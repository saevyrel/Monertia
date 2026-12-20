package com.monertia.core.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 待确认状态机单测：状态流转、证据门禁、幂等确认、终态不可复活。 */
class PendingStateMachineTest {

    private val parser = NotificationParser()
    private val t0 = 1_700_000_000_000L

    private fun captured(
        pkg: String = "com.tencent.mm",
        title: String = "微信转账",
        text: String = "[转账] 请收款",
        key: String? = "pending-key",
        postTime: Long = t0,
        receivedAt: Long = postTime + 50
    ): CapturedNotification = CapturedNotification(
        packageName = pkg,
        notificationKey = key,
        postTime = postTime,
        receivedAt = receivedAt,
        title = title,
        text = text
    )

    private fun transferPendingCaptured() = captured()

    private fun transferPendingParsed(): ParsedNotification =
        parser.parse(transferPendingCaptured())

    private fun transactionWithAmountParsed(): ParsedNotification = ParsedNotification(
        kind = ParsedKind.TRANSACTION,
        amountCents = 1000L,
        directionHint = DirectionHint.EXPENSE,
        txKindHint = TxKindHint.CASH_EXPENSE,
        channel = "微信",
        confidence = 90,
        reasons = listOf("单测样本"),
        evidenceType = EvidenceType.WALLET_DEBIT
    )

    private fun evidence(
        source: AmountEvidenceSource = AmountEvidenceSource.MANUAL,
        amountCents: Long? = 1000L,
        confidence: Int = 100
    ): AmountEvidence = AmountEvidence(
        pendingEventId = 0L,
        source = source,
        amountCents = amountCents,
        confidence = confidence
    )

    private fun eventWaitingForAmount(): PendingEvent =
        PendingStateMachine.markClaimed(
            PendingStateMachine.create(transferPendingParsed(), transferPendingCaptured(), now = t0),
            now = t0 + 100L
        )

    private fun eventWithAmount(): PendingEvent =
        PendingStateMachine.create(transactionWithAmountParsed(), transferPendingCaptured(), now = t0)

    private fun eventReadyToConfirm(): PendingEvent {
        val withAmount = PendingStateMachine.applyEvidence(
            eventWaitingForAmount(),
            evidence(AmountEvidenceSource.MANUAL),
            now = t0 + 1_000L
        )
        return PendingStateMachine.classify(
            withAmount,
            DirectionHint.EXPENSE,
            TxKindHint.CASH_EXPENSE,
            now = t0 + 2_000L
        )
    }

    // ------------------------------------------------------------ 创建

    @Test
    fun createWithoutAmountStartsWaitingForAmount() {
        val event = PendingStateMachine.create(transferPendingParsed(), transferPendingCaptured(), now = t0)
        assertEquals(PendingStatus.WAITING_FOR_CLAIM, event.status)
        assertEquals(PendingKind.WECHAT_TRANSFER_PENDING, event.kind)
        assertEquals(DirectionHint.TRANSFER, event.directionHint)
        assertEquals(transferPendingCaptured().postTime, event.occurredAt)
        assertEquals(t0, event.discoveredAt)
        assertNull(event.knownAmountCents)
        assertNull(event.resolvedTxId)
        assertNull(event.expiresAt)
        assertEquals("com.tencent.mm", event.sourcePackage)

        val claimed = PendingStateMachine.markClaimed(event, now = t0 + 100L)
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, claimed.status)
    }

    @Test
    fun unclaimedTransferCannotBeClassifiedOrConfirmed() {
        val unclaimed = PendingStateMachine.create(transferPendingParsed(), transferPendingCaptured(), now = t0)
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.classify(unclaimed, DirectionHint.INCOME, TxKindHint.INCOME, now = t0 + 1L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.confirm(unclaimed, 42L, now = t0 + 1L)
        }
    }

    @Test
    fun createWithAmountStartsWaitingForClassification() {
        val event = eventWithAmount()
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, event.status)
        assertEquals(PendingKind.AMBIGUOUS_MATCH, event.kind)
        assertEquals(1000L, event.knownAmountCents)
    }

    @Test
    fun createUsesProvidedExpiresAtAndPostTimeFallback() {
        val withExpiry = PendingStateMachine.create(
            transferPendingParsed(),
            transferPendingCaptured(),
            now = t0,
            expiresAt = t0 + 86_400_000L
        )
        assertEquals(t0 + 86_400_000L, withExpiry.expiresAt)

        val noPostTime = captured(postTime = 0L, receivedAt = t0 + 999L)
        val event = PendingStateMachine.create(parser.parse(noPostTime), noPostTime, now = t0)
        assertEquals(t0 + 999L, event.occurredAt)
    }

    // ------------------------------------------------------------ 补金额

    @Test
    fun manualEvidenceMovesToWaitingForClassification() {
        val waiting = eventWaitingForAmount()
        val updated = PendingStateMachine.applyEvidence(waiting, evidence(AmountEvidenceSource.MANUAL), now = t0 + 1_000L)
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, updated.status)
        assertEquals(t0 + 1_000L, updated.lastEvidenceAt)
        assertEquals(1000L, updated.knownAmountCents)
        // 原事件不被就地修改
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, waiting.status)
    }

    @Test
    fun directEvidenceSourcesAreAccepted() {
        for (source in listOf(
            AmountEvidenceSource.MANUAL,
            AmountEvidenceSource.BILL_IMPORT,
            AmountEvidenceSource.ACCESSIBILITY
        )) {
            val updated = PendingStateMachine.applyEvidence(
                eventWaitingForAmount(),
                evidence(source = source),
                now = t0 + 1_000L
            )
            assertEquals("source=$source", PendingStatus.WAITING_FOR_CLASSIFICATION, updated.status)
        }
    }

    @Test
    fun laterNotificationEvidenceNeedsHighConfidence() {
        val rejected = assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.applyEvidence(
                eventWaitingForAmount(),
                evidence(source = AmountEvidenceSource.LATER_NOTIFICATION, confidence = 50),
                now = t0 + 1_000L
            )
        }
        assertTrue(rejected.message!!.contains("LATER_NOTIFICATION"))

        val accepted = PendingStateMachine.applyEvidence(
            eventWaitingForAmount(),
            evidence(source = AmountEvidenceSource.LATER_NOTIFICATION, confidence = 80),
            now = t0 + 1_000L
        )
        assertEquals(PendingStatus.WAITING_FOR_CLASSIFICATION, accepted.status)
    }

    @Test
    fun onlyPositiveAmountEvidenceIsAccepted() {
        for (amount in listOf(null, 0L, -100L)) {
            assertThrows(IllegalArgumentException::class.java) {
                PendingStateMachine.applyEvidence(
                    eventWaitingForAmount(),
                    evidence(amountCents = amount),
                    now = t0 + 1_000L
                )
            }
        }
    }

    // ------------------------------------------------------------ 分类

    @Test
    fun classifyAfterAmountMovesToReadyToConfirm() {
        val withAmount = PendingStateMachine.applyEvidence(
            eventWaitingForAmount(),
            evidence(AmountEvidenceSource.MANUAL),
            now = t0 + 1_000L
        )
        val ready = PendingStateMachine.classify(
            withAmount,
            DirectionHint.EXPENSE,
            TxKindHint.CASH_EXPENSE,
            now = t0 + 2_000L
        )
        assertEquals(PendingStatus.READY_TO_CONFIRM, ready.status)
        assertEquals(DirectionHint.EXPENSE, ready.directionHint)
    }

    @Test
    fun classifyWithoutAmountStaysWaitingForAmount() {
        val classified = PendingStateMachine.classify(
            eventWaitingForAmount(),
            DirectionHint.EXPENSE,
            TxKindHint.CASH_EXPENSE,
            now = t0 + 1_000L
        )
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, classified.status)
        assertEquals(DirectionHint.EXPENSE, classified.directionHint)
    }

    @Test
    fun classifyUsesKnownAmountEvenIfStatusLagging() {
        // 兼容旧数据：knownAmountCents 已有值时说明金额已知（持久化层可能尚未同步状态）
        val withKnownAmount = eventWaitingForAmount().copy(knownAmountCents = 1000L)
        val ready = PendingStateMachine.classify(
            withKnownAmount,
            DirectionHint.EXPENSE,
            TxKindHint.CASH_EXPENSE,
            now = t0 + 1_000L
        )
        assertEquals(PendingStatus.READY_TO_CONFIRM, ready.status)
    }

    @Test
    fun classifyRejectsUnknownDirectionAndIncompatibleKind() {
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.classify(
                eventWithAmount(),
                DirectionHint.UNKNOWN,
                TxKindHint.NONE,
                now = t0 + 1_000L
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.classify(
                eventWithAmount(),
                DirectionHint.INCOME,
                TxKindHint.CASH_EXPENSE,
                now = t0 + 1_000L
            )
        }
    }

    // ------------------------------------------------------------ 确认

    @Test
    fun confirmRecordsTxAndIsIdempotent() {
        val ready = eventReadyToConfirm()
        val confirmed = PendingStateMachine.confirm(ready, 42L, now = t0 + 3_000L)
        assertEquals(PendingStatus.CONFIRMED, confirmed.status)
        assertEquals(42L, confirmed.resolvedTxId)

        val again = PendingStateMachine.confirm(confirmed, 42L, now = t0 + 4_000L)
        assertEquals(confirmed, again)
        assertEquals(42L, again.resolvedTxId)
    }

    @Test
    fun confirmedEventCannotChangeTxId() {
        val confirmed = PendingStateMachine.confirm(eventReadyToConfirm(), 42L, now = t0 + 3_000L)
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.confirm(confirmed, 43L, now = t0 + 4_000L)
        }
    }

    @Test
    fun confirmRequiresReadyToConfirm() {
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.confirm(eventWaitingForAmount(), 42L, now = t0 + 1_000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.confirm(eventWithAmount(), 42L, now = t0 + 1_000L)
        }
    }

    @Test
    fun confirmedEventCannotBeResurrected() {
        val confirmed = PendingStateMachine.confirm(eventReadyToConfirm(), 42L, now = t0 + 3_000L)

        // 后续金额证据不得让已确认事件复活
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.applyEvidence(
                confirmed,
                evidence(AmountEvidenceSource.LATER_NOTIFICATION, confidence = 90),
                now = t0 + 5_000L
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.classify(
                confirmed,
                DirectionHint.INCOME,
                TxKindHint.INCOME,
                now = t0 + 5_000L
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.dismiss(confirmed, now = t0 + 5_000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.expire(confirmed, now = t0 + 5_000L)
        }
        // 同一 txId 重复确认是幂等的，不会生成新事件
        assertEquals(confirmed, PendingStateMachine.confirm(confirmed, 42L, now = t0 + 6_000L))
    }

    // ------------------------------------------------------------ 关闭

    @Test
    fun dismissIsOnlyAllowedFromNonTerminalStates() {
        val dismissed = PendingStateMachine.dismiss(eventWaitingForAmount(), now = t0 + 1_000L)
        assertEquals(PendingStatus.DISMISSED, dismissed.status)
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.dismiss(dismissed, now = t0 + 2_000L)
        }
        // READY_TO_CONFIRM 也可以被忽略
        val readyDismissed = PendingStateMachine.dismiss(eventReadyToConfirm(), now = t0 + 3_000L)
        assertEquals(PendingStatus.DISMISSED, readyDismissed.status)
        // 已忽略的事件不能确认
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.confirm(dismissed, 42L, now = t0 + 2_000L)
        }
    }

    @Test
    fun expireIsOnlyAllowedFromNonTerminalStates() {
        val expired = PendingStateMachine.expire(eventWaitingForAmount(), now = t0 + 1_000L)
        assertEquals(PendingStatus.EXPIRED, expired.status)
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.expire(expired, now = t0 + 2_000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.applyEvidence(expired, evidence(), now = t0 + 2_000L)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PendingStateMachine.confirm(expired, 42L, now = t0 + 2_000L)
        }
    }
}
