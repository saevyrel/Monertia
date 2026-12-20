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
class M12FlowTest {
    private val cycle = ForwardBudget.Mode.CYCLE
    private val balanced = ForwardBudget.Mode.BALANCED
    private val full = ForwardBudget.Mode.FULL
    private fun testBook(block: suspend (MonertiaRepository) -> Unit) = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context,MonertiaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val repo = MonertiaRepository(db)
            repo.setReferenceBudget(300000,30)
            assertEquals(balanced,repo.dashboard.value.preferences.settings?.mode)
            block(repo)
        } finally { db.close() }
    }

    private suspend fun seed(repo: MonertiaRepository): Long {
        val cash = repo.dashboard.value.defaultAccountId!!
        for (i in 1L..3L) repo.addManualExpense(100,cash,System.currentTimeMillis()-i*86400000,
            merchant="City Bus",category="交通")
        return repo.addManualExpense(500,cash,merchant="City Bus",necessary=true)
    }

    @Test fun optInRejectRestoreAndGuardAgainstStaleEdits() = testBook { repo ->
        val id = seed(repo)
        fun state() = repo.dashboard.value
        fun advice() = state().advice(System.currentTimeMillis(),repo.zone)
        assertFalse(state().habits.enabled)
        val cash = state().budget!!.cashCents
        val remaining = state().budget!!.m6TodayRemainingCents
        repo.changeHabits(state().habits,true)
        val (f,g) = advice().reviews.single()
        assertEquals(id,f.tx.id)
        assertEquals("交通",g.label)
        assertEquals(advice().even,advice().suggested)
        assertTrue(advice().even.first()<=remaining)
        assertEquals(state().budget!!.m6AvailableCents,advice().even.sum())
        repo.changeHabits(state().habits,ignored=setOf("tx"+id))
        assertTrue(advice().reviews.isEmpty())
        assertTrue(runCatching { repo.reviewCategory(f.tx,g.label) }.isFailure)
        repo.changeHabits(state().habits,ignored=emptySet())
        assertTrue(runCatching { repo.reviewCategory(f.tx,"服装") }.isFailure)
        repo.reviewCategory(f.tx,g.label)
        assertTrue(advice().reviews.isEmpty())
        assertTrue(runCatching { repo.reviewCategory(f.tx,g.label) }.isFailure)
        val updated = repo.loadTransaction(id)!!
        assertEquals("交通",updated.category)
        assertEquals(f.tx.postings,updated.postings)
        assertEquals(f.tx.allocations,updated.allocations)
        assertEquals(cash,state().budget!!.cashCents)
        assertEquals(remaining,state().budget!!.m6TodayRemainingCents)
        repo.editTransaction(id,TxEditRequest(category="学习"))
        assertTrue(runCatching { repo.reviewCategory(updated) }.isFailure)
        assertTrue(runCatching { repo.reviewCategory(repo.loadTransaction(id)!!) }.isFailure)
        assertEquals("学习",repo.loadTransaction(id)!!.category)
        assertEquals(cash,state().budget!!.cashCents)
    }

    @Test fun adviceIgnoresUnreceivedIncomeAndHonorsProtection() = testBook { repo ->
        fun state() = repo.dashboard.value
        repo.changeHabits(HabitOptions(),true)
        val config = state().preferences.settings!!
        repo.saveBudgetSettings(config.copy(protection=30000),config)
        val today = LocalDate.now(repo.zone)
        repo.createRule(Recurrence("wage","工资",true,today.plusDays(3),Frequency.MONTHLY,800000))
        repo.createRule(Recurrence("phone","月费",false,today.plusDays(2),Frequency.MONTHLY,10000))
        val before = state().budget!!
        val a = state().advice(System.currentTimeMillis(),repo.zone)
        assertTrue(a.suggested.isNotEmpty())
        assertTrue(a.suggested.sum()<=260000)
        assertEquals(300000L,before.cashCents)
        assertEquals(before,state().budget)
        assertEquals(a.even,a.suggested)
        assertTrue(state().copy(budgetSkipped=true).advice(System.currentTimeMillis(),repo.zone).dates.isEmpty())
        assertTrue(state().copy(budget=before.copy(m6TodayRemainingCents=-10)).advice(System.currentTimeMillis(),repo.zone).dates.isEmpty())
    }

    @Test fun failedUndoMarkerWriteRollsBackRevisionAndCategory() = testBook { repo ->
        val id = seed(repo)
        repo.changeHabits(HabitOptions(),true)
        val before = repo.loadTransaction(id)!!
        val sqlite = repo.db.openHelper.writableDatabase
        sqlite.execSQL("CREATE TRIGGER block_marker BEFORE INSERT ON app_meta WHEN NEW.key='insights.v1.local' BEGIN SELECT RAISE(ABORT,'marker blocked'); END")
        assertTrue(runCatching { repo.reviewCategory(before,"交通") }.isFailure)
        assertEquals(before,repo.loadTransaction(id))
        assertTrue(repo.db.transactionRevisionDao().forTx(id).isEmpty())
        assertTrue(repo.habitOptions().undo.isEmpty())
        sqlite.execSQL("DROP TRIGGER block_marker")
        repo.reviewCategory(before,"交通")
        assertEquals(1,repo.db.transactionRevisionDao().forTx(id).size)
    }

    @Test fun restartSnapshotAndUndoAfterDisabling() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "m12-"+System.nanoTime()+".db"
        fun open() = Room.databaseBuilder(context,MonertiaDatabase::class.java,name).allowMainThreadQueries().build()
        var db = open()
        try {
            var repo = MonertiaRepository(db)
            repo.setReferenceBudget(300000,30)
            val id = seed(repo)
            repo.changeHabits(HabitOptions(),true)
            repo.reviewCategory(repo.loadTransaction(id)!!,"交通")
            val snap = BackupManager.createLocalSnapshot(context,db,"manual")
            db.close()
            db = open()
            repo = MonertiaRepository(db)
            repo.refresh()
            assertTrue(id in repo.dashboard.value.habits.undo)
            repo.changeHabits(repo.dashboard.value.habits,false)
            repo.reviewCategory(repo.loadTransaction(id)!!)
            assertNull(repo.loadTransaction(id)!!.category)
            assertTrue(repo.habitOptions().undo.isEmpty())
            BackupManager.restoreFromLocalSnapshot(context,db,context.getDatabasePath(name),snap)
            db = open()
            repo = MonertiaRepository(db)
            repo.refresh()
            assertTrue(repo.dashboard.value.habits.enabled)
            assertEquals("交通",repo.loadTransaction(id)!!.category)
            repo.reviewCategory(repo.loadTransaction(id)!!)
            assertNull(repo.loadTransaction(id)!!.category)
            repo.setMeta("insights.v1.local","broken")
            repo.refresh()
            assertTrue(repo.dashboard.value.habits.damaged)
            assertFalse(repo.dashboard.value.habits.enabled)
            assertNotNull(repo.dashboard.value.budget)
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
    }
}
