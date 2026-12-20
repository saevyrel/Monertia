package com.monertia.app.data

import com.monertia.core.model.*
import com.monertia.core.notification.*

data class FixedReserveInput(val name: String, val amountCents: Long)

data class OnboardingConfig(
    val cashBalances: Map<String, Long>,
    val creditOutstanding: Map<String, Long>,
    val supportDays: Int,
    val fixedReserves: List<FixedReserveInput> = emptyList(),
    val emergencyTargetCents: Long = 0,
    val emergencyInitialCents: Long = 0,
    val now: Long = System.currentTimeMillis()
)

data class TxListItem(
    val id: Long,
    val type: TxType,
    val amountCents: Long,
    val merchant: String?,
    val channel: String?,
    val category: String?,
    val occurredAt: Long,
    val status: TxStatus,
    val fundingLabels: List<String>,
    val sourceCount: Int,
    val note: String,
    val historicalOnly: Boolean = false,
    val editedAt: Long? = null,
    /** M5: original source (MANUAL / NOTIFICATION / IMPORT ...) for receipt/list copy; display only. */
    val source: String = "MANUAL",
    /** M6.1：反向冲销交易（如撤销还款）指向的原交易 id；普通交易为 null。 */
    val reversalOfTxId: Long? = null,
    /** M6.1：原交易发生时间（原记录不在最近 30 条时由仓库补查）；用于同日折叠/跨日正向配对。 */
    val reversalOfOccurredAt: Long? = null,
    /** M6.1：原交易类型（如 REPAYMENT）；缺失时为 null。 */
    val reversalOfType: TxType? = null,
    /** M6.1：本交易（如原还款仍为 POSTED）被哪笔反向交易冲销；未被冲销为 null。 */
    val reversedByTxId: Long? = null,
    /** M6.1：冲销交易发生时间。 */
    val reversedByOccurredAt: Long? = null
)

data class PendingView(
    val id: Long,
    val kind: PendingKind,
    val status: PendingStatus,
    val title: String,
    val text: String,
    val counterparty: String?,
    val sourcePackage: String,
    val occurredAt: Long,
    val discoveredAt: Long,
    val amountCents: Long?,
    val directionHint: DirectionHint,
    val evidenceCount: Int,
    val relatedTxId: Long? = null,
    val suggestedAccountId: Long? = null,
    val note: String = "",
    val resolvedTxId: Long? = null
)

/** 信用资料完整性（C1 只实现 UNKNOWN/CONFIRMED_NONE/LEGACY/ESTIMATED；完整模型在 C3）。 */
enum class CreditCompleteness {
    UNKNOWN,
    CONFIRMED_NONE,
    COMPLETE,
    INCOMPLETE,
    LEGACY,
    ESTIMATED
}

fun CreditState.toAppCompleteness(): CreditCompleteness = when (this) {
    CreditState.UNKNOWN -> CreditCompleteness.UNKNOWN
    CreditState.CONFIRMED_NONE -> CreditCompleteness.CONFIRMED_NONE
    CreditState.COMPLETE -> CreditCompleteness.COMPLETE
    CreditState.INCOMPLETE -> CreditCompleteness.INCOMPLETE
    CreditState.LEGACY -> CreditCompleteness.LEGACY
    CreditState.ESTIMATED -> CreditCompleteness.ESTIMATED
}

/** 可管理现金账户类型；kind 仍为 CASH，账务语义不变。 */
enum class ManageAccountType(val key: String, val label: String) {
    CASH("CASH", "现金"),
    BANK("BANK", "银行卡"),
    WECHAT("WECHAT", "微信"),
    ALIPAY("ALIPAY", "支付宝"),
    OTHER("OTHER", "其他");

    companion object {
        fun fromKey(key: String): ManageAccountType = entries.firstOrNull { it.key == key } ?: OTHER
    }
}

enum class AddAccountSource { ALLOCATE_FROM_DEFAULT, EXTERNAL }

data class AccountView(
    val id: Long,
    val name: String,
    val kind: AccountKind,
    val type: ManageAccountType,
    val balanceCents: Long,
    val isDefault: Boolean,
    val archived: Boolean = false
)

data class NotificationView(
    val id: Long,
    val packageName: String,
    val title: String,
    val text: String,
    val parseKind: ParsedKind,
    val amountCents: Long?,
    val status: NotificationRecordStatus,
    val linkedTxId: Long?,
    val receivedAt: Long,
    val postTime: Long,
    val deliveryCount: Int,
    val updateVersion: Int
)

data class DashboardState(
    val calendar: FundsCalendar? = null,
    val habits: HabitOptions = HabitOptions(),
    val feeTxIds: Set<Long> = emptySet(),
    val onboarded: Boolean = false,
    val loadedAt: Long = 0,
    val budget: BudgetSnapshot? = null,
    val accounts: List<Account> = emptyList(),
    val accountViews: List<AccountView> = emptyList(),
    val creditCompleteness: CreditCompleteness = CreditCompleteness.UNKNOWN,
    val defaultAccountId: Long? = null,
    val recentTransactions: List<TxListItem> = emptyList(),
    val pending: List<PendingView> = emptyList(),
    val notifications: List<NotificationView> = emptyList(),
    val cycle: BudgetCycle? = null,
    val emergency: EmergencyState? = null,
    val fixedCosts: List<FixedCost> = emptyList(),
    val storedReserves: List<TempReserve> = emptyList(),
    val lastNotificationAt: Long? = null,
    val lastCaptureMessage: String = "",
    val recentAudit: List<AuditEvent> = emptyList(),
    /** M2：完整信用引擎结果（产品/账单/分期/期次/未出账/调整）；UI 只读。 */
    val credit: CreditEngineResult? = null,
    val creditOverviewConfirmed: Boolean = false,
    val coverageDays: Int = 30,
    val nextIncomeDateEpochDay: Long? = null,
    /** M3：待处理历史（含已确认/已忽略/已过期）与历史周期。 */
    val pendingHistory: List<PendingView> = emptyList(),
    val cycles: List<BudgetCycle> = emptyList(),
    val lastReconcileAt: Long? = null,
    /** M3：自动记账回执与锁屏隐藏金额偏好。 */
    val receiptEnabled: Boolean = true,
    val hideAmounts: Boolean = false,
    /**
     * M6：已跳过参考预算初始化（onboarded 但尚无资金周期）。
     * 仅用于首页/组件/通知显示“今天已花”而非把未知预算显示为 0 或阻断记账。
     */
    val budgetSkipped: Boolean = false,
    val useMerchantPreference: Boolean = false,
    val reminderMinimumCents: Long = 0L,
    val preferences: BudgetPreferences = BudgetPreferences(),
    /** Net expense in the statistics view. This never changes the budget or cash balance. */
    val todayNetExpenseCents: Long? = null
) {
    // 金额未知仍需核对。此规则只用于提示，不能参与采集、入账或预算计算。
    fun allowsReminder(amountCents: Long?): Boolean =
        amountCents == null || amountCents >= reminderMinimumCents
}

data class CaptureOutcome(
    val kind: String,
    val txId: Long? = null,
    val pendingId: Long? = null,
    val notificationId: Long? = null,
    val message: String = "",
    val auditWarning: String? = null
)

data class PendingConfirmRequest(
    val amountCents: Long? = null,
    val classification: PendingClassification? = null,
    val direction: DirectionHint? = null,
    val txKind: TxKindHint? = null,
    val cashAccountId: Long? = null,
    val creditAccountId: Long? = null,
    val fromCashAccountId: Long? = null,
    val toCashAccountId: Long? = null,
    val merchant: String? = null,
    val note: String = "",
    val refundTarget: PendingRefundTarget? = null,
    val transferCandidates: List<SelfTransferReplaceCandidate>? = null
)

data class StatementRowData(
    val externalId: String,
    val accountId: Long,
    val occurredAt: Long,
    val amountCents: Long,
    val direction: DirectionHint,
    val channel: String,
    val merchant: String? = null
)

data class ImportSummary(
    val batchId: Long,
    val total: Int,
    val imported: Int,
    val duplicates: Int,
    val message: String
)

data class TransactionDetail(
    val transaction: LedgerTransaction,
    val sources: List<TxSourceRecord>,
    val notificationRecords: List<NotificationRecord>,
    val audit: List<AuditEvent>,
    val creditAllocations: List<com.monertia.core.model.CreditRepaymentAllocation> = emptyList()
)
