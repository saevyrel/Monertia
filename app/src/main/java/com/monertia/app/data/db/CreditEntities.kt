package com.monertia.app.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/** v5 新增：信用产品资料；1 个信用账户对应 1 条。 */
@Entity(
    tableName = "credit_profiles",
    foreignKeys = [ForeignKey(AccountEntity::class, ["id"], ["accountId"], onDelete = ForeignKey.NO_ACTION)],
    indices = [Index(value = ["accountId"], unique = true)]
)
data class CreditProfileEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    val productType: String = "CUSTOM",
    val displayName: String,
    val statementDay: Int? = null,
    val repaymentDay: Int? = null,
    /** M6 普通月付：NATURAL_MONTH / STATEMENT_CYCLE / UNSET。 */
    val repaymentRule: String = "UNSET",
    /** M6 期初余额里可单独指定的本期应还与日期（epochDay）。 */
    val currentDueCents: Long? = null,
    val currentDueEpochDay: Long? = null,
    val legacy: Boolean = false,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/** 账单：原始应还；退款只追加 adjustment，不改 billAmountCents。 */
@Entity(
    tableName = "credit_bills",
    foreignKeys = [ForeignKey(AccountEntity::class, ["id"], ["creditAccountId"], onDelete = ForeignKey.NO_ACTION)],
    indices = [Index("creditAccountId", "dueDate"), Index("status", "dueDate")]
)
data class CreditBillEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val creditAccountId: Long,
    val billDate: Long? = null,
    val dueDate: Long,
    val billAmountCents: Long,
    val paidCents: Long = 0,
    val paidAt: Long? = null,
    val status: String = "OPEN",
    val voidedAt: Long? = null,
    val voidReason: String? = null,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/** 分期计划：原始金额不可被退款改写；totalDue = principal + fee - prepaidApplied。 */
@Entity(
    tableName = "credit_installment_plans",
    foreignKeys = [
        ForeignKey(AccountEntity::class, ["id"], ["creditAccountId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(TransactionEntity::class, ["id"], ["purchaseTxId"], onDelete = ForeignKey.NO_ACTION)
    ],
    indices = [Index("creditAccountId", "status"), Index("purchaseTxId")]
)
data class CreditInstallmentPlanEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val creditAccountId: Long,
    val purchaseTxId: Long? = null,
    val title: String,
    val principalCents: Long,
    val feeTotalCents: Long = 0,
    val prepaidAppliedCents: Long = 0,
    val totalDueCents: Long,
    val totalPeriods: Int,
    val startEpochDay: Long,
    val legacy: Boolean = false,
    val status: String = "ACTIVE",
    val voidedAt: Long? = null,
    val voidReason: String? = null,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "credit_installment_periods",
    foreignKeys = [
        ForeignKey(CreditInstallmentPlanEntity::class, ["id"], ["planId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(AccountEntity::class, ["id"], ["creditAccountId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(CreditBillEntity::class, ["id"], ["includedInBillId"], onDelete = ForeignKey.NO_ACTION)
    ],
    indices = [
        Index(value = ["planId", "periodIndex"], unique = true),
        Index("dueDate", "status"),
        Index("creditAccountId", "dueDate"),
        Index("includedInBillId")
    ]
)
data class CreditInstallmentPeriodEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val planId: Long,
    val creditAccountId: Long,
    val periodIndex: Int,
    val dueDate: Long,
    val totalDueCents: Long,
    val paidCents: Long = 0,
    val paidAt: Long? = null,
    val includedInBillId: Long? = null,
    val status: String = "PENDING",
    val voidedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/** 还款分配：只追加/软撤销；活动还款交易的活动行合计 = tx.amount。 */
@Entity(
    tableName = "credit_repayment_allocations",
    foreignKeys = [
        ForeignKey(TransactionEntity::class, ["id"], ["txId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(CreditBillEntity::class, ["id"], ["billId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(CreditInstallmentPeriodEntity::class, ["id"], ["periodId"], onDelete = ForeignKey.NO_ACTION)
    ],
    indices = [Index("txId"), Index("billId"), Index("periodId")]
)
data class CreditRepaymentAllocationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txId: Long,
    val billId: Long? = null,
    val periodId: Long? = null,
    val amountCents: Long,
    val kind: String,
    val status: String = "ACTIVE",
    val reversedAt: Long? = null,
    val allocatedAt: Long = System.currentTimeMillis(),
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "credit_bill_items",
    foreignKeys = [
        ForeignKey(CreditBillEntity::class, ["id"], ["billId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(TransactionEntity::class, ["id"], ["txId"], onDelete = ForeignKey.NO_ACTION)
    ],
    indices = [Index("billId", "status"), Index("txId", "status")]
)
data class CreditBillItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val billId: Long,
    val txId: Long? = null,
    val amountCents: Long,
    val status: String = "ACTIVE",
    val removedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "credit_plan_fee_links",
    foreignKeys = [
        ForeignKey(CreditInstallmentPlanEntity::class, ["id"], ["planId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(TransactionEntity::class, ["id"], ["txId"], onDelete = ForeignKey.NO_ACTION)
    ],
    indices = [Index(value = ["txId"], unique = true), Index("planId", "status")]
)
data class CreditPlanFeeLinkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val planId: Long,
    val txId: Long,
    val amountCents: Long,
    val status: String = "ACTIVE",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "credit_obligation_adjustments",
    foreignKeys = [
        ForeignKey(AccountEntity::class, ["id"], ["creditAccountId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(CreditInstallmentPlanEntity::class, ["id"], ["planId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(CreditBillEntity::class, ["id"], ["billId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(CreditInstallmentPeriodEntity::class, ["id"], ["periodId"], onDelete = ForeignKey.NO_ACTION),
        ForeignKey(TransactionEntity::class, ["id"], ["refundTxId"], onDelete = ForeignKey.NO_ACTION)
    ],
    indices = [
        Index("creditAccountId", "status"), Index("planId", "status"), Index("billId", "status"),
        Index("periodId", "status"), Index("refundTxId")
    ]
)
data class CreditObligationAdjustmentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val creditAccountId: Long,
    val planId: Long? = null,
    val billId: Long? = null,
    val periodId: Long? = null,
    val kind: String,
    val amountCents: Long,
    val refundTxId: Long? = null,
    val status: String = "ACTIVE",
    val reversedAt: Long? = null,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

/** v5：旧 M1 day_plans 只读归档；不从历史表反推当前计划。 */
@Entity(tableName = "day_plan_history", indices = [Index("cycleId", "epochDay"), Index("originalPlanId")])
data class DayPlanHistoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val originalPlanId: Long,
    val cycleId: Long,
    val epochDay: Long,
    val baselineAt: Long,
    val daysLeft: Int,
    val availableAtBaseline: Long,
    val emergencyAtBaseline: Long,
    val reserveAtBaseline: Long,
    val freeAtBaseline: Long,
    val planCents: Long,
    val wasReset: Boolean,
    val budgetPolicy: String,
    val qRawAtBaselineCents: Long,
    val unallocatedAtBaselineCents: Long,
    val qAtBaselineCents: Long,
    val aPlanAtBaselineCents: Long,
    val coverageDaysAtBaseline: Int,
    val nextIncomeDateAtBaseline: Long?,
    val archivedAt: Long,
    val reason: String
)
