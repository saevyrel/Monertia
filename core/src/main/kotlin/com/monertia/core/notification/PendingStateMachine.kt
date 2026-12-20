package com.monertia.core.notification

/**
 * 待确认事件状态机（纯函数，返回新事件，不改数据库）。
 *
 * 状态流转：
 * ```
 * create:   DETECTED -> WAITING_FOR_AMOUNT（缺金额）
 *                    -> WAITING_FOR_CLASSIFICATION（有金额但性质不明）
 * 补金额:   WAITING_FOR_AMOUNT -> WAITING_FOR_CLASSIFICATION
 * 分类:     有金额 -> READY_TO_CONFIRM；缺金额 -> 保持 WAITING_FOR_AMOUNT
 * 确认:     READY_TO_CONFIRM -> CONFIRMED（幂等；不允许换 txId）
 * 关闭:     WAITING_* / READY_TO_CONFIRM -> DISMISSED / EXPIRED
 * ```
 *
 * 约定：PendingEvent 目前没有 amountCents 字段（金额证据单独存 amount_evidence 表），
 * 因此状态本身承担「金额是否已知」的语义：
 * - WAITING_FOR_AMOUNT = 金额未知；
 * - WAITING_FOR_CLASSIFICATION = 金额已知，等待方向/类型分类；
 * - READY_TO_CONFIRM = 金额与方向都已就绪。
 *
 * 非法转换统一抛 IllegalArgumentException（调用方可据此提示或回滚），不返回静默错误。
 * 终态（CONFIRMED/DISMISSED/EXPIRED）不可复活：后续证据、分类、再次关闭都会被拒绝。
 */
object PendingStateMachine {

    /** LATER_NOTIFICATION 证据只有高置信度才允许补金额，避免把无关通知当成金额来源。 */
    const val LATER_NOTIFICATION_MIN_CONFIDENCE = 70

    private val TERMINAL_STATUSES = setOf(
        PendingStatus.CONFIRMED,
        PendingStatus.DISMISSED,
        PendingStatus.EXPIRED
    )

    fun create(
        parsed: ParsedNotification,
        captured: CapturedNotification,
        now: Long,
        expiresAt: Long? = null
    ): PendingEvent {
        val kind = parsed.pendingKind ?: when {
            parsed.evidenceType == EvidenceType.RED_PACKET -> PendingKind.WECHAT_RED_PACKET
            parsed.evidenceType == EvidenceType.SELF_TRANSFER_NOTICE -> PendingKind.SELF_TRANSFER
            parsed.evidenceType == EvidenceType.TRANSFER_PENDING -> PendingKind.WECHAT_TRANSFER_PENDING
            parsed.directionHint == DirectionHint.TRANSFER -> PendingKind.WECHAT_TRANSFER_PENDING
            !parsed.hasAmount && parsed.directionHint == DirectionHint.INCOME -> PendingKind.AMOUNT_MISSING_INCOME
            !parsed.hasAmount -> PendingKind.AMOUNT_MISSING_PAYMENT
            parsed.directionHint == DirectionHint.INCOME -> PendingKind.AMOUNT_MISSING_INCOME
            else -> PendingKind.AMBIGUOUS_MATCH
        }
        // 转账/红包在通知未明确“已收款/已领取”前，不能当作已到账收入。
        val claimRequired = parsed.needsClaim(kind, captured)
        // DETECTED 是瞬时状态：创建后立即落到具体等待态
        val status = when {
            claimRequired -> PendingStatus.WAITING_FOR_CLAIM
            parsed.hasAmount -> PendingStatus.WAITING_FOR_CLASSIFICATION
            else -> PendingStatus.WAITING_FOR_AMOUNT
        }
        val note = when {
            parsed.creditProduct != null -> "信用产品：${parsed.creditProduct}"
            kind == PendingKind.SELF_TRANSFER ->
                "疑似本人银行卡与钱包零钱/余额之间的内部划转；确认后记为内部转账，不计入收入/支出。" +
                    "若账本已有同金额的银行卡支出，请在账本「账务纠正」合并为内部转账。"
            else -> ""
        }
        return PendingEvent(
            kind = kind,
            status = status,
            directionHint = parsed.directionHint,
            // 待确认展示原始通知的完整文本（含 BIG_TEXT/TEXT_LINES/MESSAGES 合并结果）
            title = NotificationPayload.effectiveTitle(captured),
            text = NotificationPayload.effectiveText(captured),
            counterparty = parsed.counterparty,
            sourcePackage = captured.packageName,
            notificationId = null,
            occurredAt = if (captured.postTime > 0L) captured.postTime else captured.receivedAt,
            discoveredAt = now,
            expiresAt = expiresAt,
            knownAmountCents = parsed.amountCents?.takeIf { it > 0L },
            claimedAt = now.takeIf { parsed.claimed == true },
            resolvedTxId = null,
            lastEvidenceAt = null,
            note = note
        )
    }

    /**
     * 补充金额证据。
     * - 只接受正金额（分）；
     * - MANUAL / BILL_IMPORT / ACCESSIBILITY 可直接填充；
     * - LATER_NOTIFICATION 只有 confidence >= [LATER_NOTIFICATION_MIN_CONFIDENCE] 才允许填充。
     */
    fun applyEvidence(event: PendingEvent, evidence: AmountEvidence, now: Long): PendingEvent {
        requireNotTerminal(event, "补金额证据")
        val amount = evidence.amountCents
        require(amount != null && amount > 0L) {
            "金额证据必须为正金额（分），当前=${evidence.amountCents}"
        }
        require(
            evidence.source != AmountEvidenceSource.LATER_NOTIFICATION ||
                evidence.confidence >= LATER_NOTIFICATION_MIN_CONFIDENCE
        ) {
            "LATER_NOTIFICATION 证据置信度 ${evidence.confidence} 低于阈值 $LATER_NOTIFICATION_MIN_CONFIDENCE，不能填充金额"
        }
        val newStatus = when (event.status) {
            PendingStatus.WAITING_FOR_CLAIM -> PendingStatus.WAITING_FOR_CLAIM
            PendingStatus.DETECTED, PendingStatus.WAITING_FOR_AMOUNT ->
                PendingStatus.WAITING_FOR_CLASSIFICATION
            // 已有金额：保持 WAITING_FOR_CLASSIFICATION / READY_TO_CONFIRM
            else -> event.status
        }
        return event.copy(status = newStatus, knownAmountCents = amount, lastEvidenceAt = now)
    }

    /**
     * 用户确认转账/红包已经实际到账。
     * 只是解除“等待到账”，仍不直接入账；金额未知继续等金额，金额已知继续等分类。
     */
    fun markClaimed(event: PendingEvent, now: Long): PendingEvent {
        requireNotTerminal(event, "标记到账")
        require(event.status == PendingStatus.WAITING_FOR_CLAIM) {
            "只有等待到账的事件可以标记到账，当前=${event.status}"
        }
        val newStatus = if ((event.knownAmountCents ?: 0L) > 0L) {
            PendingStatus.WAITING_FOR_CLASSIFICATION
        } else {
            PendingStatus.WAITING_FOR_AMOUNT
        }
        return event.copy(status = newStatus, lastEvidenceAt = now, claimedAt = now)
    }

    /** 兼容旧命名：applyAmount 与 applyEvidence 等价；未给时间戳时取事件发现时间。 */
    fun applyAmount(event: PendingEvent, evidence: AmountEvidence): PendingEvent =
        applyEvidence(event, evidence, event.discoveredAt)

    fun applyAmount(event: PendingEvent, evidence: AmountEvidence, now: Long): PendingEvent =
        applyEvidence(event, evidence, now)

    /**
     * 分类方向与类型。方向不能是 UNKNOWN，且 txKind 必须与方向兼容；
     * 金额已有时进入 READY_TO_CONFIRM，否则继续等金额。
     * 说明：PendingEvent 模型没有 txKind 字段，这里只做合法性校验；
     * 最终交易类型由确认时调用方按本次分类结果创建。
     */
    fun classify(
        event: PendingEvent,
        direction: DirectionHint,
        txKind: TxKindHint,
        now: Long = 0L
    ): PendingEvent {
        requireNotTerminal(event, "分类")
        require(event.status != PendingStatus.WAITING_FOR_CLAIM) {
            "等待到账的事件不能直接分类，请先确认到账"
        }
        require(direction != DirectionHint.UNKNOWN) { "分类方向不能为 UNKNOWN" }
        require(isTxKindCompatible(direction, txKind)) {
            "方向 $direction 与交易类型 $txKind 不匹配"
        }
        // 金额是否已知：优先看 knownAmountCents（持久化字段），
        // 兼容旧数据时再退回状态语义（WAITING_FOR_CLASSIFICATION 表示金额已补）。
        val amountKnown = (event.knownAmountCents ?: 0L) > 0L ||
            event.status == PendingStatus.WAITING_FOR_CLASSIFICATION ||
            event.status == PendingStatus.READY_TO_CONFIRM
        val newStatus = if (amountKnown) PendingStatus.READY_TO_CONFIRM else PendingStatus.WAITING_FOR_AMOUNT
        return event.copy(directionHint = direction, status = newStatus)
    }

    /** 确认并记录关联交易。幂等：同一 txId 重复确认返回同一事件；已确认事件不允许换 txId。 */
    fun confirm(event: PendingEvent, txId: Long, now: Long): PendingEvent {
        require(txId > 0L) { "交易 id 必须为正数，当前=$txId" }
        if (event.status == PendingStatus.CONFIRMED) {
            require(event.resolvedTxId == txId) {
                "已确认事件不能更换交易（resolvedTxId=${event.resolvedTxId}，请求=$txId）"
            }
            return event
        }
        require(event.status == PendingStatus.READY_TO_CONFIRM) {
            "只有 READY_TO_CONFIRM 状态可以确认，当前=${event.status}"
        }
        return event.copy(status = PendingStatus.CONFIRMED, resolvedTxId = txId)
    }

    /** 用户忽略待确认事件；终态不允许再次关闭。 */
    fun dismiss(event: PendingEvent, now: Long): PendingEvent {
        requireNotTerminal(event, "忽略")
        return event.copy(status = PendingStatus.DISMISSED)
    }

    /** 待确认事件过期；终态不允许再次关闭。 */
    fun expire(event: PendingEvent, now: Long): PendingEvent {
        requireNotTerminal(event, "过期")
        return event.copy(status = PendingStatus.EXPIRED)
    }

    private fun requireNotTerminal(event: PendingEvent, operation: String) {
        require(event.status !in TERMINAL_STATUSES) {
            "${event.status} 是终态，不允许$operation"
        }
    }

    private fun isTxKindCompatible(direction: DirectionHint, txKind: TxKindHint): Boolean = when (direction) {
        DirectionHint.EXPENSE -> txKind == TxKindHint.CASH_EXPENSE ||
            txKind == TxKindHint.CREDIT_EXPENSE ||
            txKind == TxKindHint.NONE
        DirectionHint.INCOME -> txKind == TxKindHint.INCOME || txKind == TxKindHint.NONE
        DirectionHint.REFUND -> txKind == TxKindHint.REFUND || txKind == TxKindHint.NONE
        DirectionHint.REPAYMENT -> txKind == TxKindHint.REPAYMENT || txKind == TxKindHint.NONE
        DirectionHint.TRANSFER -> txKind == TxKindHint.TRANSFER || txKind == TxKindHint.NONE
        DirectionHint.UNKNOWN -> false
    }
}
