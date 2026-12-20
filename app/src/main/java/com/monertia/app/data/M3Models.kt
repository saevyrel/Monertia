package com.monertia.app.data

import com.monertia.core.model.BudgetCycle
import com.monertia.core.model.FixedCost
import com.monertia.core.model.LedgerTransaction
import com.monertia.core.model.TxSource
import com.monertia.core.model.TxStatus
import com.monertia.core.model.TxType
import com.monertia.core.notification.TxSourceRecord
import com.monertia.core.importing.ParsedStatement
import com.monertia.core.importing.StatementChannel
import com.monertia.core.importing.StatementDirection
import com.monertia.core.importing.StatementRow

data class LedgerFilter(
    val keyword: String = "",
    val type: TxType? = null,
    /** M5: multi-type filter (e.g. 支出 = cash + credit). `type` remains for single-type callers. */
    val types: Set<TxType>? = null,
    val accountId: Long? = null,
    val from: Long? = null,
    val to: Long? = null,
    val minAmountCents: Long? = null,
    val maxAmountCents: Long? = null,
    val includeReversed: Boolean = true,
    val includeHistorical: Boolean = true
)

data class LedgerPage(
    val items: List<TxListItem>,
    val hasMore: Boolean,
    val nextBeforeAt: Long?,
    val nextBeforeId: Long?
)

data class TxRevisionView(
    val seq: Int,
    val at: Long,
    val kind: String,
    val reason: String,
    val changes: List<String>
)

data class TxDetailView(
    val tx: LedgerTransaction,
    val accountNames: Map<Long, String>,
    val sources: List<TxSourceRecord>,
    val revisions: List<TxRevisionView>,
    val related: List<String>,
    val originalNotificationText: String? = null,
    val pendingSourceId: Long? = null,
    /** M6.1：本交易是反向冲销（如撤销还款）时，指向被冲销的原交易；普通交易为 null。 */
    val reversalOf: TxReversalLink? = null,
    /** M6.1：本交易被反向冲销（原还款仍为 POSTED）时，指向冲销交易；未被冲销为 null。 */
    val reversedBy: TxReversalLink? = null,
    val fixedPaymentId: Long? = null
)

/** M6.1：交易之间的冲销链接（只含展示所需的 id/时间/类型，不含金额重算）。 */
data class TxReversalLink(
    val txId: Long,
    val occurredAt: Long,
    val type: TxType = TxType.REPAYMENT
)

data class TxEditRequest(
    val merchant: String? = null,
    val note: String? = null,
    val category: String? = null,
    val amountCents: Long? = null,
    val occurredAt: Long? = null,
    /** 非转账：新的现金/信用账户；null 表示不变。 */
    val accountId: Long? = null,
    /** 转账：新的转出/转入账户；null 表示不变。 */
    val fromAccountId: Long? = null,
    val toAccountId: Long? = null
)

data class EditPreview(
    val allowed: Boolean,
    val error: String? = null,
    val changes: List<String> = emptyList(),
    val impact: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val revisionKind: String = "FINANCIAL"
)

data class EditResult(
    val txId: Long,
    val revisionSeq: Int,
    val changes: List<String>,
    val impact: List<String>
)

data class AccountDetailView(
    val accountId: Long,
    val name: String,
    val kind: String,
    val type: String,
    val archived: Boolean,
    val archivedAt: Long?,
    val isDefault: Boolean,
    val balanceCents: Long,
    val totalCount: Int
)

data class CycleClosingPreview(
    val cycle: BudgetCycle?,
    val todayEpochDay: Long,
    val cashCents: Long,
    val emergencyCents: Long,
    val reserveCents: Long,
    val qEffCents: Long,
    val debtCents: Long,
    val unbilledCents: Long,
    val unpaidFixed: List<FixedCost>,
    val fixedPaidInCycleCents: Long,
    val periodConsumptionCents: Long,
    val creditRepaidCents: Long,
    val carriedFixedCents: Long,
    val projectedNextDailyCents: Long?,
    val endReason: String,
    val openingCashCents: Long? = null,
    val elapsedDays: Long = 0,
    val lastTransactionId: Long = 0
)

data class NewCycleOptions(
    val days: Int,
    val carryFixed: Boolean = true,
    val emergencyTopUpCents: Long = 0L,
    val closeReason: String = "ROLLED_OVER",
    val now: Long = System.currentTimeMillis()
)

data class FixedCostPayResult(
    val txId: Long,
    val paidCents: Long,
    val overageCents: Long,
    val status: String,
    val viaCredit: Boolean
)

/** 撤销固定支出最后一笔支付的结果；随后可在固定支出里按新金额重付（支付更正路径）。 */
data class FixedCostReverseResult(
    val fixedCostId: Long,
    val reversedTxId: Long,
    val paidCents: Long,
    val status: String,
    val viaCredit: Boolean,
    val remainingCents: Long,
    val message: String
)

data class EmergencyView(
    val targetCents: Long,
    val balanceCents: Long,
    val gapCents: Long,
    val events: List<com.monertia.core.model.EmergencyEvent>
)

data class ImportRecordView(
    val id: Long,
    val sourceSystem: String,
    val batchRef: String,
    val fileName: String,
    val channel: String,
    val rowCount: Int,
    val importedCount: Int,
    val duplicateCount: Int,
    val skippedCount: Int,
    val historicalCount: Int,
    val anchorAt: Long?,
    val anchorBalanceCents: Long?,
    val status: String,
    val createdAt: Long,
    val undoToken: String? = null
)

enum class ImportRowAction { IMPORT, CREDIT_HISTORY, DUPLICATE, SKIP, NEED_ACCOUNT }

data class ImportConfig(
    val fileName: String,
    val fileHash: String,
    val defaultCashAccountId: Long,
    /**
     * 银行卡类支付方式（原始 payMethod，如「建设银行储蓄卡(0101)」）→ 实际现金账户 id。
     * 支持同一账单内多张银行卡分别映射；未映射的银行卡行会标记为待选账户，不会被擅自记到默认账户。
     */
    val payMethodAccountMap: Map<String, Long> = emptyMap(),
    /**
     * 各现金账户在导入时点的实际余额（分），key=accountId；默认现金账户必填，
     * 本次导入行涉及的其他现金账户（银行卡映射/逐行调整）也必填。必须由用户确认，不用账面余额代替。
     */
    val anchorBalances: Map<Long, Long> = emptyMap(),
    /** 逐行覆盖：行 index → 实际现金账户 id（仅现金行/信用还款行；用于逐行调整，不要求拆账单）。 */
    val rowAccountOverrides: Map<Int, Long> = emptyMap(),
    val anchorAt: Long,
    /** 信用消费/信用还款作为历史记录导入（不影响当前待还/预算）；默认 true。 */
    val importCreditHistory: Boolean = true
)

data class ImportCandidate(
    val id: Long, val pending: Boolean, val at: Long, val description: String
)

/** 空选择表示明确保留为不同交易。未决定的行不提交。 */
data class ImportResolution(
    val transactionId: Long? = null, val pendingIds: Set<Long> = emptySet(),
    val correct: Boolean = false
)

enum class StatementCheck(val label: String) {
    RECORDED("已入账"), DIFFERENCE("有差异"), REVIEW("同额待核对"), MISSING("疑似漏记")
}

/** 差异只作提示，不能充当可关联的同额候选。 */
data class StatementDifference(
    val id: Long, val at: Long, val cents: Long?, val reason: String,
    val description: String, val pending: Boolean = false,
    val correction: StatementCorrection? = null
)

data class StatementCorrection(
    val oldAccount: String, val newAccount: String, val accountChanged: Boolean,
    val oldCovered: Boolean, val newCovered: Boolean
)

data class ImportPreviewRow(
    val index: Int,
    val row: StatementRow,
    val action: ImportRowAction,
    val accountId: Long? = null,
    val accountName: String = "",
    val historical: Boolean = false,
    val reason: String = "",
    val label: String = "",
    val candidates: List<ImportCandidate> = emptyList(),
    val differences: List<StatementDifference> = emptyList(),
    val recordedId: Long? = null,
    /** The actual cash posting, including the funding side of a credit repayment. */
    val cashAccountId: Long? = null
) {
    val check: StatementCheck? get() = when {
        differences.isNotEmpty() -> StatementCheck.DIFFERENCE
        recordedId != null -> StatementCheck.RECORDED
        candidates.isNotEmpty() -> StatementCheck.REVIEW
        action == ImportRowAction.IMPORT && row.direction in setOf(StatementDirection.INCOME, StatementDirection.EXPENSE) ->
            StatementCheck.MISSING
        else -> null
    }
    val needsReview: Boolean get() = differences.any { it.correction != null } ||
        (action == ImportRowAction.IMPORT && (differences.isNotEmpty() || candidates.isNotEmpty()))
    val preselected: Boolean get() = !needsReview &&
        (action == ImportRowAction.IMPORT || action == ImportRowAction.CREDIT_HISTORY)
}

data class ImportPreview(
    val fileName: String,
    val channel: StatementChannel,
    val sourceSystem: String,
    val channelLabel: String,
    val rows: List<ImportPreviewRow>,
    val warnings: List<String> = emptyList(),
    val error: String? = null,
    val alreadyImported: Boolean = false,
    val importableCount: Int = 0,
    val duplicateCount: Int = 0,
    val skipCount: Int = 0,
    val needAccountCount: Int = 0,
    val historicalCount: Int = 0,
    val todayCashCount: Int = 0,
    val bankRowCount: Int = 0,
    val hasBankRows: Boolean = false,
    val anchorAt: Long = 0L,
    val anchorBalanceCents: Long = 0L,
    val defaultCashAccountId: Long = 0L,
    val anchorBalances: Map<Long, Long> = emptyMap(),
    val usedCashAccountIds: List<Long> = emptyList(),
    val alreadyImportedBatchId: Long? = null,
    val hasCreditRowsWithoutProduct: Boolean = false,
    val existingBatchMessage: String = "",
    val revision: String = "",
    val alreadyAnchored: Boolean = false
) {
    fun accountsToReconcile(selected: Set<Int>, decisions: Map<Int, ImportResolution>): List<Long> {
        if (alreadyAnchored) return emptyList()
        return rows.asSequence().filter { it.index in selected && decisions[it.index]?.transactionId == null }
            .mapNotNull { it.cashAccountId }.distinct().toList()
    }
}

data class ImportApplyResult(
    val batchId: Long,
    val imported: Int,
    val duplicates: Int,
    val skipped: Int,
    val historical: Int,
    val todayCash: Int,
    val anchorAt: Long?,
    val anchorBalanceCents: Long?,
    val alreadyImported: Boolean,
    val message: String,
    val linked: Int = 0,
    val corrected: Int = 0,
    val resolved: Int = 0,
    val undoToken: String? = null
)
