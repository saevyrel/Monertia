package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.AccountEntity
import com.monertia.app.data.db.AmountEvidenceEntity
import com.monertia.app.data.db.CreditInstallmentPlanEntity
import com.monertia.app.data.db.EmergencyEventEntity
import com.monertia.app.data.db.FixedCostEntity
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.NotificationRecordEntity
import com.monertia.app.data.db.PendingEventEntity
import com.monertia.app.data.db.TransactionEntity
import com.monertia.app.data.db.TxSourceEntity
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.AccountKind
import com.monertia.core.model.FundingStatus
import com.monertia.core.model.LedgerTransaction
import com.monertia.core.model.TimeX
import com.monertia.core.model.TxSource
import com.monertia.core.model.TxType
import com.monertia.core.notification.PendingClassification
import com.monertia.core.notification.TxSourceRole
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * M6 账务纠正（0.6.1）：
 * - 真实场景：银行卡→微信零钱充值 ¥133.60 被自动记成 收入 +133.60 与 现金支出 −133.60；
 *   纠正为一笔内部转账后：总现金不变、今日已用减少、A 不变、额度/今天还能花/跑道按引擎重算，
 *   收入/支出统计不再包含原两笔，原记录 REVERSED 且保留修订/审计，来源与通知关联移到新转账；
 * - 校验失败与重复调用不产生任何半改；
 * - SELF_TRANSFER 待确认：无可替换记录时普通确认；有同金额自动支出时原子“确认+替换”，不重复记账。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6CorrectionTest {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private var today: Long = 0
    private var now: Long = 0
    private var bankId: Long = 0
    private var wechatId: Long = 0

    private val amount = 13_360L

    @Before
    fun setUp() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java).allowMainThreadQueries().build()
        repo = MonertiaRepository(db, zone)
        // 误记对和待确认必须晚于 00:05 建账锚点。确认及刷新也用同一合成时钟。
        today = LocalDate.of(2026, 12, 19).toEpochDay()
        now = TimeX.at(today, 1, 0, zone)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ------------------------------------------------------------------ helpers

    /** 建立账本：银行卡 5000.00、微信零钱 100.00，周期从 [cycleStartOffsetDays] 天前开始，共 [days] 天。 */
    private suspend fun seedBase(cycleStartOffsetDays: Int = 0, days: Int = 8) {
        val startDay = today - cycleStartOffsetDays
        val cycleCreatedAt = TimeX.at(startDay, 0, 5, zone)
        repo.onboard(
            OnboardingConfig(
                cashBalances = mapOf(
                    MonertiaRepository.CASH_BANK to 500_000L,
                    MonertiaRepository.CASH_WECHAT to 10_000L
                ),
                creditOutstanding = emptyMap(),
                supportDays = days,
                fixedReserves = emptyList(),
                emergencyTargetCents = 0L,
                emergencyInitialCents = 0L,
                now = cycleCreatedAt
            )
        )
        repo.refresh(now)
        bankId = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_BANK }.id
        wechatId = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_WECHAT }.id
    }

    /** 模拟 0.6.0 自动入账：直接写入 AUTO 来源的交易（不经过通知解析，测试只验证纠正/记账守恒）。 */
    private suspend fun insertAutoTx(tx: LedgerTransaction): Long = db.withTransaction {
        val entity = tx.copy(
            fundingAccountId = tx.postings.firstOrNull()?.accountId,
            fundingStatus = FundingStatus.PROVISIONAL
        ).toEntity()
        val id = db.transactionDao().insert(entity)
        db.transactionDao().insertPostings(tx.postings.map { it.copy(txId = id).toEntity() })
        db.transactionDao().insertAllocations(tx.allocations.map { it.copy(txId = id).toEntity() })
        id
    }

    private suspend fun postAutoIncome(accountId: Long, cents: Long, at: Long, merchant: String? = null): Long =
        insertAutoTx(Transactions.income(cents, accountId, at, merchant = merchant, source = TxSource.AUTO))

    private suspend fun postAutoExpense(
        accountId: Long,
        cents: Long,
        at: Long,
        merchant: String? = null,
        channel: String? = null
    ): Long = insertAutoTx(
        Transactions.expenseCash(
            cents, accountId, listOf(Transactions.dailyAllocation(cents)), at,
            merchant = merchant, channel = channel, note = "通知自动入账", source = TxSource.AUTO
        )
    )

    private suspend fun insertNotification(
        fingerprint: String,
        pkg: String,
        title: String,
        text: String,
        at: Long,
        linkedTxId: Long? = null,
        status: String = "LINKED",
        channel: String? = null
    ): Long = db.notificationDao().insert(
        NotificationRecordEntity(
            fingerprint = fingerprint, contentHash = "ch-$fingerprint", deliveryKey = "dk-$fingerprint",
            notificationKey = null, packageName = pkg, title = title, text = text,
            postTime = at, receivedAt = at, parseKind = "PAYMENT", parseAmountCents = null,
            parseCurrency = "CNY", directionHint = "TRANSFER", txKindHint = "TRANSFER",
            parseChannel = channel, confidence = 90, parseReasons = "test",
            evidenceType = "NOTIFICATION", status = status, linkedTxId = linkedTxId
        )
    )

    private suspend fun linkSource(txId: Long, role: TxSourceRole, notificationId: Long, at: Long) {
        db.txSourceDao().insert(
            TxSourceEntity(txId = txId, role = role.name, notificationId = notificationId, matchConfidence = 95, linkedAt = at)
        )
    }

    /** 典型误记对：收入 + 支出都自动记在同一账户（微信零钱），并各自带一条钱包通知与 tx_sources。 */
    private suspend fun postWrongPairOnWechat(): WrongPair {
        val incomeAt = now - 4 * 60_000L
        val expenseAt = now - 3 * 60_000L
        val incomeId = postAutoIncome(wechatId, amount, incomeAt)
        val expenseId = postAutoExpense(wechatId, amount, expenseAt, "财付通快捷", "微信支付")
        val n1 = insertNotification("n-income-$incomeId", "com.tencent.mm", "微信支付", "零钱充值 133.60", incomeAt, incomeId)
        val n2 = insertNotification("n-expense-$expenseId", "com.tencent.mm", "微信支付", "财付通快捷支付 133.60", expenseAt, expenseId)
        linkSource(incomeId, TxSourceRole.WALLET, n1, incomeAt)
        linkSource(expenseId, TxSourceRole.WALLET, n2, expenseAt)
        repo.refresh(now)
        return WrongPair(incomeId, expenseId, n1, n2, incomeAt, expenseAt)
    }

    private data class WrongPair(
        val incomeId: Long,
        val expenseId: Long,
        val incomeNotificationId: Long,
        val expenseNotificationId: Long,
        val incomeAt: Long,
        val expenseAt: Long
    )

    private fun todayRange(): Pair<Long, Long> =
        TimeX.at(today, 0, 0, zone) to TimeX.at(today + 1, 0, 0, zone)

    private suspend fun assertNoTransferSideEffects(incomeId: Long, expenseId: Long, expectedSources: Int = 2) {
        assertEquals("POSTED", db.transactionDao().getById(incomeId)!!.status)
        assertEquals("POSTED", db.transactionDao().getById(expenseId)!!.status)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.TRANSFER.name })
        assertTrue(db.transactionRevisionDao().forTx(incomeId).isEmpty())
        assertTrue(db.transactionRevisionDao().forTx(expenseId).isEmpty())
        assertEquals(0, db.transactionDao().getById(incomeId)!!.revisionCount)
        assertEquals(0, db.transactionDao().getById(expenseId)!!.revisionCount)
        assertTrue(db.auditDao().forEntity("transaction", incomeId).isEmpty())
        assertTrue(db.auditDao().forEntity("transaction", expenseId).isEmpty())
        assertEquals(expectedSources, db.txSourceDao().getForTx(incomeId).size + db.txSourceDao().getForTx(expenseId).size)
    }

    private suspend fun expectIllegal(block: suspend () -> Unit): String {
        try {
            block()
            fail("应当拒绝并抛出 IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            return e.message.orEmpty()
        }
        error("unreachable")
    }

    // ------------------------------------------------------------------ 1) 核心：误记对 → 内部转账

    @Test
    fun beforeAndAtOpeningSnapshotDoNotChangeCashButNextMillisecondDoes() = runBlocking {
        seedBase()
        val anchor = TimeX.at(today, 0, 5, zone)
        postAutoExpense(wechatId, 100L, anchor - 1, "开户前")
        postAutoExpense(wechatId, 200L, anchor, "开户同刻")
        postAutoExpense(wechatId, 300L, anchor + 1, "开户后")
        repo.refresh(now)
        assertEquals(509_700L, repo.dashboard.value.budget!!.cashCents)
        assertEquals(9_700L, repo.dashboard.value.accountViews.first { it.id == wechatId }.balanceCents)
    }

    @Test
    fun sameAccountWrongPairCorrectedToBankToWalletTransfer() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        val state0 = repo.dashboard.value
        var b = state0.budget!!
        // 纠正前：两笔误记都在微信零钱，净现金 0；支出被计入今日已用，额度被压低。
        assertEquals(510_000L, b.cashCents)
        assertEquals(510_000L, b.availableCents)
        assertEquals(510_000L, b.aPlanCents)
        assertEquals(amount, b.spentCents)
        assertEquals(amount, b.consumptionTodayCents)
        assertEquals(65_420L, b.planCents) // floor((510000 + 13360) / 8)
        assertEquals(52_060L, b.remainingCents)
        assertEquals(amount, b.trendDailySpendCents) // 观察窗 1 天
        assertNull(b.runwayDays) // 观察不足 3 天
        assertEquals(500_000L, state0.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(10_000L, state0.accountViews.first { it.id == wechatId }.balanceCents)

        val (dayStart, dayEnd) = todayRange()
        val s0 = repo.m5LedgerSummary(dayStart, dayEnd)
        assertEquals(amount, s0.expenseCents)
        assertEquals(amount, s0.incomeCents)
        assertEquals(2, s0.count)

        // 候选发现：金额相同、时间相近、同账户 → 按银行卡/钱包推断 银行卡 → 微信零钱。
        val candidates = repo.findTransferCorrectionCandidates(now)
        assertEquals(1, candidates.size)
        val cand = candidates.single()
        assertEquals(pair.incomeId, cand.incomeTxId)
        assertEquals(pair.expenseId, cand.expenseTxId)
        assertEquals(amount, cand.amountCents)
        assertEquals(bankId, cand.suggestedFromAccountId)
        assertEquals(wechatId, cand.suggestedToAccountId)
        assertEquals("自动记账", cand.incomeSourceLabel)
        assertEquals("财付通快捷", cand.expenseTitle)
        assertEquals(listOf("钱包通知"), cand.incomeSourceLabels)
        assertTrue(cand.suggestionReason.contains("银行卡"))
        assertTrue(cand.suggestionReason.contains("微信零钱"))
        assertNotNull(cand.warning)

        // 预演：只读引擎计算，不写库。
        val preview = repo.previewTransferCorrection(pair.incomeId, pair.expenseId, bankId, wechatId, now = now)
        assertEquals(510_000L, preview.cashBeforeCents)
        assertEquals(510_000L, preview.cashAfterCents)
        assertEquals(amount, preview.spentBeforeCents)
        assertEquals(0L, preview.spentAfterCents)
        assertEquals(65_420L, preview.planBeforeCents)
        assertEquals(63_750L, preview.planAfterCents) // floor(510000 / 8)
        assertEquals(52_060L, preview.remainingBeforeCents)
        assertEquals(63_750L, preview.remainingAfterCents)
        assertEquals(510_000L, preview.availableBeforeCents)
        assertEquals(510_000L, preview.availableAfterCents)
        assertEquals(amount, preview.trendDailyBeforeCents)
        assertEquals(0L, preview.trendDailyAfterCents)
        assertEquals(amount, preview.consumptionBeforeCents)
        assertEquals(0L, preview.consumptionAfterCents)
        assertEquals(listOf(pair.incomeId, pair.expenseId), preview.reversedTxIds)
        val bankDelta = preview.accountDeltas.first { it.accountId == bankId }
        assertEquals(500_000L, bankDelta.beforeCents)
        assertEquals(486_640L, bankDelta.afterCents) // 5000.00 - 133.60
        val wechatDelta = preview.accountDeltas.first { it.accountId == wechatId }
        assertEquals(10_000L, wechatDelta.beforeCents)
        assertEquals(23_360L, wechatDelta.afterCents) // 100.00 + 133.60
        assertTrue(preview.warnings.any { it.contains("两笔误记都记在") })
        // 预演不写库。
        assertEquals("POSTED", db.transactionDao().getById(pair.incomeId)!!.status)
        assertEquals("POSTED", db.transactionDao().getById(pair.expenseId)!!.status)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.TRANSFER.name })

        // 执行纠正。
        val transferId = repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now)
        assertTrue(transferId > 0)
        assertNotEquals(pair.incomeId, transferId)
        assertNotEquals(pair.expenseId, transferId)

        // 旧记录：REVERSED + 修订 + 审计；不物理删除。
        val incomeE = db.transactionDao().getById(pair.incomeId)!!
        val expenseE = db.transactionDao().getById(pair.expenseId)!!
        assertEquals("REVERSED", incomeE.status)
        assertEquals("REVERSED", expenseE.status)
        assertEquals(now, incomeE.reversedAt)
        assertEquals(now, expenseE.reversedAt)
        assertEquals(1, incomeE.revisionCount)
        assertEquals(1, expenseE.revisionCount)
        assertEquals(now, incomeE.editedAt)
        val incRev = db.transactionRevisionDao().forTx(pair.incomeId).single()
        assertEquals(CORRECTION_REVISION_KIND, incRev.kind)
        assertTrue(incRev.reason.contains("撤销"))
        assertTrue(incRev.impactJson.contains("内部转账 #$transferId"))
        assertTrue(incRev.beforeJson.contains("INCOME"))
        val expRev = db.transactionRevisionDao().forTx(pair.expenseId).single()
        assertEquals(CORRECTION_REVISION_KIND, expRev.kind)
        assertTrue(expRev.reason.contains("撤销"))
        assertTrue(expRev.impactJson.contains("内部转账 #$transferId"))
        assertTrue(expRev.beforeJson.contains("EXPENSE_CASH"))

        val incAudit = db.auditDao().forEntity("transaction", pair.incomeId)
        assertTrue(incAudit.any { it.action == "REVERSE" && it.detail.contains("transfer #$transferId") })
        val expAudit = db.auditDao().forEntity("transaction", pair.expenseId)
        assertTrue(expAudit.any { it.action == "REVERSE" && it.detail.contains("transfer #$transferId") })
        val newAudit = db.auditDao().forEntity("transaction", transferId)
        assertTrue(newAudit.any { it.action == "CREATE" && it.detail.contains("income #${pair.incomeId}") && it.detail.contains("expense #${pair.expenseId}") })

        // 新转账：唯一存续的内部转账。
        val transferE = db.transactionDao().getById(transferId)!!
        assertEquals("TRANSFER", transferE.type)
        assertEquals("POSTED", transferE.status)
        assertEquals(amount, transferE.amountCents)
        assertEquals(pair.incomeAt, transferE.occurredAt) // 取较早时间
        assertEquals(TRANSFER_CORRECTION_MERCHANT, transferE.merchant)
        assertEquals(TRANSFER_CORRECTION_NOTE, transferE.note)
        assertEquals("MANUAL", transferE.source)
        val postings = db.transactionDao().postingsFor(transferId).associateBy { it.accountId }
        assertEquals(2, postings.size)
        assertEquals(-amount, postings[bankId]!!.amountCents)
        assertEquals("TRANSFER_OUT", postings[bankId]!!.role)
        assertEquals(amount, postings[wechatId]!!.amountCents)
        assertEquals("TRANSFER_IN", postings[wechatId]!!.role)
        val allocations = db.transactionDao().allocationsFor(transferId)
        assertEquals(1, allocations.size)
        assertEquals("NONE", allocations.single().funding)

        // 证据：tx_sources 与 notification_records 从两笔旧交易移到新转账。
        assertTrue(db.txSourceDao().getForTx(pair.incomeId).isEmpty())
        assertTrue(db.txSourceDao().getForTx(pair.expenseId).isEmpty())
        val moved = db.txSourceDao().getForTx(transferId)
        assertEquals(2, moved.size)
        assertEquals(setOf(pair.incomeNotificationId, pair.expenseNotificationId), moved.mapNotNull { it.notificationId }.toSet())
        assertTrue(moved.all { it.role == TxSourceRole.WALLET.name })
        val n1 = db.notificationDao().getById(pair.incomeNotificationId)!!
        val n2 = db.notificationDao().getById(pair.expenseNotificationId)!!
        assertEquals(transferId, n1.linkedTxId)
        assertEquals(transferId, n2.linkedTxId)
        assertEquals("LINKED", n1.status)
        assertEquals("LINKED", n2.status)

        // 重算后的仪表盘：总现金/A 不变；今日已用、额度、今天还能花、趋势、跑道全部重算。
        val state1 = repo.dashboard.value
        b = state1.budget!!
        assertEquals(510_000L, b.cashCents)
        assertEquals(510_000L, b.availableCents)
        assertEquals(510_000L, b.aPlanCents)
        assertEquals(0L, b.spentCents)
        assertEquals(0L, b.consumptionTodayCents)
        assertEquals(63_750L, b.planCents)
        assertEquals(63_750L, b.remainingCents)
        assertEquals(0L, b.trendDailySpendCents)
        assertNull(b.runwayDays)
        assertTrue(b.lastRecalcReason.contains("账务纠正"))
        assertEquals(486_640L, state1.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(23_360L, state1.accountViews.first { it.id == wechatId }.balanceCents)
        assertEquals(500_000L, db.snapshotDao().latestForAccount(bankId)!!.balanceCents) // 快照未被篡改

        // 统计：收入/支出不再包含原两笔；新转账不算收入也不算支出；已撤销记录默认不计入。
        val s1 = repo.m5LedgerSummary(dayStart, dayEnd)
        assertEquals(0L, s1.expenseCents)
        assertEquals(0L, s1.incomeCents)
        assertEquals(1, s1.count)
        val allTime = repo.m5LedgerSummary(null, null)
        assertEquals(0L, allTime.expenseCents)
        assertEquals(0L, allTime.incomeCents)

        // 账本：转账筛选只出现新转账；旧记录仍可追溯（REVERSED + 修订），来源已移到新转账。
        val transferPage = repo.ledgerPage(LedgerFilter(type = TxType.TRANSFER, includeReversed = true, includeHistorical = true), limit = 20)
        assertEquals(1, transferPage.items.size)
        assertEquals(transferId, transferPage.items.single().id)
        val allPage = repo.ledgerPage(LedgerFilter(includeReversed = true, includeHistorical = true), limit = 20)
        assertEquals(3, allPage.items.size)
        assertEquals(2, allPage.items.count { it.status.name == "REVERSED" })
        val incomeDetail = repo.txDetail(pair.incomeId)!!
        assertEquals("REVERSED", incomeDetail.tx.status.name)
        assertEquals(1, incomeDetail.revisions.size)
        assertEquals(CORRECTION_REVISION_KIND, incomeDetail.revisions.single().kind)
        assertTrue(incomeDetail.revisions.single().changes.isNotEmpty())
        assertTrue(incomeDetail.sources.isEmpty())
        val transferDetail = repo.txDetail(transferId)!!
        assertEquals(2, transferDetail.sources.size)

        // 纠正后不再有候选。
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())

        // 重复调用被拒绝，且不产生新的写入。
        val auditBefore = db.auditDao().getRecent(100).size
        val msg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now + 1_000) }
        assertTrue(msg.contains("已撤销"))
        assertEquals(3, db.transactionDao().getAll().size)
        assertEquals(1, db.transactionRevisionDao().forTx(pair.incomeId).size)
        assertEquals(1, db.transactionRevisionDao().forTx(pair.expenseId).size)
        assertEquals(auditBefore, db.auditDao().getRecent(100).size)
        assertEquals("REVERSED", db.transactionDao().getById(pair.incomeId)!!.status)
        assertEquals(2, db.txSourceDao().getForTx(transferId).size)
    }

    // ------------------------------------------------------------------ 2) 跨账户（真实 0.6.0 形态）：收入进微信零钱、支出出银行卡

    @Test
    fun crossAccountWrongPairSuggestsExpenseAccountToIncomeAccountAndKeepsBalances() = runBlocking {
        seedBase()
        val incomeAt = now - 4 * 60_000L
        val expenseAt = now - 3 * 60_000L
        // 真实 0.6.0 形态：钱包充值通知被记成「收入」进微信零钱；银行卡「财付通快捷」被记成「支出」出银行卡。
        val incomeId = postAutoIncome(wechatId, amount, incomeAt)
        val expenseId = postAutoExpense(bankId, amount, expenseAt, "财付通快捷", "银行短信")
        val nWallet = insertNotification("n-wallet-$incomeId", "com.tencent.mm", "微信支付", "零钱充值 133.60", incomeAt, incomeId)
        val nBank = insertNotification(
            "n-bank-$expenseId", "com.android.sms", "银行短信", "尾号0101储蓄卡财付通快捷支付133.60元", expenseAt, expenseId,
            channel = "银行短信"
        )
        linkSource(incomeId, TxSourceRole.WALLET, nWallet, incomeAt)
        linkSource(expenseId, TxSourceRole.BANK_SMS, nBank, expenseAt)
        repo.refresh(now)
        // 纠正前：两笔分录在账户上等价于 银行卡→微信零钱，所以各账户余额已经是真实的
        // （银行卡 4866.40、微信零钱 233.60）；错的是分类：收入 +133.60、支出/今日已用 +133.60、额度被压低。
        var b = repo.dashboard.value.budget!!
        assertEquals(510_000L, b.cashCents)
        assertEquals(510_000L, b.aPlanCents)
        assertEquals(amount, b.spentCents)
        assertEquals(65_420L, b.planCents)
        assertEquals(52_060L, b.remainingCents)
        assertEquals(486_640L, repo.dashboard.value.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(23_360L, repo.dashboard.value.accountViews.first { it.id == wechatId }.balanceCents)

        val cand = repo.findTransferCorrectionCandidates(now).single()
        // 建议：支出账户（银行卡）→ 收入账户（微信零钱）；账户余额保持不变。
        assertEquals(bankId, cand.suggestedFromAccountId)
        assertEquals(wechatId, cand.suggestedToAccountId)
        assertTrue(cand.suggestionReason.contains("银行卡"))
        assertTrue(cand.suggestionReason.contains("微信零钱"))
        assertTrue(cand.incomeSourceLabels.contains("钱包通知"))
        assertTrue(cand.expenseSourceLabels.contains("银行短信"))
        assertNull(cand.warning) // 两笔不在同一账户，无同账户提示

        val preview = repo.previewTransferCorrection(incomeId, expenseId, bankId, wechatId, now = now)
        assertEquals(510_000L, preview.cashBeforeCents)
        assertEquals(510_000L, preview.cashAfterCents)
        assertEquals(amount, preview.spentBeforeCents)
        assertEquals(0L, preview.spentAfterCents)
        assertEquals(65_420L, preview.planBeforeCents)
        assertEquals(63_750L, preview.planAfterCents)
        assertEquals(510_000L, preview.availableBeforeCents)
        assertEquals(510_000L, preview.availableAfterCents)
        // 账户余额不变：纠正只改分类/统计，不动钱。
        assertTrue(preview.accountDeltas.isEmpty())

        val transferId = repo.correctCashPairToTransfer(incomeId, expenseId, bankId, wechatId, now = now)
        b = repo.dashboard.value.budget!!
        assertEquals(510_000L, b.cashCents)
        assertEquals(510_000L, b.availableCents)
        assertEquals(510_000L, b.aPlanCents)
        assertEquals(0L, b.spentCents)
        assertEquals(0L, b.consumptionTodayCents)
        assertEquals(63_750L, b.planCents)
        assertEquals(63_750L, b.remainingCents)
        assertEquals(486_640L, repo.dashboard.value.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(23_360L, repo.dashboard.value.accountViews.first { it.id == wechatId }.balanceCents)
        val postings = db.transactionDao().postingsFor(transferId).associateBy { it.accountId }
        assertEquals(-amount, postings[bankId]!!.amountCents) // 银行卡转出
        assertEquals(amount, postings[wechatId]!!.amountCents) // 微信零钱转入
        assertEquals(2, db.txSourceDao().getForTx(transferId).size)
        assertEquals(setOf(nBank, nWallet), db.txSourceDao().getForTx(transferId).mapNotNull { it.notificationId }.toSet())
        assertEquals(transferId, db.notificationDao().getById(nBank)!!.linkedTxId)
        assertEquals(transferId, db.notificationDao().getById(nWallet)!!.linkedTxId)
        val (dayStart, dayEnd) = todayRange()
        val s = repo.m5LedgerSummary(dayStart, dayEnd)
        assertEquals(0L, s.expenseCents)
        assertEquals(0L, s.incomeCents)
        assertEquals(1, s.count)
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
    }

    // ------------------------------------------------------------------ 3) 跑道 / 趋势 / 额度：3 天历史现金消费

    @Test
    fun runwayTrendAndAllowanceRecomputeAfterCorrection() = runBlocking {
        seedBase(cycleStartOffsetDays = 3, days = 10)
        // 历史 3 天：每天现金日常支出 10.00（观察窗 4 天，含今天）。
        postAutoExpense(wechatId, 1_000L, TimeX.at(today - 3, 10, 0, zone), "早餐")
        postAutoExpense(wechatId, 1_000L, TimeX.at(today - 2, 10, 0, zone), "早餐")
        postAutoExpense(wechatId, 1_000L, TimeX.at(today - 1, 10, 0, zone), "早餐")
        val pair = postWrongPairOnWechat()
        repo.refresh(now)

        var b = repo.dashboard.value.budget!!
        // 纠正前：C=500000+10000-3000=507000；A=507000；今日已用=133.60；daysLeft=7。
        assertEquals(507_000L, b.cashCents)
        assertEquals(507_000L, b.aPlanCents)
        assertEquals(amount, b.spentCents)
        assertEquals(74_337L, b.planCents) // floor((507000 + 13360) / 7)
        assertEquals(60_977L, b.remainingCents)
        assertEquals(123, b.runwayDays) // 507000 / (16360/4=4090) = 123
        assertEquals(4_090L, b.trendDailySpendCents)
        assertEquals(amount, b.consumptionTodayCents)

        val preview = repo.previewTransferCorrection(pair.incomeId, pair.expenseId, bankId, wechatId, now = now)
        assertEquals(507_000L, preview.cashBeforeCents)
        assertEquals(507_000L, preview.cashAfterCents)
        assertEquals(amount, preview.spentBeforeCents)
        assertEquals(0L, preview.spentAfterCents)
        assertEquals(74_337L, preview.planBeforeCents)
        assertEquals(72_428L, preview.planAfterCents) // floor(507000 / 7)
        assertEquals(60_977L, preview.remainingBeforeCents)
        assertEquals(72_428L, preview.remainingAfterCents)
        assertEquals(123, preview.runwayDaysBefore)
        assertEquals(676, preview.runwayDaysAfter) // 507000 / (3000/4=750) = 676
        assertEquals(4_090L, preview.trendDailyBeforeCents)
        assertEquals(750L, preview.trendDailyAfterCents)

        repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now)
        b = repo.dashboard.value.budget!!
        assertEquals(507_000L, b.cashCents)
        assertEquals(507_000L, b.aPlanCents) // A 不变
        assertEquals(507_000L, b.availableCents)
        assertEquals(0L, b.spentCents)
        assertEquals(0L, b.consumptionTodayCents)
        assertEquals(72_428L, b.planCents)
        assertEquals(72_428L, b.remainingCents)
        assertEquals(676, b.runwayDays)
        assertEquals(750L, b.trendDailySpendCents)
        assertEquals(486_640L, repo.dashboard.value.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(20_360L, repo.dashboard.value.accountViews.first { it.id == wechatId }.balanceCents) // 10000-3000+13360
    }

    // ------------------------------------------------------------------ 4) 校验失败：不产生半改

    @Test
    fun mismatchedAmountOrTimeGapRejectedWithoutSideEffects() = runBlocking {
        seedBase()
        // 金额不一致
        val incomeId = postAutoIncome(wechatId, 5_000L, now - 4 * 60_000L)
        val expenseId = postAutoExpense(wechatId, 6_000L, now - 3 * 60_000L, "财付通快捷")
        repo.refresh(now)
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg1 = expectIllegal { repo.correctCashPairToTransfer(incomeId, expenseId, bankId, wechatId, now = now) }
        assertTrue(msg1.contains("金额不一致"))
        assertNoTransferSideEffects(incomeId, expenseId, expectedSources = 0)

        // 时间相差超过 24 小时
        val income2 = postAutoIncome(wechatId, 7_000L, now - 25 * 3_600_000L)
        val expense2 = postAutoExpense(wechatId, 7_000L, now - 60_000L, "财付通快捷")
        repo.refresh(now)
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg2 = expectIllegal { repo.correctCashPairToTransfer(income2, expense2, bankId, wechatId, now = now) }
        assertTrue(msg2.contains("24 小时"))
        assertNoTransferSideEffects(income2, expense2, expectedSources = 0)
        assertEquals("POSTED", db.transactionDao().getById(incomeId)!!.status)
        assertEquals("POSTED", db.transactionDao().getById(expenseId)!!.status)
    }

    @Test
    fun invalidAccountsRejectedWithoutSideEffects() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        val creditId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CREDIT }.id

        val sameMsg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, wechatId, wechatId, now = now) }
        assertTrue(sameMsg.contains("不能相同"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)

        val creditMsg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, creditId, now = now) }
        assertTrue(creditMsg.contains("现金账户"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)

        val missingMsg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, 999_999L, wechatId, now = now) }
        assertTrue(missingMsg.contains("转出账户不存在"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)

        // 归档的账户不能用于内部转账。
        val bankEntity = db.accountDao().getById(bankId)!!
        db.accountDao().update(bankEntity.copy(archived = true, archivedAt = now))
        val archivedMsg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now) }
        assertTrue(archivedMsg.contains("已归档"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)
        db.accountDao().update(bankEntity.copy(archived = false, archivedAt = null))

        // 归档后该对仍然可以正常纠正（校验只看账户状态，不做永久封禁）。
        val transferId = repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now)
        assertTrue(transferId > 0)
    }

    @Test
    fun refundLinkedExpenseRejected() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        // 支出已有退款记录（部分退款也算）。
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.REFUND_CASH.name, amountCents = 1_000L, occurredAt = now,
                status = "POSTED", refundOfTxId = pair.expenseId, note = "部分退款"
            )
        )
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now) }
        assertTrue(msg.contains("退款"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)
    }

    @Test
    fun creditLinkedExpenseRejected() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        val creditId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CREDIT }.id
        db.creditPlanDao().insert(
            CreditInstallmentPlanEntity(
                creditAccountId = creditId, purchaseTxId = pair.expenseId, title = "误挂分期",
                principalCents = amount, totalDueCents = amount, totalPeriods = 1,
                startEpochDay = today, status = "ACTIVE"
            )
        )
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now) }
        assertTrue(msg.contains("信用"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)
    }

    @Test
    fun fixedCostLinkedExpenseRejected() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        val cycle = db.cycleDao().latest()!!
        db.fixedCostDao().insert(
            FixedCostEntity(
                cycleId = cycle.id, name = "误挂固定支出", plannedCents = amount,
                paidCents = amount, paidTxId = pair.expenseId, status = "PAID", paidAt = now
            )
        )
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now) }
        assertTrue(msg.contains("固定支出"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)
    }

    @Test
    fun emergencyLinkedExpenseRejected() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        db.emergencyDao().insertEvent(
            EmergencyEventEntity(at = now, type = "EXPENSE", amountCents = amount, txId = pair.expenseId, note = "test")
        )
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now) }
        assertTrue(msg.contains("应急"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)
    }

    @Test
    fun openPendingLinkedToRecordRejected() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        db.pendingDao().insert(
            PendingEventEntity(
                kind = "FUNDING_RECLASS", status = "READY_TO_CONFIRM", directionHint = "EXPENSE",
                title = "扣款账户待确认", text = "银行证据显示扣款账户不同", sourcePackage = "com.tencent.mm",
                occurredAt = now, discoveredAt = now, knownAmountCents = amount,
                relatedTxId = pair.expenseId, suggestedAccountId = bankId
            )
        )
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now) }
        assertTrue(msg.contains("待处理"))
        assertNoTransferSideEffects(pair.incomeId, pair.expenseId)
    }

    @Test
    fun creditExpenseCannotBeCorrected() = runBlocking {
        seedBase()
        val incomeId = postAutoIncome(wechatId, amount, now - 4 * 60_000L)
        val creditExpenseId = db.transactionDao().insert(
            TransactionEntity(
                type = TxType.EXPENSE_CREDIT.name, amountCents = amount, occurredAt = now - 3 * 60_000L,
                status = "POSTED", merchant = "信用消费"
            )
        )
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg = expectIllegal { repo.correctCashPairToTransfer(incomeId, creditExpenseId, bankId, wechatId, now = now) }
        assertTrue(msg.contains("信用消费"))
        assertEquals("POSTED", db.transactionDao().getById(incomeId)!!.status)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.TRANSFER.name })
    }

    @Test
    fun alreadyReversedRecordRejected() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        db.transactionDao().updateStatus(pair.incomeId, "REVERSED", now - 1_000L)
        repo.refresh(now)
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        val msg = expectIllegal { repo.correctCashPairToTransfer(pair.incomeId, pair.expenseId, bankId, wechatId, now = now) }
        assertTrue(msg.contains("已撤销"))
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.TRANSFER.name })
        assertEquals("POSTED", db.transactionDao().getById(pair.expenseId)!!.status)
    }

    // ------------------------------------------------------------------ 5) SELF_TRANSFER 待确认

    private suspend fun insertSelfTransferPending(
        walletNotificationId: Long,
        occurredAt: Long,
        knownAmountCents: Long?,
        status: String = "WAITING_FOR_CLASSIFICATION",
        attachedBankNotificationId: Long? = null
    ): Long {
        val pendingId = db.pendingDao().insert(
            PendingEventEntity(
                kind = "SELF_TRANSFER", status = status, directionHint = "TRANSFER",
                title = "微信支付", text = "零钱充值 133.60", counterparty = "微信零钱",
                sourcePackage = "com.tencent.mm", notificationId = walletNotificationId,
                occurredAt = occurredAt, discoveredAt = occurredAt + 10_000L,
                expiresAt = occurredAt + 7L * 24 * 3600_000L, knownAmountCents = knownAmountCents,
                note = "疑似本人银行卡与钱包零钱/余额之间的内部划转；确认后记为内部转账，不计入收入/支出。"
            )
        )
        if (knownAmountCents != null) {
            db.pendingDao().insertEvidence(
                AmountEvidenceEntity(
                    pendingEventId = pendingId, source = "LATER_NOTIFICATION",
                    amountCents = knownAmountCents, confidence = 90,
                    rawRef = "notification:$walletNotificationId", createdAt = occurredAt
                )
            )
        }
        if (attachedBankNotificationId != null) {
            db.pendingDao().insertEvidence(
                AmountEvidenceEntity(
                    pendingEventId = pendingId, source = "LATER_NOTIFICATION",
                    amountCents = knownAmountCents, confidence = 90,
                    rawRef = "notification:$attachedBankNotificationId", createdAt = occurredAt + 20_000L
                )
            )
        }
        return pendingId
    }

    @Test
    fun selfTransferPendingWithoutExistingAutoTxConfirmsAsOneTransfer() = runBlocking {
        seedBase()
        val pendingAt = now - 60_000L
        val nWallet = insertNotification(
            "n-self-wallet-$pendingAt", "com.tencent.mm", "微信支付", "零钱充值 133.60", pendingAt,
            linkedTxId = null, status = "PENDING"
        )
        val pendingId = insertSelfTransferPending(nWallet, pendingAt, amount)
        repo.refresh(now)

        val pending = repo.dashboard.value.pending.single { it.id == pendingId }
        assertEquals("SELF_TRANSFER", pending.kind.name)
        assertEquals(amount, pending.amountCents)
        assertEquals(1, pending.evidenceCount)
        val notes = repo.pendingEvidenceNotes(pendingId)
        assertEquals(1, notes.size)
        assertEquals("ORIGINAL", notes.single().source)
        assertEquals("微信支付", notes.single().appLabel)
        assertEquals("零钱充值 133.60", notes.single().text)
        // 没有可替换的自动记录。
        assertNull(repo.findSelfTransferReplacementCandidate(pendingId, now))

        val (dayStart, dayEnd) = todayRange()
        val before = repo.m5LedgerSummary(dayStart, dayEnd)
        assertEquals(0, before.count)

        val txId = repo.confirmPending(
            pendingId,
            PendingConfirmRequest(
                classification = PendingClassification.INTERNAL_TRANSFER,
                fromCashAccountId = bankId, toCashAccountId = wechatId,
                note = SELF_TRANSFER_CONFIRM_NOTE
            ),
            clock = { now }
        )
        val tx = db.transactionDao().getById(txId)!!
        assertEquals("TRANSFER", tx.type)
        assertEquals("POSTED", tx.status)
        assertEquals(amount, tx.amountCents)
        assertEquals(SELF_TRANSFER_CONFIRM_NOTE, tx.note)
        val postings = db.transactionDao().postingsFor(txId).associateBy { it.accountId }
        assertEquals(-amount, postings[bankId]!!.amountCents)
        assertEquals(amount, postings[wechatId]!!.amountCents)
        // 总现金不变、今日已用不变；只有一笔内部转账，不计入收入/支出。
        val b = repo.dashboard.value.budget!!
        assertEquals(510_000L, b.cashCents)
        assertEquals(0L, b.spentCents)
        assertEquals(63_750L, b.planCents)
        assertEquals(63_750L, b.remainingCents)
        assertEquals(486_640L, repo.dashboard.value.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(23_360L, repo.dashboard.value.accountViews.first { it.id == wechatId }.balanceCents)
        val after = repo.m5LedgerSummary(dayStart, dayEnd)
        assertEquals(0L, after.incomeCents)
        assertEquals(0L, after.expenseCents)
        assertEquals(1, after.count)
        // 待确认已确认并指向新转账；通知已关联。
        val pendingE = db.pendingDao().getById(pendingId)!!
        assertEquals("CONFIRMED", pendingE.status)
        assertEquals(txId, pendingE.resolvedTxId)
        assertEquals(txId, db.notificationDao().getById(nWallet)!!.linkedTxId)
        assertTrue(repo.findSelfTransferReplacementCandidate(pendingId, now) == null)
    }

    @Test
    fun selfTransferPendingMissingAmountConfirmsWithSuppliedAmount() = runBlocking {
        seedBase()
        val pendingAt = now - 60_000L
        val nWallet = insertNotification(
            "n-self-wallet-missing-$pendingAt", "com.tencent.mm", "微信支付", "零钱充值", pendingAt,
            linkedTxId = null, status = "PENDING"
        )
        val pendingId = insertSelfTransferPending(nWallet, pendingAt, knownAmountCents = null, status = "WAITING_FOR_AMOUNT")
        repo.refresh(now)
        val pending = repo.dashboard.value.pending.single { it.id == pendingId }
        assertNull(pending.amountCents)
        assertNull(repo.findSelfTransferReplacementCandidate(pendingId, now))

        val txId = repo.confirmPending(
            pendingId,
            PendingConfirmRequest(
                amountCents = amount,
                classification = PendingClassification.INTERNAL_TRANSFER,
                fromCashAccountId = bankId, toCashAccountId = wechatId,
                note = SELF_TRANSFER_CONFIRM_NOTE
            ),
            clock = { now }
        )
        val tx = db.transactionDao().getById(txId)!!
        assertEquals("TRANSFER", tx.type)
        assertEquals(amount, tx.amountCents)
        assertEquals(486_640L, repo.dashboard.value.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(23_360L, repo.dashboard.value.accountViews.first { it.id == wechatId }.balanceCents)
        assertEquals(510_000L, repo.dashboard.value.budget!!.cashCents)
        assertEquals("CONFIRMED", db.pendingDao().getById(pendingId)!!.status)
        assertEquals(txId, db.pendingDao().getById(pendingId)!!.resolvedTxId)
    }

    @Test
    fun selfTransferReplacementMergesExistingAutoExpenseAtomically() = runBlocking {
        seedBase()
        val oldAt = now - 2 * 60_000L
        val pendingAt = now - 60_000L
        // 银行先到：自动记了一笔“财付通快捷”现金支出（银行卡 -133.60）。
        val oldExpenseId = postAutoExpense(bankId, amount, oldAt, "财付通快捷", "银行短信")
        val nBank = insertNotification(
            "n-bank-exp-$oldExpenseId", "com.android.sms", "银行短信", "尾号0101储蓄卡财付通快捷支付133.60元", oldAt,
            linkedTxId = oldExpenseId, channel = "银行短信"
        )
        linkSource(oldExpenseId, TxSourceRole.BANK_SMS, nBank, oldAt)
        // 钱包后到：零钱充值 → SELF_TRANSFER 待确认，并把银行通知作为佐证。
        val nWallet = insertNotification(
            "n-wallet-$pendingAt", "com.tencent.mm", "微信支付", "零钱充值 133.60", pendingAt,
            linkedTxId = null, status = "PENDING"
        )
        val pendingId = insertSelfTransferPending(nWallet, pendingAt, amount, attachedBankNotificationId = nBank)
        repo.refresh(now)

        // 待确认：金额 133.60，证据 2 条（原始钱包通知 + 银行佐证）。
        val pending = repo.dashboard.value.pending.single { it.id == pendingId }
        assertEquals("SELF_TRANSFER", pending.kind.name)
        assertEquals(amount, pending.amountCents)
        assertEquals(2, pending.evidenceCount)
        val notes = repo.pendingEvidenceNotes(pendingId)
        assertEquals(2, notes.size)
        assertEquals("ORIGINAL", notes[0].source)
        assertEquals("微信支付", notes[0].appLabel)
        assertEquals("微信支付", notes[0].title)
        assertEquals("零钱充值 133.60", notes[0].text)
        assertEquals("ATTACHED", notes[1].source)
        assertEquals("银行短信", notes[1].appLabel)
        assertTrue(notes[1].text.contains("财付通快捷"))
        assertEquals(amount, notes[1].amountCents)

        // 自动发现同金额自动支出 → 可替换。
        val replace = repo.findSelfTransferReplacementCandidate(pendingId, now)
        assertNotNull(replace)
        assertEquals(oldExpenseId, replace!!.txId)
        assertEquals(TxType.EXPENSE_CASH, replace.type)
        assertEquals(amount, replace.amountCents)
        assertEquals(bankId, replace.accountId)
        assertEquals("银行卡", replace.accountName)
        assertEquals("财付通快捷", replace.title)

        // 纠正前：银行 4866.40、微信 100.00；总现金 4966.40（被误记支出压低）；今日已用 133.60。
        var b = repo.dashboard.value.budget!!
        assertEquals(496_640L, b.cashCents)
        assertEquals(496_640L, b.aPlanCents)
        assertEquals(amount, b.spentCents)
        assertEquals(63_750L, b.planCents) // floor((496640 + 13360) / 8)
        assertEquals(50_390L, b.remainingCents)
        assertEquals(486_640L, repo.dashboard.value.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(10_000L, repo.dashboard.value.accountViews.first { it.id == wechatId }.balanceCents)

        // 预演：确认+替换后总现金恢复 5100.00；银行卡维持 4866.40；微信零钱 +133.60；今日已用归零。
        val preview = repo.previewSelfTransferReplacement(pendingId, oldExpenseId, bankId, wechatId, now = now)
        assertEquals(496_640L, preview.cashBeforeCents)
        assertEquals(510_000L, preview.cashAfterCents)
        assertEquals(amount, preview.spentBeforeCents)
        assertEquals(0L, preview.spentAfterCents)
        assertEquals(63_750L, preview.planBeforeCents)
        assertEquals(63_750L, preview.planAfterCents) // (A'+0)/8 == (A+spent)/8：额度不变，今天还能花恢复
        assertEquals(50_390L, preview.remainingBeforeCents)
        assertEquals(63_750L, preview.remainingAfterCents)
        assertEquals(496_640L, preview.availableBeforeCents)
        assertEquals(510_000L, preview.availableAfterCents)
        assertEquals(listOf(oldExpenseId), preview.reversedTxIds)
        // 银行卡净变化为 0（撤销旧支出 +133.60，再转出 -133.60）；微信零钱 +133.60。
        assertTrue(preview.accountDeltas.none { it.accountId == bankId })
        val wechatDelta = preview.accountDeltas.single { it.accountId == wechatId }
        assertEquals(10_000L, wechatDelta.beforeCents)
        assertEquals(23_360L, wechatDelta.afterCents)
        assertTrue(preview.warnings.any { it.contains("不会重复记账") })
        // 预演不写库。
        assertEquals("POSTED", db.transactionDao().getById(oldExpenseId)!!.status)

        // 执行：确认待确认 + 撤销旧自动支出 + 生成一笔内部转账。
        val newId = repo.confirmSelfTransferReplacingTx(pendingId, bankId, wechatId, oldExpenseId, now = now)
        assertTrue(newId > 0)
        assertNotEquals(oldExpenseId, newId)

        // 旧自动支出：REVERSED + 修订 + 审计。
        val oldE = db.transactionDao().getById(oldExpenseId)!!
        assertEquals("REVERSED", oldE.status)
        assertEquals(now, oldE.reversedAt)
        assertEquals(1, oldE.revisionCount)
        val oldRev = db.transactionRevisionDao().forTx(oldExpenseId).single()
        assertEquals(CORRECTION_REVISION_KIND, oldRev.kind)
        assertTrue(oldRev.reason.contains("撤销"))
        assertTrue(oldRev.impactJson.contains("内部转账 #$newId"))
        assertTrue(oldRev.impactJson.contains("不再重复记账"))
        assertTrue(db.auditDao().forEntity("transaction", oldExpenseId).any { it.action == "REVERSE" && it.detail.contains("transfer #$newId") })

        // 新转账：ONE 内部转账，来源 PENDING_CONFIRM，不是收入也不是支出。
        val newE = db.transactionDao().getById(newId)!!
        assertEquals("TRANSFER", newE.type)
        assertEquals("POSTED", newE.status)
        assertEquals(amount, newE.amountCents)
        assertEquals("PENDING_CONFIRM", newE.source)
        assertEquals(TRANSFER_CORRECTION_MERCHANT, newE.merchant)
        assertEquals(SELF_TRANSFER_REPLACE_NOTE, newE.note)
        assertEquals(minOf(pendingAt, oldAt), newE.occurredAt)
        val postings = db.transactionDao().postingsFor(newId).associateBy { it.accountId }
        assertEquals(2, postings.size)
        assertEquals(-amount, postings[bankId]!!.amountCents)
        assertEquals(amount, postings[wechatId]!!.amountCents)
        assertTrue(db.auditDao().forEntity("transaction", newId).any { it.action == "CREATE" && it.detail.contains("pending #$pendingId") })

        // 待确认：CONFIRMED，指向新转账；审计 PENDING_CONFIRM。
        val pendingE = db.pendingDao().getById(pendingId)!!
        assertEquals("CONFIRMED", pendingE.status)
        assertEquals(newId, pendingE.resolvedTxId)
        assertEquals(now, pendingE.lastEvidenceAt)
        assertTrue(db.auditDao().forEntity("pending", pendingId).any { it.action == "PENDING_CONFIRM" && it.detail.contains("tx $newId") })

        // 来源/通知：旧支出来源移到新转账；原始钱包通知 LINKED；银行通知作为佐证 EVIDENCE_ONLY；无重复来源行。
        assertTrue(db.txSourceDao().getForTx(oldExpenseId).isEmpty())
        val moved = db.txSourceDao().getForTx(newId)
        assertEquals(2, moved.size)
        assertEquals(setOf(nBank, nWallet), moved.mapNotNull { it.notificationId }.toSet())
        assertTrue(moved.any { it.role == TxSourceRole.BANK_SMS.name && it.notificationId == nBank })
        assertTrue(moved.any { it.role == TxSourceRole.WALLET.name && it.notificationId == nWallet })
        val walletN = db.notificationDao().getById(nWallet)!!
        val bankN = db.notificationDao().getById(nBank)!!
        assertEquals(newId, walletN.linkedTxId)
        assertEquals("LINKED", walletN.status)
        assertEquals(newId, bankN.linkedTxId)
        assertEquals("EVIDENCE_ONLY", bankN.status)

        // 重算：总现金恢复真实值；只有一笔存续内部转账；收入/支出/今日已用/趋势/跑道都不含原记录。
        val state1 = repo.dashboard.value
        b = state1.budget!!
        assertEquals(510_000L, b.cashCents)
        assertEquals(510_000L, b.availableCents)
        assertEquals(510_000L, b.aPlanCents)
        assertEquals(0L, b.spentCents)
        assertEquals(0L, b.consumptionTodayCents)
        assertEquals(63_750L, b.planCents)
        assertEquals(63_750L, b.remainingCents)
        assertEquals(0L, b.trendDailySpendCents)
        assertEquals(486_640L, state1.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(23_360L, state1.accountViews.first { it.id == wechatId }.balanceCents)
        val (dayStart, dayEnd) = todayRange()
        val summary = repo.m5LedgerSummary(dayStart, dayEnd)
        assertEquals(0L, summary.expenseCents)
        assertEquals(0L, summary.incomeCents)
        assertEquals(1, summary.count)
        val page = repo.ledgerPage(LedgerFilter(includeReversed = true, includeHistorical = true), limit = 20)
        assertEquals(2, page.items.size) // 旧支出（已撤销）+ 新转账
        assertEquals(1, page.items.count { it.status.name == "REVERSED" })
        assertEquals(1, repo.ledgerPage(LedgerFilter(type = TxType.TRANSFER, includeReversed = true, includeHistorical = true), limit = 20).items.size)
        // 没有待处理候选，也没有可替换记录。
        assertTrue(repo.findTransferCorrectionCandidates(now).isEmpty())
        assertNull(repo.findSelfTransferReplacementCandidate(pendingId, now))
        assertTrue(repo.dashboard.value.pending.isEmpty())

        // 重复调用被拒绝，且不产生新的写入。
        val txCountBefore = db.transactionDao().getAll().size
        val msg = expectIllegal { repo.confirmSelfTransferReplacingTx(pendingId, bankId, wechatId, oldExpenseId, now = now + 1_000) }
        assertTrue(msg.contains("已处理"))
        assertEquals(txCountBefore, db.transactionDao().getAll().size)
        assertEquals(1, db.transactionRevisionDao().forTx(oldExpenseId).size)
        assertEquals("REVERSED", db.transactionDao().getById(oldExpenseId)!!.status)
        assertEquals(newId, db.pendingDao().getById(pendingId)!!.resolvedTxId)
        assertEquals(2, db.txSourceDao().getForTx(newId).size)
    }

    @Test
    fun selfTransferReplacementRejectsUnrelatedOrRestrictedOldTx() = runBlocking {
        seedBase()
        val oldAt = now - 2 * 60_000L
        val pendingAt = now - 60_000L
        // 旧自动支出已有退款关联 → 不可替换。
        val oldExpenseId = postAutoExpense(wechatId, amount, oldAt, "财付通快捷")
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.REFUND_CASH.name, amountCents = 1_000L, occurredAt = now,
                status = "POSTED", refundOfTxId = oldExpenseId, note = "部分退款"
            )
        )
        val nWallet = insertNotification(
            "n-wallet-unrelated-$pendingAt", "com.tencent.mm", "微信支付", "零钱充值 133.60", pendingAt,
            linkedTxId = null, status = "PENDING"
        )
        val pendingId = insertSelfTransferPending(nWallet, pendingAt, amount)
        repo.refresh(now)

        assertNull(repo.findSelfTransferReplacementCandidate(pendingId, now))
        val msg = expectIllegal { repo.confirmSelfTransferReplacingTx(pendingId, bankId, wechatId, oldExpenseId, now = now) }
        assertTrue(msg.contains("退款"))
        // 整笔事务未产生半改。
        assertEquals("POSTED", db.transactionDao().getById(oldExpenseId)!!.status)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.TRANSFER.name })
        assertEquals("WAITING_FOR_CLASSIFICATION", db.pendingDao().getById(pendingId)!!.status)
        assertNull(db.pendingDao().getById(pendingId)!!.resolvedTxId)
        assertTrue(db.transactionRevisionDao().forTx(oldExpenseId).isEmpty())

        // 金额不一致的旧记录也不能替换。
        val otherExpense = postAutoExpense(wechatId, 5_000L, oldAt, "别的消费")
        val msg2 = expectIllegal { repo.confirmSelfTransferReplacingTx(pendingId, bankId, wechatId, otherExpense, now = now) }
        assertTrue(msg2.contains("不一致"))
        assertEquals("POSTED", db.transactionDao().getById(otherExpense)!!.status)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.TRANSFER.name })
        assertEquals("WAITING_FOR_CLASSIFICATION", db.pendingDao().getById(pendingId)!!.status)
    }

    @Test
    fun selfTransferReplacementWithMissingPendingAmountStillFindsAutoExpense() = runBlocking {
        seedBase()
        val oldAt = now - 2 * 60_000L
        val pendingAt = now - 60_000L
        // 银行先到：自动记了同金额支出；钱包通知“零钱充值成功”未带金额 → SELF_TRANSFER 待确认金额待补。
        val oldExpenseId = postAutoExpense(bankId, amount, oldAt, "财付通快捷", "银行短信")
        val nBank = insertNotification(
            "n-bank-nomoney-$oldExpenseId", "com.android.sms", "银行短信", "尾号0101储蓄卡财付通快捷支付133.60元", oldAt,
            linkedTxId = oldExpenseId, channel = "银行短信"
        )
        linkSource(oldExpenseId, TxSourceRole.BANK_SMS, nBank, oldAt)
        val nWallet = insertNotification(
            "n-wallet-nomoney-$pendingAt", "com.tencent.mm", "微信支付", "零钱充值成功", pendingAt,
            linkedTxId = null, status = "PENDING"
        )
        val pendingId = insertSelfTransferPending(nWallet, pendingAt, knownAmountCents = null, status = "WAITING_FOR_AMOUNT")
        repo.refresh(now)

        val pending = repo.dashboard.value.pending.single { it.id == pendingId }
        assertEquals("SELF_TRANSFER", pending.kind.name)
        assertNull(pending.amountCents)
        // 金额未知时无法匹配；用户补录金额后（Inbox 传入 amountOverride）应能找到同金额自动支出，避免重复记账。
        assertNull(repo.findSelfTransferReplacementCandidate(pendingId, now))
        val replace = repo.findSelfTransferReplacementCandidate(pendingId, now, amountOverride = amount)
        assertNotNull(replace)
        assertEquals(oldExpenseId, replace!!.txId)
        assertEquals(bankId, replace.accountId)

        val preview = repo.previewSelfTransferReplacement(pendingId, oldExpenseId, bankId, wechatId, amountCents = amount, now = now)
        assertEquals(496_640L, preview.cashBeforeCents)
        assertEquals(510_000L, preview.cashAfterCents)
        assertEquals(0L, preview.spentAfterCents)

        val newId = repo.confirmSelfTransferReplacingTx(pendingId, bankId, wechatId, oldExpenseId, amountCents = amount, now = now)
        assertTrue(newId > 0)
        assertEquals("REVERSED", db.transactionDao().getById(oldExpenseId)!!.status)
        val transfer = db.transactionDao().getById(newId)!!
        assertEquals("TRANSFER", transfer.type)
        assertEquals(amount, transfer.amountCents)
        val pendingE = db.pendingDao().getById(pendingId)!!
        assertEquals("CONFIRMED", pendingE.status)
        assertEquals(newId, pendingE.resolvedTxId)
        assertEquals(amount, pendingE.knownAmountCents)
        // 补录金额写入了 MANUAL 证据行，可在已处理里追溯。
        assertTrue(db.pendingDao().evidenceFor(pendingId).any { it.source == "MANUAL" && it.amountCents == amount })
        val b = repo.dashboard.value.budget!!
        assertEquals(510_000L, b.cashCents)
        assertEquals(0L, b.spentCents)
        assertEquals(63_750L, b.planCents)
        assertEquals(63_750L, b.remainingCents)
        assertEquals(486_640L, repo.dashboard.value.accountViews.first { it.id == bankId }.balanceCents)
        assertEquals(23_360L, repo.dashboard.value.accountViews.first { it.id == wechatId }.balanceCents)
        val (dayStart, dayEnd) = todayRange()
        val summary = repo.m5LedgerSummary(dayStart, dayEnd)
        assertEquals(0L, summary.expenseCents)
        assertEquals(0L, summary.incomeCents)
        assertEquals(1, summary.count)
    }

    @Test
    fun manualPairOptionsListEligibleRecordsAndExcludeRestricted() = runBlocking {
        seedBase()
        val pair = postWrongPairOnWechat()
        // 另一笔被退款关联的现金支出不应出现在可纠正选项里。
        val refundedExpense = postAutoExpense(wechatId, 2_000L, now - 10 * 60_000L, "带退款的消费")
        db.transactionDao().insert(
            TransactionEntity(
                type = TxType.REFUND_CASH.name, amountCents = 2_000L, occurredAt = now,
                status = "POSTED", refundOfTxId = refundedExpense, note = "全额退款"
            )
        )
        val options = repo.findCorrectionPairOptions(now)
        assertEquals(listOf(pair.incomeId), options.incomes.map { it.txId })
        assertEquals(listOf(pair.expenseId), options.expenses.map { it.txId })
        assertEquals("微信零钱", options.incomes.single().accountName) // 该误记对的两笔都在微信零钱
        assertEquals("自动记账", options.incomes.single().sourceLabel)
        assertEquals("财付通快捷", options.expenses.single().title)

        // 手动选择建议：与候选一致的 银行卡 → 微信零钱。
        val suggestion = repo.suggestTransferCorrectionAccounts(pair.incomeId, pair.expenseId, now)
        assertEquals(bankId, suggestion.suggestedFromAccountId)
        assertEquals(wechatId, suggestion.suggestedToAccountId)
        assertEquals(amount, suggestion.amountCents)
        assertEquals(pair.incomeAt, suggestion.occurredAt)

        // 手动选了不匹配的两笔（时间/金额不一致）→ 校验给出原因。
        val anotherIncome = postAutoIncome(wechatId, 9_000L, now - 30 * 60_000L)
        val mismatch = expectIllegal { repo.suggestTransferCorrectionAccounts(anotherIncome, pair.expenseId, now) }
        assertTrue(mismatch.contains("金额不一致"))
        val farExpense = postAutoExpense(wechatId, 9_000L, now - 30 * 3_600_000L, "很早的支出")
        val farMsg = expectIllegal { repo.suggestTransferCorrectionAccounts(anotherIncome, farExpense, now) }
        assertTrue(farMsg.contains("24 小时"))
    }

    @Test
    fun accountSuggestionPromptsAddWhenOnlyOneCashAccountExists() = runBlocking {
        // 只用 quickStart 建一个“我的现金”账户；误记对都在这个账户上 → 缺少转入账户。
        // quickStart/addAccount 内部用真实时钟写快照与周期，因此这里把测试时间放在真实时间之后 10 分钟，
        // 保证两笔误记发生在快照/周期开始之后（避免“记录早于初始快照”导致余额口径失真）。
        val base = System.currentTimeMillis()
        val tNow = base + 10 * 60_000L
        repo.quickStart(cashCents = 100_000L, days = 8)
        repo.confirmNoCredit(tNow)
        repo.refresh(tNow)
        val onlyId = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val incomeId = postAutoIncome(onlyId, amount, tNow - 4 * 60_000L)
        val expenseId = postAutoExpense(onlyId, amount, tNow - 3 * 60_000L, "财付通快捷")
        repo.refresh(tNow)
        val cand = repo.findTransferCorrectionCandidates(tNow).single()
        assertEquals(onlyId, cand.suggestedFromAccountId)
        assertNull(cand.suggestedToAccountId)
        assertTrue(cand.suggestionReason.contains("还需要新增"))
        // 同账户 from==to 会被拒绝。
        val msg = expectIllegal { repo.correctCashPairToTransfer(incomeId, expenseId, onlyId, onlyId, now = tNow) }
        assertTrue(msg.contains("不能相同"))
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.TRANSFER.name })

        // 内联新增「微信零钱」（EXTERNAL 初始 0，总现金不变）后即可纠正。
        val newId = repo.addAccount(
            MonertiaRepository.CASH_WECHAT, ManageAccountType.WECHAT, 0L, AddAccountSource.EXTERNAL
        )
        repo.refresh(tNow)
        val b = repo.dashboard.value.budget!!
        assertEquals(100_000L, b.cashCents) // 新增 0 元账户不改变总现金
        val transferId = repo.correctCashPairToTransfer(incomeId, expenseId, onlyId, newId, now = tNow)
        assertTrue(transferId > 0)
        val after = repo.dashboard.value.budget!!
        assertEquals(100_000L, after.cashCents)
        assertEquals(0L, after.spentCents)
        assertEquals(86_640L, repo.dashboard.value.accountViews.first { it.id == onlyId }.balanceCents) // 1000 - 133.60
        assertEquals(13_360L, repo.dashboard.value.accountViews.first { it.id == newId }.balanceCents) // 0 + 133.60
    }
}
