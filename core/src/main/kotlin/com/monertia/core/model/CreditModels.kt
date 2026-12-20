package com.monertia.core.model

/** M2 信用产品类型；未知历史数据归为 LEGACY。 */
enum class CreditProductType { HUABEI, BAITIAO, MEITUAN, CUSTOM, LEGACY }

enum class CreditBillStatus { OPEN, PARTIAL, PAID, OVERDUE, VOIDED }

enum class InstallmentPlanStatus { ACTIVE, PAID, VOIDED }

enum class InstallmentPeriodStatus { PENDING, PARTIAL, PAID, OVERDUE, VOIDED }

enum class RepaymentAllocationKind { BILL, PERIOD, UNALLOCATED, EXTRA }

enum class CreditRecordStatus { ACTIVE, REVERSED, REMOVED }

enum class ObligationAdjustmentKind {
    REFUND_BILL, REFUND_PERIOD, UNALLOCATED_REFUND,
    /** M3 纠错：只改记账错误，不是真实退款；正数减少有效应还，负数增加有效应还。 */
    CORRECTION_BILL, CORRECTION_PERIOD
}

enum class CreditState { UNKNOWN, CONFIRMED_NONE, COMPLETE, INCOMPLETE, LEGACY, ESTIMATED }

enum class FundingStatus { PROVISIONAL, CONFIRMED, UNKNOWN, NOT_APPLICABLE }

data class CreditProfile(
    val id: Long = 0,
    val accountId: Long,
    val productType: CreditProductType = CreditProductType.CUSTOM,
    val displayName: String,
    val statementDay: Int? = null,
    val repaymentDay: Int? = null,
    /** M6 普通月付规则：NATURAL_MONTH / STATEMENT_CYCLE / UNSET。 */
    val repaymentRule: String = "UNSET",
    /** M6 期初余额中可单独指定的本期应还（分）与到期日（epochDay）；null=未单独指定。 */
    val currentDueCents: Long? = null,
    val currentDueEpochDay: Long? = null,
    val legacy: Boolean = false,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

data class CreditBill(
    val id: Long = 0,
    val creditAccountId: Long,
    val billDate: Long? = null,
    val dueDate: Long,
    /** 原始应还；退款只追加 adjustment，不改此字段。 */
    val billAmountCents: Long,
    val paidCents: Long = 0,
    val paidAt: Long? = null,
    val status: CreditBillStatus = CreditBillStatus.OPEN,
    val voidedAt: Long? = null,
    val voidReason: String? = null,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

data class CreditInstallmentPlan(
    val id: Long = 0,
    val creditAccountId: Long,
    /** 唯一主消费交易；补录历史分期可为空。 */
    val purchaseTxId: Long? = null,
    val title: String,
    val principalCents: Long,
    val feeTotalCents: Long = 0,
    val prepaidAppliedCents: Long = 0,
    /** 原始净义务 = principal + fee - prepaidApplied；退款不改写。 */
    val totalDueCents: Long,
    val totalPeriods: Int,
    val startEpochDay: Long,
    val legacy: Boolean = false,
    val status: InstallmentPlanStatus = InstallmentPlanStatus.ACTIVE,
    val voidedAt: Long? = null,
    val voidReason: String? = null,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

data class CreditInstallmentPeriod(
    val id: Long = 0,
    val planId: Long,
    val creditAccountId: Long,
    val periodIndex: Int,
    val dueDate: Long,
    /** 原始应还；退款只追加 adjustment，不改此字段。 */
    val totalDueCents: Long,
    val paidCents: Long = 0,
    val paidAt: Long? = null,
    val includedInBillId: Long? = null,
    val status: InstallmentPeriodStatus = InstallmentPeriodStatus.PENDING,
    val voidedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

data class CreditRepaymentAllocation(
    val id: Long = 0,
    val txId: Long,
    val billId: Long? = null,
    val periodId: Long? = null,
    val amountCents: Long,
    val kind: RepaymentAllocationKind,
    val status: CreditRecordStatus = CreditRecordStatus.ACTIVE,
    val reversedAt: Long? = null,
    val allocatedAt: Long = System.currentTimeMillis(),
    val createdAt: Long = System.currentTimeMillis()
)

data class CreditBillItem(
    val id: Long = 0,
    val billId: Long,
    val txId: Long? = null,
    /** 归属净额（交易金额 - prepaidApplied；若出账前已退款，则为剩余净额）。 */
    val amountCents: Long,
    val status: CreditRecordStatus = CreditRecordStatus.ACTIVE,
    val removedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis()
)

data class CreditPlanFeeLink(
    val id: Long = 0,
    val planId: Long,
    val txId: Long,
    val amountCents: Long,
    val status: CreditRecordStatus = CreditRecordStatus.ACTIVE,
    val createdAt: Long = System.currentTimeMillis()
)

data class CreditObligationAdjustment(
    val id: Long = 0,
    val creditAccountId: Long,
    val planId: Long? = null,
    val billId: Long? = null,
    val periodId: Long? = null,
    val kind: ObligationAdjustmentKind,
    val amountCents: Long,
    val refundTxId: Long? = null,
    val status: CreditRecordStatus = CreditRecordStatus.ACTIVE,
    val reversedAt: Long? = null,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

/** 信用引擎输入；全部来自持久层；纯函数，不写库。 */
data class CreditInputs(
    val accounts: List<Account>,
    val snapshots: List<BalanceSnapshot>,
    val transactions: List<LedgerTransaction>,
    val profiles: List<CreditProfile>,
    val bills: List<CreditBill>,
    val plans: List<CreditInstallmentPlan>,
    val periods: List<CreditInstallmentPeriod>,
    val allocations: List<CreditRepaymentAllocation>,
    val billItems: List<CreditBillItem>,
    val feeLinks: List<CreditPlanFeeLink>,
    val adjustments: List<CreditObligationAdjustment>,
    val now: Long,
    val todayEpochDay: Long,
    val daysLeft: Int,
    val coverageDays: Int = 30,
    val nextIncomeDateEpochDay: Long? = null,
    /** 持久化的用户选择：UNKNOWN/CONFIRMED_NONE/COMPLETE/INCOMPLETE/LEGACY/ESTIMATED。 */
    val storedCreditState: CreditState = CreditState.UNKNOWN,
    val overviewConfirmed: Boolean = false
)

data class CreditBillState(
    val bill: CreditBill,
    val effectiveDueCents: Long,
    val paidCents: Long,
    val outstandingCents: Long,
    val overdue: Boolean,
    val inWindow: Boolean,
    val linkedPeriodIds: List<Long>,
    val linkedTxIds: List<Long>,
    val linkedBillItemIds: List<Long> = emptyList(),
    val activeRefundAdjustmentsCents: Long,
    val activeAllocationCents: Long,
    val linkedItems: List<CreditBillItem> = emptyList(),
    val linkedTransactions: Map<Long,LedgerTransaction> = emptyMap()
)

data class CreditPeriodState(
    val period: CreditInstallmentPeriod,
    val planTitle: String,
    val effectiveDueCents: Long,
    val paidCents: Long,
    val outstandingCents: Long,
    val overdue: Boolean,
    val inWindow: Boolean,
    val includedInBill: Boolean,
    val activeRefundAdjustmentsCents: Long
    ,
    /**
     * M6：历史未知期次（旧补录/旧版数据里到期日已过、但无法确认当时是否已还）。
     * needsReview=true 时不计逾期、不计入近期应还窗口，但仍计入计划未还合计（Δ 守恒）。
     */
    val needsReview: Boolean = false
)

data class CreditPlanState(
    val plan: CreditInstallmentPlan,
    val periods: List<CreditPeriodState>,
    val grossCents: Long,
    val effectiveTotalDueCents: Long,
    val paidCents: Long,
    val outstandingCents: Long,
    val activeRefundAdjustmentsCents: Long,
    val activeFeeLinksCents: Long,
    val activeFeeLinkTxIds: List<Long>,
    val voided: Boolean,
    /** M6：计划内是否存在历史未知期次（UI 可显示“历史待核”）。 */
    val needsReview: Boolean = false,
    /** M6：补录/导入备注里记录的“已过期数”（total - remaining），不物化为期次、不推定逾期。 */
    val historicalPeriods: Int = 0
)

data class CreditUnbilledState(
    val tx: LedgerTransaction,
    val creditAccountId: Long,
    val contributionCents: Long,
    val refundedCents: Long,
    val remainingCents: Long
)

data class CreditProductState(
    val accountId: Long,
    val name: String,
    val profile: CreditProfile?,
    val netCents: Long,
    val debtCents: Long,
    val prepaidCents: Long,
    val obligationBillsCents: Long,
    val obligationPeriodsCents: Long,
    val obligationCents: Long,
    val unbilledCents: Long,
    val unallocatedCents: Long,
    val qRawCents: Long,
    val qEffCents: Long,
    val deltaCents: Long,
    val overdueCents: Long,
    val activeAllocations: List<CreditRepaymentAllocation>,
    val refundAdjustments: List<CreditObligationAdjustment>,
    val bills: List<CreditBillState>,
    val plans: List<CreditPlanState>,
    val periods: List<CreditPeriodState>,
    val unbilled: List<CreditUnbilledState>,
    val dataComplete: Boolean
)

data class CreditTotals(
    val cashCents: Long,
    val creditNetCents: Long,
    val debtCents: Long,
    val prepaidCents: Long,
    val obligationCents: Long,
    val unbilledCents: Long,
    val unallocatedCents: Long,
    val qRawCents: Long,
    val qEffCents: Long,
    val deltaCents: Long,
    val overdueCents: Long,
    val netWorthCents: Long
)

data class CreditEngineResult(
    val products: List<CreditProductState>,
    val totals: CreditTotals,
    val state: CreditState,
    val dataComplete: Boolean,
    val noneEligible: Boolean,
    val overviewConfirmed: Boolean,
    val hasCreditAccounts: Boolean,
    val coverageDays: Int,
    val hDays: Int,
    val nextIncomeDateEpochDay: Long?,
    val bills: List<CreditBillState>,
    val plans: List<CreditPlanState>,
    val periods: List<CreditPeriodState>,
    val unbilled: List<CreditUnbilledState>,
    val errors: List<String> = emptyList()
) {
    val completeness: CreditState get() = state
}
