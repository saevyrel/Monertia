package com.monertia.core.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 入库决策单测：覆盖用户明确要求的 7 项决策场景 + 身份哈希、中性证据、待确认路径。
 */
class NotificationDecisionsTest {

    private val parser = NotificationParser()
    private val t0 = 1_700_000_000_000L

    // ------------------------------------------------------------ 构造辅助

    private fun captured(
        pkg: String,
        title: String,
        text: String,
        key: String? = "key-1",
        postTime: Long = t0,
        receivedAt: Long = postTime + 50,
        source: CaptureSource = CaptureSource.NOTIFICATION
    ): CapturedNotification = CapturedNotification(
        packageName = pkg,
        notificationKey = key,
        postTime = postTime,
        receivedAt = receivedAt,
        title = title,
        text = text,
        source = source
    )

    private fun context(
        now: Long,
        candidates: List<TxCandidate> = emptyList(),
        existingByDeliveryKey: NotificationRecord? = null,
        existingByNotificationKey: NotificationRecord? = null
    ): DecisionContext = DecisionContext(
        existingByDeliveryKey = existingByDeliveryKey,
        existingByNotificationKey = existingByNotificationKey,
        candidates = candidates,
        now = now
    )

    private fun recordFor(captured: CapturedNotification, id: Long): NotificationRecord = NotificationRecord(
        id = id,
        fingerprint = NotificationIdentity.fingerprint(captured, 1L),
        contentHash = NotificationIdentity.contentHash(captured),
        deliveryKey = NotificationIdentity.deliveryKey(captured),
        notificationKey = captured.notificationKey,
        packageName = captured.packageName,
        title = captured.title,
        text = captured.text,
        postTime = captured.postTime,
        receivedAt = captured.receivedAt,
        parse = parser.parse(captured),
        status = NotificationRecordStatus.UNPROCESSED
    )

    private fun candidate(
        txId: Long,
        amountCents: Long,
        direction: DirectionHint = DirectionHint.EXPENSE,
        occurredAt: Long = t0,
        merchant: String? = null,
        channels: Set<String> = emptySet(),
        roles: Set<String> = emptySet(),
        hasBankSource: Boolean = false,
        hasWalletSource: Boolean = false,
        hasCarrierSource: Boolean = false,
        isManualEntry: Boolean = false
    ): TxCandidate = TxCandidate(
        txId = txId,
        amountCents = amountCents,
        direction = direction,
        type = null,
        merchant = merchant,
        occurredAt = occurredAt,
        channels = channels,
        roles = roles,
        hasBankSource = hasBankSource,
        hasWalletSource = hasWalletSource,
        hasCarrierSource = hasCarrierSource,
        sourceCount = if (isManualEntry) 0 else if (hasBankSource || hasWalletSource || hasCarrierSource || roles.isNotEmpty()) 1 else 0,
        isManualEntry = isManualEntry
    )

    private fun wechatPayment(
        amountYuan: String = "10.00",
        merchant: String? = "瑞幸咖啡",
        key: String = "wx-pay",
        postTime: Long = t0
    ): CapturedNotification {
        val merchantPart = merchant?.let { "，收款方:$it" } ?: ""
        return captured(
            "com.tencent.mm",
            "微信支付",
            "微信支付凭证：您已支付¥$amountYuan$merchantPart",
            key = key,
            postTime = postTime
        )
    }

    private fun bankSms(
        amount: String = "10.00",
        merchant: String? = null,
        key: String = "sms-bank",
        postTime: Long = t0 + 15_000L
    ): CapturedNotification {
        val merchantPart = merchant?.let { "，商户名称:$it" } ?: ""
        return captured(
            "sms",
            "工商银行",
            "【工商银行】您尾号1234账户于10:30支出${amount}元，余额8,888.00元$merchantPart。",
            key = key,
            postTime = postTime,
            source = CaptureSource.SMS
        )
    }

    // ------------------------------------------------------------ 身份哈希

    @Test
    fun contentHashIgnoresWhitespaceButNotPackageOrContent() {
        val a = captured("com.tencent.mm", "微信支付", "您已支付¥10.00")
        val b = captured("com.tencent.mm", " 微信支付 ", "您已支付¥10.00  ")
        val c = captured("com.tencent.mm", "微信支付", "您已支付¥20.00")
        val d = captured("com.eg.android.AlipayGphone", "微信支付", "您已支付¥10.00")
        assertEquals(NotificationIdentity.contentHash(a), NotificationIdentity.contentHash(b))
        assertNotEquals(NotificationIdentity.contentHash(a), NotificationIdentity.contentHash(c))
        assertNotEquals(NotificationIdentity.contentHash(a), NotificationIdentity.contentHash(d))
    }

    @Test
    fun deliveryKeyDistinguishesNotificationKeysButIgnoresReceivedAt() {
        val base = wechatPayment(key = "wx-1")
        val sameDelivery = base.copy(receivedAt = base.receivedAt + 5_000L)
        val otherKey = wechatPayment(key = "wx-2")
        assertEquals(NotificationIdentity.deliveryKey(base), NotificationIdentity.deliveryKey(sameDelivery))
        assertNotEquals(NotificationIdentity.deliveryKey(base), NotificationIdentity.deliveryKey(otherKey))
    }

    @Test
    fun fingerprintChangesWithSequenceAndReceivedAt() {
        val base = wechatPayment()
        val fp = NotificationIdentity.fingerprint(base, 1L)
        assertNotEquals(fp, NotificationIdentity.fingerprint(base, 2L))
        assertNotEquals(fp, NotificationIdentity.fingerprint(base.copy(receivedAt = base.receivedAt + 1L), 1L))
        assertEquals(fp, NotificationIdentity.fingerprint(base.copy(), 1L))
    }

    // ------------------------------------------------------------ 用户要求的 7 项决策

    /** 决策 1：5 分钟内两笔同金额、同商户真实消费 -> 两次都 CREATE_TRANSACTION。 */
    @Test
    fun decision1_twoSameAmountSameMerchantWithinFiveMinutesBothCreate() {
        val first = wechatPayment(amountYuan = "20.00", merchant = "全家便利店", key = "wx-a", postTime = t0)
        val firstParsed = parser.parse(first)
        assertEquals(ParsedKind.TRANSACTION, firstParsed.kind)
        assertEquals(2000L, firstParsed.amountCents)
        val firstDecision = NotificationDecisions.decide(first, firstParsed, context(now = t0))
        assertEquals(IngestAction.CREATE_TRANSACTION, firstDecision.action)

        val walletTx = candidate(
            txId = 11L,
            amountCents = 2000L,
            occurredAt = t0,
            merchant = "全家便利店",
            channels = setOf("微信"),
            hasWalletSource = true
        )
        val second = wechatPayment(
            amountYuan = "20.00",
            merchant = "全家便利店",
            key = "wx-b",
            postTime = t0 + 5 * 60_000L
        )
        val secondParsed = parser.parse(second)
        val secondDecision = NotificationDecisions.decide(
            second,
            secondParsed,
            context(now = second.postTime, candidates = listOf(walletTx))
        )
        // 同渠道（钱包）不自动合并：第二笔仍是独立真实交易
        assertEquals(IngestAction.CREATE_TRANSACTION, secondDecision.action)
        assertEquals(
            listOf(IngestAction.CREATE_TRANSACTION, IngestAction.CREATE_TRANSACTION),
            listOf(firstDecision.action, secondDecision.action)
        )
    }

    /** 决策 2：15 秒内两笔同金额消费（不同 notificationKey）-> 都 CREATE_TRANSACTION。 */
    @Test
    fun decision2_twoSameAmountWithinFifteenSecondsBothCreate() {
        val first = wechatPayment(amountYuan = "20.00", key = "wx-c", postTime = t0)
        val firstParsed = parser.parse(first)
        assertEquals(IngestAction.CREATE_TRANSACTION, NotificationDecisions.decide(first, firstParsed, context(t0)).action)

        val second = wechatPayment(amountYuan = "20.00", key = "wx-d", postTime = t0 + 15_000L)
        val secondParsed = parser.parse(second)
        // 内容相同但 notificationKey 不同 = 两条通知，不能按内容去重
        assertEquals(NotificationIdentity.contentHash(first), NotificationIdentity.contentHash(second))
        assertNotEquals(NotificationIdentity.deliveryKey(first), NotificationIdentity.deliveryKey(second))

        val walletTx = candidate(
            txId = 21L,
            amountCents = 2000L,
            occurredAt = t0,
            channels = setOf("微信"),
            hasWalletSource = true
        )
        val decision = NotificationDecisions.decide(
            second,
            secondParsed,
            context(now = second.postTime, candidates = listOf(walletTx))
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    /** 决策 3：同一 notification 重复回调（deliveryKey 相同）-> DUPLICATE_DELIVERY + IGNORE。 */
    @Test
    fun decision3_duplicateDeliveryIsIgnored() {
        val original = wechatPayment(key = "wx-dup", postTime = t0)
        val record = recordFor(original, id = 77L)
        val repeatCallback = original.copy(receivedAt = original.receivedAt + 3_000L)

        val decision = NotificationDecisions.decide(
            repeatCallback,
            parser.parse(repeatCallback),
            context(now = t0 + 3_000L, existingByDeliveryKey = record)
        )
        assertEquals(IdentityDecision.DUPLICATE_DELIVERY, decision.identity)
        assertEquals(IngestAction.IGNORE, decision.action)
        assertEquals(77L, decision.duplicateOfNotificationId)
    }

    /** 决策 4：同一 notificationKey 更新正文（contentHash 变化）-> CONTENT_UPDATE + IGNORE。 */
    @Test
    fun decision4_contentUpdateIsIgnoredNotCreated() {
        val before = captured(
            "com.tencent.mm",
            "微信支付",
            "您已支付¥10.00",
            key = "wx-update",
            postTime = t0
        )
        val record = recordFor(before, id = 55L)
        val after = before.copy(text = "您已支付¥20.00")

        val update = NotificationDecisions.decide(
            after,
            parser.parse(after),
            context(now = t0 + 1_000L, existingByNotificationKey = record)
        )
        assertEquals(IdentityDecision.CONTENT_UPDATE, update.identity)
        assertEquals(IngestAction.IGNORE, update.action)
        assertEquals(55L, update.duplicateOfNotificationId)
        assertNotEquals(IngestAction.CREATE_TRANSACTION, update.action)

        // 同一 contentHash + 同一 postTime -> 重复回调
        val sameContent = NotificationDecisions.decide(
            before,
            parser.parse(before),
            context(now = t0, existingByNotificationKey = recordFor(before, 55L))
        )
        assertEquals(IdentityDecision.DUPLICATE_DELIVERY, sameContent.identity)

        // 同文不同发布时间，无法证明是同一笔
        val refreshed = before.copy(postTime = t0 + 2_000L, receivedAt = t0 + 2_050L)
        val refreshDecision = NotificationDecisions.decide(
            refreshed,
            parser.parse(refreshed),
            context(now = refreshed.postTime, existingByNotificationKey = record)
        )
        assertEquals(IdentityDecision.NEW_NOTIFICATION, refreshDecision.identity)
        assertEquals(IngestAction.CREATE_PENDING, refreshDecision.action)
    }

    /** 决策 5：微信支付 + 银行扣款通知 -> 第二条 LINK_TO_TX。 */
    @Test
    fun decision5_bankNotificationLinksToWalletTransaction() {
        val wallet = wechatPayment(amountYuan = "10.00", merchant = null, key = "wx-link", postTime = t0)
        val walletParsed = parser.parse(wallet)
        val walletDecision = NotificationDecisions.decide(wallet, walletParsed, context(now = t0))
        assertEquals(IngestAction.CREATE_TRANSACTION, walletDecision.action)
        assertEquals(TxSourceRole.WALLET, walletDecision.sourceRole)

        val walletTx = candidate(
            txId = 42L,
            amountCents = 1000L,
            occurredAt = t0,
            channels = setOf("微信"),
            hasWalletSource = true
        )
        val bank = bankSms(amount = "10.00", key = "sms-link", postTime = t0 + 15_000L)
        val bankParsed = parser.parse(bank)
        assertEquals(ParsedKind.TRANSACTION, bankParsed.kind)
        assertEquals(1000L, bankParsed.amountCents)

        val bankDecision = NotificationDecisions.decide(
            bank,
            bankParsed,
            context(now = bank.postTime, candidates = listOf(walletTx))
        )
        assertEquals(IngestAction.LINK_TO_TX, bankDecision.action)
        assertEquals(42L, bankDecision.targetTxId)
        assertEquals(TxSourceRole.BANK_SMS, bankDecision.sourceRole)
    }

    /** 决策 6：两笔同金额候选都满足银行通知时间条件 -> AMBIGUOUS_PENDING，不自动关联。 */
    @Test
    fun decision6_twoMatchingCandidatesBecomeAmbiguousPending() {
        val bank = bankSms(amount = "10.00", key = "sms-amb", postTime = t0 + 20_000L)
        val parsed = parser.parse(bank)
        val candidates = listOf(
            candidate(
                txId = 100L,
                amountCents = 1000L,
                occurredAt = t0,
                channels = setOf("微信"),
                hasWalletSource = true
            ),
            candidate(
                txId = 101L,
                amountCents = 1000L,
                occurredAt = t0 + 5_000L,
                channels = setOf("微信"),
                hasWalletSource = true
            )
        )
        val decision = NotificationDecisions.decide(
            bank,
            parsed,
            context(now = bank.postTime, candidates = candidates)
        )
        assertEquals(IngestAction.AMBIGUOUS_PENDING, decision.action)
        assertNull(decision.targetTxId)
        assertEquals(PendingKind.AMBIGUOUS_MATCH, decision.pendingKind)
    }

    /** 决策 7：同一通知最多关联一笔交易；多候选时 targetTxId 必须为空。 */
    @Test
    fun decision7_notificationNeverLinksTwoTransactions() {
        val bank = bankSms(amount = "10.00", key = "sms-single", postTime = t0 + 10_000L)
        val parsed = parser.parse(bank)

        val linked = NotificationDecisions.decide(
            bank,
            parsed,
            context(
                now = bank.postTime,
                candidates = listOf(
                    candidate(
                        txId = 7L,
                        amountCents = 1000L,
                        occurredAt = t0,
                        channels = setOf("微信"),
                        hasWalletSource = true
                    )
                )
            )
        )
        // 唯一目标：要么为空，要么恰好是一个候选 id
        val linkedTargets = listOfNotNull(linked.targetTxId)
        assertEquals(1, linkedTargets.distinct().size)
        assertEquals(7L, linkedTargets.single())

        val ambiguous = NotificationDecisions.decide(
            bank,
            parsed,
            context(
                now = bank.postTime,
                candidates = listOf(
                    candidate(txId = 8L, amountCents = 1000L, occurredAt = t0, channels = setOf("微信"), hasWalletSource = true),
                    candidate(txId = 9L, amountCents = 1000L, occurredAt = t0, channels = setOf("微信"), hasWalletSource = true)
                )
            )
        )
        assertEquals(IngestAction.AMBIGUOUS_PENDING, ambiguous.action)
        assertNull("多候选时不得任选一个目标", ambiguous.targetTxId)
    }

    // ------------------------------------------------------------ 其他决策路径

    @Test
    fun ignoredParseIsIgnored() {
        val antiFraud = captured(
            "sms",
            "反诈中心",
            "警惕！转账诈骗案例频发，请勿轻信。",
            key = "sms-fraud",
            source = CaptureSource.SMS
        )
        val decision = NotificationDecisions.decide(antiFraud, parser.parse(antiFraud), context(t0))
        assertEquals(IngestAction.IGNORE, decision.action)
    }

    @Test
    fun neutralEvidenceLinksOnlyToUniqueStrongCandidate() {
        val carrier = captured(
            "10086",
            "中国移动",
            "【中国移动】您的话费交费金额10.00元已到账",
            key = "carrier-1",
            postTime = t0 + 30_000L,
            source = CaptureSource.SMS
        )
        val parsed = parser.parse(carrier)
        assertEquals(ParsedKind.NEUTRAL_EVIDENCE, parsed.kind)
        val tx = candidate(
            txId = 9L,
            amountCents = 1000L,
            occurredAt = t0,
            channels = setOf("短信"),
            hasBankSource = true
        )
        val linked = NotificationDecisions.decide(
            carrier,
            parsed,
            context(now = carrier.postTime, candidates = listOf(tx))
        )
        assertEquals(IngestAction.LINK_TO_TX, linked.action)
        assertEquals(9L, linked.targetTxId)

        val noCandidate = NotificationDecisions.decide(
            carrier,
            parsed,
            context(now = carrier.postTime)
        )
        assertEquals(IngestAction.IGNORE, noCandidate.action)

        val twoCandidates = NotificationDecisions.decide(
            carrier,
            parsed,
            context(
                now = carrier.postTime,
                candidates = listOf(
                    candidate(txId = 31L, amountCents = 1000L, occurredAt = t0, channels = setOf("短信"), hasBankSource = true),
                    candidate(txId = 32L, amountCents = 1000L, occurredAt = t0 + 1_000L, channels = setOf("短信"), hasBankSource = true)
                )
            )
        )
        assertEquals(IngestAction.IGNORE, twoCandidates.action)
    }

    @Test
    fun pendingNoAmountBecomesWaitingForAmount() {
        val transfer = wechatPayment(key = "wx-pending").copy(
            title = "微信转账",
            text = "[转账] 请收款"
        )
        val parsed = parser.parse(transfer)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        val decision = NotificationDecisions.decide(transfer, parsed, context(t0))
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingStatus.WAITING_FOR_CLAIM, decision.pendingStatus)
        assertEquals(PendingKind.WECHAT_TRANSFER_PENDING, decision.pendingKind)
        assertEquals(EvidenceType.TRANSFER_PENDING, decision.evidenceType)
    }

    @Test
    fun transactionWithoutAmountBecomesWaitingForAmount() {
        val notification = captured(
            "com.tencent.mm",
            "微信支付",
            "微信支付成功，详情请查看支付账单",
            key = "wx-noamount",
            postTime = t0
        )
        val parsed = parser.parse(notification)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        val decision = NotificationDecisions.decide(notification, parsed, context(t0))
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, decision.pendingStatus)
        assertEquals(PendingKind.AMOUNT_MISSING_PAYMENT, decision.pendingKind)
    }

    @Test
    fun transferWithAmountWaitsForClassification() {
        val transfer = captured(
            "com.tencent.mm",
            "微信转账",
            "[转账] 请收款，转账金额¥100.00",
            key = "wx-transfer",
            postTime = t0
        )
        val parsed = parser.parse(transfer)
        assertEquals(ParsedKind.PENDING_NO_AMOUNT, parsed.kind)
        val decision = NotificationDecisions.decide(transfer, parsed, context(t0))
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingStatus.WAITING_FOR_CLAIM, decision.pendingStatus)
        assertEquals(PendingKind.WECHAT_TRANSFER_PENDING, decision.pendingKind)
    }

    @Test
    fun claimedTransferWithAmountWaitsForClassification() {
        val transfer = captured(
            "com.tencent.mm",
            "微信转账",
            "[转账] 已收款，转账金额¥100.00",
            key = "wx-transfer-claimed",
            postTime = t0
        )
        val parsed = parser.parse(transfer)
        assertEquals(true, parsed.claimed)
        val decision = NotificationDecisions.decide(transfer, parsed, context(t0))
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, decision.pendingStatus)
    }

    @Test
    fun lowConfidenceWithoutCandidatesWaitsForClassification() {
        val notification = captured("com.tencent.mm", "未知", "有一条支付消息", key = "wx-low", postTime = t0)
        val parsed = ParsedNotification(
            kind = ParsedKind.TRANSACTION,
            amountCents = 1000L,
            directionHint = DirectionHint.EXPENSE,
            txKindHint = TxKindHint.CASH_EXPENSE,
            channel = "微信",
            confidence = 55,
            reasons = listOf("单测低置信度样本"),
            evidenceType = EvidenceType.WALLET_DEBIT
        )
        val decision = NotificationDecisions.decide(notification, parsed, context(t0))
        assertEquals(IngestAction.CREATE_PENDING, decision.action)
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, decision.pendingStatus)
    }

    @Test
    fun merchantMismatchIsNotMerged() {
        val bank = bankSms(amount = "10.00", merchant = "肯德基", key = "sms-merchant", postTime = t0 + 15_000L)
        val parsed = parser.parse(bank)
        assertEquals("肯德基", parsed.merchant)
        val decision = NotificationDecisions.decide(
            bank,
            parsed,
            context(
                now = bank.postTime,
                candidates = listOf(
                    candidate(
                        txId = 61L,
                        amountCents = 1000L,
                        occurredAt = t0,
                        merchant = "星巴克",
                        channels = setOf("微信"),
                        hasWalletSource = true
                    )
                )
            )
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    @Test
    fun outOfTimeWindowIsNotMerged() {
        val bank = bankSms(amount = "10.00", key = "sms-late", postTime = t0 + 181_000L)
        val parsed = parser.parse(bank)
        val decision = NotificationDecisions.decide(
            bank,
            parsed,
            context(
                now = bank.postTime,
                candidates = listOf(
                    candidate(
                        txId = 62L,
                        amountCents = 1000L,
                        occurredAt = t0,
                        channels = setOf("微信"),
                        hasWalletSource = true
                    )
                )
            )
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    @Test
    fun secondBankSmsWithSameRoleDoesNotMerge() {
        val bank = bankSms(amount = "10.00", key = "sms-second", postTime = t0 + 15_000L)
        val parsed = parser.parse(bank)
        val decision = NotificationDecisions.decide(
            bank,
            parsed,
            context(
                now = bank.postTime,
                candidates = listOf(
                    candidate(
                        txId = 63L,
                        amountCents = 1000L,
                        occurredAt = t0,
                        channels = setOf("短信"),
                        hasBankSource = true
                    )
                )
            )
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, decision.action)
    }

    @Test
    fun bankAppAndBankSmsCanLinkWithinWindow() {
        val bank = bankSms(amount = "10.00", key = "sms-pair", postTime = t0 + 15_000L)
        val parsed = parser.parse(bank)
        val decision = NotificationDecisions.decide(
            bank,
            parsed,
            context(
                now = bank.postTime,
                candidates = listOf(
                    candidate(
                        txId = 64L,
                        amountCents = 1000L,
                        occurredAt = t0,
                        channels = setOf("工商银行"),
                        hasBankSource = true
                    )
                )
            )
        )
        assertEquals(IngestAction.LINK_TO_TX, decision.action)
        assertEquals(64L, decision.targetTxId)
    }

    @Test
    fun bankRolesInCandidateDecideBankAppSmsPairing() {
        val bank = bankSms(amount = "10.00", key = "sms-role-pair", postTime = t0 + 15_000L)
        val parsed = parser.parse(bank)

        // 候选交易已拥有 BANK_APP role：银行短信是不同 role，可关联
        val linked = NotificationDecisions.decide(
            bank,
            parsed,
            context(
                now = bank.postTime,
                candidates = listOf(
                    candidate(
                        txId = 70L,
                        amountCents = 1000L,
                        occurredAt = t0,
                        roles = setOf(TxSourceRole.BANK_APP.name),
                        hasBankSource = true
                    )
                )
            )
        )
        assertEquals(IngestAction.LINK_TO_TX, linked.action)
        assertEquals(70L, linked.targetTxId)

        // 候选交易已拥有 BANK_SMS role：同 role，不自动合并
        val notMerged = NotificationDecisions.decide(
            bank,
            parsed,
            context(
                now = bank.postTime,
                candidates = listOf(
                    candidate(
                        txId = 71L,
                        amountCents = 1000L,
                        occurredAt = t0,
                        roles = setOf(TxSourceRole.BANK_SMS.name),
                        hasBankSource = true
                    )
                )
            )
        )
        assertEquals(IngestAction.CREATE_TRANSACTION, notMerged.action)
    }

    @Test
    fun carrierEvidenceOutOfWindowIsNotLinked() {
        val carrier = captured(
            "10086",
            "中国移动",
            "【中国移动】您的话费交费金额10.00元已到账",
            key = "carrier-late",
            postTime = t0 + 601_000L,
            source = CaptureSource.SMS
        )
        val parsed = parser.parse(carrier)
        assertEquals(ParsedKind.NEUTRAL_EVIDENCE, parsed.kind)
        val decision = NotificationDecisions.decide(
            carrier,
            parsed,
            context(
                now = carrier.postTime,
                candidates = listOf(
                    candidate(
                        txId = 65L,
                        amountCents = 1000L,
                        occurredAt = t0,
                        channels = setOf("短信"),
                        hasBankSource = true
                    )
                )
            )
        )
        assertEquals(IngestAction.IGNORE, decision.action)
    }

    // ------------------------------------------------------------ M6 追加：手动补录去重、跨来源合并、信用待确认

    @Test
    fun manualEntryMatchesNearbyNotificationWithinWindowButNotBeyondOrOnMerchantMismatch() {
        val manual = candidate(
            txId = 80L, amountCents = 3600L, occurredAt = t0,
            merchant = "某商户", isManualEntry = true
        )
        val notification = captured(
            "com.eg.android.AlipayGphone", "支付宝",
            "花呗消费提醒：您已使用花呗支付¥36.00，商户:某商户",
            key = "ali-manual-1", postTime = t0 + 60_000L
        )
        val parsed = parser.parse(notification)
        assertEquals(ParsedKind.TRANSACTION, parsed.kind)
        val linked = NotificationDecisions.decide(notification, parsed, context(t0 + 60_000L, candidates = listOf(manual)))
        assertEquals(IngestAction.LINK_TO_TX, linked.action)
        assertEquals(80L, linked.targetTxId)

        // 超出 10 分钟窗口：不自动关联，按新发现处理（不重复合并到旧手动记录）。
        val late = notification.copy(postTime = t0 + 10 * 60_000L + 5_000L, receivedAt = t0 + 10 * 60_000L + 5_050L)
        val lateDecision = NotificationDecisions.decide(late, parser.parse(late), context(late.postTime, candidates = listOf(manual)))
        assertNotEquals(IngestAction.LINK_TO_TX, lateDecision.action)

        // 商户不兼容：金额相同也不自动合并。
        val otherMerchant = captured(
            "com.eg.android.AlipayGphone", "支付宝",
            "花呗消费提醒：您已使用花呗支付¥36.00，商户:另一商户",
            key = "ali-manual-2", postTime = t0 + 60_000L
        )
        val mismatch = NotificationDecisions.decide(otherMerchant, parser.parse(otherMerchant), context(otherMerchant.postTime, candidates = listOf(manual)))
        assertNotEquals(IngestAction.LINK_TO_TX, mismatch.action)
    }

    private fun discoveryPending(
        id: Long = 9L,
        product: String = "美团月付",
        amount: Long? = 3600L,
        occurredAt: Long = t0,
        roles: List<String> = listOf(TxSourceRole.WALLET.name),
        kind: PendingKind = PendingKind.CREDIT_PRODUCT_DISCOVERY,
        scene: String = CreditPendingScene.DISCOVERY
    ): PendingEvent {
        val meta = CreditPendingMeta(
            scene = scene,
            product = product.takeIf { it.isNotBlank() },
            productKey = CreditProductCatalog.productKey(product),
            sourceLabels = roles.map { creditSourceLabel(it) },
            sourceRoles = roles,
            mergedCount = roles.size.coerceAtLeast(1),
            merchant = null,
            channel = null
        )
        return PendingEvent(
            id = id,
            kind = kind,
            status = if (amount == null) PendingStatus.WAITING_FOR_AMOUNT else PendingStatus.WAITING_FOR_CLASSIFICATION,
            directionHint = if (scene == CreditPendingScene.REPAYMENT) DirectionHint.REPAYMENT else DirectionHint.EXPENSE,
            title = "通知",
            text = "通知",
            sourcePackage = if (roles.contains(TxSourceRole.BANK_SMS.name)) "sms" else "com.sankuai.meituan",
            occurredAt = occurredAt,
            discoveredAt = occurredAt,
            knownAmountCents = amount,
            note = meta.encode()
        )
    }

    private fun creditCtx(candidates: List<TxCandidate> = emptyList(), existingPending: List<PendingEvent> = emptyList(), now: Long = t0) =
        DecisionContext(now = now, candidates = candidates, existingPending = existingPending)

    @Test
    fun creditExpenseCrossSourceSmsAttachesToDiscoveryPendingOnlyWhenEvidenceEnough() {
        val pending = discoveryPending()
        val wallet = captured("com.sankuai.meituan", "美团", "您已使用美团月付支付¥36.00", key = "mt-1", postTime = t0)
        // 同渠道（WALLET）另一 key：可能是第二笔真实消费，不自动并进同一待确认（也不重复并证据）。
        val sameChannel = captured("com.sankuai.meituan", "美团", "您已使用美团月付支付¥36.00", key = "mt-2", postTime = t0 + 20_000L)
        val sameChannelDecision = NotificationDecisions.decide(sameChannel, parser.parse(sameChannel), creditCtx(existingPending = listOf(pending), now = sameChannel.postTime))
        assertNotEquals(IngestAction.ATTACH_CREDIT_EVIDENCE, sameChannelDecision.action)

        // 短信（BANK_SMS）同产品/同金额/时间窗内 → 作为佐证合并到原待确认，不新建第二笔。
        val sms = captured(
            "sms", "美团", "【美团】您已使用美团月付支付¥36.00元", key = "sms-mt-1",
            postTime = t0 + 20_000L, source = CaptureSource.SMS
        )
        val smsParsed = parser.parse(sms)
        assertEquals(ParsedKind.TRANSACTION, smsParsed.kind)
        assertEquals(TxKindHint.CREDIT_EXPENSE, smsParsed.txKindHint)
        val attached = NotificationDecisions.decide(sms, smsParsed, creditCtx(existingPending = listOf(pending), now = sms.postTime))
        assertEquals(IngestAction.ATTACH_CREDIT_EVIDENCE, attached.action)
        assertEquals(9L, attached.targetPendingId)
        assertEquals(TxSourceRole.BANK_SMS, attached.sourceRole)

        // 产品不一致（抖音月付）：不合并。
        val otherProduct = captured(
            "sms", "抖音", "【抖音】您已使用抖音月付支付¥36.00元", key = "sms-dy-1",
            postTime = t0 + 20_000L, source = CaptureSource.SMS
        )
        assertNotEquals(
            IngestAction.ATTACH_CREDIT_EVIDENCE,
            NotificationDecisions.decide(otherProduct, parser.parse(otherProduct), creditCtx(existingPending = listOf(pending), now = otherProduct.postTime)).action
        )

        // 金额不一致：不合并。
        val otherAmount = captured(
            "sms", "美团", "【美团】您已使用美团月付支付¥56.00元", key = "sms-mt-2",
            postTime = t0 + 20_000L, source = CaptureSource.SMS
        )
        assertNotEquals(
            IngestAction.ATTACH_CREDIT_EVIDENCE,
            NotificationDecisions.decide(otherAmount, parser.parse(otherAmount), creditCtx(existingPending = listOf(pending), now = otherAmount.postTime)).action
        )

        // 超出 180s 合并窗口：不合并。
        val late = captured(
            "sms", "美团", "【美团】您已使用美团月付支付¥36.00元", key = "sms-mt-3",
            postTime = t0 + 181_000L, source = CaptureSource.SMS
        )
        assertNotEquals(
            IngestAction.ATTACH_CREDIT_EVIDENCE,
            NotificationDecisions.decide(late, parser.parse(late), creditCtx(existingPending = listOf(pending), now = late.postTime)).action
        )
    }

    @Test
    fun creditPendingAttachFillsMissingAmountAndMissingProductClue() {
        // 先到的是缺金额的信用消费待确认（WALLET），后到短信带金额 → 合并并补金额证据，不新建第二笔。
        val missingAmountPending = discoveryPending(
            id = 12L, product = "花呗", amount = null, occurredAt = t0,
            roles = listOf(TxSourceRole.WALLET.name),
            kind = PendingKind.AMOUNT_MISSING_PAYMENT, scene = CreditPendingScene.CREDIT
        )
        val smsWithAmount = captured(
            "sms", "支付宝", "【支付宝】您已使用花呗支付¥88.00元", key = "sms-hb-1",
            postTime = t0 + 10_000L, source = CaptureSource.SMS
        )
        val parsedSms = parser.parse(smsWithAmount)
        assertEquals(TxKindHint.CREDIT_EXPENSE, parsedSms.txKindHint)
        val attached = NotificationDecisions.decide(smsWithAmount, parsedSms, creditCtx(existingPending = listOf(missingAmountPending), now = smsWithAmount.postTime))
        assertEquals(IngestAction.ATTACH_CREDIT_EVIDENCE, attached.action)
        assertEquals(12L, attached.targetPendingId)

        // 还款待确认缺产品名（先到的是银行短信），后到钱包还款成功（带花呗线索）→ 合并并补产品线索。
        val repayPending = discoveryPending(
            id = 13L, product = "", amount = 10000L, occurredAt = t0,
            roles = listOf(TxSourceRole.BANK_SMS.name),
            kind = PendingKind.CREDIT_REPAYMENT_PENDING, scene = CreditPendingScene.REPAYMENT
        )
        val walletRepay = captured(
            "com.eg.android.AlipayGphone", "支付宝", "花呗还款成功，金额¥100.00元",
            key = "ali-repay-1", postTime = t0 + 15_000L
        )
        val parsedRepay = parser.parse(walletRepay)
        assertEquals(DirectionHint.REPAYMENT, parsedRepay.directionHint)
        assertEquals("花呗", parsedRepay.creditProduct)
        val repayAttach = NotificationDecisions.decide(walletRepay, parsedRepay, creditCtx(existingPending = listOf(repayPending), now = walletRepay.postTime))
        assertEquals(IngestAction.ATTACH_CREDIT_EVIDENCE, repayAttach.action)
        assertEquals(13L, repayAttach.targetPendingId)
    }

    @Test
    fun creditExpenseWithoutMatchIsMarkedForDiscoveryAndRepaymentForPending() {
        // 低置信度（未知来源）+ 无候选：不是静默自动入账，也不是普通待分类，而是“自动发现”待确认。
        val unknown = captured(
            "com.example.unknown", "", "花呗消费提醒：您已使用花呗支付¥88.00",
            key = "unknown-credit-1", postTime = t0
        )
        val unknownParsed = parser.parse(unknown)
        assertEquals(ParsedKind.TRANSACTION, unknownParsed.kind)
        val unknownDecision = NotificationDecisions.decide(unknown, unknownParsed, creditCtx(now = t0))
        assertEquals(IngestAction.CREATE_PENDING, unknownDecision.action)
        assertEquals(PendingKind.CREDIT_PRODUCT_DISCOVERY, unknownDecision.pendingKind)

        // 无产品名的还款成功：方向明确会尝试自动入账；若账户层面无法唯一确定，则由仓库层创建 CREDIT_REPAYMENT_PENDING。
        val genericRepay = captured(
            "sms", "工商银行", "【工商银行】您的信用卡还款成功，金额100.00元。",
            key = "sms-repay-generic", postTime = t0 + 5_000L, source = CaptureSource.SMS
        )
        val genericParsed = parser.parse(genericRepay)
        assertNull(genericParsed.creditProduct)
        val genericDecision = NotificationDecisions.decide(genericRepay, genericParsed, creditCtx(now = genericRepay.postTime))
        assertEquals(IngestAction.CREATE_TRANSACTION, genericDecision.action)
        assertEquals(PendingKind.CREDIT_REPAYMENT_PENDING, genericDecision.pendingKind)
    }

    @Test
    fun repaymentReminderDecisionIsIgnoredAndNeverCreatesTransaction() {
        val reminder = captured(
            "sms", "工商银行", "【工商银行】您本期账单应还1,000.00元，将于12月20日自动扣款，请保持余额充足。",
            key = "sms-reminder-1", postTime = t0, source = CaptureSource.SMS
        )
        val parsed = parser.parse(reminder)
        assertEquals(ParsedKind.REPAYMENT_REMINDER, parsed.kind)
        val decision = NotificationDecisions.decide(reminder, parsed, creditCtx(now = t0))
        assertEquals(IngestAction.IGNORE, decision.action)
        assertEquals(EvidenceType.REPAYMENT_REMINDER, decision.evidenceType)
    }
}
