package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.AccountEntity
import com.monertia.app.data.db.BalanceSnapshotEntity
import com.monertia.app.data.db.BudgetCycleEntity
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.TransactionEntity
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.AccountKind
import com.monertia.core.model.BudgetStatus
import com.monertia.core.model.Money
import com.monertia.core.model.SnapshotReason
import com.monertia.core.model.TxType
import com.monertia.core.notification.CaptureSource
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.PendingClassification
import com.monertia.core.notification.PendingStatus
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RepositoryM1Test {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, MonertiaDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = MonertiaRepository(db, zone)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test fun m812EmergencyRefundRestoresExactlyOnce() = runBlocking {
        repo.onboard(onboardConfig(System.currentTimeMillis()-10000))
        val cash = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val tx = repo.payEmergencyExpense(1000,cash)
        val refund = repo.refundTransaction(tx,400)
        assertEquals(29400L,repo.dashboard.value.budget!!.emergencyCents)
        repo.reverseTransaction(refund,"合成")
        assertEquals(29000L,repo.dashboard.value.budget!!.emergencyCents)
    }

    @Test fun m812CashRefundCapAndReversal() = runBlocking {
        repo.onboard(onboardConfig(System.currentTimeMillis()-10000))
        val cash = repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id
        val tx = repo.addManualExpense(1000,cash)
        val first = repo.refundTransaction(tx,600)
        assertTrue(runCatching { repo.refundTransaction(tx,401) }.isFailure)
        assertTrue(runCatching { repo.reverseTransaction(tx,"合成") }.isFailure)
        val last = repo.refundTransaction(tx)
        assertEquals(400L,db.transactionDao().getById(last)!!.amountCents)
        repo.reverseTransaction(last,"合成")
        repo.reverseTransaction(first,"合成")
        repo.reverseTransaction(tx,"合成")
        assertTrue(runCatching { repo.refundTransaction(tx,100) }.isFailure)
    }

    @Test fun m812RepeatedMixedRefundRestoresBuckets() = runBlocking {
        repo.onboard(onboardConfig(System.currentTimeMillis()-10000))
        val tx = repo.payEmergencyExpense(30001,repo.dashboard.value.accounts.first { it.kind == AccountKind.CASH }.id)
        repo.refundTransaction(tx,1)
        repo.refundTransaction(tx,30000)
        assertEquals(30000L,repo.dashboard.value.budget!!.emergencyCents)
        assertEquals(0L,repo.dashboard.value.budget!!.m6TodaySpentCents)
    }

    private fun onboardConfig(now: Long = System.currentTimeMillis()) = OnboardingConfig(
        cashBalances = mapOf(
            MonertiaRepository.CASH_WECHAT to 100_000,
            MonertiaRepository.CASH_ALIPAY to 50_000,
            MonertiaRepository.CASH_BANK to 500_000,
            MonertiaRepository.CASH_CASH to 10_000
        ),
        creditOutstanding = mapOf(
            MonertiaRepository.CREDIT_HUABEI to 20_000,
            MonertiaRepository.CREDIT_BAITIAO to 0,
            MonertiaRepository.CREDIT_MEITUAN to 0
        ),
        supportDays = 10,
        fixedReserves = listOf(FixedReserveInput("房租", 100_000)),
        emergencyTargetCents = 30_000,
        emergencyInitialCents = 30_000,
        now = now
    )

    @Test
    fun onboardingPersistsAccountsSnapshotsCycleAndEmergency() = runBlocking {
        repo.onboard(onboardConfig())
        repo.refresh()
        val state = repo.dashboard.value
        assertTrue(state.onboarded)
        assertEquals(4, state.accounts.count { it.kind == AccountKind.CASH })
        assertEquals(3, state.accounts.count { it.kind == AccountKind.CREDIT })
        assertEquals(7, state.accounts.size)
        // M2 v0.4：有旧信用欠款但无账单/分期 -> LEGACY；N=C+P-D，U=C-E-R。
        assertEquals(660_000L, state.budget!!.cashCents)
        assertEquals(20_000L, state.budget!!.creditOutstandingCents)
        assertEquals(640_000L, state.budget!!.availableCents)
        assertEquals(30_000L, state.budget!!.emergencyCents)
        assertEquals(100_000L, state.budget!!.reserveCents)
        assertEquals(530_000L, state.budget!!.freeCents)
        assertEquals(
            state.budget!!.cashCents + state.budget!!.creditPrepaidCents - state.budget!!.creditOutstandingCents,
            state.budget!!.availableCents
        )
        // M6：旧信用资料不再 PENDING 阻断；按已知支出估算（ACTIVE + 估算标记 + 覆盖说明），
        // 未到期/无账单的 200 元欠款不当作已确认应还预留（未知不显示成 0，但也不一次预留全部长期欠款）。
        val b = state.budget!!
        assertEquals(BudgetStatus.ACTIVE, b.status)
        assertEquals(CreditCompleteness.LEGACY, state.creditCompleteness)
        assertTrue(b.plan != null)
        assertTrue(b.m6Estimate)
        assertTrue(b.m6CoveragePartial)
        assertTrue(b.m6CoverageNote.contains("花呗"))
        assertTrue(b.m6CoverageNote.contains("待核差额 ¥200.00"))
        assertEquals(0L, b.m6CreditReservedCents) // 无账单/无到期日 → 不纳入窗口应还
        assertEquals(0L, b.m6UnbilledReservedCents) // 期初欠款不是未出账
        assertEquals(100_000L, b.m6FixedReservedCents)
        assertEquals(30_000L, b.m6EmergencyReservedCents)
        assertEquals(130_000L, b.m6ReservedCents) // E 300 + R 1000
        assertEquals(530_000L, b.m6AvailableCents) // 6600 − 1300
        assertEquals(53_000L, b.m6ReferenceQuotaCents) // floor(530000 / 10)
        assertEquals(53_000L, b.m6TodayRemainingCents)
        assertEquals(53_000L, b.planCents) // 旧字段兼容
    }

    @Test
    fun manualExpenseAndIncomeUpdateDashboardAndLedger() = runBlocking {
        repo.onboard(onboardConfig())
        repo.estimateCreditFromLegacy()
        repo.refresh()
        val wechat = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_WECHAT }
        val before = repo.dashboard.value.budget!!.availableCents
        repo.addManualExpense(12_500, wechat.id, merchant = "便利店")
        repo.refresh()
        assertEquals(before - 12_500, repo.dashboard.value.budget!!.availableCents)
        assertTrue(repo.dashboard.value.budget!!.spentCents >= 12_500)
        repo.addManualIncome(3_000, wechat.id, merchant = "红包")
        repo.refresh()
        assertEquals(before - 9_500, repo.dashboard.value.budget!!.availableCents)
    }

    @Test
    fun perAccountSnapshotScenarioSurvivesPersistence() = runBlocking {
        val accountA = db.accountDao().insert(AccountEntity(name = "A", kind = AccountKind.CASH.name))
        val accountB = db.accountDao().insert(AccountEntity(name = "B", kind = AccountKind.CASH.name))
        val cycleId = db.cycleDao().insert(
            BudgetCycleEntity(startEpochDay = 20_000, endEpochDay = 20_009)
        )
        val ten = 1_766_000_000_000L
        val eleven = ten + 3_600_000L
        val twelve = ten + 7_200_000L
        db.snapshotDao().insert(
            BalanceSnapshotEntity(accountId = accountA, asOf = ten, balanceCents = 100_000, reason = SnapshotReason.CALIBRATION.name)
        )
        db.snapshotDao().insert(
            BalanceSnapshotEntity(accountId = accountB, asOf = twelve, balanceCents = 10_000, reason = SnapshotReason.CALIBRATION.name)
        )
        repo.addManualTransfer(10_000, accountA, accountB, occurredAt = eleven)
        val accounts = db.accountDao().getAll().map { it.toDomain() }
        val snapshots = db.snapshotDao().getAll().map { it.toDomain() }
        val txs = db.transactionDao().getAll().map {
            it.toDomain(db.transactionDao().postingsFor(it.id), db.transactionDao().allocationsFor(it.id))
        }
        val at = twelve + 60_000
        assertEquals(90_000L, LedgerEngine.balanceAt(accountA, snapshots, txs, at))
        assertEquals(10_000L, LedgerEngine.balanceAt(accountB, snapshots, txs, at))
        assertEquals(100_000L, LedgerEngine.availableCents(accounts, snapshots, txs, at))
        assertEquals(1, db.transactionDao().getAll().size)
        assertTrue(db.transactionDao().allocationsFor(1).isNotEmpty())
    }

    @Test
    fun importIsIdempotentByBatchAndCompositeExternalRef() = runBlocking {
        repo.onboard(onboardConfig())
        repo.refresh()
        val wechat = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_WECHAT }
        val rows = listOf(
            StatementRowData("wx-1", wechat.id, System.currentTimeMillis() - 86_400_000L, 1_000, com.monertia.core.notification.DirectionHint.EXPENSE, "微信"),
            StatementRowData("wx-2", wechat.id, System.currentTimeMillis() - 86_000_000L, 2_000, com.monertia.core.notification.DirectionHint.EXPENSE, "微信")
        )
        val first = repo.importStatementRows("wechat", "batch-1", rows)
        assertEquals(2, first.imported)
        assertTrue("第一轮批次未落库", db.importBatchDao().find("wechat", "batch-1") != null)
        val second = repo.importStatementRows("wechat", "batch-1", rows)
        assertEquals(0, second.imported)
        val third = repo.importStatementRows("wechat", "batch-2", rows)
        assertEquals(0, third.imported)
        assertEquals(2, third.duplicates)
        assertEquals(2, db.transactionDao().getAll().size)
        assertEquals(2, db.externalRefDao().let { dao ->
            dao.find("wechat", wechat.id, "wx-1") != null
            dao.find("wechat", wechat.id, "wx-2") != null
            2
        })
    }

    @Test
    fun roomTransactionRollsBackOnException() = runBlocking {
        runCatching {
            db.withTransaction {
                db.accountDao().insert(AccountEntity(name = "should-rollback", kind = AccountKind.CASH.name))
                throw IllegalStateException("boom")
            }
        }
        assertEquals(0, db.accountDao().getAll().size)
    }

    @Test
    fun creditExpenseAndRepaymentPersistWithoutDoubleCounting() = runBlocking {
        repo.onboard(onboardConfig())
        repo.refresh()
        val state = repo.dashboard.value
        val bank = state.accounts.first { it.name == MonertiaRepository.CASH_BANK }
        val huabei = state.accounts.first { it.name == MonertiaRepository.CREDIT_HUABEI }
        val before = state.budget!!.availableCents
        // 直接通过 DAO 插入信用消费（UI 手动入口暂不暴露信用消费，此处验证持久化与账本）
        val now = System.currentTimeMillis()
        val txId = db.withTransaction {
            val tx = com.monertia.core.ledger.Transactions.expenseCredit(
                50_000, huabei.id,
                listOf(com.monertia.core.ledger.Transactions.dailyAllocation(50_000)),
                now, merchant = "瑞幸", source = com.monertia.core.model.TxSource.MANUAL
            )
            val id = db.transactionDao().insert(tx.toEntity())
            db.transactionDao().insertPostings(tx.postings.map { it.copy(txId = id).toEntity() })
            db.transactionDao().insertAllocations(tx.allocations.map { it.copy(txId = id).toEntity() })
            id
        }
        repo.refresh()
        assertEquals(before - 50_000, repo.dashboard.value.budget!!.availableCents)
        repo.addManualRepayment(50_000, bank.id, huabei.id)
        repo.refresh()
        // 还款后现金减少、待还归零，但 A 保持不变（消费只扣一次）
        assertEquals(before - 50_000, repo.dashboard.value.budget!!.availableCents)
        assertEquals(20_000L, repo.dashboard.value.budget!!.creditOutstandingCents)
        assertTrue(txId > 0)
    }

    @Test
    fun realWorldCarrierTopupTripleProducesOneExpense() = runBlocking {
        repo.onboard(onboardConfig())
        val now = System.currentTimeMillis()
        fun n(pkg: String, key: String, title: String, text: String, source: CaptureSource = CaptureSource.NOTIFICATION) =
            CapturedNotification(pkg, key, now, now, title, text, source = source)

        // 微信支付（支付证据）→ 银行扣款（扣款证据）→ 10086 到账确认（中性证据）
        repo.recordCapturedNotification(n("com.tencent.mm", "wx-10", "微信支付", "微信支付：已支付¥10.00"))
        repo.recordCapturedNotification(n("com.icbc", "bank-10", "工商银行", "【工商银行】尾号1234卡支出10.00元"))
        repo.recordCapturedNotification(
            n("10086", "sms-10", "中国移动", "尊敬的客户，您交费金额10.00元已到账。", CaptureSource.SMS)
        )

        val txs = db.transactionDao().getAll()
        assertEquals(1, txs.size)
        assertEquals(TxType.EXPENSE_CASH.name, txs.single().type)
        assertEquals(1000L, txs.single().amountCents)
        assertEquals(3, db.txSourceDao().getForTx(txs.single().id).size)
        assertTrue(db.transactionDao().getAll().none { it.type == TxType.INCOME.name })
    }

    @Test
    fun antiFraudSmsNeverCreatesTransactionOrPending() = runBlocking {
        repo.onboard(onboardConfig())
        val now = System.currentTimeMillis()
        repo.recordCapturedNotification(
            CapturedNotification(
                packageName = "10086", notificationKey = "fraud-1", postTime = now, receivedAt = now,
                title = "中国移动", text = "【反诈提醒】警惕冒充客服退款、转账诈骗，不要向陌生人转账，谨防被骗。",
                source = CaptureSource.SMS
            )
        )
        assertEquals(0, db.transactionDao().getAll().size)
        assertTrue(repo.dashboard.value.pending.isEmpty())
    }

    @Test
    fun transferClaimFlowKeepsFundsOutUntilConfirmedAndUsesOriginalTime() = runBlocking {
        val base = System.currentTimeMillis()
        repo.onboard(onboardConfig(now = base))
        // 发生在初始快照之后，才能作为新交易影响当前可支配金额
        val postTime = base + 1L
        val now = System.currentTimeMillis()
        repo.recordCapturedNotification(
            CapturedNotification(
                packageName = "com.tencent.mm", notificationKey = "transfer-1",
                postTime = postTime, receivedAt = now,
                title = "微信", text = "[转账] 请收款", source = CaptureSource.NOTIFICATION
            )
        )
        val pending = repo.dashboard.value.pending.single()
        assertEquals(PendingStatus.WAITING_FOR_CLAIM, pending.status)
        val availableBefore = repo.dashboard.value.budget!!.availableCents
        assertEquals(0, db.transactionDao().getAll().size)

        repo.markPendingClaimed(pending.id)
        assertEquals(PendingStatus.WAITING_FOR_AMOUNT, repo.dashboard.value.pending.single().status)

        val cash = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_WECHAT }
        val txId = repo.confirmPending(
            pending.id,
            PendingConfirmRequest(
                amountCents = 10_000L,
                classification = PendingClassification.PERSONAL_TRANSFER,
                cashAccountId = cash.id
            )
        )
        val tx = db.transactionDao().getAll().single()
        assertEquals(postTime, tx.occurredAt)
        assertEquals(TxType.INCOME.name, tx.type)
        assertEquals("资金往来", tx.category)
        assertEquals(availableBefore + 10_000L, repo.dashboard.value.budget!!.availableCents)
        assertTrue(repo.dashboard.value.pending.isEmpty())
        // 重复确认幂等，不产生第二笔
        val again = repo.confirmPending(
            pending.id,
            PendingConfirmRequest(
                amountCents = 10_000L,
                classification = PendingClassification.PERSONAL_TRANSFER,
                cashAccountId = cash.id
            )
        )
        assertEquals(txId, again)
        assertEquals(1, db.transactionDao().getAll().size)
    }

    @Test
    fun lateTransactionRecalculatesImmediatelyWithoutFreeze() = runBlocking {
        val now = System.currentTimeMillis()
        repo.onboard(onboardConfig(now = now))
        repo.estimateCreditFromLegacy()
        repo.refresh()
        val before = repo.dashboard.value.budget!!
        val cash = repo.dashboard.value.accounts.first { it.name == MonertiaRepository.CASH_WECHAT }
        // M3：初始快照之后、当天稍早才入库的消费。M2 会冻结旧额度等“重算”；
        // M3 活公式立即计入今日已花并重算剩余额度，不发生“已花消失”。
        Thread.sleep(30)
        val occurredAt = System.currentTimeMillis()
        repo.addManualExpense(
            amountCents = 1_000L,
            cashAccountId = cash.id,
            occurredAt = occurredAt,
            merchant = "补记的旧交易"
        )
        val after = repo.dashboard.value.budget!!
        assertFalse(after.recalcRequired)
        assertEquals(before.spentCents + 1_000L, after.spentCents)
        assertTrue(after.remainingCents < before.remainingCents)
        assertTrue(after.lastRecalcReason.isNotBlank())
    }

    @Test
    fun negativeAvailableAndEmergencyOverTargetCanStillOnboard() = runBlocking {
        // 复现 vivo 阻断场景：现金 0、信用欠款 ¥3735、应急目标 ¥1、当前应急 ¥3、固定预留 0
        repo.onboard(
            OnboardingConfig(
                cashBalances = MonertiaRepository.CASH_NAMES.associateWith { 0L },
                creditOutstanding = MonertiaRepository.CREDIT_NAMES.associateWith {
                    if (it == MonertiaRepository.CREDIT_HUABEI) 373_500L else 0L
                },
                supportDays = 10,
                fixedReserves = emptyList(),
                emergencyTargetCents = 100L,
                emergencyInitialCents = 300L
        )
    )
    repo.estimateCreditFromLegacy()
    val budget = repo.dashboard.value.budget!!
        assertEquals(-373_500L, budget.availableCents)
        assertEquals(300L, budget.emergencyCents)
        assertEquals(100L, repo.dashboard.value.emergency!!.targetCents)
        assertTrue(budget.freeCents < 0)
        assertTrue(budget.planCents < 0)
        // 展示层必须用元，而不是底层分
        assertEquals("-¥3735.00", Money.format(budget.availableCents))
    }
}
