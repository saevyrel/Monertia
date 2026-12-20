package com.monertia.core.notification

import com.monertia.core.model.TimeX

/**
 * 通知入库决策（纯函数，不写库）。
 *
 * 决策顺序（身份优先）：
 * 1) deliveryKey 命中 -> 同一投递重复回调，IGNORE；
 * 2) 同一 notificationKey 先排除通知槽复用，剩余更新按以下规则处理：
 *    - contentHash 变化 -> CONTENT_UPDATE（持久化层更新原记录并喂待确认证据，不新建交易）；
 *    - contentHash 与 postTime 均相同 -> 重复回调；
 *    - contentHash 相同但 postTime 不同 -> CONTENT_UPDATE（刷新/重复投递）。
 * 3) 解析 kind：IGNORED / NEUTRAL_EVIDENCE / PENDING_NO_AMOUNT / TRANSACTION 分别处理。
 *
 * 匹配原则：金额必须完全相等；方向兼容；时间窗内；商户兼容；该交易尚未拥有同渠道 role。
 * 时间窗：钱包↔银行 180s，钱包↔运营商 600s，银行↔运营商 600s，银行 App↔银行短信 180s；
 * 同渠道（不同 notificationKey）不自动合并，允许两笔同金额真实交易。
 * 任何通知最多关联一笔交易：多候选一律 AMBIGUOUS_PENDING，不任选一个。
 */
object NotificationDecisions {

    private const val WALLET_BANK_WINDOW_MS = 180_000L
    private const val WALLET_CARRIER_WINDOW_MS = 600_000L
    private const val BANK_CARRIER_WINDOW_MS = 600_000L
    private const val BANK_APP_SMS_WINDOW_MS = 180_000L

    /** 内部划转待确认与后续银行/钱包通知的自动附加证据时间窗。 */
    private const val SELF_TRANSFER_ATTACH_WINDOW_MS = 180_000L

    /**
     * 手动补录（无来源记录的交易）与稍后到达的通知/短信之间的关联时间窗。
     * 金额必须完全相等、方向兼容、商户兼容；超出窗口不自动合并（交给用户核对）。
     */
    private const val MANUAL_MATCH_WINDOW_MS = 10 * 60_000L

    /**
     * 同一笔信用消费/还款的通知 ↔ 短信跨来源合并时间窗。
     * 仅在不同来源 role 之间合并（例如支付通知 WALLET + 短信 BANK_SMS），同渠道不同 key 视为独立通知；
     * 金额必须一致（或已有待确认金额未知时由新证据补金额），产品线索兼容，超窗不合并。
     */
    private const val CREDIT_EVIDENCE_ATTACH_WINDOW_MS = 180_000L

    /**
     * 银行快捷支付通知指向钱包/支付通道的语义提示。
     * 附加证据必须同时满足：已有显式 SELF_TRANSFER 待确认 + 金额一致（或待确认金额未知）+
     * 时间窗内 + 银行通知本身带通道语义（财付通/微信/零钱/支付宝/快捷支付/充值/提现/转入/转出）。
     * 绝不“仅凭同金额+接近时间”就并入内部划转，也绝不自动合并交易。
     */
    private val SELF_TRANSFER_RAIL_HINTS = listOf(
        "财付通", "微信", "零钱", "支付宝", "快捷支付", "网上支付", "第三方支付", "充值", "提现", "转入", "转出"
    )

    /** 唯一候选需要达到的最低匹配分，低于该分说明证据不足，不自动合并。 */
    private const val STRONG_MATCH_SCORE = 60

    /** 无候选时允许自动建交易的解析置信度下限。 */
    private const val AUTO_CREATE_CONFIDENCE = 70

    fun decide(
        captured: CapturedNotification,
        parsed: ParsedNotification,
        context: DecisionContext
    ): IngestDecision {
        val role = NotificationSourceClassifier.roleOf(captured, parsed)
        val contentHash = NotificationIdentity.contentHash(captured)

        // 1) 同一投递的重复回调：身份最高优先级
        context.existingByDeliveryKey?.let { existing ->
            return IngestDecision(
                identity = IdentityDecision.DUPLICATE_DELIVERY,
                action = IngestAction.IGNORE,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                duplicateOfNotificationId = existing.id,
                confidence = 100,
                reason = "deliveryKey 命中已有通知（id=${existing.id}），属于同一投递重复回调"
            )
        }

        // 2) 同一 notificationKey：内容更新 vs 重复回调
        val existing = context.existingByNotificationKey
        if (existing != null && !existing.startsSeparateEvent(captured, parsed)) {
            val sameContent = existing.contentHash.equals(contentHash, ignoreCase = true)
            val samePostTime = existing.postTime == captured.postTime
            val identity = when {
                !sameContent -> IdentityDecision.CONTENT_UPDATE
                samePostTime -> IdentityDecision.DUPLICATE_DELIVERY
                else -> IdentityDecision.CONTENT_UPDATE
            }
            val reason = when (identity) {
                IdentityDecision.CONTENT_UPDATE ->
                    "同一 notificationKey 的内容更新（postTime=${captured.postTime}），由持久化层更新原记录，不新建交易"
                else ->
                    "同一 notificationKey 且 contentHash/postTime 相同，属于重复回调"
            }
            return IngestDecision(
                identity = identity,
                action = IngestAction.IGNORE,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                duplicateOfNotificationId = existing.id,
                confidence = 100,
                reason = reason
            )
        }

        // 2.5) 同一通知被以不同 notificationKey 重发：同包名 + 同内容 + 同 postTime。
        // 两笔真实交易不可能在同一毫秒有完全相同内容，按重复投递忽略，不新建第二笔待确认/交易。
        context.existingSameContentSamePostTime?.let { original ->
            return IngestDecision(
                identity = IdentityDecision.DUPLICATE_DELIVERY,
                action = IngestAction.IGNORE,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                duplicateOfNotificationId = original.id,
                confidence = 100,
                reason = "同一通知在不同 notificationKey 下以相同 postTime 与相同内容重发（疑似多 key 重发），按重复投递忽略"
            )
        }

        // 2.8) 第二道保险：即使 parser 误将运营商月账单/账期或充值确认返回为支出或待确认，
        // 只要来源是运营商（非钱包/银行），绝不独立创建交易或待确认。
        val isWalletOrBank = NotificationSourceClassifier.isWalletChannel(parsed.channel) ||
            NotificationSourceClassifier.isBankChannel(parsed.channel) ||
            NotificationSourceClassifier.isWalletChannel(NotificationSourceClassifier.channelOf(captured)) ||
            NotificationSourceClassifier.isBankChannel(NotificationSourceClassifier.channelOf(captured)) ||
            NotificationSourceClassifier.isBankAppPackage(captured.packageName)
        if (!isWalletOrBank) {
            val normTitle = NotificationIdentity.normalize(NotificationPayload.effectiveTitle(captured))
            val normText = NotificationIdentity.normalize(NotificationPayload.effectiveText(captured))
            val rawForBill = listOf(normTitle, normText).filter { it.isNotEmpty() }.joinToString(" ")
            val hardBill = NotificationSourceClassifier.carrierHardBillMarker(rawForBill)
            val strongCompletion = NotificationSourceClassifier.carrierStrongCompletionSignal(rawForBill)
            val billMarker = NotificationSourceClassifier.carrierBillMarker(rawForBill)
            val isCarrierSource = NotificationSourceClassifier.carrierOf(captured, normTitle, normText) != null ||
                role == TxSourceRole.CARRIER_CONFIRMATION
            if (isCarrierSource) {
                if (hardBill != null || (strongCompletion == null && billMarker != null)) {
                    return IngestDecision(
                        identity = IdentityDecision.NEW_NOTIFICATION,
                        action = IngestAction.IGNORE,
                        evidenceType = EvidenceType.UNKNOWN,
                        sourceRole = role,
                        confidence = 0,
                        reason = "决策层拦截：运营商账单/账期通知（含“${hardBill ?: billMarker ?: "账单"}”）只作参考，不创建交易或待确认"
                    )
                }
                if (strongCompletion != null &&
                    (parsed.kind == ParsedKind.TRANSACTION || parsed.kind == ParsedKind.PENDING_NO_AMOUNT)
                ) {
                    return IngestDecision(
                        identity = IdentityDecision.NEW_NOTIFICATION,
                        action = IngestAction.IGNORE,
                        evidenceType = EvidenceType.CARRIER_TOPUP_CONFIRMATION,
                        sourceRole = TxSourceRole.CARRIER_CONFIRMATION,
                        confidence = 0,
                        reason = "决策层拦截：运营商充值确认（含“$strongCompletion”）只能作为中性证据，不独立入账"
                    )
                }
            }
        }

        // 3) 解析结果分流
        if (parsed.kind == ParsedKind.IGNORED) {
            return IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.IGNORE,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = "解析器判定为非交易通知：${parsed.reasons.firstOrNull().orEmpty()}"
            )
        }

        // 还款/账单提醒：只说明将来要还，不是已完成还款，也不忽略成“成功”；绝不入账。
        if (parsed.kind == ParsedKind.REPAYMENT_REMINDER) {
            return IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.IGNORE,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = 0,
                reason = "还款/账单提醒，不是已完成还款，不进入账本：${parsed.reasons.firstOrNull().orEmpty()}"
            )
        }

        if (parsed.kind == ParsedKind.UNKNOWN) {
            return IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.IGNORE,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = "解析结果未知，仅保存原始记录，不入账"
            )
        }

        // 4) 中性证据：只能佐证已有交易，绝不独立产生收入/支出
        if (parsed.kind == ParsedKind.NEUTRAL_EVIDENCE) {
            val amount = parsed.amountCents
            if (amount == null || amount <= 0L) {
                return IngestDecision(
                    identity = IdentityDecision.NEW_NOTIFICATION,
                    action = IngestAction.IGNORE,
                    evidenceType = parsed.evidenceType,
                    sourceRole = role,
                    confidence = parsed.confidence,
                    reason = "中性证据无金额，无法匹配交易，仅保存为证据"
                )
            }
            val matches = eligibleMatches(captured, parsed, role, context)
            if (matches.size == 1 && matches[0].strong) {
                return IngestDecision(
                    identity = IdentityDecision.NEW_NOTIFICATION,
                    action = IngestAction.LINK_TO_TX,
                    targetTxId = matches[0].candidate.txId,
                    evidenceType = parsed.evidenceType,
                    sourceRole = role,
                    confidence = matches[0].score,
                    reason = "中性证据存在唯一强候选交易，关联为佐证"
                )
            }
            return IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.IGNORE,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = if (matches.isEmpty()) {
                    "中性证据没有匹配交易，仅保存为证据"
                } else {
                    "中性证据存在多个/弱候选交易，保留证据但不自动关联"
                }
            )
        }

        // 5) 解析器已判定为「无金额待确认」
        if (parsed.kind == ParsedKind.PENDING_NO_AMOUNT) {
            val pendingKind = parsed.pendingKind ?: if (parsed.directionHint == DirectionHint.INCOME) {
                PendingKind.AMOUNT_MISSING_INCOME
            } else {
                PendingKind.AMOUNT_MISSING_PAYMENT
            }
            // 内部划转：不产生收入/支出；已有同金额/未知金额的内部划转待确认时，仅把本条作为佐证附加。
            if (pendingKind == PendingKind.SELF_TRANSFER) {
                val attach = findSelfTransferAttach(captured, parsed, role, context, explicitSelfTransfer = true)
                attach.target?.let { target ->
                    return attachDecision(parsed, role, target, attach.reason)
                }
                return IngestDecision(
                    identity = IdentityDecision.NEW_NOTIFICATION,
                    action = IngestAction.CREATE_PENDING,
                    pendingKind = PendingKind.SELF_TRANSFER,
                    pendingStatus = if (parsed.hasAmount) PendingStatus.WAITING_FOR_CLASSIFICATION
                    else PendingStatus.WAITING_FOR_AMOUNT,
                    evidenceType = parsed.evidenceType,
                    sourceRole = role,
                    confidence = parsed.confidence,
                    reason = when {
                        attach.ambiguous ->
                            "存在多笔同金额的内部划转待确认（${attach.candidateIds.joinToString { "#$it" }}），" +
                                "无法判断归属，本条另行进入待确认，不自动合并"
                        parsed.hasAmount ->
                            "识别到内部划转语义（零钱充值/提现/转入/余额充值等）且有金额，进入待确认，" +
                                "等待用户确认转入/转出账户后记为内部转账，不产生收入/支出"
                        else ->
                            "识别到内部划转语义但缺少金额，进入待确认等待补金额，不产生收入/支出"
                    }
                )
            }
            // 信用消费/还款（金额缺失）：若已有同一笔的信用待确认（另一来源先到），把本条作为佐证合并；
            // 不新建第二条待确认。金额由后续来源补齐，已有金额则不覆盖金额。
            if (parsed.txKindHint == TxKindHint.CREDIT_EXPENSE || parsed.txKindHint == TxKindHint.REPAYMENT) {
                val attach = findCreditEvidenceAttach(captured, parsed, role, context)
                attach.target?.let { target ->
                    return IngestDecision(
                        identity = IdentityDecision.NEW_NOTIFICATION,
                        action = IngestAction.ATTACH_CREDIT_EVIDENCE,
                        targetPendingId = target.id,
                        pendingKind = target.kind,
                        pendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
                        evidenceType = parsed.evidenceType,
                        sourceRole = role,
                        confidence = maxOf(parsed.confidence, 85),
                        reason = attach.reason
                    )
                }
                if (attach.ambiguous) {
                    return IngestDecision(
                        identity = IdentityDecision.NEW_NOTIFICATION,
                        action = IngestAction.CREATE_PENDING,
                        pendingKind = pendingKind,
                        pendingStatus = PendingStatus.WAITING_FOR_AMOUNT,
                        evidenceType = parsed.evidenceType,
                        sourceRole = role,
                        confidence = parsed.confidence,
                        reason = "存在多笔同产品/同金额的信用待确认（${attach.candidateIds.joinToString { "#$it" }}），" +
                            "无法确定归属，本条另行进入待确认，不自动合并"
                    )
                }
            }
            val awaitingClaim = parsed.needsClaim(pendingKind, captured)
            return IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.CREATE_PENDING,
                pendingKind = pendingKind,
                pendingStatus = when {
                    awaitingClaim -> PendingStatus.WAITING_FOR_CLAIM
                    parsed.hasAmount -> PendingStatus.WAITING_FOR_CLASSIFICATION
                    else -> PendingStatus.WAITING_FOR_AMOUNT
                },
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = if (awaitingClaim) "转账/红包尚未确认到账，等待用户确认领取（pendingKind=$pendingKind）"
                else if (parsed.hasAmount) "金额已识别，等待核对用途"
                else "无金额通知进入待确认，等待补金额（pendingKind=$pendingKind）"
            )
        }

        // 6) TRANSACTION
        val amount = parsed.amountCents
        if (amount == null || amount <= 0L) {
            val pendingKind = if (parsed.directionHint == DirectionHint.INCOME) {
                PendingKind.AMOUNT_MISSING_INCOME
            } else {
                PendingKind.AMOUNT_MISSING_PAYMENT
            }
            return IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.CREATE_PENDING,
                pendingKind = pendingKind,
                pendingStatus = PendingStatus.WAITING_FOR_AMOUNT,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = "交易类通知缺少金额，进入待确认且不猜测金额"
            )
        }

        // 转账 / 红包性质不明：先分类（内部划转还是真实收支），不直接入账
        val redPacketUnclear =
            parsed.evidenceType == EvidenceType.RED_PACKET && parsed.directionHint == DirectionHint.UNKNOWN
        if (parsed.directionHint == DirectionHint.TRANSFER ||
            parsed.txKindHint == TxKindHint.TRANSFER ||
            redPacketUnclear
        ) {
            val pendingKind = if (parsed.evidenceType == EvidenceType.RED_PACKET) {
                PendingKind.WECHAT_RED_PACKET
            } else {
                PendingKind.WECHAT_TRANSFER_PENDING
            }
            return IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.CREATE_PENDING,
                pendingKind = pendingKind,
                pendingStatus = if (parsed.needsClaim(pendingKind, captured)) PendingStatus.WAITING_FOR_CLAIM
                else PendingStatus.WAITING_FOR_CLASSIFICATION,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = if (parsed.needsClaim(pendingKind, captured)) "转账/红包尚未确认到账，等待用户确认领取"
                else "转账/红包性质不明，进入待确认等待分类"
            )
        }

        val matches = eligibleMatches(captured, parsed, role, context)
        // 信用消费/还款：没有可关联的已有交易时，若存在同一笔的信用待确认（另一来源先到，
        // 例如支付通知先建“自动发现/还款待确认”，短信随后到达），只把本条合并为佐证证据，
        // 不新建第二笔待确认；不同来源 role 才合并，金额/产品/时间窗必须兼容。
        if (matches.isEmpty() &&
            (parsed.txKindHint == TxKindHint.CREDIT_EXPENSE || parsed.txKindHint == TxKindHint.REPAYMENT) &&
            (parsed.directionHint == DirectionHint.EXPENSE || parsed.directionHint == DirectionHint.REPAYMENT)
        ) {
            val creditAttach = findCreditEvidenceAttach(captured, parsed, role, context)
            creditAttach.target?.let { target ->
                return IngestDecision(
                    identity = IdentityDecision.NEW_NOTIFICATION,
                    action = IngestAction.ATTACH_CREDIT_EVIDENCE,
                    targetPendingId = target.id,
                    pendingKind = target.kind,
                    pendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
                    evidenceType = parsed.evidenceType,
                    sourceRole = role,
                    confidence = maxOf(parsed.confidence, 85),
                    reason = creditAttach.reason
                )
            }
            if (creditAttach.ambiguous) {
                return IngestDecision(
                    identity = IdentityDecision.NEW_NOTIFICATION,
                    action = IngestAction.AMBIGUOUS_PENDING,
                    pendingKind = PendingKind.AMBIGUOUS_MATCH,
                    pendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
                    evidenceType = parsed.evidenceType,
                    sourceRole = role,
                    confidence = parsed.confidence,
                    reason = "存在多笔同产品/同金额的信用待确认（${creditAttach.candidateIds.joinToString { "#$it" }}），" +
                        "无法确定归属，未自动入账，请人工确认"
                )
            }
        }
        // 银行快捷支付通知（如“财付通快捷支付转出/支出”）遇到已存在的内部划转待确认时：
        // 若没有可强关联的已有交易，则只作为佐证附加到该待确认，不自动创建一笔支出。
        // 注意：若已有同金额银行卡支出交易（例如银行通知先到、之后才有钱包充值提示），
        // 上面的 matches 会先命中已有交易并按原逻辑关联/去重，这里不会重复追加。
        if (matches.isEmpty() || (matches.size == 1 && !matches[0].strong)) {
            val attach = findSelfTransferAttach(captured, parsed, role, context, explicitSelfTransfer = false)
            attach.target?.let { target ->
                return attachDecision(parsed, role, target, attach.reason)
            }
            if (attach.ambiguous) {
                return IngestDecision(
                    identity = IdentityDecision.NEW_NOTIFICATION,
                    action = IngestAction.CREATE_PENDING,
                    pendingKind = PendingKind.SUSPECTED_DUPLICATE,
                    pendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
                    evidenceType = parsed.evidenceType,
                    sourceRole = role,
                    confidence = parsed.confidence,
                    reason = "存在多笔同金额的内部划转待确认（${attach.candidateIds.joinToString { "#$it" }}），" +
                        "这笔银行通知无法确定归属，未自动入账，请人工确认"
                )
            }
        }
        val creditDiscoveryEligible = parsed.txKindHint == TxKindHint.CREDIT_EXPENSE &&
            !parsed.creditProduct.isNullOrBlank() && (parsed.amountCents ?: 0L) > 0L
        val creditRepaymentEligible = parsed.txKindHint == TxKindHint.REPAYMENT &&
            (parsed.amountCents ?: 0L) > 0L
        return when {
            // 多候选：绝不任选一个
            matches.size >= 2 -> IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.AMBIGUOUS_PENDING,
                targetTxId = null,
                pendingKind = PendingKind.AMBIGUOUS_MATCH,
                pendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = matches.maxOf { it.score },
                reason = "存在 ${matches.size} 笔同金额候选交易（${matches.joinToString { it.candidate.txId.toString() }}），保留待确认，不自动关联"
            )

            // 唯一且证据充分：跨渠道关联
            matches.size == 1 && matches[0].strong -> IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.LINK_TO_TX,
                targetTxId = matches[0].candidate.txId,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = matches[0].score,
                reason = "唯一强候选交易（金额相等、方向兼容、时间窗内、商户兼容），关联到一笔交易"
            )

            // 唯一但证据不足：可能是重复，交由用户确认
            matches.size == 1 -> IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.CREATE_PENDING,
                pendingKind = PendingKind.SUSPECTED_DUPLICATE,
                pendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = "存在唯一候选但匹配证据不足（匹配分=${matches[0].score}），进入待确认防止重复记账"
            )

            // 同额重发、时间戳冲突或乱序的不同凭证交由用户核对，避免自动再扣。
            existing != null && existing.parse.kind == ParsedKind.TRANSACTION &&
                !(existing.parse.externalId != null && parsed.externalId != null &&
                    existing.parse.externalId != parsed.externalId) &&
                (existing.parse.externalId != null && existing.parse.externalId == parsed.externalId ||
                    captured.postTime <= existing.postTime ||
                    (existing.parse.amountCents == parsed.amountCents &&
                        existing.parse.directionHint == parsed.directionHint)) -> IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.CREATE_PENDING,
                pendingKind = PendingKind.SUSPECTED_DUPLICATE,
                pendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = "通知可能重复或订单信息有变化，请核对是否为另一笔"
            )

            // 无候选：高置信度且方向明确才自动建交易
            parsed.confidence >= AUTO_CREATE_CONFIDENCE && isDirectionExplicit(parsed.directionHint) ->
                IngestDecision(
                    identity = IdentityDecision.NEW_NOTIFICATION,
                    action = IngestAction.CREATE_TRANSACTION,
                    // 信用消费无匹配交易时：先尝试按产品线索自动匹配信用账户；匹配不到唯一账户，
                    // 由持久化层创建“自动发现待确认”（而不是静默入账或取第一个相似账户）。
                    pendingKind = when {
                        creditDiscoveryEligible -> PendingKind.CREDIT_PRODUCT_DISCOVERY
                        creditRepaymentEligible -> PendingKind.CREDIT_REPAYMENT_PENDING
                        else -> null
                    },
                    evidenceType = parsed.evidenceType,
                    sourceRole = role,
                    confidence = parsed.confidence,
                    reason = "无匹配交易，置信度 ${parsed.confidence} 且方向明确，创建交易"
                )

            // 低置信度/方向不明：待分类
            else -> IngestDecision(
                identity = IdentityDecision.NEW_NOTIFICATION,
                action = IngestAction.CREATE_PENDING,
                pendingKind = when {
                    creditDiscoveryEligible -> PendingKind.CREDIT_PRODUCT_DISCOVERY
                    creditRepaymentEligible -> PendingKind.CREDIT_REPAYMENT_PENDING
                    else -> PendingKind.AMBIGUOUS_MATCH
                },
                pendingStatus = PendingStatus.WAITING_FOR_CLASSIFICATION,
                evidenceType = parsed.evidenceType,
                sourceRole = role,
                confidence = parsed.confidence,
                reason = "无匹配交易但置信度/方向不足（confidence=${parsed.confidence}），进入待确认"
            )
        }
    }

    // ------------------------------------------------------------ 匹配辅助

    private data class Match(
        val candidate: TxCandidate,
        val score: Int,
        val strong: Boolean
    )

    private fun isDirectionExplicit(direction: DirectionHint): Boolean = when (direction) {
        DirectionHint.EXPENSE, DirectionHint.INCOME, DirectionHint.REFUND, DirectionHint.REPAYMENT -> true
        else -> false
    }

    private fun notificationTime(captured: CapturedNotification): Long =
        if (captured.postTime > 0L) captured.postTime else captured.receivedAt

    private fun eligibleMatches(
        captured: CapturedNotification,
        parsed: ParsedNotification,
        role: TxSourceRole?,
        context: DecisionContext
    ): List<Match> {
        val amount = parsed.amountCents ?: return emptyList()
        val roleValue = role ?: return emptyList()
        val at = notificationTime(captured)
        return context.candidates.mapNotNull { candidate ->
            if (candidate.amountCents != amount) return@mapNotNull null
            // 手动补录/无来源记录的交易：允许在较短时间内（金额相等、方向兼容、商户兼容）与通知关联为佐证，
            // 避免“手动记一笔 + 稍后通知/短信到达”重复入账。不改写金额/时间，只把通知挂为证据。
            val manualEntry = candidate.isManualEntry ||
                (candidate.sourceCount == 0 && !hasWalletSource(candidate) && !hasBankSource(candidate) && !hasCarrierSource(candidate))
            if (manualEntry) {
                if (!TimeX.withinMillis(at, candidate.occurredAt, MANUAL_MATCH_WINDOW_MS)) return@mapNotNull null
            } else {
                if (candidateOwnsSameRole(candidate, roleValue)) return@mapNotNull null
                val window = windowMillis(roleValue, candidate) ?: return@mapNotNull null
                if (!TimeX.withinMillis(at, candidate.occurredAt, window)) return@mapNotNull null
            }
            if (!directionCompatible(parsed.directionHint, candidate.direction)) return@mapNotNull null
            if (!merchantCompatible(parsed.merchant, candidate.merchant)) return@mapNotNull null
            val score = matchScore(captured, parsed, candidate)
            Match(candidate, score, score >= STRONG_MATCH_SCORE)
        }.sortedByDescending { it.score }
    }

    /**
     * 该交易是否已拥有与本次通知相同的渠道 role。
     * 银行 App 与银行短信在模型里都折叠为 hasBankSource，因此能拿到 channels 时按渠道名区分，
     * 拿不到时保守视为同 role（宁可待确认，不重复关联）。
     */
    private fun candidateOwnsSameRole(candidate: TxCandidate, role: TxSourceRole): Boolean =
        when (role) {
            TxSourceRole.WALLET -> hasWalletSource(candidate)
            TxSourceRole.BANK_APP -> candidateHasBankRole(candidate, TxSourceRole.BANK_APP)
            TxSourceRole.BANK_SMS -> candidateHasBankRole(candidate, TxSourceRole.BANK_SMS)
            TxSourceRole.CARRIER_CONFIRMATION -> hasCarrierSource(candidate)
            else -> false
        }

    private fun candidateHasBankRole(candidate: TxCandidate, role: TxSourceRole): Boolean {
        if (!hasBankSource(candidate)) return false
        // 有 roles 时按精确来源 role 判断（银行 App 与银行短信是不同 role，可以互相匹配）
        if (candidate.roles.isNotEmpty()) return candidate.roles.contains(role.name)
        // 旧数据无 roles 时退化为渠道名判断
        val hasSms = candidate.channels.contains(NotificationSourceClassifier.SMS_CHANNEL)
        val hasApp = candidate.channels.any { NotificationSourceClassifier.isBankChannel(it) }
        return when {
            hasSms || hasApp -> when (role) {
                TxSourceRole.BANK_SMS -> hasSms
                TxSourceRole.BANK_APP -> hasApp
                else -> false
            }
            // 有银行来源但渠道未知：保守视为已拥有该 role
            else -> true
        }
    }

    /** 按来源 role 与候选交易已有来源选择时间窗；返回 null 表示不允许自动合并。 */
    private fun windowMillis(role: TxSourceRole, candidate: TxCandidate): Long? = when (role) {
        TxSourceRole.WALLET -> when {
            hasBankSource(candidate) -> WALLET_BANK_WINDOW_MS
            hasCarrierSource(candidate) -> WALLET_CARRIER_WINDOW_MS
            else -> null
        }
        TxSourceRole.BANK_APP, TxSourceRole.BANK_SMS -> when {
            hasWalletSource(candidate) -> WALLET_BANK_WINDOW_MS
            hasCarrierSource(candidate) -> BANK_CARRIER_WINDOW_MS
            hasBankSource(candidate) ->
                if (bankRolesDiffer(role, candidate)) BANK_APP_SMS_WINDOW_MS else null
            else -> null
        }
        TxSourceRole.CARRIER_CONFIRMATION -> when {
            hasWalletSource(candidate) || hasBankSource(candidate) -> BANK_CARRIER_WINDOW_MS
            else -> null
        }
        else -> null
    }

    /** 候选来源既看显式 flag / roles，也看 channels，避免调用方漏填时失配。 */
    private fun hasWalletSource(candidate: TxCandidate): Boolean =
        candidate.hasWalletSource ||
            candidate.roles.contains(TxSourceRole.WALLET.name) ||
            candidate.channels.any { NotificationSourceClassifier.isWalletChannel(it) }

    private fun hasBankSource(candidate: TxCandidate): Boolean =
        candidate.hasBankSource ||
            candidate.roles.contains(TxSourceRole.BANK_APP.name) ||
            candidate.roles.contains(TxSourceRole.BANK_SMS.name) ||
            candidate.channels.any { NotificationSourceClassifier.isBankChannel(it) }

    private fun hasCarrierSource(candidate: TxCandidate): Boolean =
        candidate.hasCarrierSource ||
            candidate.roles.contains(TxSourceRole.CARRIER_CONFIRMATION.name) ||
            candidate.channels.any { NotificationSourceClassifier.isCarrierChannel(it) }

    private fun bankRolesDiffer(newRole: TxSourceRole, candidate: TxCandidate): Boolean {
        if (candidate.roles.isNotEmpty()) {
            val bankRoles = candidate.roles.filter {
                it == TxSourceRole.BANK_APP.name || it == TxSourceRole.BANK_SMS.name
            }
            return bankRoles.isNotEmpty() && bankRoles.none { it == newRole.name }
        }
        val hasSms = candidate.channels.contains(NotificationSourceClassifier.SMS_CHANNEL)
        val hasApp = candidate.channels.any { NotificationSourceClassifier.isBankChannel(it) }
        return when (newRole) {
            TxSourceRole.BANK_SMS -> hasApp && !hasSms
            TxSourceRole.BANK_APP -> hasSms && !hasApp
            else -> false
        }
    }

    private fun directionCompatible(notification: DirectionHint, candidate: DirectionHint): Boolean {
        if (notification == DirectionHint.UNKNOWN || candidate == DirectionHint.UNKNOWN) return true
        return notification == candidate
    }

    /**
     * 商户兼容：双方都有商户时必须相等/包含；一方缺失算中性；
     * 商户不同但金额相同不得自动合并。
     */
    private fun merchantCompatible(a: String?, b: String?): Boolean {
        val left = a?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val right = b?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        return left == right || left.contains(right) || right.contains(left)
    }

    private fun matchScore(
        captured: CapturedNotification,
        parsed: ParsedNotification,
        candidate: TxCandidate
    ): Int {
        var score = 50 // 金额完全相等
        score += when {
            parsed.directionHint == candidate.direction -> 15
            parsed.directionHint == DirectionHint.UNKNOWN || candidate.direction == DirectionHint.UNKNOWN -> 10
            else -> 0
        }
        val dt = TimeX.distanceSaturated(notificationTime(captured), candidate.occurredAt)
        if (dt <= 60_000L) score += 10
        if (parsed.merchant != null && candidate.merchant != null) score += 10
        if (parsed.confidence >= AUTO_CREATE_CONFIDENCE) score += 10
        return score.coerceAtMost(100)
    }

    // ------------------------------------------------------------ 信用待确认跨来源合并

    private data class CreditAttachResult(
        val target: PendingEvent?,
        val ambiguous: Boolean,
        val candidateIds: List<Long>,
        val reason: String
    )

    /**
     * 查找同一笔信用消费/还款已有的待确认（自动发现、还款待确认、缺金额信用待确认），
     * 供通知 ↔ 短信跨来源合并为同一笔（不新建第二笔待确认/交易）。
     *
     * 合并条件（全部满足，证据不足则不合并）：
     * - 已有待确认带 `M6CREDIT:` 元数据（新流程创建），场景为自动发现/还款/信用；
     * - 方向一致：信用消费只与消费待确认合并，还款只与还款待确认合并；
     * - 金额一致，或已有待确认金额未知（由本条补金额）；两者都有金额且不等 → 不合并；
     * - 产品线索兼容：双方都有产品键时必须相等；一方缺失时仅在“还款待确认”场景允许；
     * - 时间窗 [CREDIT_EVIDENCE_ATTACH_WINDOW_MS] 内（以首次发现时间与通知时间为准）；
     * - 来源 role 不同（同一渠道不同 key 可能真是两笔，不自动合并；跨渠道才互为佐证），
     *   且该 role 未在已有待确认的来源里出现过。
     * 多个候选时不任选：返回 ambiguous，由调用方转人工确认。
     */
    private fun findCreditEvidenceAttach(
        captured: CapturedNotification,
        parsed: ParsedNotification,
        role: TxSourceRole?,
        context: DecisionContext
    ): CreditAttachResult {
        val empty = CreditAttachResult(null, false, emptyList(), "")
        val roleValue = role ?: return empty
        val at = notificationTime(captured)
        val amount = parsed.amountCents
        val parsedKey = CreditProductCatalog.productKey(parsed.creditProduct)
        val expectedDirection = when (parsed.txKindHint) {
            TxKindHint.CREDIT_EXPENSE -> DirectionHint.EXPENSE
            TxKindHint.REPAYMENT -> DirectionHint.REPAYMENT
            else -> return empty
        }
        if (parsed.directionHint != expectedDirection) return empty
        val candidates = context.existingPending.mapNotNull { p ->
            if (p.kind == PendingKind.SELF_TRANSFER || p.kind == PendingKind.WECHAT_TRANSFER_PENDING ||
                p.kind == PendingKind.WECHAT_RED_PACKET
            ) return@mapNotNull null
            val meta = CreditPendingMeta.decode(p.note) ?: return@mapNotNull null
            val sceneDirection = when (meta.scene) {
                CreditPendingScene.DISCOVERY, CreditPendingScene.CREDIT -> DirectionHint.EXPENSE
                CreditPendingScene.REPAYMENT -> DirectionHint.REPAYMENT
                else -> return@mapNotNull null
            }
            if (sceneDirection != expectedDirection) return@mapNotNull null
            val pendingKey = meta.productKey ?: CreditProductCatalog.productKey(meta.product)
            if (parsedKey != null && pendingKey != null && parsedKey != pendingKey) return@mapNotNull null
            // 还款场景允许一方缺产品名（还款成功可能只写金额）；消费场景缺少产品线索说明不是同一笔。
            if (expectedDirection == DirectionHint.EXPENSE && (parsedKey == null || pendingKey == null)) {
                return@mapNotNull null
            }
            val pendingAmount = p.knownAmountCents
            if (amount != null && pendingAmount != null && amount != pendingAmount) return@mapNotNull null
            if (!TimeX.withinMillis(at, p.occurredAt, CREDIT_EVIDENCE_ATTACH_WINDOW_MS)) return@mapNotNull null
            if (meta.sourceRoles.contains(roleValue.name)) return@mapNotNull null
            // 兼容旧格式“信用产品：X”（未带来源 roles）：无法证明跨渠道时不合并，避免把同渠道两条通知并成一笔。
            if (meta.sourceRoles.isEmpty()) return@mapNotNull null
            p
        }
        return when {
            candidates.size == 1 -> {
                val target = candidates.single()
                val meta = CreditPendingMeta.decode(target.note)
                val roleLabel = creditSourceLabel(roleValue.name)
                CreditAttachResult(
                    target = target, ambiguous = false, candidateIds = listOf(target.id),
                    reason = "同一笔信用${if (expectedDirection == DirectionHint.REPAYMENT) "还款" else "消费"}的" +
                        "新来源（$roleLabel，金额一致/可补金额、产品线索兼容且在时间窗内），" +
                        "作为佐证合并到待确认 #${target.id}（${meta?.sourceLabels?.joinToString("+").orEmpty()}），" +
                        "不重复记账"
                )
            }
            candidates.size > 1 -> CreditAttachResult(
                target = null, ambiguous = true, candidateIds = candidates.map { it.id },
                reason = "存在 ${candidates.size} 笔同产品/同金额的信用待确认（${candidates.joinToString { "#${it.id}" }}），" +
                    "无法判断归属，本条不自动合并"
            )
            else -> empty
        }
    }

    // ------------------------------------------------------------ 内部划转待确认 / 佐证附加

    private data class AttachResult(
        val target: PendingEvent?,
        val ambiguous: Boolean,
        val candidateIds: List<Long>,
        val reason: String
    )

    /**
     * 查找可以附加证据的内部划转待确认。
     *
     * @param explicitSelfTransfer 本条通知本身已被解析器判定为内部划转（零钱充值/提现/余额充值等）。
     *   为 false 时表示普通银行扣款通知：必须带支付通道语义（财付通/微信/零钱/支付宝/快捷支付/充值/提现/转入/转出）、
     *   不带具体消费商户，且方向为支出/未知，才允许附加到已有内部划转待确认。
     * 约束：金额一致（或待确认金额未知）、180s 内、唯一候选；多候选时返回 ambiguous，不任选、不自动合并。
     */
    private fun findSelfTransferAttach(
        captured: CapturedNotification,
        parsed: ParsedNotification,
        role: TxSourceRole?,
        context: DecisionContext,
        explicitSelfTransfer: Boolean
    ): AttachResult {
        val empty = AttachResult(null, false, emptyList(), "")
        val amount = parsed.amountCents
        if (amount == null || amount <= 0L) return empty
        val roleValue = role ?: return empty
        val text = NotificationPayload.effectiveTitle(captured) + " " + NotificationPayload.effectiveText(captured)
        val railHit = SELF_TRANSFER_RAIL_HINTS.firstOrNull { text.contains(it) }
        if (!explicitSelfTransfer) {
            if (roleValue != TxSourceRole.BANK_APP && roleValue != TxSourceRole.BANK_SMS) return empty
            if (railHit == null) return empty
            if (parsed.directionHint != DirectionHint.EXPENSE && parsed.directionHint != DirectionHint.UNKNOWN) return empty
            val merchant = parsed.merchant?.trim().orEmpty()
            val merchantIsRail = merchant.isNotEmpty() && SELF_TRANSFER_RAIL_HINTS.any { merchant.contains(it) }
            if (merchant.isNotEmpty() && !merchantIsRail) return empty
        }
        val at = notificationTime(captured)
        val newFlow = if (explicitSelfTransfer) selfTransferFlow(text) else null
        val candidates = context.existingPending
            .filter { it.kind == PendingKind.SELF_TRANSFER }
            .filter { pending ->
                val pendingAmount = pending.knownAmountCents
                if (pendingAmount != null && pendingAmount != amount) return@filter false
                if (!TimeX.withinMillis(at, pending.occurredAt, SELF_TRANSFER_ATTACH_WINDOW_MS)) return@filter false
                if (explicitSelfTransfer && newFlow != null) {
                    val pendingFlow = selfTransferFlow(pending.title + " " + pending.text)
                    // 充值流入与提现流出即使金额相同也不是同一笔，不互相附加
                    if (pendingFlow != null && pendingFlow != newFlow) return@filter false
                }
                if (explicitSelfTransfer) {
                    // 同一来源渠道的两条“明确划转”通知（如钱包连续两次零钱充值）可能是两笔真实业务，
                    // 不自动并成一条待确认；跨渠道（钱包↔银行/银行App↔银行短信）才互为佐证。
                    val pendingRole = selfTransferRoleOfPending(pending.sourcePackage)
                    if (pendingRole != null && pendingRole == roleValue) return@filter false
                } else {
                    // 普通银行扣款通知（如“财付通快捷支付转出”）是充值腿；对“提现/转出到银行卡”的待确认
                    // 不能作为佐证（提现的银行侧应是入账通知），避免同金额巧合被并入。
                    val pendingFlow = selfTransferFlow(pending.title + " " + pending.text)
                    if (pendingFlow == "OUT") return@filter false
                }
                true
            }
        return when {
            candidates.size == 1 -> {
                val target = candidates.single()
                val reason = if (explicitSelfTransfer) {
                    "识别到新的内部划转通知（金额 $amount 分，与待确认 #${target.id} 一致且在 " +
                        "${SELF_TRANSFER_ATTACH_WINDOW_MS / 1000}s 内），作为佐证附加到原待确认，不新建交易"
                } else {
                    "银行通知命中支付通道语义（$railHit），金额/时间与内部划转待确认 #${target.id} 一致，" +
                        "作为佐证附加，不自动创建支出"
                }
                AttachResult(target, false, listOf(target.id), reason)
            }
            candidates.size > 1 -> AttachResult(
                null, true, candidates.map { it.id },
                "存在 ${candidates.size} 笔同金额内部划转待确认（${candidates.joinToString { "#${it.id}" }}），无法确定归属"
            )
            else -> empty
        }
    }

    private fun attachDecision(
        parsed: ParsedNotification,
        role: TxSourceRole?,
        target: PendingEvent,
        reason: String
    ): IngestDecision = IngestDecision(
        identity = IdentityDecision.NEW_NOTIFICATION,
        action = IngestAction.ATTACH_EVIDENCE,
        targetPendingId = target.id,
        pendingKind = PendingKind.SELF_TRANSFER,
        pendingStatus = if ((target.knownAmountCents ?: 0L) > 0L || parsed.hasAmount) {
            PendingStatus.WAITING_FOR_CLASSIFICATION
        } else {
            PendingStatus.WAITING_FOR_AMOUNT
        },
        evidenceType = parsed.evidenceType,
        sourceRole = role,
        confidence = maxOf(parsed.confidence, 85),
        reason = reason
    )

    /** 内部划转方向：IN=充值/转入（银行→钱包），OUT=提现/转出（钱包→银行卡）；无法判断返回 null。 */
    private fun selfTransferFlow(text: String): String? = when {
        text.contains("提现") || text.contains("转出到") || text.contains("转出至") -> "OUT"
        text.contains("充值") || text.contains("转入") || text.contains("存入") -> "IN"
        else -> null
    }

    /** 待确认来源包的 role（用于判断跨渠道佐证；无法判断返回 null）。 */
    private fun selfTransferRoleOfPending(sourcePackage: String): TxSourceRole? {
        val pkg = sourcePackage.trim()
        if (pkg.isEmpty()) return null
        val lower = pkg.lowercase()
        return when {
            lower == "sms" || lower == "mms" || pkg.all { it.isDigit() } -> TxSourceRole.BANK_SMS
            NotificationSourceClassifier.isBankAppPackage(pkg) -> TxSourceRole.BANK_APP
            else -> TxSourceRole.WALLET
        }
    }
}

/** Android 通知标识指向可反复使用的展示位置。实时监听与主动扫描必须采用同一判定。 */
fun NotificationRecord.startsSeparateEvent(next: CapturedNotification, parsed: ParsedNotification): Boolean {
    if (separateWechatEvent(next, parsed)) return true
    // 短信广播时间戳精度有限。精确投递已在入口去重，同秒其他正文不能覆盖原短信。
    if (next.source == CaptureSource.SMS) return contentHash != NotificationIdentity.contentHash(next)
    if (next.source != CaptureSource.NOTIFICATION) return false
    if (parsed.kind == ParsedKind.NEUTRAL_EVIDENCE)
        return parse.kind != parsed.kind || parse.amountCents != parsed.amountCents ||
            TimeX.distanceSaturated(next.postTime, postTime) > 180_000L
    if (parsed.kind != ParsedKind.TRANSACTION && parsed.kind != ParsedKind.PENDING_NO_AMOUNT) return false
    if (parse.kind != ParsedKind.TRANSACTION && parse.kind != ParsedKind.PENDING_NO_AMOUNT) return true
    // 尚未分流的同一次发布允许用展开详情更正解析结果。已处理的凭证不能这样改写。
    if (parse.externalId != null && parsed.externalId != null)
        return parse.externalId != parsed.externalId || parse.directionHint != parsed.directionHint ||
            parse.amountCents != parsed.amountCents || parse.currency != parsed.currency
    if (next.postTime == postTime && status == NotificationRecordStatus.UNPROCESSED) return false
    if (parse.directionHint != DirectionHint.UNKNOWN && parsed.directionHint != DirectionHint.UNKNOWN &&
        parse.directionHint != parsed.directionHint) return true
    if (parse.kind == ParsedKind.PENDING_NO_AMOUNT && !parse.hasAmount && parsed.hasAmount &&
        (linkedTxId != null || status == NotificationRecordStatus.IGNORED)) return true
    if (parse.hasAmount && parsed.hasAmount && !parse.merchant.isNullOrBlank() &&
        !parsed.merchant.isNullOrBlank() && parse.merchant != parsed.merchant) return true
    if (parse.hasAmount && parsed.hasAmount &&
        (parse.amountCents != parsed.amountCents || parse.currency != parsed.currency)) return true
    // 缺金额补全和转账等专用流程保留原窗口。普通同额收支缺少共同订单号时，不同发布时间须独立核对。
    if (parse.kind == ParsedKind.TRANSACTION && parsed.kind == ParsedKind.TRANSACTION &&
        parsed.txKindHint in setOf(TxKindHint.CASH_EXPENSE, TxKindHint.INCOME, TxKindHint.CREDIT_EXPENSE) &&
        parse.hasAmount && parsed.hasAmount) return next.postTime != postTime
    return TimeX.distanceSaturated(next.postTime, postTime) > 180_000L && parsed.hasAmount
}
