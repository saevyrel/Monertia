package com.monertia.app.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface AccountDao {
    @Insert
    suspend fun insert(account: AccountEntity): Long

    @Query("SELECT * FROM accounts ORDER BY id")
    suspend fun getAll(): List<AccountEntity>

    @Query("SELECT * FROM accounts WHERE archived = 0 ORDER BY id")
    fun observeAll(): Flow<List<AccountEntity>>

    @Query("SELECT * FROM accounts WHERE id = :id")
    suspend fun getById(id: Long): AccountEntity?

    @Update
    suspend fun update(account: AccountEntity)
}

@Dao
interface AppMetaDao {
    @Query("SELECT * FROM app_meta WHERE key GLOB 'budget.v1.*'")
    suspend fun budgetPreferences(): List<AppMetaEntity>

    @Query("DELETE FROM app_meta WHERE key = :key AND key GLOB 'budget.v1.necessary.*'")
    suspend fun removeBudgetFlag(key: String)

    @Query("SELECT * FROM app_meta WHERE key GLOB 'calendar.v1.*' ORDER BY key")
    suspend fun calendarRules(): List<AppMetaEntity>

    @Query("SELECT value FROM app_meta WHERE `key` = :key LIMIT 1")
    suspend fun get(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: AppMetaEntity)

    @Query("SELECT * FROM app_meta")
    suspend fun getAll(): List<AppMetaEntity>
}

@Dao
interface SnapshotDao {
    @Query("DELETE FROM balance_snapshots WHERE id = :id AND reason = 'IMPORT_ANCHOR'")
    suspend fun removeImportEntry(id: Long): Int

    @Insert
    suspend fun insert(snapshot: BalanceSnapshotEntity): Long

    @Query("SELECT * FROM balance_snapshots ORDER BY asOf ASC, id ASC")
    suspend fun getAll(): List<BalanceSnapshotEntity>

    @Query("SELECT * FROM balance_snapshots WHERE accountId = :accountId ORDER BY asOf DESC, id DESC LIMIT 1")
    suspend fun latestForAccount(accountId: Long): BalanceSnapshotEntity?

    @Query("SELECT * FROM balance_snapshots ORDER BY asOf ASC, id ASC")
    fun observeAll(): Flow<List<BalanceSnapshotEntity>>
}

data class RepaymentHeader(val id: Long, val occurredAt: Long, val cashAccountId: Long?)

@Dao
interface TransactionDao {
    @Query("""
        SELECT t.id, t.occurredAt,
               (SELECT p.accountId FROM postings p WHERE p.txId = t.id AND p.role = 'CASH_LEG' LIMIT 1) AS cashAccountId
        FROM transactions t
        WHERE t.type = 'REPAYMENT' AND t.status = 'POSTED' AND t.reversalOfTxId IS NULL
          AND EXISTS(SELECT 1 FROM postings p WHERE p.txId = t.id AND p.accountId = :product AND p.role = 'CREDIT_LEG')
          AND EXISTS(SELECT 1 FROM credit_repayment_allocations a WHERE a.txId = t.id AND a.status = 'ACTIVE')
        ORDER BY t.occurredAt DESC, t.id DESC LIMIT :limit
    """)
    suspend fun activeRepayments(product: Long, limit: Int): List<RepaymentHeader>

    @Update
    suspend fun updatePosting(posting: PostingEntity)

    @Update
    suspend fun updateAllocation(allocation: AllocationEntity)

    @Insert
    suspend fun insert(tx: TransactionEntity): Long

    @Insert
    suspend fun insertPostings(postings: List<PostingEntity>)

    @Insert
    suspend fun insertAllocations(allocations: List<AllocationEntity>)

    @Query("SELECT * FROM transactions ORDER BY occurredAt DESC, id DESC")
    suspend fun getAll(): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE status = 'POSTED' ORDER BY occurredAt DESC, id DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE status = 'POSTED' ORDER BY occurredAt DESC, id DESC")
    fun observePosted(): Flow<List<TransactionEntity>>

    @Query("SELECT * FROM transactions WHERE status = 'POSTED' AND amountCents = :amount AND occurredAt BETWEEN :start AND :end ORDER BY id")
    suspend fun recoveryCandidates(amount: Long, start: Long, end: Long): List<TransactionEntity>

    @Query("SELECT * FROM transactions WHERE status = 'POSTED' AND occurredAt >= :since ORDER BY occurredAt DESC")
    suspend fun getPostedSince(since: Long): List<TransactionEntity>

    @Query("SELECT * FROM postings")
    suspend fun getAllPostings(): List<PostingEntity>

    @Query("SELECT * FROM postings")
    fun observePostings(): Flow<List<PostingEntity>>

    @Query("SELECT * FROM allocations")
    suspend fun getAllAllocations(): List<AllocationEntity>

    @Query("SELECT * FROM allocations")
    fun observeAllocations(): Flow<List<AllocationEntity>>

    @Query("SELECT * FROM transactions WHERE id = :id")
    suspend fun getById(id: Long): TransactionEntity?

    /** M6.1：某笔原交易（如仍为 POSTED 的原还款）被哪笔反向交易冲销；取最新一笔。 */
    @Query("SELECT * FROM transactions WHERE reversalOfTxId = :originalId AND status = 'POSTED' ORDER BY occurredAt DESC, id DESC LIMIT 1")
    suspend fun getReversalOf(originalId: Long): TransactionEntity?

    @Query("SELECT * FROM postings WHERE txId = :txId")
    suspend fun postingsFor(txId: Long): List<PostingEntity>

    @Query("SELECT * FROM allocations WHERE txId = :txId")
    suspend fun allocationsFor(txId: Long): List<AllocationEntity>

    @Query("SELECT * FROM transactions WHERE type = :type AND status = 'POSTED' AND amountCents = :amountCents ORDER BY occurredAt DESC LIMIT 20")
    suspend fun findPostedByTypeAndAmount(type: String, amountCents: Long): List<TransactionEntity>

    @Query("UPDATE transactions SET status = :status, reversedAt = :reversedAt WHERE id = :id")
    suspend fun updateStatus(id: Long, status: String, reversedAt: Long?)

    @Query("DELETE FROM postings WHERE txId = :txId")
    suspend fun deletePostings(txId: Long)

    @Query("DELETE FROM allocations WHERE txId = :txId")
    suspend fun deleteAllocations(txId: Long)

    @Update
    suspend fun update(tx: TransactionEntity)

    @Query(
        """
        SELECT * FROM transactions
        WHERE (:type IS NULL OR type = :type)
          AND (:typesCsv IS NULL OR instr(',' || :typesCsv || ',', ',' || type || ',') > 0)
          AND (:accountId IS NULL OR EXISTS(SELECT 1 FROM postings p WHERE p.txId = transactions.id AND p.accountId = :accountId))
          AND (:from IS NULL OR occurredAt >= :from)
          AND (:to IS NULL OR occurredAt < :to)
          AND (:minAmount IS NULL OR amountCents >= :minAmount)
          AND (:maxAmount IS NULL OR amountCents <= :maxAmount)
          AND (:includeReversed OR status = 'POSTED')
          AND (:includeHistorical OR historicalOnly = 0)
          AND (:keyword IS NULL OR merchant LIKE :keyword ESCAPE '\' OR note LIKE :keyword ESCAPE '\' OR category LIKE :keyword ESCAPE '\' OR channel LIKE :keyword ESCAPE '\' OR CAST(amountCents AS TEXT) LIKE :keyword ESCAPE '\')
          AND (:lastAt IS NULL OR occurredAt < :lastAt OR (occurredAt = :lastAt AND id < :lastId))
        ORDER BY occurredAt DESC, id DESC
        LIMIT :limit
        """
    )
    suspend fun queryPage(
        type: String?,
        typesCsv: String?,
        accountId: Long?,
        from: Long?,
        to: Long?,
        minAmount: Long?,
        maxAmount: Long?,
        includeReversed: Boolean,
        includeHistorical: Boolean,
        keyword: String?,
        lastAt: Long?,
        lastId: Long?,
        limit: Int
    ): List<TransactionEntity>
}

@Dao
interface FixedCostDao {
    @Query("""SELECT * FROM audit_events WHERE entityType = 'transaction' AND action = 'CREATE'
        AND detail LIKE 'fixed cost credit payment #% actual=%'
        AND entityId IN (SELECT txId FROM allocations WHERE funding = 'CREDIT_DEFERRED' AND fixedCostId IS NULL)""")
    suspend fun legacyCreditPayments(): List<AuditEventEntity>

    // Payments remain linked after a memo edit. Old credit rows have a creation audit but no allocation ID.
    @Query("""SELECT * FROM transactions WHERE historicalOnly = 0
        AND type IN ('EXPENSE_CASH','EXPENSE_CREDIT') AND id IN (
            SELECT txId FROM allocations WHERE fixedCostId = :costId AND funding IN ('FIXED_RESERVE', 'CREDIT_DEFERRED')
            UNION SELECT entityId FROM audit_events WHERE entityType = 'transaction' AND action = 'CREATE'
              AND detail LIKE ('fixed cost credit payment #' || :costId || ' actual=%')
            UNION SELECT paidTxId FROM fixed_costs WHERE id = :costId
        ) ORDER BY id DESC""")
    suspend fun payments(costId: Long): List<TransactionEntity>

    @Query("""SELECT * FROM fixed_costs WHERE paidTxId = :txId OR
        id IN (SELECT fixedCostId FROM allocations WHERE txId = :txId AND funding IN ('FIXED_RESERVE','CREDIT_DEFERRED'))
        OR EXISTS (SELECT 1 FROM audit_events WHERE entityType = 'transaction' AND entityId = :txId AND action = 'CREATE'
            AND detail LIKE ('fixed cost credit payment #' || fixed_costs.id || ' actual=%'))
        LIMIT 1""")
    suspend fun forPayment(txId: Long): FixedCostEntity?

    @Insert
    suspend fun insert(cost: FixedCostEntity): Long

    @Query("SELECT * FROM fixed_costs ORDER BY dueAt, id")
    suspend fun getAll(): List<FixedCostEntity>

    @Query("SELECT * FROM fixed_costs ORDER BY dueAt, id")
    fun observeAll(): Flow<List<FixedCostEntity>>

    @Query("SELECT * FROM fixed_costs WHERE id = :id")
    suspend fun getById(id: Long): FixedCostEntity?

    @Update
    suspend fun update(cost: FixedCostEntity)
}

@Dao
interface CycleDao {
    @Insert
    suspend fun insert(cycle: BudgetCycleEntity): Long

    @Query("SELECT * FROM budget_cycles ORDER BY id DESC LIMIT 1")
    suspend fun latest(): BudgetCycleEntity?

    @Query("SELECT * FROM budget_cycles ORDER BY id DESC LIMIT 1")
    fun observeLatest(): Flow<BudgetCycleEntity?>

    @Update
    suspend fun update(cycle: BudgetCycleEntity)

    @Query("SELECT * FROM budget_cycles ORDER BY startEpochDay DESC, id DESC")
    suspend fun getAll(): List<BudgetCycleEntity>

    @Query("SELECT * FROM budget_cycles WHERE status = 'ACTIVE' ORDER BY id DESC LIMIT 1")
    suspend fun latestActive(): BudgetCycleEntity?
}

@Dao
interface DayPlanDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(plan: DayPlanEntity): Long

    @Query("SELECT * FROM day_plans WHERE cycleId = :cycleId AND epochDay = :epochDay LIMIT 1")
    suspend fun get(cycleId: Long, epochDay: Long): DayPlanEntity?

    @Query("SELECT * FROM day_plans WHERE cycleId = :cycleId AND epochDay = :epochDay LIMIT 1")
    fun observe(cycleId: Long, epochDay: Long): Flow<DayPlanEntity?>

    @Query("SELECT * FROM day_plans WHERE cycleId = :cycleId ORDER BY epochDay")
    suspend fun getForCycle(cycleId: Long): List<DayPlanEntity>
}

@Dao
interface EmergencyDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertFund(fund: EmergencyFundEntity)

    @Query("SELECT * FROM emergency_fund WHERE id = 1")
    suspend fun getFund(): EmergencyFundEntity?

    @Query("SELECT * FROM emergency_fund WHERE id = 1")
    fun observeFund(): Flow<EmergencyFundEntity?>

    @Insert
    suspend fun insertEvent(event: EmergencyEventEntity): Long

    @Query("SELECT * FROM emergency_events ORDER BY at, id")
    suspend fun getEvents(): List<EmergencyEventEntity>

    @Query("SELECT * FROM emergency_events ORDER BY at, id")
    fun observeEvents(): Flow<List<EmergencyEventEntity>>
}

data class PlatformRecord(val packageName: String, val receivedAt: Long, val status: String)

@Dao
interface NotificationDao {
    // 仅以最近两笔仍有效的人工确认作为依据，自动记账不能强化自己的猜测。
    @Query("""SELECT t.fundingAccountId FROM notification_records n
        JOIN pending_events p ON p.notificationId = n.id AND p.resolvedTxId = n.linkedTxId
        JOIN transactions t ON t.id = n.linkedTxId
        WHERE n.packageName = :pkg AND n.parseMerchant = :merchant AND n.status = 'LINKED'
        AND n.parseChannel = :channel AND n.txKindHint = 'CASH_EXPENSE' AND n.directionHint = 'EXPENSE'
        AND p.status = 'CONFIRMED' AND t.source = 'PENDING_CONFIRM' AND t.status = 'POSTED'
        AND t.type = 'EXPENSE_CASH' AND t.currency = 'CNY' AND t.fundingAccountId IS NOT NULL
        AND t.amountCents = n.parseAmountCents AND t.reversedAt IS NULL AND t.historicalOnly = 0
        AND t.occurredAt BETWEEN :since AND :before AND t.fundingStatus = 'CONFIRMED'
        GROUP BY t.id ORDER BY t.createdAt DESC, t.id DESC LIMIT 2""")
    suspend fun recentMerchantChoices(pkg: String, merchant: String, channel: String,
        since: Long, before: Long): List<Long>

    @Query("""
        SELECT * FROM notification_records WHERE id IN (
            SELECT notificationId FROM pending_events WHERE resolvedTxId IS NULL
                AND status NOT IN ('DISMISSED', 'EXPIRED') AND notificationId IS NOT NULL
        ) ORDER BY id
    """)
    suspend fun openPendingNotifications(): List<NotificationRecordEntity>

    @Query("""
        SELECT packageName, receivedAt, status FROM notification_records
        WHERE id IN (
            SELECT MAX(n.id) FROM notification_records n
            JOIN (SELECT packageName, MAX(receivedAt) AS latest FROM notification_records GROUP BY packageName) t
              ON n.packageName = t.packageName AND n.receivedAt = t.latest
            GROUP BY n.packageName
        ) ORDER BY receivedAt DESC, id DESC
    """)
    fun observeLatestByPackage(): Flow<List<PlatformRecord>>


    @Insert
    suspend fun insert(record: NotificationRecordEntity): Long

    @Update
    suspend fun update(record: NotificationRecordEntity)

    @Query("SELECT * FROM notification_records WHERE deliveryKey = :deliveryKey LIMIT 1")
    suspend fun findByDeliveryKey(deliveryKey: String): NotificationRecordEntity?

    @Query("""SELECT * FROM notification_records WHERE packageName = :pkg AND externalId = :ref
        AND directionHint = :direction AND parseCurrency = :currency AND parseAmountCents = :amount
        AND postTime BETWEEN :start AND :end ORDER BY id DESC LIMIT 1""")
    suspend fun samePayment(pkg: String, ref: String, direction: String, currency: String,
        amount: Long, start: Long, end: Long): NotificationRecordEntity?

    @Query("SELECT * FROM notification_records WHERE notificationKey = :key AND packageName = :pkg ORDER BY postTime DESC, id DESC LIMIT 1")
    suspend fun findByNotificationKey(key: String, pkg: String): NotificationRecordEntity?

    @Query("SELECT * FROM notification_records WHERE packageName = :pkg AND postTime = :at AND contentHash = :hash LIMIT 1")
    suspend fun samePosting(pkg: String, at: Long, hash: String): NotificationRecordEntity?

    @Query("SELECT * FROM notification_records WHERE contentHash = :contentHash ORDER BY receivedAt DESC LIMIT 10")
    suspend fun findByContentHash(contentHash: String): List<NotificationRecordEntity>

    @Query("SELECT * FROM notification_records WHERE id = :id")
    suspend fun getById(id: Long): NotificationRecordEntity?

    @Query("SELECT * FROM notification_records ORDER BY receivedAt DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<NotificationRecordEntity>

    @Query("SELECT * FROM notification_records ORDER BY receivedAt DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<NotificationRecordEntity>>

    @Query("SELECT * FROM notification_records WHERE status IN ('PENDING','AMBIGUOUS','UNPROCESSED') ORDER BY receivedAt DESC")
    suspend fun getUnresolved(): List<NotificationRecordEntity>

    @Query("UPDATE notification_records SET linkedTxId = :txId, status = :status, updatedAt = :at WHERE id = :id")
    suspend fun linkToTx(id: Long, txId: Long, status: String, at: Long)

    @Query("SELECT * FROM notification_records WHERE linkedTxId = :txId ORDER BY receivedAt DESC")
    suspend fun getByLinkedTx(txId: Long): List<NotificationRecordEntity>

    @Query("SELECT * FROM notification_records ORDER BY receivedAt DESC")
    suspend fun getAll(): List<NotificationRecordEntity>
}

@Dao
interface TxSourceDao {
    @Insert
    suspend fun insert(source: TxSourceEntity): Long

    @Query("SELECT * FROM tx_sources WHERE txId = :txId")
    suspend fun getForTx(txId: Long): List<TxSourceEntity>

    @Query("SELECT * FROM tx_sources WHERE txId = :txId")
    fun observeForTx(txId: Long): Flow<List<TxSourceEntity>>

    @Query("SELECT * FROM tx_sources WHERE notificationId = :notificationId")
    suspend fun getForNotification(notificationId: Long): List<TxSourceEntity>

    @Query("SELECT * FROM tx_sources")
    suspend fun getAll(): List<TxSourceEntity>

    /** M6 账务纠正：把来源记录从被撤销的旧交易移到合并后的新转账（不删历史，只改归属）。 */
    @Query("UPDATE tx_sources SET txId = :txId, linkedAt = :linkedAt WHERE id = :id")
    suspend fun repoint(id: Long, txId: Long, linkedAt: Long)

    /** M6 账务纠正：合并来源时去掉重复来源行（同一通知/同一 role 只保留一条）。 */
    @Query("DELETE FROM tx_sources WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Dao
interface PendingDao {
    @Query("""SELECT * FROM pending_events WHERE notificationId = :id OR id IN
        (SELECT pendingEventId FROM amount_evidence WHERE rawRef = :ref)
        ORDER BY CASE WHEN notificationId = :id THEN 0 ELSE 1 END, id DESC LIMIT 1""")
    suspend fun captureOwner(id: Long, ref: String): PendingEventEntity?

    @Query("SELECT * FROM pending_events WHERE knownAmountCents = :amount AND occurredAt BETWEEN :start AND :end ORDER BY id")
    suspend fun recoveryCandidates(amount: Long, start: Long, end: Long): List<PendingEventEntity>

    @Insert
    suspend fun insert(event: PendingEventEntity): Long

    @Update
    suspend fun update(event: PendingEventEntity)

    @Query("SELECT * FROM pending_events ORDER BY discoveredAt DESC")
    suspend fun getAll(): List<PendingEventEntity>

    @Query("SELECT * FROM pending_events WHERE status NOT IN ('CONFIRMED','DISMISSED','EXPIRED') ORDER BY discoveredAt DESC")
    fun observeOpen(): Flow<List<PendingEventEntity>>

    @Query("SELECT * FROM pending_events WHERE id = :id")
    suspend fun getById(id: Long): PendingEventEntity?

    @Query("SELECT * FROM pending_events WHERE notificationId = :notificationId AND status NOT IN ('CONFIRMED','DISMISSED','EXPIRED') LIMIT 1")
    suspend fun findOpenForNotification(notificationId: Long): PendingEventEntity?

    @Insert
    suspend fun insertEvidence(evidence: AmountEvidenceEntity): Long

    @Query("SELECT * FROM amount_evidence WHERE pendingEventId = :pendingId ORDER BY createdAt")
    suspend fun evidenceFor(pendingId: Long): List<AmountEvidenceEntity>

    @Query("SELECT * FROM amount_evidence ORDER BY createdAt")
    suspend fun getAllEvidence(): List<AmountEvidenceEntity>
}

@Dao
interface ExternalRefDao {
    @Update
    suspend fun updateReference(ref: ExternalRefEntity)

    @Query("UPDATE external_refs SET txId = :txId WHERE id = :id")
    suspend fun moveToTransaction(id: Long, txId: Long)

    @Query("DELETE FROM external_refs WHERE id = :id")
    suspend fun removeImportEntry(id: Long): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(ref: ExternalRefEntity): Long

    @Query("SELECT * FROM external_refs WHERE sourceSystem = :sourceSystem AND accountId = :accountId AND externalId = :externalId LIMIT 1")
    suspend fun find(sourceSystem: String, accountId: Long?, externalId: String): ExternalRefEntity?

    @Query("SELECT * FROM external_refs")
    suspend fun getAll(): List<ExternalRefEntity>
}

@Dao
interface AuditDao {
    // 只认每条待确认最后一次操作，避免解除后再次入账、合并时复活旧关联。
    @Query("""SELECT * FROM audit_events WHERE id IN (
        SELECT MAX(id) FROM audit_events WHERE entityType = 'pending' GROUP BY entityId
    ) AND action = 'PENDING_CONFIRM' AND detail LIKE 'linked existing tx %' ORDER BY id DESC""")
    suspend fun inboxLinks(): List<AuditEventEntity>

    @Insert
    suspend fun insert(event: AuditEventEntity): Long

    @Query("SELECT * FROM audit_events ORDER BY at DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<AuditEventEntity>>

    @Query("SELECT * FROM audit_events ORDER BY at DESC LIMIT :limit")
    suspend fun getRecent(limit: Int): List<AuditEventEntity>

    @Query("SELECT * FROM audit_events WHERE entityType = :entityType AND entityId = :entityId ORDER BY at DESC")
    suspend fun forEntity(entityType: String, entityId: Long): List<AuditEventEntity>
}

@Dao
interface ImportBatchDao {
    @Query("DELETE FROM import_batches WHERE id = :id")
    suspend fun removeImportEntry(id: Long): Int

    @Insert
    suspend fun insert(batch: ImportBatchEntity): Long

    @Query("SELECT * FROM import_batches WHERE sourceSystem = :sourceSystem AND batchRef = :batchRef LIMIT 1")
    suspend fun find(sourceSystem: String, batchRef: String): ImportBatchEntity?

    @Query("SELECT * FROM import_batches ORDER BY createdAt DESC, id DESC")
    suspend fun getAll(): List<ImportBatchEntity>

    @Update
    suspend fun update(batch: ImportBatchEntity)
}

@Dao
interface TransactionRevisionDao {
    @Insert
    suspend fun insert(revision: TransactionRevisionEntity): Long

    @Query("SELECT * FROM transaction_revisions WHERE txId = :txId ORDER BY seq, id")
    suspend fun forTx(txId: Long): List<TransactionRevisionEntity>

    @Query("SELECT COALESCE(MAX(seq), 0) + 1 FROM transaction_revisions WHERE txId = :txId")
    suspend fun nextSeq(txId: Long): Int
}
