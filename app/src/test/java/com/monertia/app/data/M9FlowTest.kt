package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.backup.BackupManager
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.core.budget.*
import com.monertia.core.model.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M9FlowTest {
    @Test fun repeatedConfirmationAndCorruptRule() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context,MonertiaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MonertiaRepository(db)
            repo.quickStart(100000,10)
            val cash = repo.dashboard.value.defaultAccountId!!
            repo.createRule(Recurrence("monthly","合成收入",true,LocalDate.now(),Frequency.MONTHLY,8000))
            val item = repo.dashboard.value.calendar!!.rows.first()
            val outcomes = (1..4).map {
                async { runCatching { repo.settleItem(item,1000,cash) } }
            }.awaitAll()
            assertEquals(1,outcomes.count { it.isSuccess })
            assertTrue(outcomes.filter { it.isFailure }.all { it.exceptionOrNull() is IllegalArgumentException })
            assertEquals(101000L,repo.dashboard.value.budget!!.cashCents)
            assertEquals(7000L,repo.dashboard.value.calendar!!.rows.first().remaining)
            repo.setMeta("calendar.v1.monthly","{")
            repo.refresh()
            assertTrue(repo.dashboard.value.calendar!!.damaged)
            assertNull(repo.dashboard.value.budget)
            assertTrue(repo.checkLedgerHealth().findings.any { it.code == "CALENDAR_LINK" })
            assertEquals(1,db.transactionDao().getAll().size)
        } finally { db.close() }
    }

    @Test fun importedCashAnchorAndCreditOverlap() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context,MonertiaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MonertiaRepository(db)
            repo.quickStart(100000,10)
            repo.confirmNoCredit()
            val cash = repo.dashboard.value.defaultAccountId!!
            val today = LocalDate.now()
            repo.createRule(Recurrence("fee","保险",false,today,Frequency.YEARLY,6000))
            val csv = "日期,时间,类型,金额,分类,商户,支付方式,备注,来源\n" +
                "${today.minusDays(1)},12:00:00,支出,60.00,保险,合成保险,零钱,测试,自动\n"
            val parsed = com.monertia.core.importing.StatementParser.parse(csv.toByteArray(),"own.csv")
            val now = System.currentTimeMillis()+5000
            val cfg = ImportConfig("own.csv","m9-test",cash,anchorBalances=mapOf(cash to 94000L),anchorAt=now-1)
            val indices = repo.previewStatementImport(parsed,cfg,now=now).rows.map { it.index }.toSet()
            assertEquals(1,repo.applyStatementImport(parsed,cfg,indices,now=now).imported)
            val cal = repo.dashboard.value.calendar!!
            val tx = cal.transactions.single { it.source == TxSource.IMPORT }
            repo.settleItem(cal.rows.first(),6000,existingId=tx.id,now=now)
            val state = repo.dashboard.value
            assertEquals(94000L,state.budget!!.cashCents)
            assertEquals(0L,state.budget!!.reserveCents)
            val day = today.toEpochDay()
            val bill = CreditBillState(CreditBill(1,2,dueDate=day,billAmountCents=5000),
                5000,2000,3000,false,true,listOf(7L),emptyList(),emptyList(),0,0)
            val period = CreditPeriodState(CreditInstallmentPeriod(7,1,2,1,day,3000),
                "分期",3000,0,3000,false,true,true,0)
            val synthetic = state.copy(credit=state.credit!!.copy(bills=listOf(bill),periods=listOf(period)))
            assertEquals(91000L,state.calendar!!.path(synthetic,repo.zone).last().balance)
        } finally { db.close() }
    }

    @Test fun reserveMatchReverseReopenRestore() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "m9-" + System.nanoTime() + ".db"
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        fun open() = Room.databaseBuilder(context,MonertiaDatabase::class.java,name).allowMainThreadQueries().build()
        var db = open()
        var repo = MonertiaRepository(db,zone)
        fun state() = repo.dashboard.value
        fun calendar() = state().calendar!!
        fun item(id: String) = calendar().rows.first { it.rule.id == id }
        try {
            repo.quickStart(100000,10)
            repo.confirmNoCredit()
            val cash = state().accounts.first { it.kind == AccountKind.CASH }.id
            repo.createRule(Recurrence("rent","房租",false,today,Frequency.MONTHLY,120000))
            repo.createRule(Recurrence("salary","工资",true,today.plusDays(2),Frequency.MONTHLY,300000))
            assertEquals(100000L,state().budget!!.cashCents)
            assertEquals(120000L,state().budget!!.reserveCents)
            val first = item("rent")
            val tx = repo.settleItem(first,40000,cash)
            assertTrue(runCatching { repo.settleItem(first,40000,cash) }.isFailure)
            assertEquals(60000L,state().budget!!.cashCents)
            assertEquals(80000L,state().budget!!.reserveCents)
            assertEquals(0L,state().budget!!.m6TodaySpentCents)
            assertEquals(-20000L,calendar().path(state(),zone).first().balance)
            val cycle = state().cycle
            assertTrue(runCatching {
                repo.startNewCycle(NewCycleOptions(days=10,carryFixed=true,emergencyTopUpCents=1,
                    closeReason="ROLLED_OVER",now=System.currentTimeMillis()))
            }.exceptionOrNull() is IllegalArgumentException)
            repo.refresh()
            assertEquals(cycle,state().cycle)
            assertEquals(80000L,state().budget!!.reserveCents)
            val snap = BackupManager.createLocalSnapshot(context,db,"manual")
            repo.reverseTransaction(tx,"测试撤销")
            assertEquals(120000L,item("rent").remaining)
            assertTrue(tx in calendar().stale)
            repo.unlinkPayment(item("rent"),tx)
            assertEquals(100000L,state().budget!!.cashCents)
            BackupManager.restoreFromLocalSnapshot(context,db,context.getDatabasePath(name),snap)
            db = open()
            repo = MonertiaRepository(db,zone)
            repo.refresh()
            assertEquals(80000L,item("rent").remaining)
            assertEquals(60000L,state().budget!!.cashCents)
            val deposit = repo.addManualIncome(100000,cash)
            repo.settleItem(item("salary"),100000,existingId=deposit)
            assertEquals(160000L,state().budget!!.cashCents)
            assertEquals(200000L,item("salary").remaining)
            assertTrue(runCatching { repo.settleItem(item("salary"),100000,existingId=deposit) }.isFailure)
            repo.unlinkPayment(item("salary"),deposit)
            assertEquals(160000L,state().budget!!.cashCents)
            repo.startNewCycle(NewCycleOptions(days=8,carryFixed=true,emergencyTopUpCents=0,closeReason="ROLLED_OVER",now=System.currentTimeMillis()))
            assertEquals(80000L,state().budget!!.reserveCents)
            repo.settleItem(item("rent"),80000,cash)
            assertEquals(0L,state().budget!!.reserveCents)
            assertEquals(80000L,state().budget!!.cashCents)
            repo.adjustItem(item("salary"),due=today.plusDays(8),amount=310000,onward=true)
            repo.adjustItem(item("salary"),skip=true)
            assertTrue(item("salary").skip)
            repo.adjustItem(item("salary"),skip=false)
            repo.togglePause(item("salary").rule)
            assertEquals(1,calendar().rows.count { it.rule.id=="salary" })
            repo.togglePause(item("salary").rule)
            db.close()
            db = open()
            repo = MonertiaRepository(db,zone)
            repo.refresh()
            assertEquals(today.plusDays(8),item("salary").date)
            assertEquals(310000L,calendar().rows.last { it.rule.id=="salary" }.amount)
            assertEquals(0L,item("rent").remaining)
            assertTrue(repo.checkLedgerHealth().healthy)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
