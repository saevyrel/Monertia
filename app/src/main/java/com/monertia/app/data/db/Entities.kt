package com.monertia.app.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.ColumnInfo

@Entity(tableName = "accounts")
data class AccountEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val kind: String,
    val accountType: String = "CASH",
    val includeInAvailable: Boolean = true,
    val currency: String = "CNY",
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val archivedAt: Long? = null
)

/** 应用级键值状态：独立 onboarding、信用资料完整性、默认资金账户。 */
@Entity(tableName = "app_meta")
data class AppMetaEntity(
    @PrimaryKey val key: String,
    val value: String
)

@Entity(
    tableName = "balance_snapshots",
    foreignKeys = [ForeignKey(AccountEntity::class, ["id"], ["accountId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("accountId", "asOf")]
)
data class BalanceSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val accountId: Long,
    val asOf: Long,
    val balanceCents: Long,
    val reason: String,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "transactions",
    indices = [
        Index("occurredAt"), Index("status"), Index("type"), Index("fundingAccountId"),
        Index(value = ["status", "occurredAt", "id"]),
        Index(value = ["historicalOnly", "occurredAt"])
    ]
)
data class TransactionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val type: String,
    val amountCents: Long,
    val currency: String = "CNY",
    val occurredAt: Long,
    val createdAt: Long = System.currentTimeMillis(),
    val merchant: String? = null,
    val channel: String? = null,
    val category: String? = null,
    val note: String = "",
    val status: String = "POSTED",
    val reversedAt: Long? = null,
    val reversalOfTxId: Long? = null,
    val refundOfTxId: Long? = null,
    val replacesTxId: Long? = null,
    val source: String = "MANUAL",
    val fundingAccountId: Long? = null,
    @ColumnInfo(defaultValue = "UNKNOWN") val fundingStatus: String = "UNKNOWN",
    @ColumnInfo(defaultValue = "0") val prepaidAppliedCents: Long = 0,
    @ColumnInfo(defaultValue = "0") val historicalOnly: Boolean = false,
    val editedAt: Long? = null,
    @ColumnInfo(defaultValue = "0") val revisionCount: Int = 0
)

@Entity(
    tableName = "postings",
    foreignKeys = [ForeignKey(TransactionEntity::class, ["id"], ["txId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("txId"), Index("accountId")]
)
data class PostingEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txId: Long,
    val accountId: Long,
    val amountCents: Long,
    val role: String
)

@Entity(
    tableName = "allocations",
    foreignKeys = [ForeignKey(TransactionEntity::class, ["id"], ["txId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("txId")]
)
data class AllocationEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txId: Long,
    val funding: String,
    val amountCents: Long,
    val fixedCostId: Long? = null,
    val emergencyEventId: Long? = null,
    val note: String = ""
)

@Entity(tableName = "fixed_costs", indices = [Index("cycleId")])
data class FixedCostEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cycleId: Long,
    val name: String,
    val plannedCents: Long,
    val dueAt: Long? = null,
    val paidAt: Long? = null,
    val paidTxId: Long? = null,
    val actualPaidCents: Long? = null,
    @ColumnInfo(defaultValue = "0") val paidCents: Long = 0,
    @ColumnInfo(defaultValue = "PLANNED") val status: String = "PLANNED",
    val carriedFromId: Long? = null,
    val carriedToId: Long? = null,
    val cancelledAt: Long? = null,
    @ColumnInfo(defaultValue = "") val note: String = "",
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0
)

@Entity(tableName = "budget_cycles")
data class BudgetCycleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val startEpochDay: Long,
    val endEpochDay: Long,
    val status: String = "ACTIVE",
    val createdAt: Long = System.currentTimeMillis(),
    val closedAt: Long? = null,
    @ColumnInfo(defaultValue = "") val closeReason: String = "",
    val rolloverFromCycleId: Long? = null,
    @ColumnInfo(defaultValue = "") val summaryJson: String = ""
)

@Entity(
    tableName = "day_plans",
    indices = [Index(value = ["cycleId", "epochDay"], unique = true)]
)
data class DayPlanEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val cycleId: Long,
    val epochDay: Long,
    val baselineAt: Long,
    val daysLeft: Int,
    val availableAtBaseline: Long,
    val emergencyAtBaseline: Long,
    val reserveAtBaseline: Long,
    val freeAtBaseline: Long,
    val planCents: Long,
    val wasReset: Boolean = false,
    @ColumnInfo(defaultValue = "C") val budgetPolicy: String = "C",
    @ColumnInfo(defaultValue = "0") val qRawAtBaselineCents: Long = 0,
    @ColumnInfo(defaultValue = "0") val unallocatedAtBaselineCents: Long = 0,
    @ColumnInfo(defaultValue = "0") val qAtBaselineCents: Long = 0,
    @ColumnInfo(defaultValue = "0") val aPlanAtBaselineCents: Long = 0,
    @ColumnInfo(defaultValue = "30") val coverageDaysAtBaseline: Int = 30,
    val nextIncomeDateAtBaseline: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "0") val startPlanCents: Long = 0,
    @ColumnInfo(defaultValue = "0") val recalcCount: Int = 0,
    val lastRecalcAt: Long? = null,
    @ColumnInfo(defaultValue = "") val lastRecalcReason: String = "",
    @ColumnInfo(defaultValue = "DAY_START") val baselineKind: String = "DAY_START"
)

@Entity(tableName = "emergency_fund")
data class EmergencyFundEntity(
    @PrimaryKey val id: Long = 1,
    val targetCents: Long,
    val initialBalanceCents: Long,
    val initialAt: Long
)

@Entity(
    tableName = "emergency_events",
    indices = [Index("at")]
)
data class EmergencyEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val at: Long,
    val type: String,
    val amountCents: Long,
    val txId: Long? = null,
    val note: String = ""
)

@Entity(
    tableName = "notification_records",
    indices = [
        Index(value = ["fingerprint"], unique = true),
        Index(value = ["deliveryKey"], unique = true),
        Index(value = ["notificationKey", "packageName"]),
        Index(value = ["contentHash"]),
        Index(value = ["linkedTxId"])
    ]
)
data class NotificationRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val fingerprint: String,
    val contentHash: String,
    val deliveryKey: String,
    val notificationKey: String?,
    val packageName: String,
    val title: String,
    val text: String,
    val postTime: Long,
    val receivedAt: Long,
    val parseKind: String,
    val parseAmountCents: Long? = null,
    val parseCurrency: String = "CNY",
    val directionHint: String,
    val txKindHint: String,
    val parseChannel: String? = null,
    val parseMerchant: String? = null,
    val parseCounterparty: String? = null,
    val parseCreditProduct: String? = null,
    val confidence: Int,
    val parseReasons: String = "",
    val evidenceType: String,
    val externalId: String? = null,
    val pendingKind: String? = null,
    val status: String,
    val linkedTxId: Long? = null,
    val deliveryCount: Int = 1,
    val updateVersion: Int = 1,
    val parserVersion: String = "m1-1",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "tx_sources",
    indices = [Index("txId"), Index(value = ["notificationId"], unique = false)]
)
data class TxSourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txId: Long,
    val role: String,
    val notificationId: Long? = null,
    val importRowId: String? = null,
    val matchConfidence: Int = 0,
    val linkedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "pending_events",
    indices = [Index("status"), Index("notificationId"), Index("resolvedTxId")]
)
data class PendingEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val kind: String,
    val status: String,
    val directionHint: String,
    val title: String,
    val text: String,
    val counterparty: String? = null,
    val sourcePackage: String,
    val notificationId: Long? = null,
    val occurredAt: Long,
    val discoveredAt: Long,
    val expiresAt: Long? = null,
    val knownAmountCents: Long? = null,
    val resolvedTxId: Long? = null,
    val lastEvidenceAt: Long? = null,
    val note: String = "",
    val claimedAt: Long? = null,
    val relatedTxId: Long? = null,
    val suggestedAccountId: Long? = null
)

@Entity(
    tableName = "amount_evidence",
    indices = [Index("pendingEventId")]
)
data class AmountEvidenceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pendingEventId: Long,
    val source: String,
    val amountCents: Long? = null,
    val currency: String = "CNY",
    val confidence: Int = 0,
    val rawRef: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "external_refs",
    indices = [Index(value = ["sourceSystem", "accountId", "externalId"], unique = true)]
)
data class ExternalRefEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txId: Long,
    val sourceSystem: String,
    val accountId: Long? = null,
    val externalId: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(tableName = "audit_events", indices = [Index("at"), Index("entityType", "entityId")])
data class AuditEventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val at: Long,
    val action: String,
    val entityType: String,
    val entityId: Long? = null,
    val detail: String = "",
    val actor: String = "local_user"
)

/** v2 新增：导入批次，用于幂等与可追溯。 */
@Entity(tableName = "import_batches", indices = [Index(value = ["sourceSystem", "batchRef"], unique = true)])
data class ImportBatchEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sourceSystem: String,
    val batchRef: String,
    val rowCount: Int,
    val importedCount: Int,
    val duplicateCount: Int,
    val createdAt: Long = System.currentTimeMillis(),
    @ColumnInfo(defaultValue = "") val fileName: String = "",
    @ColumnInfo(defaultValue = "") val channel: String = "",
    val anchorAt: Long? = null,
    val anchorBalanceCents: Long? = null,
    @ColumnInfo(defaultValue = "0") val skippedCount: Int = 0,
    @ColumnInfo(defaultValue = "0") val historicalCount: Int = 0,
    @ColumnInfo(defaultValue = "DONE") val status: String = "DONE",
    @ColumnInfo(defaultValue = "") val appVersion: String = ""
)

/** M3：交易修订历史；保留每次修改前后值，不物理删除。 */
@Entity(
    tableName = "transaction_revisions",
    indices = [Index("txId"), Index(value = ["txId", "seq"])]
)
data class TransactionRevisionEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val txId: Long,
    val seq: Int,
    val at: Long,
    val kind: String,
    val reason: String = "",
    val beforeJson: String = "",
    val afterJson: String = "",
    val impactJson: String = "",
    val actor: String = "local_user"
)
