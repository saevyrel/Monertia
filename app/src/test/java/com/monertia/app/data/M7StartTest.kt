package com.monertia.app.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.ui.m5.m6IsSkipBudget
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class M7StartTest {
    @Test fun firstBudgetIsVisibleWithoutPublishingSkipFirst() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(),
            MonertiaDatabase::class.java).allowMainThreadQueries().build()
        try {
            val zone = ZoneId.of("Asia/Shanghai")
            val now = System.currentTimeMillis()
            val repo = MonertiaRepository(db, zone)
            repo.setReferenceBudget(150000L, 30, now)
            val reopened = MonertiaRepository(db, zone)
            reopened.refresh(now + 1000)
            for (r in listOf(repo, reopened)) {
                val state = r.dashboard.value
                assertTrue(state.onboarded)
                assertFalse(m6IsSkipBudget(state))
                assertEquals(1, state.accounts.size)
                assertEquals(5000L, state.budget!!.m6ReferenceQuotaCents)
            }
        } finally {
            db.close()
        }
    }
}
