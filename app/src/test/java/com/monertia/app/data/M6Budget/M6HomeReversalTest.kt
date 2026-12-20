package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.AccountEntity
import com.monertia.app.data.db.AppMetaEntity
import com.monertia.app.data.db.BalanceSnapshotEntity
import com.monertia.app.data.db.BudgetCycleEntity
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.TransactionEntity
import com.monertia.app.ui.m5.M5Format
import com.monertia.app.ui.m5.M6RecordKind
import com.monertia.app.ui.m5.M6RecordTone
import com.monertia.app.ui.m5.m5IsReversal
import com.monertia.app.ui.m5.m5IsReversedByReversal
import com.monertia.app.ui.m5.m5TxAmountText
import com.monertia.app.ui.m5.m5TxTitle
import com.monertia.app.ui.m5.m6TodayRecordGroups
import com.monertia.core.model.AccountKind
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.CreditState
import com.monertia.core.model.SnapshotReason
import com.monertia.core.model.TimeX
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

/**
 * M6.1 撤销还款后的首页配对 / 详情 / 账本 / 重启一致性（Robolectric + Room + 真实 Repository 还款与撤销路径）。
 *
 * 背景：撤销还款保留原还款（POSTED）并追加一笔反向交易（reversalOfTxId=原交易，同为 REPAYMENT），
 * 若列表直接展示会出现两行“还款 −¥100.00”。本测试验证：
 * - 同日原还款 + 反向交易：首页折叠为一行“已撤销还款 ¥0.00”，不出现两行负向；
 * - 跨日（原还款昨天、撤销今天）：首页只显示一行“撤销还款 +¥300.00”（副标题带原还款日期）；
 * - 原还款在最近 30 条之外：今天撤销仍能凭补查的原发生时间正确折叠/正向展示；
 * - 详情：反向交易有 reversalOf 链接，原还款（仍 POSTED）有 reversedBy 链接；
 * - 账本：还款筛选仍含两笔，反向行显示“撤销还款 +¥300.00”与冲销信息，原行带“已撤销”配对信息；
 * - 重启（同一 DB 新建 Repository 实例）后配对结果一致。
 *
 * 全部为合成数据，固定观察日 2026-12-16/17（Asia/Shanghai），所有写操作显式传入 occurredAt/now。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M6HomeReversalTest {

    private lateinit var db: MonertiaDatabase
    private lateinit var repo: MonertiaRepository
    private val zone = ZoneId.of("Asia/Shanghai")
    private val day1 = LocalDate.of(2026, 12, 16).toEpochDay()
    private val day2 = LocalDate.of(2026, 12, 17).toEpochDay()
    private val repayCents = 30_000L

    private fun at(day: Long, hour: Int, minute: Int = 0): Long = TimeX.at(day, hour, minute, zone)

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

    // ---------------------------------------------------------------- seed helpers

    /** 现金账户（期初快照在 day1 0 点前）+ 活跃周期 + onboarding/信用元数据；返回 cashId。 */
    private suspend fun seedBase(cashCents: Long, days: Int = 10): Long {
        val dayStart = TimeX.at(day1, 0, 0, zone)
        val cashId = db.accountDao().insert(
            AccountEntity(name = "现金", kind = AccountKind.CASH.name, accountType = "CASH", createdAt = at(day1, 8))
        )
        db.snapshotDao().insert(
            BalanceSnapshotEntity(
                accountId = cashId, asOf = dayStart - 3_600_000L, balanceCents = cashCents,
                reason = SnapshotReason.INITIAL.name, note = "合成期初现金", createdAt = at(day1, 8)
            )
        )
        db.cycleDao().insert(
            BudgetCycleEntity(startEpochDay = day1, endEpochDay = day1 + days - 1, createdAt = dayStart)
        )
        db.appMetaDao().upsert(AppMetaEntity(MonertiaRepository.META_ONBOARDING, "true"))
        db.appMetaDao().upsert(AppMetaEntity(MonertiaRepository.META_CREDIT_COMPLETENESS, CreditState.CONFIRMED_NONE.name))
        db.appMetaDao().upsert(AppMetaEntity(MonertiaRepository.META_OVERVIEW_CONFIRMED, "true"))
        db.appMetaDao().upsert(AppMetaEntity(MonertiaRepository.META_DEFAULT_ACCOUNT, cashId.toString()))
        repo.refresh(at(day1, 9))
        return cashId
    }

    /** 现金 + 花呗（一张 day1+2 到期、金额 300 元的账单），确认完整后刷新。返回 cashId to creditId。 */
    private suspend fun seedHuabei(cashCents: Long = 130_000L): Pair<Long, Long> {
        val cashId = seedBase(cashCents)
        val hbId = repo.addCreditProduct("花呗", CreditProductType.HUABEI, debtCents = repayCents, now = at(day1, 9, 10))
        repo.createBill(hbId, dueDate = day1 + 2, amountCents = repayCents, now = at(day1, 9, 11))
        repo.confirmCreditOverview(now = at(day1, 9, 13))
        repo.refresh(at(day1, 9, 14))
        return cashId to hbId
    }

    /** 直接写入 POSTED 现金支出填充行（仅用于把原还款挤出最近 30 条）；不依赖任何业务 UI。 */
    private suspend fun seedFillers(count: Int, atMs: Long) {
        repeat(count) { i ->
            db.transactionDao().insert(
                TransactionEntity(
                    type = TxType.EXPENSE_CASH.name,
                    amountCents = 100L + i,
                    occurredAt = atMs + i,
                    status = TxStatus.POSTED.name,
                    merchant = "填充 $i",
                    note = "filler-$i"
                )
            )
        }
    }

    private suspend fun recordRepay(cashId: Long, hbId: Long, occurredAt: Long): Long =
        repo.recordCreditRepayment(
            creditAccountId = hbId, cashAccountId = cashId, amountCents = repayCents,
            occurredAt = occurredAt, now = occurredAt
        )

    // ---------------------------------------------------------------- tests

    @Test
    fun sameDayReversal_homeFoldsToOneZeroRow_detailAndLedgerPair_restartStable() = runBlocking {
        val (cashId, hbId) = seedHuabei()
        val origAt = at(day1, 11, 0)
        val revAt = at(day1, 11, 5)
        val payId = recordRepay(cashId, hbId, origAt)
        val revId = repo.reverseRepayment(payId, "测试撤销", now = revAt)

        // 账本冲销逻辑保留：原还款 POSTED + 反向交易 POSTED，两笔均为 REPAYMENT。
        val recent = repo.dashboard.value.recentTransactions
        val orig = recent.first { it.id == payId }
        val rev = recent.first { it.id == revId }
        assertEquals(TxStatus.POSTED, orig.status)
        assertEquals(TxStatus.POSTED, rev.status)
        assertEquals(TxType.REPAYMENT, orig.type)
        assertEquals(TxType.REPAYMENT, rev.type)
        // 仓库已传递配对信息（最近 30 条内两笔都在）。
        assertEquals(revId, orig.reversedByTxId)
        assertEquals(revAt, orig.reversedByOccurredAt)
        assertEquals(payId, rev.reversalOfTxId)
        assertEquals(origAt, rev.reversalOfOccurredAt)
        assertEquals(TxType.REPAYMENT, rev.reversalOfType)

        // 首页：先折叠再展示——同日只出现一行“已撤销还款 ¥0.00”，绝不出现两行 −¥300.00。
        val groups = m6TodayRecordGroups(recent, day1)
        val pair = groups.single { it.kind == M6RecordKind.REVERSED_PAIR }
        assertEquals("已撤销还款", pair.title)
        assertEquals("¥0.00", pair.amountText)
        assertEquals(M6RecordTone.NEUTRAL, pair.tone)
        assertEquals("已撤销", pair.tag)
        assertEquals(revId, pair.txId)
        assertEquals(payId, pair.originalId)
        assertEquals("原还款已撤销 · ${M5Format.time(revAt)}", pair.subtitle)
        assertFalse(groups.any { it.kind == M6RecordKind.NORMAL && it.primary.type == TxType.REPAYMENT })
        assertFalse(groups.any { it.kind == M6RecordKind.NORMAL && it.primary.id == payId })
        assertFalse(groups.any { it.amountText.startsWith("−") })

        // 详情：反向交易显示冲销链接；原还款仍 POSTED 但有 reversedBy，供 UI 标“已撤销（由撤销还款冲销）”。
        val revDetail = repo.txDetail(revId)!!
        assertEquals(payId, revDetail.tx.reversalOfTxId)
        assertEquals(TxReversalLink(payId, origAt, TxType.REPAYMENT), revDetail.reversalOf)
        assertNull(revDetail.reversedBy)
        val payDetail = repo.txDetail(payId)!!
        assertEquals(TxStatus.POSTED, payDetail.tx.status)
        assertNull(payDetail.reversalOf)
        assertEquals(TxReversalLink(revId, revAt, TxType.REPAYMENT), payDetail.reversedBy)

        // 账本：还款筛选仍含两笔；反向行是正向“撤销还款”，原行带“已撤销”配对信息（由原行 UI/helper 展示）。
        val page = repo.ledgerPage(LedgerFilter(type = TxType.REPAYMENT), limit = 40)
        val lOrig = page.items.single { it.id == payId }
        val lRev = page.items.single { it.id == revId }
        assertEquals(revId, lOrig.reversedByTxId)
        assertEquals(payId, lRev.reversalOfTxId)
        assertEquals(origAt, lRev.reversalOfOccurredAt)
        assertEquals("撤销还款", m5TxTitle(lRev))
        assertEquals("+¥300.00", m5TxAmountText(lRev))
        assertTrue(m5IsReversal(lRev))
        assertEquals("还款", m5TxTitle(lOrig))
        assertTrue(m5IsReversedByReversal(lOrig))
        assertEquals("+¥300.00", m5TxAmountText(lRev))

        // 重启（同一 DB 新建 Repository 实例）后一致。
        val repo2 = MonertiaRepository(db, zone)
        repo2.refresh(at(day1, 11, 6))
        val recent2 = repo2.dashboard.value.recentTransactions
        val orig2 = recent2.first { it.id == payId }
        val rev2 = recent2.first { it.id == revId }
        assertEquals(revId, orig2.reversedByTxId)
        assertEquals(payId, rev2.reversalOfTxId)
        assertEquals(origAt, rev2.reversalOfOccurredAt)
        val groups2 = m6TodayRecordGroups(recent2, day1)
        assertEquals(1, groups2.count { it.kind == M6RecordKind.REVERSED_PAIR })
        assertEquals("¥0.00", groups2.single { it.kind == M6RecordKind.REVERSED_PAIR }.amountText)
        assertFalse(groups2.any { it.amountText.startsWith("−") })
        val revDetail2 = repo2.txDetail(revId)!!
        assertEquals(TxReversalLink(payId, origAt, TxType.REPAYMENT), revDetail2.reversalOf)
        assertEquals(TxReversalLink(revId, revAt, TxType.REPAYMENT), repo2.txDetail(payId)!!.reversedBy)
    }

    @Test
    fun crossDayReversal_todayShowsOnePositiveRow_notTwoNegatives() = runBlocking {
        val (cashId, hbId) = seedHuabei()
        val origAt = at(day1, 22, 0)
        val revAt = at(day2, 9, 30)
        val payId = recordRepay(cashId, hbId, origAt)
        val revId = repo.reverseRepayment(payId, "跨日撤销", now = revAt)
        repo.refresh(at(day2, 9, 31))

        val recent = repo.dashboard.value.recentTransactions
        val orig = recent.first { it.id == payId }
        val rev = recent.first { it.id == revId }
        assertEquals(revId, orig.reversedByTxId)
        assertEquals(payId, rev.reversalOfTxId)
        assertEquals(origAt, rev.reversalOfOccurredAt)

        // 今天（day2）只有反向交易：一行“撤销还款 +¥300.00”，副标题带原还款日期。
        val todayGroups = m6TodayRecordGroups(recent, day2)
        assertEquals(1, todayGroups.size)
        val g = todayGroups.single()
        assertEquals(M6RecordKind.REVERSAL_CROSS_DAY, g.kind)
        assertEquals("撤销还款", g.title)
        assertEquals("+¥300.00", g.amountText)
        assertEquals(M6RecordTone.POSITIVE, g.tone)
        assertEquals("反向冲销", g.tag)
        assertEquals(revId, g.txId)
        assertEquals(origAt, g.originalOccurredAt)
        assertEquals(
            "原还款 ${M5Format.shortDate(day1)} 已撤销 · ${M5Format.time(revAt)}",
            g.subtitle
        )
        assertTrue(todayGroups.none { it.amountText.startsWith("−") })
        assertTrue(todayGroups.none { it.primary.type == TxType.REPAYMENT && it.kind == M6RecordKind.NORMAL })

        // 若回看 day1（原还款当天）：两笔都不在新一天，且原还款已有 reversedBy → 最多一行中性“已撤销还款 ¥0.00”，不出现两笔负向。
        val day1Groups = m6TodayRecordGroups(recent, day1)
        assertEquals(1, day1Groups.size)
        assertEquals(M6RecordKind.REVOKED_ONLY, day1Groups.single().kind)
        assertEquals("¥0.00", day1Groups.single().amountText)
        assertTrue(day1Groups.none { it.amountText.startsWith("−") })

        // 详情双向链接。
        assertEquals(TxReversalLink(payId, origAt, TxType.REPAYMENT), repo.txDetail(revId)!!.reversalOf)
        assertEquals(TxReversalLink(revId, revAt, TxType.REPAYMENT), repo.txDetail(payId)!!.reversedBy)
    }

    @Test
    fun originalOutsideTop30_sameDayReversal_stillFoldsAndPairsAfterRestart() = runBlocking {
        val (cashId, hbId) = seedHuabei()
        val origAt = at(day1, 11, 0)
        val revAt = at(day1, 13, 0)
        val payId = recordRepay(cashId, hbId, origAt)
        // 35 笔发生在原还款之后、撤销之前 → 原还款被挤出最近 30 条；反向交易仍应在列。
        seedFillers(35, at(day1, 12, 0))
        val revId = repo.reverseRepayment(payId, "超 30 条撤销", now = revAt)

        val recent = repo.dashboard.value.recentTransactions
        assertEquals(30, recent.size)
        assertTrue("原还款应被挤出最近 30 条", recent.none { it.id == payId })
        val rev = recent.first { it.id == revId }
        assertEquals(payId, rev.reversalOfTxId)
        assertEquals(origAt, rev.reversalOfOccurredAt) // 仓库补查原交易时间（即使不在 30 条内）
        assertEquals(TxType.REPAYMENT, rev.reversalOfType)

        // 今天（day1）仍正确折叠为一行“已撤销还款 ¥0.00”，不是孤立的正向行，也不是两笔负向。
        val groups = m6TodayRecordGroups(recent, day1)
        assertEquals(30, groups.size)
        val pair = groups.first()
        assertEquals(M6RecordKind.REVERSED_PAIR, pair.kind)
        assertEquals("已撤销还款", pair.title)
        assertEquals("¥0.00", pair.amountText)
        assertEquals(revId, pair.txId)
        assertEquals(payId, pair.originalId)
        assertFalse(groups.any { it.kind == M6RecordKind.NORMAL && it.primary.type == TxType.REPAYMENT })
        assertFalse(groups.any { it.amountText == "−¥300.00" })

        // 详情仍可双向追溯（原还款不在最近 30 条也能查）。
        assertEquals(TxReversalLink(payId, origAt, TxType.REPAYMENT), repo.txDetail(revId)!!.reversalOf)
        val payDetail = repo.txDetail(payId)!!
        assertEquals(TxStatus.POSTED, payDetail.tx.status)
        assertEquals(TxReversalLink(revId, revAt, TxType.REPAYMENT), payDetail.reversedBy)

        // 账本：反向行与（仍在 40 条页内）原行都带配对信息；原行标“已撤销”。
        val page = repo.ledgerPage(limit = 40)
        val lRev = page.items.single { it.id == revId }
        assertEquals(payId, lRev.reversalOfTxId)
        assertEquals(origAt, lRev.reversalOfOccurredAt)
        val lOrig = page.items.firstOrNull { it.id == payId }
        if (lOrig != null) {
            assertEquals(revId, lOrig.reversedByTxId)
            assertTrue(m5IsReversedByReversal(lOrig))
        }

        // 重启：新 Repository 实例 + refresh 后仍一致。
        val repo2 = MonertiaRepository(db, zone)
        repo2.refresh(at(day1, 13, 1))
        val recent2 = repo2.dashboard.value.recentTransactions
        assertTrue(recent2.none { it.id == payId })
        val rev2 = recent2.first { it.id == revId }
        assertEquals(payId, rev2.reversalOfTxId)
        assertEquals(origAt, rev2.reversalOfOccurredAt)
        val groups2 = m6TodayRecordGroups(recent2, day1)
        assertEquals(M6RecordKind.REVERSED_PAIR, groups2.first().kind)
        assertEquals("¥0.00", groups2.first().amountText)
        assertFalse(groups2.any { it.amountText == "−¥300.00" })
    }

    @Test
    fun originalOutsideTop30_crossDayReversal_showsSinglePositiveRow() = runBlocking {
        val (cashId, hbId) = seedHuabei()
        val origAt = at(day1, 11, 0)
        val revAt = at(day2, 9, 30)
        val payId = recordRepay(cashId, hbId, origAt)
        seedFillers(35, at(day1, 12, 0))
        val revId = repo.reverseRepayment(payId, "超 30 条跨日撤销", now = revAt)
        repo.refresh(at(day2, 9, 31))

        val recent = repo.dashboard.value.recentTransactions
        assertTrue("原还款应被挤出最近 30 条", recent.none { it.id == payId })
        val rev = recent.first { it.id == revId }
        assertEquals(payId, rev.reversalOfTxId)
        assertEquals(origAt, rev.reversalOfOccurredAt)

        val groups = m6TodayRecordGroups(recent, day2)
        assertEquals(1, groups.size)
        val g = groups.single()
        assertEquals(M6RecordKind.REVERSAL_CROSS_DAY, g.kind)
        assertEquals("撤销还款", g.title)
        assertEquals("+¥300.00", g.amountText)
        assertEquals(revId, g.txId)
        assertEquals(origAt, g.originalOccurredAt)
        assertTrue(groups.none { it.amountText.startsWith("−") })
        assertEquals(TxReversalLink(payId, origAt, TxType.REPAYMENT), repo.txDetail(revId)!!.reversalOf)
    }
}
