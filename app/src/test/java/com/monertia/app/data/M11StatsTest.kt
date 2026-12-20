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
class M11StatsTest {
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

    @Test fun actualDateAndAmountSurviveAllocationRefundAndUndo() = testBook { repo ->
        fun rows() = repo.dashboard.value.insightFacts(System.currentTimeMillis(),ZoneId.systemDefault())
        val id = repo.addManualExpense(6000,repo.dashboard.value.defaultAccountId!!,necessary=true)
        val before = repo.dashboard.value.budget!!
        assertEquals(200L,before.forward!!.charge.today)
        assertEquals(6000L,rows().single().expense)
        assertTrue(rows().single().necessary)
        assertEquals(before,repo.dashboard.value.budget)
        val refund = repo.refundTransaction(id,1001)
        assertEquals(4999L,rows().sumOf { it.expense })
        assertTrue(rows().all { it.necessary })
        repo.reverseTransaction(refund,"undo")
        assertEquals(6000L,rows().single().expense)
        repo.reverseTransaction(id,"undo")
        assertTrue(rows().isEmpty())
        assertEquals(300000L,repo.dashboard.value.budget!!.cashCents)
    }
}
