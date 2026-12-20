package com.monertia.app.ui.m5

import com.monertia.app.data.*
import com.monertia.app.ui.m5.screens.matchesFilter
import com.monertia.app.ui.m5.screens.retainedImportSelection
import com.monertia.core.importing.StatementChannel
import com.monertia.core.importing.StatementDirection
import com.monertia.core.importing.StatementRow
import org.junit.Assert.*
import org.junit.Test

class M13ImportTest {
    private fun row(n: Int, account: Long = 1) = ImportPreviewRow(n,
        StatementRow(orderId = "demo-$n", amountCents = 1200L, direction = StatementDirection.EXPENSE),
        ImportRowAction.IMPORT, accountId = account, cashAccountId = account)
    private val linked = row(1).copy(candidates = listOf(ImportCandidate(8, false, 100, "咖啡")))
    private val decision = ImportResolution(8)

    @Test fun changingAnotherAccountDoesNotReselectUncheckedRowsOrDropDecisions() {
        val before = listOf(row(0), linked, row(2))
        val after = listOf(row(0), linked, row(2, 2))
        val picked = setOf(1, 2)
        val answers = mapOf(1 to decision)
        assertEquals(picked to answers, retainedImportSelection(before, after, picked, answers))
    }

    @Test fun changedMatchesMustBeReviewedEvenIfTheSameIdIsStillPresent() {
        val before = listOf(row(0), linked)
        val after = listOf(row(0).copy(candidates = linked.candidates), linked.copy(accountId = 2, cashAccountId = 2))
        val (picked, answers) = retainedImportSelection(before, after, setOf(0, 1), mapOf(1 to decision))
        assertTrue(picked.isEmpty())
        assertTrue(answers.isEmpty())
        val clear = retainedImportSelection(before, listOf(row(0), row(1)), setOf(1), mapOf(1 to decision))
        assertTrue(clear.first.isEmpty())
    }

    @Test fun accountSummaryOnlyIncludesNewCashPostingsOnce() {
        val rows = listOf(row(0), linked.copy(cashAccountId = 2), row(2, 3), row(3, 4), row(4),
            row(5, 8).copy(action = ImportRowAction.CREDIT_HISTORY, cashAccountId = null),
            row(6, 9).copy(action = ImportRowAction.CREDIT_HISTORY, cashAccountId = 7))
        val preview = ImportPreview("demo", StatementChannel.WECHAT, "wechat", "微信", rows)
        val chosen = setOf(0, 1, 2, 4, 5, 6)
        val decisions = mapOf(1 to decision, 2 to ImportResolution(9, correct = true))
        assertEquals(listOf(1L, 7L), preview.accountsToReconcile(chosen, decisions))
        assertTrue(preview.copy(alreadyAnchored = true).accountsToReconcile(chosen, decisions).isEmpty())
    }

    @Test fun filtersRespectReviewFlagsAndHiddenSelection() {
        val diff = row(2).copy(differences = listOf(StatementDifference(10, 20, 1010, "金额", "地铁")))
        val all = listOf(row(0), linked, diff, row(3).copy(action = ImportRowAction.SKIP),
            row(4).copy(action = ImportRowAction.NEED_ACCOUNT),
            row(5).copy(action = ImportRowAction.DUPLICATE, recordedId = 33))
        val totals = mapOf("all" to 6, "difference" to 1, "recorded" to 1, "review" to 1,
            "missing" to 1, "import" to 3, "skip" to 1, "issue" to 2)
        for ((filter, expected) in totals) assertEquals(filter, expected, all.count { it.matchesFilter(filter) })
        assertEquals(listOf(row(0)), all.filter { it.preselected })
        assertFalse(linked.matchesFilter("difference"))
    }
}
