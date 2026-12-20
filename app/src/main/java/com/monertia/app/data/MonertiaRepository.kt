package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.budget.BudgetEngine
import com.monertia.core.budget.CashflowBudgetEngine
import com.monertia.core.credit.CreditEngine
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import com.monertia.core.notification.*
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId

/**
 * Monertia M1 持久化门面。
 * 所有写路径在 Room 事务内完成；账务计算统一委托给 :core，UI/服务只读 DashboardState。
 */
class MonertiaRepository(
    internal val db: MonertiaDatabase,
    internal val zone: ZoneId = ZoneId.systemDefault()
) {
    /** 只在来源页面订阅，独立于首页最近 60 条记录。多个别名按最新记录归入同一平台。 */
    internal fun platformHistory() = db.notificationDao().observeLatestByPackage().map { rows ->
        buildMap<NotificationPlatform, Pair<Long, NotificationRecordStatus>> {
            for (row in rows) {
                val source = NotificationPlatform.resolve(row.packageName) ?: continue
                if (containsKey(source)) continue
                val status = NotificationRecordStatus.entries.find { it.name == row.status }
                    ?: NotificationRecordStatus.UNPROCESSED
                put(source, row.receivedAt to status)
            }
        }
    }

    private val parser = NotificationParser()
    private val refreshMutex = Mutex()
    // Only this instance can authorize a reviewed legacy retraction. Never persist a cached approval.
    @Volatile internal var legacySnapshotProof: LegacySnapshotProof? = null
    /** 自动发现确认/撤销串行化：重复点击或并发确认只记一笔（幂等）。 */
    private val creditDiscoveryMutex = Mutex()
    private val _dashboard = MutableStateFlow(DashboardState())
    val dashboard: StateFlow<DashboardState> = _dashboard.asStateFlow()
    @Volatile private var pendingRecalcReason: String = ""

    companion object {
        const val CASH_WECHAT = "微信零钱"
        const val CASH_ALIPAY = "支付宝余额"
        const val CASH_BANK = "银行卡"
        const val CASH_CASH = "现金"
        const val CREDIT_HUABEI = "花呗"
        const val CREDIT_BAITIAO = "白条"
        const val CREDIT_MEITUAN = "美团月付"
        val CASH_NAMES = listOf(CASH_WECHAT, CASH_ALIPAY, CASH_BANK, CASH_CASH)
        val CREDIT_NAMES = listOf(CREDIT_HUABEI, CREDIT_BAITIAO, CREDIT_MEITUAN)
        private const val PENDING_TTL_MS = 7L * 24 * 60 * 60 * 1000
        const val META_ONBOARDING = "onboarding_completed"
        const val META_CREDIT_COMPLETENESS = "credit_completeness"
        const val META_DEFAULT_ACCOUNT = "default_account_id"
        const val META_LEDGER_NAME = "ledger_name"
        const val META_OVERVIEW_CONFIRMED = "credit_overview_confirmed"
        const val META_COVERAGE_DAYS = "coverage_days"
        const val META_NEXT_INCOME_DATE = "next_income_date"
        const val META_BUDGET_POLICY = "budget_policy"
        const val META_LAST_RECONCILE = "last_reconcile_at"
        const val META_REMINDER_MINIMUM = "reminder_minimum_cents"
        const val META_RECEIPT_ENABLED = "auto_receipt_enabled"
        const val META_HIDE_AMOUNTS = "hide_amounts"
        /** AppMeta 键前缀：产品键 → 已确认关联的信用账户 id（确认一次后复用）。 */
        const val META_PRODUCT_MAP_PREFIX = "m6_product_map:"
        const val DEFAULT_CASH_NAME = "我的现金"
    }

    // ------------------------------------------------------------- 生命周期

    suspend fun refresh(now: Long = System.currentTimeMillis()) {
        refreshMutex.withLock {
            // M6.1：普通月付跨月/到期自动出账（只对已设规则的产品；幂等；不在 preview 路径触发）。
            // 若异常历史库存在 64 位金额溢出，跳过自动出账让下方降级告警与健康检查仍可安全展示。
            try {
                m6AutoIssueDueBills(now)
            } catch (_: ArithmeticException) {
            }
            val recalcReason = pendingRecalcReason
            pendingRecalcReason = ""
            val data = db.withTransaction { loadAll() }
            val calendar = data.calendar(now,zone)
            val onboarded = db.appMetaDao().get(META_ONBOARDING) == "true"
            val creditInputs = loadCreditInputs(now)
            var overflowDetected = false
            val creditResult = try {
                CreditEngine.evaluate(creditInputs)
            } catch (_: ArithmeticException) {
                overflowDetected = true
                null
            }
            val creditCompleteness = (creditResult?.state ?: CreditState.INCOMPLETE).toAppCompleteness()
            val defaultAccountId = db.appMetaDao().get(META_DEFAULT_ACCOUNT)?.toLongOrNull()
            val accountViews = data.accounts.map { account ->
                val balBig = LedgerEngine.balanceBigAt(account.id, data.snapshots, data.transactions, now)
                if (!SafeMoneyMath.isWithinLongRange(balBig)) overflowDetected = true
                AccountView(
                    id = account.id, name = account.name, kind = account.kind,
                    type = if (account.kind == AccountKind.CREDIT) ManageAccountType.OTHER
                    else ManageAccountType.fromKey(account.accountType),
                    balanceCents = SafeMoneyMath.toLongSaturated(balBig),
                    isDefault = account.id == defaultAccountId,
                    archived = account.archived
                )
            }
            if (!onboarded) {
                _dashboard.value = DashboardState(
                    onboarded = false, loadedAt = now, accounts = data.accounts,
                    accountViews = accountViews, creditCompleteness = creditCompleteness,
                    defaultAccountId = defaultAccountId, credit = creditResult,
                    creditOverviewConfirmed = creditInputs.overviewConfirmed, coverageDays = creditInputs.coverageDays,
                    nextIncomeDateEpochDay = creditInputs.nextIncomeDateEpochDay, preferences = data.preferences,
                    useMerchantPreference = db.appMetaDao().get(MERCHANT_PREFERENCE) == "true",
                    reminderMinimumCents = db.appMetaDao().get(META_REMINDER_MINIMUM)?.toLongOrNull()
                        ?.takeIf { it >= 0 } ?: 0L,
                    receiptEnabled = db.appMetaDao().get(META_RECEIPT_ENABLED) != "false",
                    hideAmounts = db.appMetaDao().get(META_HIDE_AMOUNTS) == "true"
                )
                return
            }
            val epochDay = TimeX.epochDay(now, zone)
            val cycle = data.cycle
            // M6：临时预留与上一次参考额度轨迹（仅展示/原因推断用，不参与账务）。
            val tempReserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES))
            val previousTrace = db.appMetaDao().get(META_BUDGET_TRACE)?.let { BudgetTrace.decode(it) }
            val rawBudget = if (data.accounts.isEmpty() || calendar.damaged || data.preferences.damaged) {
                null
            } else if (overflowDetected) {
                BudgetSnapshot(
                    status = BudgetStatus.ESTIMATED,
                    cycleId = cycle?.id,
                    epochDay = epochDay,
                    daysLeft = 0,
                    cashCents = 0L,
                    creditNetCents = 0L,
                    availableCents = 0L,
                    emergencyCents = 0L,
                    reserveCents = 0L,
                    freeCents = 0L,
                    planCents = 0L,
                    spentCents = 0L,
                    remainingCents = 0L,
                    plan = null,
                    planIsNew = false,
                    recalcRequired = false,
                    creditAccounts = emptyList(),
                    message = "账本存在超出安全范围的异常金额，已暂停自动预算计算；请前往「设置 → 账本健康检查」核对，或从「备份与隐私」恢复快照。"
                )
            } else {
                val planEntity = cycle?.let { db.dayPlanDao().get(it.id, epochDay) }
                try {
                    CashflowBudgetEngine.evaluate(
                        CashflowBudgetEngine.Inputs(
                            accounts = data.accounts,
                            snapshots = data.snapshots,
                            transactions = calendar.budgetTransactions().filter { !it.historicalOnly },
                            emergency = data.emergency,
                            fixedCosts = calendar.budgetRows(data.fixedCosts,data.cycle,zone),
                            cycle = cycle,
                            existingPlan = planEntity?.toDomain(),
                            credit = creditInputs,
                            now = now,
                            zone = zone,
                            recalcReason = recalcReason,
                            tempReserves = tempReserves,
                            previousTrace = previousTrace,
                            forward = data.preferences.context(calendar)
                        )
                    )
                } catch (_: ArithmeticException) {
                    BudgetSnapshot(
                        status = BudgetStatus.ESTIMATED,
                        cycleId = cycle?.id,
                        epochDay = epochDay,
                        daysLeft = 0,
                        cashCents = 0L,
                        creditNetCents = 0L,
                        availableCents = 0L,
                        emergencyCents = 0L,
                        reserveCents = 0L,
                        freeCents = 0L,
                        planCents = 0L,
                        spentCents = 0L,
                        remainingCents = 0L,
                        plan = null,
                        planIsNew = false,
                        recalcRequired = false,
                        creditAccounts = emptyList(),
                        message = "账本存在超出安全范围的异常金额，已暂停自动预算计算；请前往「设置 → 账本健康检查」核对，或从「备份与隐私」恢复快照。"
                    )
                }
            }
            val budget = rawBudget
            if (cycle != null && budget != null &&
                (budget.status == BudgetStatus.ACTIVE || budget.status == BudgetStatus.ESTIMATED) &&
                budget.plan != null
            ) {
                val existingEntity = db.dayPlanDao().get(cycle.id, epochDay)
                val newPlan = budget.plan!!
                val needPersist = existingEntity == null ||
                    existingEntity.planCents != newPlan.planCents ||
                    existingEntity.baselineAt != newPlan.baselineAt ||
                    existingEntity.lastRecalcReason != newPlan.lastRecalcReason ||
                    existingEntity.recalcCount != newPlan.recalcCount
                if (needPersist) {
                    db.dayPlanDao().upsert(newPlan.copy(id = existingEntity?.id ?: 0, cycleId = cycle.id).toEntity())
                }
                // M6：持久化本次参考额度轨迹，供下一次刷新推断“跨日/还款/退款/消费/目标日”等变化原因。
                db.appMetaDao().upsert(
                    AppMetaEntity(META_BUDGET_TRACE, BudgetTrace.fromSnapshot(budget).encode())
                )
            }
            val txById = data.transactions.associateBy { it.id }
            // M6.1：撤销还款保留原还款（POSTED）并追加反向交易（reversalOfTxId=原交易）。最近 30 条里若只有反向交易、
            // 原交易在 30 条之外，也按 txById 补出原交易时间/类型，供首页同日折叠、跨日正向展示与账本/详情配对。
            val reversalByOriginal = data.transactions
                .filter { it.reversalOfTxId != null && it.status == TxStatus.POSTED }
                .sortedWith(compareBy({ it.occurredAt }, { it.id }))
                .associateBy { it.reversalOfTxId!! }
            val txItems = data.transactionEntities.mapNotNull { entity ->
                val domain = txById[entity.id] ?: return@mapNotNull null
                if (domain.status != TxStatus.POSTED || domain.historicalOnly) return@mapNotNull null
                val reversalOf = domain.reversalOfTxId?.let { txById[it] }
                val reversedBy = if (domain.reversalOfTxId == null) reversalByOriginal[domain.id] else null
                TxListItem(
                    id = entity.id,
                    type = domain.type,
                    amountCents = domain.amountCents,
                    merchant = domain.merchant,
                    channel = domain.channel,
                    category = domain.category,
                    occurredAt = domain.occurredAt,
                    status = domain.status,
                    fundingLabels = domain.allocations.map { it.funding.name }.distinct(),
                    sourceCount = data.sources.count { it.txId == domain.id },
                    note = domain.note,
                    historicalOnly = domain.historicalOnly,
                    editedAt = domain.editedAt,
                    source = domain.source.name,
                    reversalOfTxId = domain.reversalOfTxId,
                    reversalOfOccurredAt = reversalOf?.occurredAt,
                    reversalOfType = reversalOf?.type,
                    reversedByTxId = reversedBy?.id,
                    reversedByOccurredAt = reversedBy?.occurredAt
                )
            }.sortedByDescending { it.occurredAt }.take(30)

            val evidence = db.pendingDao().getAllEvidence().groupBy { it.pendingEventId }
            val closedPendingStatus = setOf(PendingStatus.CONFIRMED, PendingStatus.DISMISSED, PendingStatus.EXPIRED)
            val allPendingViews = data.pending.map { p ->
                PendingView(
                    id = p.id, kind = p.kind, status = p.status, title = p.title, text = p.text,
                    counterparty = p.counterparty, sourcePackage = p.sourcePackage,
                    occurredAt = p.occurredAt, discoveredAt = p.discoveredAt,
                    amountCents = evidence[p.id]?.lastOrNull { it.amountCents != null }?.amountCents
                        ?: p.knownAmountCents,
                    directionHint = p.directionHint,
                    evidenceCount = evidence[p.id]?.size ?: 0,
                    relatedTxId = p.relatedTxId,
                    suggestedAccountId = p.suggestedAccountId,
                    resolvedTxId = p.resolvedTxId,
                    note = p.note
                )
            }
            val pendingViews = allPendingViews.filter { it.status !in closedPendingStatus }
            val notificationViews = data.notificationEntities.take(50).map { it.toDomain() }.map { n ->
                NotificationView(
                    id = n.id, packageName = n.packageName, title = n.title, text = n.text,
                    parseKind = n.parse.kind, amountCents = n.parse.amountCents, status = n.status,
                    linkedTxId = n.linkedTxId, receivedAt = n.receivedAt, postTime = n.postTime,
                    deliveryCount = n.deliveryCount, updateVersion = n.updateVersion
                )
            }
            _dashboard.value = DashboardState(
                onboarded = true,
                loadedAt = now,
                budget = budget,
                accounts = data.accounts,
                accountViews = accountViews,
                creditCompleteness = creditCompleteness,
                defaultAccountId = defaultAccountId,
                recentTransactions = txItems,
                pending = pendingViews,
                notifications = notificationViews,
                cycle = data.cycle,
                emergency = data.emergency,
                fixedCosts = data.fixedCosts,
                storedReserves = tempReserves,
                calendar = calendar,
                todayNetExpenseCents = try {
                    com.monertia.core.insights.todayNetExpense(calendar.transactions, now, zone)
                } catch (_: ArithmeticException) { null },
                habits = habitOptions(),
                feeTxIds = creditInputs.feeLinks.filter { it.status == CreditRecordStatus.ACTIVE }.map { it.txId }.toSet(),
                preferences = data.preferences,
                lastNotificationAt = data.notificationEntities.maxOfOrNull { it.receivedAt },
                lastCaptureMessage = "",
                credit = creditResult,
                creditOverviewConfirmed = creditInputs.overviewConfirmed,
                coverageDays = creditInputs.coverageDays,
                nextIncomeDateEpochDay = creditInputs.nextIncomeDateEpochDay,
                pendingHistory = allPendingViews,
                cycles = db.cycleDao().getAll().map { it.toDomain() },
                lastReconcileAt = db.appMetaDao().get(META_LAST_RECONCILE)?.toLongOrNull(),
                useMerchantPreference = db.appMetaDao().get(MERCHANT_PREFERENCE) == "true",
                reminderMinimumCents = db.appMetaDao().get(META_REMINDER_MINIMUM)?.toLongOrNull()
                    ?.takeIf { it >= 0 } ?: 0L,
                receiptEnabled = db.appMetaDao().get(META_RECEIPT_ENABLED) != "false",
                hideAmounts = db.appMetaDao().get(META_HIDE_AMOUNTS) == "true",
                budgetSkipped = data.cycle == null
            )
        }
    }

    /** M3：写操作后带原因刷新，用于额度变化解释；原因不参与财务计算。 */
    suspend fun refreshWithReason(reason: String, now: Long = System.currentTimeMillis()) {
        pendingRecalcReason = reason
        refresh(now)
    }

    /**
     * M5：记一笔前的真实预演。用同一引擎把“假设交易”代入当前账本做一次 dry-run，
     * 不写入数据库、不落 day_plan；UI 只展示返回的引擎结果。
     * 仅支持今天的现金/信用/收入/转账；补记到过去时 UI 不显示伪精确数字。
     */
    suspend fun previewQuickAdd(
        kind: String,
        amountCents: Long,
        accountId: Long,
        occurredAt: Long = System.currentTimeMillis(),
        toAccountId: Long? = null,
        necessary: Boolean = false
    ): QuickAddPreview? {
        if (amountCents <= 0) return null
        val now = System.currentTimeMillis()
        val today = TimeX.epochDay(now, zone)
        val occurredDay = TimeX.epochDay(occurredAt, zone)
        if (occurredDay != today) return null
        val data = loadAll()
        val cycle = data.cycle ?: return null
        val before = _dashboard.value.budget ?: return null
        val creditInputs = loadCreditInputs(now)
        val synthetic: LedgerTransaction = when (kind) {
            "EXPENSE" -> Transactions.expenseCash(
                amountCents = amountCents, cashAccountId = accountId,
                allocations = listOf(Transactions.dailyAllocation(amountCents)),
                occurredAt = occurredAt, merchant = "预演", note = ""
            )
            "INCOME" -> Transactions.income(amountCents, accountId, occurredAt, merchant = "预演")
            "TRANSFER" -> {
                val to = toAccountId ?: return null
                Transactions.transfer(amountCents, accountId, to, occurredAt)
            }
            "CREDIT" -> Transactions.expenseCredit(
                amountCents = amountCents, creditAccountId = accountId,
                allocations = listOf(Allocation(funding = Funding.DAILY, amountCents = amountCents)),
                occurredAt = occurredAt, merchant = "预演", note = ""
            )
            else -> return null
        }.copy(id = -9_000_000L - amountCents)
        val epochDay = today
        val planEntity = db.dayPlanDao().get(cycle.id, epochDay)
        val tempReserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES))
        val calendar = data.calendar(now,zone)
        val after = CashflowBudgetEngine.evaluate(
            CashflowBudgetEngine.Inputs(
                accounts = data.accounts,
                snapshots = data.snapshots,
                transactions = calendar.budgetTransactions().filter { !it.historicalOnly } + synthetic,
                emergency = data.emergency,
                fixedCosts = calendar.budgetRows(data.fixedCosts,data.cycle,zone),
                cycle = cycle,
                existingPlan = planEntity?.toDomain(),
                credit = if (data.preferences.settings == null) creditInputs else creditInputs.copy(transactions = creditInputs.transactions + synthetic),
                now = now,
                zone = zone,
                recalcReason = "",
                tempReserves = tempReserves,
                forward = data.preferences.context(calendar)?.let {
                    if (necessary) it.copy(necessary = it.necessary + synthetic.id) else it
                }
            )
        )
        return QuickAddPreview(
            kind = kind, amountCents = amountCents,
            remainingBeforeCents = if (before.forward != null) before.m6TodayRemainingCents else before.remainingCents,
            remainingAfterCents = if (after.forward != null) after.m6TodayRemainingCents else after.remainingCents,
            planBeforeCents = if (before.forward != null) before.m6ReferenceQuotaCents else before.planCents,
            planAfterCents = if (after.forward != null) after.m6ReferenceQuotaCents else after.planCents,
            runwayBeforeDays = before.runwayDays,
            runwayAfterDays = after.runwayDays,
            runwayBeforeEndEpochDay = before.runwayToEpochDay,
            runwayAfterEndEpochDay = after.runwayToEpochDay,
            isToday = true
        )
    }

    /**
     * M5：消费情景预演（每天多/少花 N 元）。仅用引擎给出的跑道资金与现金日均求约数；
     * 不写入账本，真实日期口径与引擎一致（最后可用日 = 今天 + 天数 − 1）。
     */
    suspend fun previewRunwayPace(
        deltaPerDayCents: Long,
        now: Long = System.currentTimeMillis()
    ): RunwayPacePreview? {
        val b = _dashboard.value.budget ?: return null
        if (b.runwayDays == null || b.status != BudgetStatus.ACTIVE && b.status != BudgetStatus.ESTIMATED) return null
        val burn = b.runwayBurnDailyCents
        val newBurn = Math.addExact(burn, deltaPerDayCents)
        val aPlan = b.runwayFundsCents
        if (newBurn <= 0L) return null
        val days = if (aPlan <= 0L) 0 else (aPlan / newBurn).coerceIn(0L, 36500L).toInt()
        val today = TimeX.epochDay(now, zone)
        return RunwayPacePreview(
            deltaPerDayCents = deltaPerDayCents,
            burnDailyCents = newBurn,
            runwayDays = days,
            runwayEndEpochDay = if (days <= 0) today else today + days - 1L
        )
    }

    /** 与跑道同源，排除未来记录、历史导入以及已归属周期收付的分配。 */
    suspend fun dailyCashSeries(days: Int = 5, now: Long = System.currentTimeMillis()): List<Long> = db.withTransaction {
        val inputs = loadAll().calendar(now, zone).budgetTransactions()
        CashflowBudgetEngine.cashSeries(inputs, days.coerceIn(1, 14), now, zone)
    }

    suspend fun onboard(config: OnboardingConfig): Long {
        require(config.supportDays >= 1) { "支撑天数必须 >= 1" }
        val cycleId = db.withTransaction {
            require(db.accountDao().getAll().isEmpty()) { "已存在账户，不能重复初始化" }
            val now = config.now
            val day = TimeX.epochDay(now, zone)
            val created = mutableMapOf<String, Long>()
            for (name in CASH_NAMES) {
                val balance = config.cashBalances[name] ?: 0L
                val id = db.accountDao().insert(
                    AccountEntity(name = name, kind = AccountKind.CASH.name, createdAt = now)
                )
                db.snapshotDao().insert(
                    BalanceSnapshotEntity(
                        accountId = id, asOf = now, balanceCents = balance,
                        reason = SnapshotReason.INITIAL.name, createdAt = now
                    )
                )
                created[name] = id
            }
            for (name in CREDIT_NAMES) {
                val outstanding = config.creditOutstanding[name] ?: 0L
                val id = db.accountDao().insert(
                    AccountEntity(name = name, kind = AccountKind.CREDIT.name, createdAt = now)
                )
                db.creditProfileDao().insert(
                    CreditProfileEntity(
                        accountId = id,
                        productType = when (name) {
                            CREDIT_HUABEI -> "HUABEI"
                            CREDIT_BAITIAO -> "BAITIAO"
                            CREDIT_MEITUAN -> "MEITUAN"
                            else -> "LEGACY"
                        },
                        displayName = name, legacy = true, createdAt = now, updatedAt = now
                    )
                )
                db.snapshotDao().insert(
                    BalanceSnapshotEntity(
                        accountId = id, asOf = now, balanceCents = -outstanding,
                        reason = SnapshotReason.INITIAL.name, note = "信用待还 $outstanding 分", createdAt = now
                    )
                )
                created[name] = id
            }
            val cycleId = db.cycleDao().insert(
                BudgetCycleEntity(
                    startEpochDay = day, endEpochDay = day + config.supportDays - 1, createdAt = now
                )
            )
            val cashTotal = CASH_NAMES.sumExactOf { config.cashBalances[it] ?: 0L }
            val creditTotal = CREDIT_NAMES.sumExactOf { config.creditOutstanding[it] ?: 0L }
            require(config.emergencyInitialCents >= 0) { "应急资金不能为负" }
            require(config.emergencyTargetCents >= 0) { "应急资金目标不能为负" }
            // 初始化不能用“应急资金不得超过可支配资金”阻止用户建立账本：
            // 信用负债可能使可支配资金为负，这是真实财务状况；预算会显示负值/待完善，
            // 而不是要求用户虚构余额或删除负债。E/R/U 的守恒由 BudgetEngine 统一计算。
            db.emergencyDao().upsertFund(
                EmergencyFundEntity(
                    targetCents = config.emergencyTargetCents,
                    initialBalanceCents = config.emergencyInitialCents,
                    initialAt = now
                )
            )
            for (reserve in config.fixedReserves) {
                db.fixedCostDao().insert(
                    FixedCostEntity(
                        cycleId = cycleId, name = reserve.name, plannedCents = reserve.amountCents
                    )
                )
            }
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "onboarding",
                    detail = "initial cash=$cashTotal credit=$creditTotal days=${config.supportDays}"
                )
            )
            // 旧版一次性完整表单：用户已经填写信用欠款，视为完整；新用户走 quickStart/confirmNoCredit。
            db.appMetaDao().upsert(AppMetaEntity(META_ONBOARDING, "true"))
            if (creditTotal == 0L) {
                db.appMetaDao().upsert(AppMetaEntity(META_CREDIT_COMPLETENESS, CreditState.CONFIRMED_NONE.name))
                db.appMetaDao().upsert(AppMetaEntity(META_OVERVIEW_CONFIRMED, "true"))
            } else {
                // 有欠款但无账单/分期/到期日：不得假造义务，也不得当作 COMPLETE；走 LEGACY 补录/估算。
                db.appMetaDao().upsert(AppMetaEntity(META_CREDIT_COMPLETENESS, CreditState.LEGACY.name))
                db.appMetaDao().upsert(AppMetaEntity(META_OVERVIEW_CONFIRMED, "false"))
            }
            db.appMetaDao().upsert(AppMetaEntity(META_BUDGET_POLICY, "C"))
            db.appMetaDao().upsert(AppMetaEntity(META_COVERAGE_DAYS, "30"))
            cycleId
        }
        refresh()
        return cycleId
    }

    // ------------------------------------------------------------- C1 渐进式初始化

    /**
     * 快速开始：只收集可选的一个现金总数和可选天数。
     * - 现金 > 0：建立默认“我的现金”账户 + 初始快照；
     * - 天数非空：建立预算周期（信用未确认时不会生成正常预算）；
     * - 都不填：等价于“先开始记账”，仍可进入主页。
     */
    suspend fun quickStart(cashCents: Long?, days: Int?): Long? {
        require(cashCents == null || cashCents >= 0) { "初始资金不能为负" }
        if (cashCents != null) SafeMoneyMath.requireWithinCeiling(cashCents, "初始资金")
        require(days == null || days >= 1) { "使用天数必须 >= 1" }
        val now = System.currentTimeMillis()
        var accountId: Long? = null
        db.withTransaction {
            require(db.accountDao().getAll().isEmpty()) { "已有账户，不能重复快速开始" }
            if (cashCents != null && cashCents > 0) {
                val id = db.accountDao().insert(
                    AccountEntity(
                        name = DEFAULT_CASH_NAME, kind = AccountKind.CASH.name,
                        accountType = ManageAccountType.CASH.key, createdAt = now
                    )
                )
                db.snapshotDao().insert(
                    BalanceSnapshotEntity(
                        accountId = id, asOf = now, balanceCents = cashCents,
                        reason = SnapshotReason.INITIAL.name, note = "快速开始初始资金", createdAt = now
                    )
                )
                accountId = id
                db.appMetaDao().upsert(AppMetaEntity(META_DEFAULT_ACCOUNT, id.toString()))
            }
            if (days != null) {
                val day = TimeX.epochDay(now, zone)
                db.cycleDao().insert(
                    BudgetCycleEntity(startEpochDay = day, endEpochDay = day + days - 1, createdAt = now)
                )
            }
            setMeta(META_ONBOARDING, "true")
            setMeta(META_CREDIT_COMPLETENESS, CreditCompleteness.UNKNOWN.name)
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "onboarding",
                    entityId = accountId, detail = "quick_start cash=${cashCents ?: 0} days=${days ?: 0} credit=UNKNOWN"
                )
            )
        }
        refresh(now)
        return accountId
    }

    /** 先开始记账：不创建账户/周期/预算；仍可收通知、看账本、之后补充资料。 */
    suspend fun skipOnboarding() {
        val now = System.currentTimeMillis()
        db.withTransaction {
            if (db.appMetaDao().get(META_ONBOARDING) != "true") initializeBudget()
            setMeta(META_ONBOARDING, "true")
            if (db.appMetaDao().get(META_CREDIT_COMPLETENESS) == null) {
                setMeta(META_CREDIT_COMPLETENESS, CreditCompleteness.UNKNOWN.name)
            }
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "onboarding",
                    detail = "skip onboarding"
                )
            )
        }
        refresh(now)
    }

    /** 用户明确确认没有信用负债；仅当 D=P=O=U=A=0 时允许（24 §3.3）。 */
    suspend fun confirmNoCredit(now: Long = System.currentTimeMillis()) {
        db.withTransaction {
            val engine = this.creditEngineAt(now)
            require(engine.noneEligible) {
                "当前仍有信用欠款/溢缴/未清义务/未出账/待分配金额，不能确认没有信用负债；请先处理待核对项"
            }
            setMeta(META_CREDIT_COMPLETENESS, CreditState.CONFIRMED_NONE.name)
            setMeta(META_OVERVIEW_CONFIRMED, "true")
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
                    detail = "confirm no credit debt; D=P=O=U=A=0"
                )
            )
        }
        refresh(now)
    }

    /**
     * 历史/不完整信用资料：用户主动选择按已知总欠款保守估算。
     * 旧预算引擎本身按“现金 - 全部信用欠款”计算，不会把已知负债当 0。
     */
    suspend fun estimateCreditFromLegacy(now: Long = System.currentTimeMillis()) {
        db.withTransaction {
            val engine = this.creditEngineAt(now)
            require(engine.totals.debtCents > 0) { "没有已知信用欠款，不需要估算" }
            require(!(engine.dataComplete && engine.overviewConfirmed)) { "信用资料已完整确认，不需要估算" }
            require(engine.state in setOf(CreditState.LEGACY, CreditState.INCOMPLETE, CreditState.UNKNOWN)) {
                "当前信用状态不需要估算"
            }
            setMeta(META_CREDIT_COMPLETENESS, CreditState.ESTIMATED.name)
            setMeta(META_OVERVIEW_CONFIRMED, "false")
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "credit_profile",
                    detail = "conservative estimate debt=${engine.totals.debtCents} (Q_budget=D)"
                )
            )
        }
        refresh(now)
    }

    /** 设置/修改本周期剩余天数（从今天起算到新的目标日；M3 开放已有周期修改）。 */
    suspend fun setBudgetDays(days: Int) {
        require(days >= 1) { "使用天数必须 >= 1" }
        val now = System.currentTimeMillis()
        db.withTransaction {
            val day = TimeX.epochDay(now, zone)
            val active = db.cycleDao().latestActive()
            val end = day + days - 1
            if (active == null) {
                db.cycleDao().insert(
                    BudgetCycleEntity(startEpochDay = day, endEpochDay = end, createdAt = now)
                )
            } else {
                db.cycleDao().update(active.copy(endEpochDay = end))
            }
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "budget_cycle",
                    entityId = active?.id, detail = "set budget days=$days; endEpochDay=$end"
                )
            )
        }
        refreshWithReason("修改周期目标日/天数", now)
    }

    // ------------------------------------------------------------- C2 账户管理

    /**
     * 添加账户。
     * - ALLOCATE_FROM_DEFAULT：从默认资金账户内部 TRANSFER，总资产不变；
     * - EXTERNAL：新增外部资金，CALIBRATION 快照，总资产变化并写审计。
     */
    suspend fun addAccount(
        name: String,
        type: ManageAccountType,
        initialCents: Long,
        source: AddAccountSource
    ): Long {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "账户名称不能为空" }
        require(initialCents >= 0) { "金额不能为负" }
        SafeMoneyMath.requireWithinCeiling(initialCents, "初始余额")
        val now = System.currentTimeMillis()
        val newId = db.withTransaction {
            val existing = db.accountDao().getAll()
            require(existing.none { it.name == trimmed }) { "已有同名账户" }
            when (source) {
                AddAccountSource.ALLOCATE_FROM_DEFAULT -> {
                    require(initialCents > 0) { "分配金额必须大于 0" }
                    val defaultId = db.appMetaDao().get(META_DEFAULT_ACCOUNT)?.toLongOrNull()
                        ?: error("还没有默认资金账户，请先设置默认账户或选择新增外部资金")
                    val data = loadAll()
                    val default = data.accounts.firstOrNull { it.id == defaultId }
                        ?: error("默认资金账户不存在")
                    val defaultBalance = LedgerEngine.balanceAt(default.id, data.snapshots, data.transactions, now)
                    require(initialCents <= defaultBalance) {
                        "默认账户余额不足（可用 ${Money.format(defaultBalance)}）"
                    }
                    val id = db.accountDao().insert(
                        AccountEntity(
                            name = trimmed, kind = AccountKind.CASH.name,
                            accountType = type.key, createdAt = now
                        )
                    )
                    // 新账户快照包含本次转入；同一时刻的 TRANSFER 分录不再重复加到余额。
                    db.snapshotDao().insert(
                        BalanceSnapshotEntity(
                            accountId = id, asOf = now, balanceCents = initialCents,
                            reason = SnapshotReason.INITIAL.name,
                            note = "从默认账户 ${default.name} 分配", createdAt = now
                        )
                    )
                    val tx = Transactions.transfer(
                        amountCents = initialCents, fromAccountId = default.id, toAccountId = id,
                        occurredAt = now, note = "分配资金到 $trimmed", source = TxSource.MANUAL
                    )
                    val txId = persistTransaction(tx)
                    db.auditDao().insert(
                        AuditEventEntity(
                            at = now, action = AuditAction.TRANSFER.name, entityType = "transaction",
                            entityId = txId, detail = "allocate ${Money.format(initialCents)} to $trimmed"
                        )
                    )
                    id
                }

                AddAccountSource.EXTERNAL -> {
                    val id = db.accountDao().insert(
                        AccountEntity(
                            name = trimmed, kind = AccountKind.CASH.name,
                            accountType = type.key, createdAt = now
                        )
                    )
                    db.snapshotDao().insert(
                        BalanceSnapshotEntity(
                            accountId = id, asOf = now, balanceCents = initialCents,
                            reason = SnapshotReason.CALIBRATION.name,
                            note = "新增外部资金", createdAt = now
                        )
                    )
                    if (db.appMetaDao().get(META_DEFAULT_ACCOUNT) == null) {
                        setMeta(META_DEFAULT_ACCOUNT, id.toString())
                    }
                    db.auditDao().insert(
                        AuditEventEntity(
                            at = now, action = AuditAction.CALIBRATE.name, entityType = "account",
                            entityId = id, detail = "external funds ${Money.format(initialCents)}"
                        )
                    )
                    if (db.cycleDao().latest() != null &&
                        readCreditCompleteness() in setOf(
                            CreditCompleteness.CONFIRMED_NONE,
                            CreditCompleteness.COMPLETE,
                            CreditCompleteness.ESTIMATED
                        )
                    ) {
                        // 新增外部资金改变了总资产：在同一事务内重算今天的计划，保证原子性。
                        recreatePlan(now)
                    }
                    id
                }
            }
        }
        refresh(now)
        return newId
    }

    suspend fun setDefaultAccount(accountId: Long) {
        val now = System.currentTimeMillis()
        db.withTransaction {
            val account = db.accountDao().getById(accountId) ?: error("账户不存在")
            require(account.kind == AccountKind.CASH.name) { "只有现金类账户可以设为默认资金账户" }
            setMeta(META_DEFAULT_ACCOUNT, accountId.toString())
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "account",
                    entityId = accountId, detail = "set default account ${account.name}"
                )
            )
        }
        refresh(now)
    }

    // ------------------------------------------------------------- 通知入库

    suspend fun recordCapturedNotification(captured: CapturedNotification): CaptureOutcome {
        val parsed = parser.parse(captured)
        val contentHash = NotificationIdentity.contentHash(captured)
        val deliveryKey = NotificationIdentity.deliveryKey(captured)
        val now = captured.receivedAt
        val outcome = db.withTransaction {
            val existingDelivery = db.notificationDao().findByDeliveryKey(deliveryKey)
                ?: db.notificationDao().paymentReplay(captured, parsed)
            val repost = if (existingDelivery == null && captured.postTime > 0 && captured.source == CaptureSource.NOTIFICATION)
                db.notificationDao().samePosting(captured.packageName, captured.postTime, contentHash) else null
            val existingKey = captured.notificationKey?.let {
                db.notificationDao().findByNotificationKey(it, captured.packageName)
            }
            val accounts = db.accountDao().getAll().map { it.toDomain() }
            val candidates = buildCandidates(now)
            val openPending = db.pendingDao().getAll().filter {
                it.status !in setOf(
                    PendingStatus.CONFIRMED.name, PendingStatus.DISMISSED.name, PendingStatus.EXPIRED.name
                )
            }.map { it.toDomain() }
            val decision = NotificationDecisions.decide(
                captured, parsed,
                DecisionContext(
                    existingByDeliveryKey = (existingDelivery ?: repost)?.toDomain(),
                    existingByNotificationKey = existingKey?.toDomain(),
                    candidates = candidates,
                    existingPending = openPending,
                    now = now
                )
            )
            val saved = when (decision.identity) {
                IdentityDecision.DUPLICATE_DELIVERY -> {
                    val target = existingDelivery ?: repost ?: existingKey
                    if (target != null) {
                        db.notificationDao().update(target.copy(deliveryCount = target.deliveryCount + 1, updatedAt = now))
                    }
                    CaptureOutcome("duplicate", notificationId = target?.id, message = decision.reason)
                }
                IdentityDecision.CONTENT_UPDATE -> {
                    val target = existingKey ?: existingDelivery
                    if (target == null) {
                        CaptureOutcome("ignored", message = "缺少可更新的原通知")
                    } else {
                        // 迟到的回调、聊天、折叠文本或同一发布时间的矛盾金额不能改写已有付款凭证。
                        if (captured.postTime < target.postTime ||
                            (target.parseKind == ParsedKind.PENDING_NO_AMOUNT.name &&
                                (parsed.kind !in setOf(ParsedKind.PENDING_NO_AMOUNT, ParsedKind.TRANSACTION) ||
                                    (target.parseAmountCents != null && parsed.amountCents == null))) ||
                            (target.parseKind in setOf(ParsedKind.TRANSACTION.name, ParsedKind.NEUTRAL_EVIDENCE.name) &&
                                target.parseAmountCents != null &&
                                (parsed.kind.name != target.parseKind || parsed.amountCents != target.parseAmountCents ||
                                    parsed.directionHint.name != target.directionHint))) {
                            return@withTransaction CaptureOutcome("ignored", notificationId = target.id,
                                message = "保留原交易凭证，忽略过期或不一致的更新")
                        }
                        val updated = target.copy(
                            // 持久化合并后的有效文本（含 BIG_TEXT/TEXT_LINES/MESSAGES），诊断/展示可看到完整来源
                            title = NotificationPayload.effectiveTitle(captured),
                            text = NotificationPayload.effectiveText(captured),
                            contentHash = contentHash,
                            deliveryKey = deliveryKey,
                            postTime = captured.postTime,
                            receivedAt = captured.receivedAt,
                            parseKind = parsed.kind.name,
                            parseAmountCents = parsed.amountCents,
                            parseCurrency = parsed.currency,
                            directionHint = parsed.directionHint.name,
                            txKindHint = parsed.txKindHint.name,
                            parseChannel = parsed.channel,
                            parseMerchant = parsed.merchant,
                            parseCounterparty = parsed.counterparty,
                            parseCreditProduct = parsed.creditProduct,
                            confidence = parsed.confidence,
                            parseReasons = parsed.reasons.joinToString("；"),
                            evidenceType = parsed.evidenceType.name,
                            externalId = parsed.externalId ?: target.externalId,
                            pendingKind = parsed.pendingKind?.name,
                            updateVersion = target.updateVersion + 1,
                            updatedAt = now
                        )
                        db.notificationDao().update(updated)
                        var pendingE = db.pendingDao().findOpenForNotification(target.id)
                        // 折叠通知更新后才给出明确转出证据。只修正尚未处理的转账，不标记已领取。
                        if (pendingE != null && pendingE.kind == PendingKind.WECHAT_TRANSFER_PENDING.name &&
                            pendingE.status == PendingStatus.WAITING_FOR_CLAIM.name &&
                            parsed.pendingKind == PendingKind.WECHAT_TRANSFER_PENDING &&
                            wechatTransfer(updated.packageName, updated.title, updated.text) == WechatTransfer.SENT) {
                            pendingE = pendingE.copy(title = updated.title, text = updated.text,
                                status = if (pendingE.knownAmountCents != null) PendingStatus.WAITING_FOR_CLASSIFICATION.name
                                else PendingStatus.WAITING_FOR_AMOUNT.name)
                            db.pendingDao().update(pendingE)
                        }
                        if (pendingE != null && parsed.hasAmount) {
                            val event = pendingE.toDomain()
                            val withAmount = PendingStateMachine.applyEvidence(
                                event,
                                AmountEvidence(
                                    pendingEventId = event.id, source = AmountEvidenceSource.LATER_NOTIFICATION,
                                    amountCents = parsed.amountCents, confidence = maxOf(parsed.confidence, 90),
                                    rawRef = "notification:${target.id}", createdAt = now
                                ),
                                now
                            )
                            db.pendingDao().insertEvidence(
                                AmountEvidenceEntity(
                                    pendingEventId = event.id, source = AmountEvidenceSource.LATER_NOTIFICATION.name,
                                    amountCents = parsed.amountCents, confidence = maxOf(parsed.confidence, 90),
                                    rawRef = "notification:${target.id}", createdAt = now
                                )
                            )
                            db.pendingDao().update(
                                withAmount.copy(
                                    lastEvidenceAt = now,
                                    note = (withAmount.note + " 通知更新补金额").trim()
                                ).toEntity()
                            )
                        }
                        db.auditDao().insert(
                            AuditEventEntity(
                                at = now, action = AuditAction.UPDATE.name, entityType = "notification",
                                entityId = target.id, detail = "content update -> v${target.updateVersion + 1}"
                            )
                        )
                        CaptureOutcome(
                            "updated", notificationId = target.id,
                            txId = target.linkedTxId, message = "通知内容更新，未重复入账"
                        )
                    }
                }
                IdentityDecision.NEW_NOTIFICATION -> {
                    val record = NotificationRecord(
                        fingerprint = NotificationIdentity.fingerprint(captured, now),
                        contentHash = contentHash,
                        deliveryKey = deliveryKey,
                        notificationKey = captured.notificationKey,
                        packageName = captured.packageName,
                        // 合并所有文本 extras（TITLE/TITLE_BIG/TEXT/BIG_TEXT/SUB_TEXT/SUMMARY/TEXT_LINES/MESSAGES）
                        title = NotificationPayload.effectiveTitle(captured),
                        text = NotificationPayload.effectiveText(captured),
                        postTime = captured.postTime,
                        receivedAt = captured.receivedAt,
                        parse = parsed,
                        status = NotificationRecordStatus.UNPROCESSED
                    )
                    val notificationId = db.notificationDao().insert(record.toEntity())
                    when (decision.action) {
                        IngestAction.IGNORE -> {
                            val status = if (parsed.kind == ParsedKind.NEUTRAL_EVIDENCE &&
                                decision.evidenceType != EvidenceType.UNKNOWN
                            ) {
                                NotificationRecordStatus.EVIDENCE_ONLY
                            } else {
                                NotificationRecordStatus.IGNORED
                            }
                            db.notificationDao().update(
                                record.copy(id = notificationId, status = status).toEntity()
                            )
                            CaptureOutcome("ignored", notificationId = notificationId, message = decision.reason)
                        }
                IngestAction.LINK_TO_TX -> {
                    val txId = decision.targetTxId ?: error("LINK_TO_TX 缺少目标交易")
                    val sourceRole = decision.sourceRole ?: roleFor(parsed, captured)
                    db.txSourceDao().insert(
                        TxSourceEntity(
                            txId = txId, role = sourceRole.name,
                            notificationId = notificationId, matchConfidence = decision.confidence,
                            linkedAt = now
                        )
                    )
                    db.auditDao().insert(
                        AuditEventEntity(
                            at = now, action = AuditAction.UPDATE.name, entityType = "transaction",
                            entityId = txId, detail = "linked notification $notificationId (${decision.reason})"
                        )
                    )
                    // 银行证据与“暂定钱包”现金交易匹配：不新建交易，生成扣款账户重分类待确认。
                    val targetTx = db.transactionDao().getById(txId)
                    val bankAccount = selectCashAccount(accounts, parsed.channel, captured, forReclassSuggestion = true)
                    val isBankEvidence = sourceRole == TxSourceRole.BANK_APP || sourceRole == TxSourceRole.BANK_SMS
                    val cashTypes = setOf(TxType.EXPENSE_CASH.name, TxType.REFUND_CASH.name, TxType.INCOME.name)
                    val canSuggestReclass = isBankEvidence && targetTx != null &&
                        targetTx.type in cashTypes &&
                        targetTx.status == TxStatus.POSTED.name &&
                        targetTx.fundingStatus == FundingStatus.PROVISIONAL.name &&
                        bankAccount != null && bankAccount.id != targetTx.fundingAccountId &&
                        openPending.none { it.kind == PendingKind.FUNDING_RECLASS && it.relatedTxId == txId }
                    if (canSuggestReclass && targetTx != null && bankAccount != null) {
                        val currentAccount = accounts.firstOrNull { it.id == targetTx.fundingAccountId }?.name ?: "钱包"
                        val pendingId = db.pendingDao().insert(
                            PendingEventEntity(
                                kind = PendingKind.FUNDING_RECLASS.name,
                                status = PendingStatus.READY_TO_CONFIRM.name,
                                directionHint = parsed.directionHint.name,
                                title = "扣款账户待确认：${targetTx.merchant ?: targetTx.category ?: "交易"}",
                                text = "${captured.title}：${captured.text}",
                                counterparty = captured.title.take(40),
                                sourcePackage = captured.packageName,
                                notificationId = notificationId,
                                occurredAt = targetTx.occurredAt,
                                discoveredAt = now,
                                expiresAt = now + PENDING_TTL_MS,
                                knownAmountCents = targetTx.amountCents,
                                note = "银行证据显示实际扣款账户可能为 ${bankAccount.name}；当前暂定 $currentAccount；不新建交易、不改金额/时间",
                                relatedTxId = txId,
                                suggestedAccountId = bankAccount.id
                            )
                        )
                        db.pendingDao().insertEvidence(
                            AmountEvidenceEntity(
                                pendingEventId = pendingId, source = AmountEvidenceSource.LATER_NOTIFICATION.name,
                                amountCents = targetTx.amountCents, confidence = maxOf(parsed.confidence, 80),
                                rawRef = "notification:$notificationId", createdAt = now
                            )
                        )
                        db.notificationDao().update(
                            record.copy(
                                id = notificationId, status = NotificationRecordStatus.PENDING,
                                linkedTxId = txId
                            ).toEntity()
                        )
                        db.auditDao().insert(
                            AuditEventEntity(
                                at = now, action = AuditAction.PENDING_CREATE.name, entityType = "pending",
                                entityId = pendingId,
                                detail = "funding reclass suggested tx=$txId ${currentAccount}->${bankAccount.name}"
                            )
                        )
                        CaptureOutcome(
                            "reclass_pending", txId = txId, notificationId = notificationId,
                            pendingId = pendingId,
                            message = "银行证据匹配暂定钱包交易，待确认实际扣款账户"
                        )
                    } else {
                        db.notificationDao().update(
                            record.copy(
                                id = notificationId, status = NotificationRecordStatus.EVIDENCE_ONLY,
                                linkedTxId = txId
                            ).toEntity()
                        )
                        CaptureOutcome(
                            "linked", txId = txId, notificationId = notificationId,
                            message = decision.reason
                        )
                    }
                }
                        IngestAction.ATTACH_EVIDENCE -> {
                            // 银行快捷支付/钱包通知作为佐证附加到已有待确认（典型：零钱充值 + 银行快捷支付），
                            // 不新建收入/支出交易；证据存入 amount_evidence（rawRef=notification:<id>），
                            // 待确认 note 记录已关联的佐证通知，用户仍需自行确认内部转账。
                            val pendingId = decision.targetPendingId ?: error("ATTACH_EVIDENCE 缺少目标待确认")
                            val pendingE = db.pendingDao().getById(pendingId) ?: error("目标待确认不存在")
                            var event = pendingE.toDomain()
                            val amount = parsed.amountCents
                            val evidenceConfidence = maxOf(parsed.confidence, 85)
                            // 待确认金额未知时，用佐证通知补金额（不覆盖已有金额）
                            if (amount != null && amount > 0L && (event.knownAmountCents ?: 0L) <= 0L) {
                                event = PendingStateMachine.applyEvidence(
                                    event,
                                    AmountEvidence(
                                        pendingEventId = event.id,
                                        source = AmountEvidenceSource.LATER_NOTIFICATION,
                                        amountCents = amount,
                                        confidence = evidenceConfidence,
                                        rawRef = "notification:$notificationId",
                                        createdAt = now
                                    ),
                                    now
                                )
                            }
                            db.pendingDao().insertEvidence(
                                AmountEvidenceEntity(
                                    pendingEventId = pendingId,
                                    source = AmountEvidenceSource.LATER_NOTIFICATION.name,
                                    amountCents = amount,
                                    confidence = evidenceConfidence,
                                    rawRef = "notification:$notificationId",
                                    createdAt = now
                                )
                            )
                            val evidenceLabel = when (decision.sourceRole) {
                                TxSourceRole.BANK_SMS -> "银行短信"
                                TxSourceRole.BANK_APP -> "银行App通知"
                                TxSourceRole.WALLET -> "钱包通知"
                                else -> parsed.channel ?: "通知"
                            }
                            val appended = "已关联佐证通知：$evidenceLabel（#$notificationId）"
                            val note = if (event.note.contains(appended)) event.note
                            else (event.note + " " + appended).trim()
                            db.pendingDao().update(
                                event.copy(lastEvidenceAt = now, note = note.take(600)).toEntity()
                            )
                            db.notificationDao().update(
                                record.copy(
                                    id = notificationId,
                                    status = NotificationRecordStatus.EVIDENCE_ONLY
                                ).toEntity()
                            )
                            db.auditDao().insert(
                                AuditEventEntity(
                                    at = now, action = AuditAction.UPDATE.name, entityType = "pending",
                                    entityId = pendingId,
                                    detail = "attached evidence notification $notificationId (${decision.reason})"
                                )
                            )
                            CaptureOutcome(
                                "attached_evidence", pendingId = pendingId,
                                notificationId = notificationId, message = decision.reason
                            )
                        }
                        IngestAction.ATTACH_CREDIT_EVIDENCE -> {
                            // 同一笔信用消费/还款的另一来源（通知 ↔ 短信）：只作为佐证合并进已有待确认，
                            // 更新来源合并说明/候选/金额（已有金额不覆盖），不新建第二笔待确认或交易。
                            val pendingId = decision.targetPendingId ?: error("ATTACH_CREDIT_EVIDENCE 缺少目标待确认")
                            val pendingE = db.pendingDao().getById(pendingId) ?: error("目标信用待确认不存在")
                            var event = pendingE.toDomain()
                            val oldMeta = CreditPendingMeta.decode(event.note) ?: CreditPendingMeta(
                                scene = when (parsed.txKindHint) {
                                    TxKindHint.REPAYMENT -> CreditPendingScene.REPAYMENT
                                    else -> CreditPendingScene.CREDIT
                                },
                                product = parsed.creditProduct,
                                productKey = CreditProductCatalog.productKey(parsed.creditProduct)
                            )
                            val roleName = decision.sourceRole?.name
                                ?: creditRoleOfPackage(captured.packageName, captured.source).name
                            val roleLabel = creditSourceLabel(roleName)
                            val amount = parsed.amountCents
                            val evidenceConfidence = maxOf(parsed.confidence, 85)
                            // 已有金额不覆盖；金额未知时由新来源补金额（补金额证据走状态机校验）。
                            if (amount != null && amount > 0L && (event.knownAmountCents ?: 0L) <= 0L) {
                                event = PendingStateMachine.applyEvidence(
                                    event,
                                    AmountEvidence(
                                        pendingEventId = event.id,
                                        source = AmountEvidenceSource.LATER_NOTIFICATION,
                                        amountCents = amount,
                                        confidence = evidenceConfidence,
                                        rawRef = "notification:$notificationId",
                                        createdAt = now
                                    ),
                                    now
                                )
                            }
                            db.pendingDao().insertEvidence(
                                AmountEvidenceEntity(
                                    pendingEventId = pendingId,
                                    source = AmountEvidenceSource.LATER_NOTIFICATION.name,
                                    amountCents = amount,
                                    confidence = evidenceConfidence,
                                    rawRef = "notification:$notificationId",
                                    createdAt = now
                                )
                            )
                            val accounts = db.accountDao().getAll().map { it.toDomain() }
                            val productForMatch = oldMeta.product ?: parsed.creditProduct
                            val match = matchCreditProductAccount(accounts, productForMatch)
                            val candidates = when (match) {
                                is CreditAccountMatch.Unique -> listOf(match.accountId)
                                is CreditAccountMatch.Ambiguous -> match.candidateIds
                                CreditAccountMatch.None -> oldMeta.candidateAccountIds
                            }
                            val newMeta = oldMeta.withSource(roleLabel, roleName).copy(
                                product = oldMeta.product ?: parsed.creditProduct,
                                productKey = oldMeta.productKey ?: CreditProductCatalog.productKey(parsed.creditProduct),
                                candidateAccountIds = candidates,
                                merchant = oldMeta.merchant ?: parsed.merchant,
                                channel = oldMeta.channel ?: parsed.channel
                            )
                            val newSuggested = when (match) {
                                is CreditAccountMatch.Unique -> match.accountId
                                is CreditAccountMatch.Ambiguous -> null
                                CreditAccountMatch.None -> if (candidates.isEmpty()) null else event.suggestedAccountId
                            }
                            db.pendingDao().update(
                                event.copy(
                                    lastEvidenceAt = now,
                                    suggestedAccountId = newSuggested,
                                    note = newMeta.encode()
                                ).toEntity()
                            )
                            // 新来源的通知本身标记为仅佐证（不单独入账），确认时随主待确认一并关联到新交易。
                            db.notificationDao().update(
                                record.copy(
                                    id = notificationId,
                                    status = NotificationRecordStatus.EVIDENCE_ONLY
                                ).toEntity()
                            )
                            db.auditDao().insert(
                                AuditEventEntity(
                                    at = now, action = AuditAction.UPDATE.name, entityType = "pending",
                                    entityId = pendingId,
                                    detail = "attached credit evidence notification $notificationId (${decision.reason})"
                                )
                            )
                            CaptureOutcome(
                                "credit_merged", pendingId = pendingId,
                                notificationId = notificationId, message = decision.reason
                            )
                        }
                        IngestAction.CREATE_PENDING, IngestAction.AMBIGUOUS_PENDING -> {
                            val discoveryEligible = parsed.kind == ParsedKind.TRANSACTION &&
                                parsed.txKindHint == TxKindHint.CREDIT_EXPENSE &&
                                !parsed.creditProduct.isNullOrBlank() && parsed.hasAmount &&
                                decision.pendingKind == PendingKind.CREDIT_PRODUCT_DISCOVERY
                            val pending = if (discoveryEligible) {
                                createCreditDiscoveryPending(parsed, captured, notificationId, now, decision.reason)
                            } else {
                                createPending(
                                    parsed, captured, notificationId, now,
                                    forceAmbiguous = decision.action == IngestAction.AMBIGUOUS_PENDING,
                                    reason = decision.reason,
                                    kindOverride = decision.pendingKind?.takeIf {
                                        it == PendingKind.CREDIT_REPAYMENT_PENDING ||
                                            (it == PendingKind.SUSPECTED_DUPLICATE && parsed.txKindHint in setOf(TxKindHint.CASH_EXPENSE, TxKindHint.INCOME))
                                    }
                                )
                            }
                            val status = when {
                                discoveryEligible -> NotificationRecordStatus.PENDING
                                decision.action == IngestAction.AMBIGUOUS_PENDING -> NotificationRecordStatus.AMBIGUOUS
                                else -> NotificationRecordStatus.PENDING
                            }
                            db.notificationDao().update(
                                record.copy(id = notificationId, status = status).toEntity()
                            )
                            CaptureOutcome(
                                when {
                                    discoveryEligible -> "discovery_pending"
                                    decision.action == IngestAction.AMBIGUOUS_PENDING -> "ambiguous"
                                    else -> "pending"
                                },
                                pendingId = pending, notificationId = notificationId,
                                message = if (discoveryEligible) {
                                    "首次发现信用产品消费，等待确认添加/关联产品并记账：${decision.reason}"
                                } else decision.reason
                            )
                        }
                        IngestAction.CREATE_TRANSACTION -> {
                            val createdTxId = createTransactionFromParsed(parsed, captured, now, notificationId)
                            if (createdTxId != null) {
                                db.auditDao().insert(
                                    AuditEventEntity(
                                        at = now, action = AuditAction.CREATE.name, entityType = "transaction",
                                        entityId = createdTxId, detail = "auto from notification $notificationId"
                                    )
                                )
                                CaptureOutcome(
                                    "created", txId = createdTxId, notificationId = notificationId,
                                    message = "自动入账"
                                )
                            } else {
                                // 信用消费无法唯一匹配账户 → 自动发现待确认（添加/关联产品并记账）；
                                // 还款无法确定目标 → 还款待确认（列出候选信用账户，绝不盲配）。
                                val discoveryEligible = parsed.txKindHint == TxKindHint.CREDIT_EXPENSE &&
                                    !parsed.creditProduct.isNullOrBlank() && parsed.hasAmount
                                val pending = if (discoveryEligible) {
                                    createCreditDiscoveryPending(
                                        parsed, captured, notificationId, now,
                                        "信用产品「${parsed.creditProduct}」尚未唯一匹配到已有信用账户"
                                    )
                                } else {
                                    createPending(
                                        parsed, captured, notificationId, now, forceAmbiguous = false,
                                        reason = "账户或交易性质无法自动确定",
                                        kindOverride = if (parsed.txKindHint == TxKindHint.REPAYMENT && parsed.hasAmount) {
                                            PendingKind.CREDIT_REPAYMENT_PENDING
                                        } else null
                                    )
                                }
                                db.notificationDao().update(
                                    record.copy(id = notificationId, status = NotificationRecordStatus.PENDING).toEntity()
                                )
                                CaptureOutcome(
                                    if (discoveryEligible) "discovery_pending" else "pending",
                                    pendingId = pending, notificationId = notificationId,
                                    message = if (discoveryEligible) {
                                        "首次发现信用产品「${parsed.creditProduct}」，等待确认添加/关联产品并记账"
                                    } else "账户/性质无法自动确定，已转待确认"
                                )
                            }
                        }
                    }
                }
            }
            db.verifyCapture(saved, now)
        }
        // M6.1：用事件观察时刻（receivedAt）刷新；生产环境≈当前时间，合成/回放事件也时间线自洽。
        refresh(now)
        return outcome
    }

    // ------------------------------------------------------------- 自动发现确认 / 撤销

    /**
     * 自动发现待确认的“添加产品并记账 / 关联已有产品并记账”。
     *
     * 语义（用户确认一次后完成，且幂等）：
     * 1) 目标信用账户：linkAccountId 指定关联已有产品；否则先看已确认映射/同名已有产品，
     *    都没有才在此时创建一次产品（debtCents=0，只记录本笔消费，不推断历史欠款）；
     * 2) 新建产品（或已有产品尚未设置月付规则）时保存“当月消费、次月 repaymentDay 日还”规则；
     *    关联已有产品时保留其现有规则与还款日（未设置才补写），不改已有账单/历史；
     * 3) 生成且仅生成一笔信用消费：金额=待确认金额、计入 occurredAt（当天的消费）、记入目标产品；
     *    若同账户同金额时间窗内已有用户手动补录的同一笔，则只把本待确认关联到该笔、不重复记账；
     * 4) 把主通知与已合并的短信/通知证据一并关联到该交易并补 tx_sources；货币产品映射持久化；
     * 5) 待确认置为 CONFIRMED 并记录 resolvedTxId/relatedTxId。重复调用直接返回同一 txId，不再创建。
     */
    suspend fun confirmCreditDiscovery(
        pendingId: Long,
        request: CreditDiscoveryConfirmRequest
    ): CreditDiscoveryResult = creditDiscoveryMutex.withLock {
        val now = request.now
        val pendingE = db.pendingDao().getById(pendingId) ?: error("待确认事件不存在")
        require(pendingE.kind == PendingKind.CREDIT_PRODUCT_DISCOVERY.name) { "该待确认不是信用产品自动发现" }
        val meta = CreditPendingMeta.decode(pendingE.note) ?: error("自动发现信息缺失，请忽略后重新通知")
        val product = meta.product?.trim()?.takeIf { it.isNotEmpty() } ?: error("缺少信用产品名称")
        val existingResolved = pendingE.resolvedTxId
        if (pendingE.status == PendingStatus.CONFIRMED.name && existingResolved != null) {
            // 幂等：已经确认过，直接返回原交易，绝不重复创建第二笔消费/第二张产品。
            return@withLock CreditDiscoveryResult(
                txId = existingResolved,
                accountId = pendingE.suggestedAccountId ?: meta.candidateAccountIds.firstOrNull() ?: 0L,
                productName = product,
                linkedExisting = meta.linkedExisting,
                createdProduct = false
            )
        }
        require(pendingE.status != PendingStatus.DISMISSED.name) { "这条自动发现已忽略/已撤销，请先在已处理中重新处理" }
        val repaymentDay = request.repaymentDay ?: 8
        require(repaymentDay in 1..31) { "次月还款日需为 1–31 日" }
        val amount = pendingE.knownAmountCents?.takeIf { it > 0L }
            ?: db.pendingDao().evidenceFor(pendingId).lastOrNull { (it.amountCents ?: 0L) > 0L }?.amountCents
            ?: error("金额未知，不能记账")
        val occurredAt = pendingE.occurredAt

        val key = meta.productKey ?: CreditProductCatalog.productKey(product)
        var createdProduct = false
        var linkedExisting = false
        var accountId = 0L
        val txId = db.withTransaction {
            val fresh = db.pendingDao().getById(pendingId) ?: error("待确认事件不存在")
            if (fresh.status == PendingStatus.CONFIRMED.name && fresh.resolvedTxId != null) {
                accountId = fresh.suggestedAccountId ?: meta.candidateAccountIds.firstOrNull() ?: 0L
                return@withTransaction fresh.resolvedTxId!!
            }
            require(fresh == pendingE && fresh.status != PendingStatus.EXPIRED.name &&
                (fresh.expiresAt == null || fresh.expiresAt > now)) { "信用提醒已变化，请重新核对" }
            val accountsBefore = db.accountDao().getAll().map { it.toDomain() }
            val creditsBefore = accountsBefore.filter { it.kind == AccountKind.CREDIT && !it.archived }
            if (request.linkAccountId != null) {
                val linked = creditsBefore.firstOrNull { it.id == request.linkAccountId }
                    ?: error("要关联的信用产品不存在或已归档")
                accountId = linked.id
            } else {
                val mapped = key?.let { readProductMapping()[it] }?.takeIf { id -> creditsBefore.any { it.id == id } }
                val exact = creditsBefore.firstOrNull { it.name.trim() == product }
                when {
                    mapped != null -> accountId = mapped
                    exact != null -> accountId = exact.id
                    else -> {
                        accountId = insertCreditProduct(
                            name = product,
                            productType = creditProductTypeOf(product),
                            debtCents = 0,
                            prepaidCents = 0,
                            statementDay = null,
                            repaymentDay = null,
                            // 初始快照必须早于该笔消费的发生时间，否则消费落在快照之前不会被计入欠款；
                            // 用 min(now, occurredAt) 创建，保证“只记这一笔消费”且欠款/未出账正确。
                            now = minOf(now, occurredAt)
                        )
                        createdProduct = true
                    }
                }
            }
            // 月付规则：新建产品必设；关联已有产品只在尚未设置规则/还款日时补写，保留用户已有设置。
            val profile = db.creditProfileDao().getByAccount(accountId)
            val ruleNow = CreditRepaymentRule.fromKey(profile?.repaymentRule)
            val needRule = createdProduct || profile == null || ruleNow == CreditRepaymentRule.UNSET || profile.repaymentDay == null
            if (needRule) {
                setMonthlyCreditRuleInTx(
                    productId = accountId,
                    rule = CreditRepaymentRule.NATURAL_MONTH,
                    statementDay = null,
                    repaymentDay = repaymentDay,
                    currentDueCents = null,
                    currentDueEpochDay = null,
                    now = now
                )
            }
            val freshEvent = fresh.toDomain()
            // 同账户同金额短时间窗内已有用户手动补录的同一笔：只关联，不重复记一笔。
            val manualMatch = findManualCreditExpenseMatch(accountId, amount, occurredAt, meta.merchant)
            val resolvedTxId: Long
            if (manualMatch != null) {
                linkedExisting = true
                resolvedTxId = manualMatch.id
            } else {
                val txOccurredAt = effectiveCreditOccurredAt(accountId, occurredAt, now)
                applyUnallocatedAuto(accountId, now)
                val prepaid = minOf(amount, prepaidAt(accountId, txOccurredAt))
                val tx = Transactions.creditExpense(
                    amountCents = amount,
                    creditAccountId = accountId,
                    prepaidAppliedCents = prepaid,
                    occurredAt = txOccurredAt,
                    merchant = meta.merchant,
                    channel = meta.channel,
                    note = "自动发现确认入账（$product）",
                    source = TxSource.PENDING_CONFIRM
                )
                resolvedTxId = persistTransaction(tx)
                auditCreate(resolvedTxId, "credit discovery confirmed expense amount=$amount product=$product account=$accountId", now)
            }
            // 关联主通知 + 已合并的每条证据通知；补 tx_sources 供后续跨来源去重/证据链使用。
            val linkedNotifIds = linkedNotificationIdsOf(freshEvent)
            for (nid in linkedNotifIds) {
                val rec = db.notificationDao().getById(nid) ?: continue
                val already = db.txSourceDao().getForNotification(nid).any { it.txId == resolvedTxId }
                if (!already) {
                    db.txSourceDao().insert(
                        TxSourceEntity(
                            txId = resolvedTxId,
                            role = roleForNotificationRecord(rec).name,
                            notificationId = nid,
                            matchConfidence = 100,
                            linkedAt = now
                        )
                    )
                }
                val isPrimary = !linkedExisting && nid == freshEvent.notificationId
                db.notificationDao().linkToTx(
                    nid, resolvedTxId,
                    if (isPrimary) NotificationRecordStatus.LINKED.name else NotificationRecordStatus.EVIDENCE_ONLY.name,
                    now
                )
            }
            rememberProductAccount(product, accountId)
            var event = freshEvent
            event = PendingStateMachine.classify(event, DirectionHint.EXPENSE, TxKindHint.CREDIT_EXPENSE, now)
            val confirmed = PendingStateMachine.confirm(event, resolvedTxId, now)
            val newMeta = meta.copy(
                product = product,
                productKey = CreditProductCatalog.productKey(product),
                candidateAccountIds = listOf(accountId),
                linkedExisting = linkedExisting,
                undone = false,
                mergedCount = maxOf(meta.mergedCount, meta.sourceLabels.size, linkedNotifIds.size)
            )
            db.pendingDao().update(
                confirmed.copy(
                    lastEvidenceAt = now,
                    relatedTxId = resolvedTxId,
                    suggestedAccountId = accountId,
                    note = newMeta.encode()
                ).toEntity()
            )
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.PENDING_CONFIRM.name, entityType = "pending",
                    entityId = pendingId,
                    detail = "credit discovery confirmed -> tx $resolvedTxId account=$accountId product=$product " +
                        (if (linkedExisting) "linkedExisting=true" else "createdExpense=true") +
                        (if (createdProduct) " createdProduct=true" else "")
                )
            )
            resolvedTxId
        }
        refresh(now)
        return CreditDiscoveryResult(
            txId = txId,
            accountId = accountId,
            productName = product,
            linkedExisting = linkedExisting,
            createdProduct = createdProduct
        )
    }

    /**
     * 撤销自动发现确认（“撤销记账”/“拒绝”后可恢复）：
     * - 本流程创建的信用消费：按该交易做全额退款（未出账则欠款与未出账同步回退，已出账/分期由
     *   信用退款调整义务），待确认置为 DISMISSED 并标记 undone；不删除原交易与证据，保留审计。
     * - 关联的是用户已有手动记录：仅解除本次关联并恢复待确认（READY_TO_CONFIRM），不改用户原账。
     * 幂等：已撤销/已忽略直接返回。
     */
    suspend fun undoCreditDiscovery(
        pendingId: Long,
        now: Long = System.currentTimeMillis()
    ): CreditDiscoveryUndoResult = creditDiscoveryMutex.withLock {
        val pendingE = db.pendingDao().getById(pendingId) ?: error("待确认事件不存在")
        require(pendingE.kind == PendingKind.CREDIT_PRODUCT_DISCOVERY.name) { "该记录不是信用产品自动发现" }
        val meta = CreditPendingMeta.decode(pendingE.note) ?: CreditPendingMeta(scene = CreditPendingScene.DISCOVERY)
        if (pendingE.status == PendingStatus.DISMISSED.name || meta.undone) {
            return@withLock CreditDiscoveryUndoResult(refunded = false, reopened = false)
        }
        val txId = pendingE.resolvedTxId
        if (pendingE.status != PendingStatus.CONFIRMED.name || txId == null) {
            error("这笔自动发现尚未确认，无需撤销；可直接忽略或保留稍后确认")
        }
        val tx = db.transactionDao().getById(txId) ?: error("已入账交易不存在")
        val linkedNotifIds = linkedNotificationIdsOf(pendingE.toDomain())
        if (meta.linkedExisting || tx.source != TxSource.PENDING_CONFIRM.name) {
            // 关联到用户已有记录：只取消关联/恢复待确认，不对用户原记录退款。
            val doneAt = maxOf(now, System.currentTimeMillis())
            db.withTransaction {
                for (nid in linkedNotifIds) {
                    db.txSourceDao().getForNotification(nid)
                        .filter { it.txId == txId }
                        .forEach { db.txSourceDao().deleteById(it.id) }
                }
                val fresh = db.pendingDao().getById(pendingId) ?: return@withTransaction
                db.pendingDao().update(
                    fresh.copy(
                        status = PendingStatus.READY_TO_CONFIRM.name,
                        resolvedTxId = null,
                        relatedTxId = null,
                        note = meta.copy(linkedExisting = false, undone = false).encode(),
                        lastEvidenceAt = doneAt
                    )
                )
                db.auditDao().insert(
                    AuditEventEntity(
                        at = doneAt, action = AuditAction.UPDATE.name, entityType = "pending",
                        entityId = pendingId, detail = "undo credit discovery link (keep existing tx $txId)"
                    )
                )
            }
            refresh(doneAt)
            return@withLock CreditDiscoveryUndoResult(refunded = false, reopened = true)
        }
        // 本流程创建的信用消费：单事务内按剩余可退额退款 + 置待确认 DISMISSED，避免半提交与部分退款后超退。
        val doneAt = maxOf(now, System.currentTimeMillis())
        var refunded = false
        db.withTransaction {
            val priorRefunds = db.transactionDao().getAll()
                .filter {
                    it.refundOfTxId == txId &&
                        it.type == TxType.REFUND_CREDIT.name &&
                        it.status == TxStatus.POSTED.name
                }
                .sumExactOf { it.amountCents }
            val remainingToRefund = tx.amountCents - priorRefunds
            if (remainingToRefund > 0L) {
                recordCreditRefundInTx(
                    originalTxId = txId,
                    amountCents = remainingToRefund,
                    occurredAt = doneAt,
                    now = doneAt
                )
                refunded = true
            }
            val fresh = db.pendingDao().getById(pendingId) ?: return@withTransaction
            val freshMeta = CreditPendingMeta.decode(fresh.note) ?: meta
            db.pendingDao().update(
                fresh.copy(
                    status = PendingStatus.DISMISSED.name,
                    resolvedTxId = txId,
                    relatedTxId = txId,
                    note = freshMeta.copy(undone = true, linkedExisting = false).encode(),
                    lastEvidenceAt = doneAt
                )
            )
            db.auditDao().insert(
                AuditEventEntity(
                    at = doneAt, action = AuditAction.REVERSE.name, entityType = "pending",
                    entityId = pendingId,
                    detail = "undo credit discovery confirmed expense -> refund tx $txId (refunded=$refunded)"
                )
            )
        }
        refresh(doneAt)
        CreditDiscoveryUndoResult(refunded = refunded, reopened = false)
    }

    /** 主通知 + amount_evidence 中 rawRef=notification:<id> 的已合并证据通知。 */
    private suspend fun linkedNotificationIdsOf(event: PendingEvent): Set<Long> {
        val ids = LinkedHashSet<Long>()
        event.notificationId?.let { ids.add(it) }
        for (ev in db.pendingDao().evidenceFor(event.id)) {
            val ref = ev.rawRef ?: continue
            if (!ref.startsWith("notification:")) continue
            ref.removePrefix("notification:").toLongOrNull()?.let { ids.add(it) }
        }
        return ids
    }

    // ------------------------------------------------------------- 待确认

    suspend fun confirmPending(
        pendingId: Long,
        request: PendingConfirmRequest,
        review: PendingReview? = null,
        clock: () -> Long = System::currentTimeMillis
    ): Long {
        val txId = db.withTransaction {
            if (review != null) db.verifyReview(pendingId, review)
            val pendingE = db.pendingDao().getById(pendingId) ?: error("待确认事件不存在")
            if (pendingE.status == PendingStatus.CONFIRMED.name && pendingE.resolvedTxId != null) {
                return@withTransaction pendingE.resolvedTxId!!
            }
            var event = pendingE.toDomain()
            val now = clock()
            val evidence = db.pendingDao().evidenceFor(pendingId).map { it.toDomain() }
            require(pendingE.kind != PendingKind.FUNDING_RECLASS.name) { "请在原流水核对扣款账户" }
            require(pendingE.expiresAt == null || pendingE.expiresAt > now) { "这条提醒已过期，请重新核对" }
            val amount = request.amountCents ?: event.knownAmountCents ?: evidence.lastOrNull { it.amountCents != null }?.amountCents
                ?: error("金额未知，不能确认")
            require(review == null || review.checkedAmount == amount) { "金额已变化，请重新核对同额流水" }
            if (request.transferCandidates != null) {
                require(request.transferCandidates == selfTransferCandidates(pendingId, now, amount)) {
                    "可合并的流水已变化，请重新核对"
                }
            }
            if (request.amountCents != null) {
                event = PendingStateMachine.applyEvidence(
                    event,
                    AmountEvidence(
                        pendingEventId = event.id, source = AmountEvidenceSource.MANUAL,
                        amountCents = request.amountCents, confidence = 100, createdAt = now
                    ),
                    now
                )
                db.pendingDao().insertEvidence(
                    AmountEvidenceEntity(
                        pendingEventId = pendingId, source = AmountEvidenceSource.MANUAL.name,
                        amountCents = request.amountCents, confidence = 100, createdAt = now
                    )
                )
            }
            val classification = request.classification
            val txKind = request.txKind
                ?: classification?.let { classificationToTxKind(it) }
                ?: throw IllegalArgumentException("请选择交易性质")
            val direction = request.direction ?: directionOfKind(txKind)
            event = PendingStateMachine.classify(event, direction, txKind, now)
            if (event.status != PendingStatus.READY_TO_CONFIRM) {
                throw IllegalArgumentException("事件状态 ${event.status} 不能确认")
            }
            val accounts = db.accountDao().getAll().map { it.toDomain() }
            val tx = buildTransactionForPending(event, txKind, amount, accounts, request, classification)
                ?: throw IllegalArgumentException("无法完成入账：缺少账户或关联交易")
            val inserted = persistTransaction(tx, notificationId = pendingE.notificationId, sourceRole = TxSourceRole.MANUAL)
            if (tx.type == TxType.REPAYMENT) {
                val creditId = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
                if (creditId != null) allocateExistingRepayment(inserted, creditId, tx.amountCents, now)
            }
            // 用户确认还款/信用消费时选择的目标信用账户：若待确认带产品线索，记住“产品键 → 账户”，
            // 下次同一产品的通知/短信直接复用，不再询问；不改变金额与账务语义。
            if (tx.type == TxType.REPAYMENT || tx.type == TxType.EXPENSE_CREDIT) {
                val creditId = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
                val hint = creditProductHintFromNote(pendingE.note)
                if (creditId != null && hint != null) rememberProductAccount(hint, creditId)
            }
            if (pendingE.notificationId != null) {
                db.notificationDao().linkToTx(
                    pendingE.notificationId, inserted, NotificationRecordStatus.LINKED.name, now
                )
            }
            // 附加到待确认的佐证通知（rawRef=notification:<id>，例如内部划转的银行快捷支付/钱包通知）
            // 一并关联到新交易（保持 EVIDENCE_ONLY，不重复入账），保留完整证据链。
            val linkedNotificationIds = mutableSetOf<Long>()
            pendingE.notificationId?.let { linkedNotificationIds.add(it) }
            for (ev in db.pendingDao().evidenceFor(pendingId)) {
                val ref = ev.rawRef ?: continue
                if (!ref.startsWith("notification:")) continue
                val nid = ref.removePrefix("notification:").toLongOrNull() ?: continue
                if (!linkedNotificationIds.add(nid)) continue
                db.notificationDao().linkToTx(nid, inserted, NotificationRecordStatus.EVIDENCE_ONLY.name, now)
                // 佐证通知也补一条 tx_sources（来源 role 按通知渠道推导，如 BANK_SMS/WALLET），保留完整证据链
                db.notificationDao().getById(nid)?.let { rec ->
                    db.txSourceDao().insert(
                        TxSourceEntity(
                            txId = inserted,
                            role = roleForNotificationRecord(rec).name,
                            notificationId = nid,
                            matchConfidence = ev.confidence,
                            linkedAt = now
                        )
                    )
                }
            }
            val confirmed = PendingStateMachine.confirm(event, inserted, now)
            db.pendingDao().update(
                confirmed.copy(lastEvidenceAt = now).toEntity()
            )
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.PENDING_CONFIRM.name, entityType = "pending",
                    entityId = pendingId, detail = "confirmed -> tx $inserted"
                )
            )
            inserted
        }
        refresh(clock())
        return txId
    }

    suspend fun dismissPending(pendingId: Long) {
        db.withTransaction {
            val pendingE = db.pendingDao().getById(pendingId) ?: return@withTransaction
            val now = System.currentTimeMillis()
            val dismissed = PendingStateMachine.dismiss(pendingE.toDomain(), now)
            db.pendingDao().update(dismissed.toEntity())
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.PENDING_DISMISS.name, entityType = "pending",
                    entityId = pendingId, detail = "dismissed"
                )
            )
        }
        refresh()
    }

    /** 用户确认转账/红包已经到账；只解除“等待到账”，不直接入账。 */
    suspend fun markPendingClaimed(pendingId: Long) {
        db.withTransaction {
            val pendingE = db.pendingDao().getById(pendingId) ?: return@withTransaction
            val now = System.currentTimeMillis()
            val claimed = PendingStateMachine.markClaimed(pendingE.toDomain(), now)
            db.pendingDao().update(claimed.toEntity())
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.PENDING_CLAIM.name, entityType = "pending",
                    entityId = pendingId, detail = "claimed -> ${claimed.status}"
                )
            )
        }
        refresh()
    }

    // ------------------------------------------------------------- 手动账务

    suspend fun addManualExpense(
        amountCents: Long,
        cashAccountId: Long,
        occurredAt: Long = System.currentTimeMillis(),
        merchant: String? = null,
        note: String = "",
        category: String? = null,
        necessary: Boolean = false
    ): Long {
        val txId = db.withTransaction {
            val tx = Transactions.expenseCash(
                amountCents = amountCents, cashAccountId = cashAccountId,
                allocations = listOf(Transactions.dailyAllocation(amountCents)),
                occurredAt = occurredAt, merchant = merchant, note = note
            ).copy(category = category)
            val id = persistTransaction(tx)
            if (necessary) markNecessary(id)
            auditCreate(id, "manual cash expense", occurredAt)
            id
        }
        refresh()
        return txId
    }

    suspend fun addManualIncome(
        amountCents: Long,
        cashAccountId: Long,
        occurredAt: Long = System.currentTimeMillis(),
        merchant: String? = null,
        note: String = "",
        category: String? = null
    ): Long {
        val txId = db.withTransaction {
            val tx = Transactions.income(amountCents, cashAccountId, occurredAt, merchant, note).copy(category = category)
            val id = persistTransaction(tx)
            auditCreate(id, "manual income", occurredAt)
            id
        }
        refresh()
        return txId
    }

    suspend fun addManualRepayment(
        amountCents: Long,
        cashAccountId: Long,
        creditAccountId: Long,
        occurredAt: Long = System.currentTimeMillis()
    ): Long {
        val credit = db.accountDao().getById(creditAccountId)
        require(credit != null && credit.kind == AccountKind.CREDIT.name) { "还款目标必须是信用账户" }
        return this.recordCreditRepayment(
            creditAccountId = creditAccountId, cashAccountId = cashAccountId,
            amountCents = amountCents, occurredAt = occurredAt
        )
    }

    data class TransferReview(
        val amountCents: Long, val from: Long, val to: Long, val occurredAt: Long,
        val fromAsOf: Long?, val toAsOf: Long?
    ) {
        val effect: String get() = when {
            fromAsOf != null && toAsOf != null -> "两边余额均已核对，本次只补流水。"
            fromAsOf != null -> "转出账户已核对，仅增加转入账户余额。"
            else -> "转入账户已核对，仅减少转出账户余额。"
        }
    }

    class ReviewTransfer(val review: TransferReview) : IllegalStateException(review.effect)

    suspend fun addManualTransfer(
        amountCents: Long,
        fromAccountId: Long,
        toAccountId: Long,
        occurredAt: Long = System.currentTimeMillis(),
        note: String = "",
        checkCashAccounts: Boolean = false,
        reviewed: TransferReview? = null
    ): Long {
        val txId = db.withTransaction {
            val tx = Transactions.transfer(amountCents, fromAccountId, toAccountId, occurredAt, note = note)
            if (checkCashAccounts) {
                val now = System.currentTimeMillis()
                val data = loadAll()
                require(occurredAt <= now) { "转账时间不能晚于现在" }
                require(fromAccountId != toAccountId) { "转入与转出账户必须不同" }
                val legs = listOf(fromAccountId, toAccountId)
                for (id in legs) {
                    require(data.accounts.any { it.id == id && it.kind == AccountKind.CASH && !it.archived }) {
                        "账户状态已变，请重新选择"
                    }
                }
                // Backfills follow the per-account cutoff. Present the exact effect before committing.
                fun covered(id: Long) = LedgerEngine.latestSnapshot(data.snapshots, id, now)?.asOf
                    ?.takeIf { occurredAt <= it }
                val from = covered(fromAccountId)
                val to = covered(toAccountId)
                if (from != null || to != null) {
                    val review = TransferReview(amountCents, fromAccountId, toAccountId, occurredAt, from, to)
                    if (reviewed != review) throw ReviewTransfer(review)
                } else require(reviewed == null) { "余额核对状态已变化，请重新确认" }
                if (from == null) {
                    val before = LedgerEngine.balanceAt(fromAccountId, data.snapshots, data.transactions, now)
                    require(amountCents <= before) { "转出金额超过账户余额" }
                }
                if (to == null) SafeMoneyMath.addExact(
                    LedgerEngine.balanceAt(toAccountId, data.snapshots, data.transactions, now), amountCents)
            }
            val id = persistTransaction(tx)
            auditCreate(id, "manual transfer", occurredAt)
            id
        }
        refresh()
        return txId
    }

    suspend fun refundTransaction(
        txId: Long,
        amountCents: Long = -1,
        occurredAt: Long = System.currentTimeMillis(),
        now: Long = occurredAt
    ): Long {
        val originalEntity = db.transactionDao().getById(txId)
        if (originalEntity?.type == TxType.EXPENSE_CREDIT.name) {
            return this.recordCreditRefund(originalTxId = txId, amountCents = amountCents, occurredAt = occurredAt, now = now)
        }
        val refundId = db.withTransaction {
            val original = loadTransaction(txId) ?: error("交易不存在")
            require(original.type == TxType.EXPENSE_CASH && original.status == TxStatus.POSTED) { "请核对原支出状态" }
            val amount = if (amountCents == -1L) m5RefundableCents(txId) else amountCents
            val refund = Transactions.refund(original, amount, occurredAt)
            // 应急金恢复由 persistTransaction 在同一事务中唯一写入。
            val id = persistTransaction(refund)
            db.auditDao().insert(
                AuditEventEntity(
                    at = refund.occurredAt, action = AuditAction.REFUND.name,
                    entityType = "transaction", entityId = id, detail = "refund of $txId"
                )
            )
            id
        }
        refresh(now)
        return refundId
    }

    suspend fun reverseTransaction(txId: Long, reason: String, now: Long = System.currentTimeMillis()) {
        val entity = db.transactionDao().getById(txId)
        if (entity?.type == TxType.REPAYMENT.name) {
            this.reverseRepayment(txId, reason, now)
            return
        }
        if (entity?.type == TxType.EXPENSE_CREDIT.name || entity?.type == TxType.REFUND_CREDIT.name) {
            throw IllegalArgumentException("信用消费/信用退款请使用退款或相应调整，不能用普通撤销绕过义务")
        }
        db.withTransaction {
            val current = db.transactionDao().getById(txId) ?: error("交易不存在")
            if (current.status == TxStatus.REVERSED.name) return@withTransaction
            if (current.type == TxType.EXPENSE_CASH.name) requireNoCashRefunds(txId)
            val allocations = db.transactionDao().allocationsFor(txId).map { it.toDomain() }
            if (current.type == TxType.EXPENSE_CASH.name && allocations.any { it.fixedCostId != null }) {
                val owner = db.fixedCostDao().forPayment(txId)
                require(owner != null && owner.paidTxId == txId &&
                    owner.status in setOf(FixedCostStatus.PARTIAL.name, FixedCostStatus.PAID.name) &&
                    owner.cycleId == db.cycleDao().latestActive()?.id && db.fixedCostDao().payments(owner.id)
                        .count { it.status == TxStatus.POSTED.name } == 1) {
                    "多次或跨期固定支付请从固定支出核对并撤销"
                }
            }
            // R12: 撤销曾恢复应急金的退款前，必须确认当前应急金余额足够扣回，避免 E < 0。
            val emergencyDeduct = allocations
                .filter { it.funding == Funding.EMERGENCY && !current.type.startsWith("EXPENSE") }
                .sumExactOf { it.amountCents }
            if (emergencyDeduct > 0L) {
                val emgNow = loadAll().emergency.balanceAt(now)
                require(emgNow >= emergencyDeduct) {
                    "当前应急金余额（${Money.format(emgNow)}）不足以撤销该笔应急恢复（${Money.format(emergencyDeduct)}），否则应急金将变为负数"
                }
            }
            db.transactionDao().updateStatus(txId, TxStatus.REVERSED.name, now)
            for (allocation in allocations) {
                when (allocation.funding) {
                    Funding.EMERGENCY -> {
                        val sign = if (current.type.startsWith("EXPENSE")) 1L else -1L
                        db.emergencyDao().insertEvent(
                            EmergencyEventEntity(
                                at = now, type = EmergencyEventType.ADJUST.name,
                                amountCents = sign * allocation.amountCents, txId = txId,
                                note = "reverse tx $txId"
                            )
                        )
                    }
                    Funding.FIXED_RESERVE -> {
                        allocation.fixedCostId?.let { id ->
                            db.fixedCostDao().getById(id)?.let { cost ->
                                val newPaid = (cost.paidCents - allocation.amountCents).coerceAtLeast(0L)
                                val newStatus = when {
                                    newPaid <= 0L -> FixedCostStatus.PLANNED.name
                                    newPaid < cost.plannedCents -> FixedCostStatus.PARTIAL.name
                                    else -> FixedCostStatus.PAID.name
                                }
                                val clearLink = newPaid <= 0L || cost.paidTxId == txId
                                db.fixedCostDao().update(
                                    cost.copy(
                                        paidCents = newPaid,
                                        status = newStatus,
                                        paidAt = if (clearLink) null else cost.paidAt,
                                        paidTxId = if (clearLink) null else cost.paidTxId,
                                        actualPaidCents = if (clearLink) null else cost.actualPaidCents,
                                        updatedAt = now
                                    )
                                )
                            }
                        }
                    }
                    else -> Unit
                }
            }
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.REVERSE.name, entityType = "transaction",
                    entityId = txId, detail = reason
                )
            )
        }
        refresh(now)
    }

    // ------------------------------------------------------------- 预算 / 余额

    private suspend fun writeCalibration(accountId: Long, actualBalanceCents: Long, now: Long) {
        db.snapshotDao().insert(
            BalanceSnapshotEntity(
                accountId = accountId, asOf = now, balanceCents = actualBalanceCents,
                reason = SnapshotReason.CALIBRATION.name, createdAt = now
            )
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CALIBRATE.name, entityType = "account",
                entityId = accountId, detail = "balance -> $actualBalanceCents"
            )
        )
    }

    suspend fun calibrate(accountId: Long, actualBalanceCents: Long, resetToday: Boolean = true) {
        SafeMoneyMath.requireWithinCeiling(actualBalanceCents, "校准余额")
        db.withTransaction {
            val now = System.currentTimeMillis()
            writeCalibration(accountId, actualBalanceCents, now)
            setMeta(META_LAST_RECONCILE, now.toString())
            if (resetToday) recreatePlan(now)
        }
        refreshWithReason("余额核对")
    }

    /** Read-only simulation. The same snapshots and budget engine are used when saving. */
    internal suspend fun previewReconciliation(actual: Map<Long, Long>): Long? = db.withTransaction {
        val now = System.currentTimeMillis()
        val data = loadAll()
        val cycle = data.cycle ?: return@withTransaction null
        val calendar = data.calendar(now, zone)
        if (calendar.damaged || data.preferences.damaged) return@withTransaction null
        val liveIds = data.accounts.filter { !it.archived && it.kind == AccountKind.CASH }.map { it.id }.toSet()
        require(liveIds == actual.keys) { "账户已变化，请重新核对" }
        val snapshots = data.snapshots + actual.map { (id, amount) ->
            SafeMoneyMath.requireWithinCeiling(amount)
            BalanceSnapshot(Long.MAX_VALUE, id, now, amount, SnapshotReason.CALIBRATION)
        }
        val after = CashflowBudgetEngine.evaluate(CashflowBudgetEngine.Inputs(
            accounts = data.accounts, snapshots = snapshots,
            transactions = calendar.budgetTransactions().filter { !it.historicalOnly }, emergency = data.emergency,
            fixedCosts = calendar.budgetRows(data.fixedCosts, cycle, zone), cycle = cycle,
            existingPlan = db.dayPlanDao().get(cycle.id, TimeX.epochDay(now, zone))?.toDomain(),
            credit = loadCreditInputs(now), now = now, zone = zone, recalcReason = "余额核对",
            tempReserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)),
            previousTrace = db.appMetaDao().get(META_BUDGET_TRACE)?.let { BudgetTrace.decode(it) },
            forward = data.preferences.context(calendar)
        ))
        when (after.status) {
            BudgetStatus.ACTIVE, BudgetStatus.ESTIMATED -> if (after.forward != null) after.m6TodayRemainingCents else after.remainingCents
            else -> null
        }
    }

    /** Compare the complete preview with the live book, then record all balances at one cutoff. */
    internal suspend fun reconcileCash(expected: Map<Long, Long>, actual: Map<Long, Long>) {
        require(expected.isNotEmpty() && expected.keys == actual.keys) { "账户列表已变，请重新核对" }
        actual.values.forEach { SafeMoneyMath.requireWithinCeiling(it, "校准余额") }
        actual.values.fold(0L) { sum, n -> SafeMoneyMath.addExact(sum, n) }
        db.withTransaction {
            val now = System.currentTimeMillis()
            val data = loadAll()
            val live = data.accounts.filter { it.kind == AccountKind.CASH && !it.archived }
                .associate { it.id to LedgerEngine.balanceAt(it.id, data.snapshots, data.transactions, now) }
            require(live == expected) { "账面余额已变化，请重新核对" }
            actual.forEach { (id, cents) -> writeCalibration(id, cents, now) }
            setMeta(META_LAST_RECONCILE, now.toString())
        }
        refreshWithReason("余额核对")
    }

    suspend fun recalculateToday() {
        db.withTransaction {
            recreatePlan(System.currentTimeMillis())
        }
        refresh()
    }

    // ------------------------------------------------------------- 应急 / 固定预留

    suspend fun topUpEmergency(
        amountCents: Long, now: Long = System.currentTimeMillis(), reviewedBalance: Long? = null
    ) {
        require(amountCents > 0)
        SafeMoneyMath.requireWithinCeiling(amountCents, "补充金额")
        db.withTransaction {
            val data = loadAll()
            val balance = data.emergency.balanceAt(now)
            require(reviewedBalance == null || balance == reviewedBalance) { "应急金余额已变化，请重新核对" }
            val free = emergencyLimit(
                LedgerEngine.cashCents(data.accounts, data.snapshots, data.transactions, now),
                LedgerEngine.availableCents(data.accounts, data.snapshots, data.transactions, now), balance,
                LedgerEngine.reserveCents(data.calendar(now, zone).budgetRows(data.fixedCosts, data.cycle, zone), now)
            )
            require(amountCents <= free) { "最多可补充 ${Money.format(free)}" }
            db.emergencyDao().insertEvent(
                EmergencyEventEntity(at = now, type = EmergencyEventType.TOPUP.name, amountCents = amountCents)
            )
            db.auditDao().insert(
                AuditEventEntity(at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "emergency", detail = "topup $amountCents")
            )
        }
        refreshWithReason("应急金补充", now)
    }

    suspend fun drawEmergency(
        amountCents: Long, now: Long = System.currentTimeMillis(), reviewedBalance: Long? = null
    ) {
        require(amountCents > 0)
        db.withTransaction {
            val data = loadAll()
            val balance = data.emergency.balanceAt(now)
            require(reviewedBalance == null || balance == reviewedBalance) { "应急金余额已变化，请重新核对" }
            require(amountCents <= balance) { "超过应急资金余额" }
            db.emergencyDao().insertEvent(
                EmergencyEventEntity(at = now, type = EmergencyEventType.DRAW.name, amountCents = -amountCents)
            )
            db.auditDao().insert(
                AuditEventEntity(at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "emergency", detail = "draw $amountCents")
            )
        }
        refreshWithReason("应急金动用", now)
    }

    suspend fun payEmergencyExpense(amountCents: Long, cashAccountId: Long, now: Long = System.currentTimeMillis()): Long {
        require(amountCents > 0)
        val txId = db.withTransaction {
            val data = loadAll()
            val emergencyBalance = data.emergency.balanceAt(now)
            val fromEmergency = minOf(amountCents, emergencyBalance)
            val daily = amountCents - fromEmergency
            val allocations = buildList {
                if (fromEmergency > 0) add(Transactions.emergencyAllocation(fromEmergency))
                if (daily > 0) add(Transactions.dailyAllocation(daily))
            }
            val tx = Transactions.expenseCash(
                amountCents = amountCents, cashAccountId = cashAccountId,
                allocations = allocations, occurredAt = now, merchant = "应急支出",
                note = "emergency=$fromEmergency daily=$daily"
            )
            val id = persistTransaction(tx)
            if (fromEmergency > 0) {
                db.emergencyDao().insertEvent(
                    EmergencyEventEntity(
                        at = now, type = EmergencyEventType.EXPENSE.name,
                        amountCents = -fromEmergency, txId = id
                    )
                )
            }
            auditCreate(id, "emergency expense", now)
            id
        }
        refreshWithReason("应急支出", now)
        return txId
    }

    suspend fun payFixedCost(fixedCostId: Long, actualCents: Long, cashAccountId: Long, now: Long = System.currentTimeMillis()): Long {
        val txId = db.withTransaction {
            val cost = db.fixedCostDao().getById(fixedCostId) ?: error("固定支出不存在")
            require(cost.paidAt == null) { "固定支出已支付" }
            require(actualCents > 0)
            val reservePart = minOf(actualCents, cost.plannedCents)
            val dailyPart = actualCents - reservePart
            val allocations = buildList {
                if (reservePart > 0) add(Transactions.reserveAllocation(reservePart, fixedCostId))
                if (dailyPart > 0) add(Transactions.dailyAllocation(dailyPart))
            }
            val tx = Transactions.expenseCash(
                amountCents = actualCents, cashAccountId = cashAccountId, allocations = allocations,
                occurredAt = now, merchant = cost.name, note = "fixed cost ${cost.name}"
            )
            val id = persistTransaction(tx)
            db.fixedCostDao().update(
                cost.copy(
                    paidAt = now, paidTxId = id, actualPaidCents = actualCents,
                    paidCents = reservePart, status = FixedCostStatus.PAID.name, updatedAt = now
                )
            )
            auditCreate(id, "fixed cost payment", now)
            id
        }
        refreshWithReason("固定支出支付", now)
        return txId
    }

    // ------------------------------------------------------------- 导入

    suspend fun importStatementRows(
        sourceSystem: String,
        batchRef: String,
        rows: List<StatementRowData>
    ): ImportSummary {
        val summary = db.withTransaction {
            db.importBatchDao().find(sourceSystem, batchRef)?.let {
                return@withTransaction ImportSummary(
                    it.id, it.rowCount, imported = 0, duplicates = it.rowCount,
                    message = "批次已导入，幂等跳过（首次导入 ${it.importedCount} 条）"
                )
            }
            var imported = 0
            var duplicates = 0
            for (row in rows) {
                val existingRef = db.externalRefDao().find(sourceSystem, row.accountId, row.externalId)
                if (existingRef != null) {
                    duplicates++
                    continue
                }
                val account = db.accountDao().getById(row.accountId)
                if (account == null) {
                    duplicates++
                    continue
                }
                val type: TxType
                when (row.direction) {
                    DirectionHint.EXPENSE ->
                        type = if (account.kind == AccountKind.CASH.name) TxType.EXPENSE_CASH else TxType.EXPENSE_CREDIT
                    DirectionHint.INCOME -> type = TxType.INCOME
                    DirectionHint.REFUND ->
                        type = if (account.kind == AccountKind.CASH.name) TxType.REFUND_CASH else TxType.REFUND_CREDIT
                    else -> {
                        duplicates++
                        continue
                    }
                }
                val tx = when (type) {
                    TxType.EXPENSE_CASH -> Transactions.expenseCash(
                        row.amountCents, row.accountId, listOf(Transactions.dailyAllocation(row.amountCents)),
                        row.occurredAt, row.merchant, row.channel, source = TxSource.IMPORT
                    )
                    TxType.EXPENSE_CREDIT -> Transactions.expenseCredit(
                        row.amountCents, row.accountId, listOf(Transactions.dailyAllocation(row.amountCents)),
                        row.occurredAt, row.merchant, row.channel, source = TxSource.IMPORT
                    )
                    TxType.INCOME -> Transactions.income(
                        row.amountCents, row.accountId, row.occurredAt, row.merchant,
                        source = TxSource.IMPORT
                    )
                    TxType.REFUND_CASH -> LedgerTransaction(
                        type = TxType.REFUND_CASH, amountCents = row.amountCents, occurredAt = row.occurredAt,
                        merchant = row.merchant, channel = row.channel, source = TxSource.IMPORT,
                        postings = listOf(Posting(accountId = row.accountId, amountCents = row.amountCents, role = PostingRole.CASH_LEG)),
                        allocations = listOf(Transactions.dailyAllocation(row.amountCents))
                    )
                    TxType.REFUND_CREDIT -> LedgerTransaction(
                        type = TxType.REFUND_CREDIT, amountCents = row.amountCents, occurredAt = row.occurredAt,
                        merchant = row.merchant, channel = row.channel, source = TxSource.IMPORT,
                        postings = listOf(Posting(accountId = row.accountId, amountCents = row.amountCents, role = PostingRole.CREDIT_LEG)),
                        allocations = listOf(Transactions.dailyAllocation(row.amountCents))
                    )
                    else -> continue
                }
                val inserted = persistTransaction(tx)
                db.externalRefDao().insert(
                    ExternalRefEntity(
                        txId = inserted, sourceSystem = sourceSystem,
                        accountId = row.accountId, externalId = row.externalId
                    )
                )
                imported++
            }
            val batchId = db.importBatchDao().insert(
                ImportBatchEntity(
                    sourceSystem = sourceSystem, batchRef = batchRef,
                    rowCount = rows.size, importedCount = imported, duplicateCount = duplicates
                )
            )
            ImportSummary(batchId, rows.size, imported, duplicates, "导入完成：$imported 条，重复 $duplicates 条")
        }
        refresh()
        return summary
    }

    // ------------------------------------------------------------- 查询

    suspend fun transactionDetail(txId: Long): TransactionDetail? {
        val tx = loadTransaction(txId) ?: return null
        val sources = db.txSourceDao().getForTx(txId).map { it.toDomain() }
        val notifications = sources.mapNotNull { source ->
            source.notificationId?.let { db.notificationDao().getById(it)?.toDomain() }
        }
        val audit = db.auditDao().forEntity("transaction", txId).map { it.toDomain() }
        val creditAllocations = if (tx.type == TxType.REPAYMENT) {
            db.creditAllocationDao().getByTx(txId).map { it.toDomain() }
        } else emptyList()
        return TransactionDetail(tx, sources, notifications, audit, creditAllocations)
    }

    suspend fun recentNotifications(limit: Int = 100): List<NotificationRecord> =
        db.notificationDao().recent(limit).map { it.toDomain() }

    suspend fun pendingEvidence(pendingId: Long): List<AmountEvidence> =
        db.pendingDao().evidenceFor(pendingId).map { it.toDomain() }

    // ------------------------------------------------------------- 内部实现

internal data class LoadedData(
        val preferences: BudgetPreferences,
        val book: RuleBook,
        val accounts: List<Account>,
        val snapshots: List<BalanceSnapshot>,
        val transactions: List<LedgerTransaction>,
        val transactionEntities: List<TransactionEntity>,
        val fixedCosts: List<FixedCost>,
        val emergency: EmergencyState,
        val cycle: BudgetCycle?,
        val pending: List<PendingEvent>,
        val sources: List<TxSourceRecord>,
        val notificationEntities: List<NotificationRecordEntity>
    )

internal suspend fun loadAll(): LoadedData {
        val accountEntities = db.accountDao().getAll()
        val snapshotEntities = db.snapshotDao().getAll()
        val txEntities = db.transactionDao().getAll()
        val postings = db.transactionDao().getAllPostings().groupBy { it.txId }
        val allocations = db.transactionDao().getAllAllocations().groupBy { it.txId }
        // Older credit payments stored the fixed ID only in the immutable creation record.
        // Read it as a link for budgeting and statistics. A user memo is never a payment link.
        val legacyFixed = if (allocations.values.any { list -> list.any {
                it.funding == Funding.CREDIT_DEFERRED.name && it.fixedCostId == null
            } }) db.fixedCostDao().legacyCreditPayments().mapNotNull { entry ->
            val txId = entry.entityId ?: return@mapNotNull null
            entry.detail.substringAfter('#').substringBefore(" actual=").toLongOrNull()?.let { txId to it }
        }.toMap() else emptyMap()
        val transactions = txEntities.map { entity ->
            val parts = allocations[entity.id].orEmpty()
            val id = legacyFixed[entity.id]
            val linked = if (id == null || entity.type != TxType.EXPENSE_CREDIT.name) parts
            else parts.map { part -> if (part.funding == Funding.CREDIT_DEFERRED.name && part.fixedCostId == null)
                part.copy(fixedCostId = id) else part }
            entity.toDomain(postings[entity.id].orEmpty(), linked)
        }
        val fixedCosts = db.fixedCostDao().getAll().map { it.toDomain() }
            val fundEntity = db.emergencyDao().getFund()
            val emergencyEvents = db.emergencyDao().getEvents()
            val emergency = fundEntity?.toState(emergencyEvents)
                // 没有任何应急金行时（如 quickStart / 从零开始）：没有初始余额，但之后的事件仍必须可见。
                // 旧实现 initialAt=Long.MAX_VALUE 会让 balanceAt 永远返回 0，且会丢掉事件，导致新周期转入应急金/补充后显示为 0。
                ?: EmergencyState(0, 0, 0L, emergencyEvents.map { it.toDomain() })
        val cycle = db.cycleDao().latest()?.toDomain()
        val pending = db.pendingDao().getAll().map { it.toDomain() }
        val sources = db.txSourceDao().getAll().map { it.toDomain() }
        return LoadedData(
            preferences = readBudgetPreferences(),
            book = readRules(),
            accounts = accountEntities.map { it.toDomain() },
            snapshots = snapshotEntities.map { it.toDomain() },
            transactions = transactions,
            transactionEntities = txEntities,
            fixedCosts = fixedCosts,
            emergency = emergency,
            cycle = cycle,
            pending = pending,
            sources = sources,
            notificationEntities = db.notificationDao().recent(60)
        )
    }

    internal suspend fun loadTransaction(txId: Long): LedgerTransaction? {
        val entity = db.transactionDao().getById(txId) ?: return null
        return entity.toDomain(
            db.transactionDao().postingsFor(txId),
            db.transactionDao().allocationsFor(txId)
        )
    }

    internal suspend fun readStoredCreditState(): CreditState {
        val raw = db.appMetaDao().get(META_CREDIT_COMPLETENESS) ?: return CreditState.UNKNOWN
        return when (raw) {
            "CONFIRMED_NONE" -> CreditState.CONFIRMED_NONE
            "COMPLETE" -> CreditState.COMPLETE
            "INCOMPLETE" -> CreditState.INCOMPLETE
            "LEGACY" -> CreditState.LEGACY
            "ESTIMATED" -> CreditState.ESTIMATED
            else -> CreditState.UNKNOWN
        }
    }

    /** 读取完整信用输入；refresh 与写操作前的检查共用。 */
    internal suspend fun loadCreditInputs(now: Long): CreditInputs {
        val accountEntities = db.accountDao().getAll()
        val snapshotEntities = db.snapshotDao().getAll()
        val txEntities = db.transactionDao().getAll()
        val postings = db.transactionDao().getAllPostings().groupBy { it.txId }
        val allocations = db.transactionDao().getAllAllocations().groupBy { it.txId }
        val transactions = txEntities.map { it.toDomain(postings[it.id].orEmpty(), allocations[it.id].orEmpty()) }
        val cycle = db.cycleDao().latest()?.toDomain()
        val today = TimeX.epochDay(now, zone)
        val daysLeft = if (cycle != null && today in cycle.startEpochDay..cycle.endEpochDay) {
            (cycle.endEpochDay - today + 1).toInt()
        } else 0
        val coverage = db.appMetaDao().get(META_COVERAGE_DAYS)?.toIntOrNull()
            ?.takeIf { it in setOf(7, 30, 60, 90) } ?: 30
        val nextIncome = db.appMetaDao().get(META_NEXT_INCOME_DATE)?.toLongOrNull()
        return CreditInputs(
            accounts = accountEntities.map { it.toDomain() },
            snapshots = snapshotEntities.map { it.toDomain() },
            transactions = transactions.filter { !it.historicalOnly },
            profiles = db.creditProfileDao().getAll().map { it.toDomain() },
            bills = db.creditBillDao().getAll().map { it.toDomain() },
            plans = db.creditPlanDao().getAll().map { it.toDomain() },
            periods = db.creditPeriodDao().getAll().map { it.toDomain() },
            allocations = db.creditAllocationDao().getAll().map { it.toDomain() },
            billItems = db.creditBillItemDao().getAll().map { it.toDomain() },
            feeLinks = db.creditFeeLinkDao().getAll().map { it.toDomain() },
            adjustments = db.creditAdjustmentDao().getAll().map { it.toDomain() },
            now = now,
            todayEpochDay = today,
            daysLeft = daysLeft,
            coverageDays = coverage,
            nextIncomeDateEpochDay = nextIncome,
            storedCreditState = readStoredCreditState(),
            overviewConfirmed = db.appMetaDao().get(META_OVERVIEW_CONFIRMED) == "true"
        )
    }

    private suspend fun buildCandidates(now: Long): List<TxCandidate> {
        val since = now - 2L * 24 * 60 * 60 * 1000
        val txs = db.transactionDao().getPostedSince(since)
        if (txs.isEmpty()) return emptyList()
        val sources = db.txSourceDao().getAll().groupBy { it.txId }
        return txs.map { entity ->
            val txSources = sources[entity.id].orEmpty()
            val isCreditTx = entity.type == TxType.EXPENSE_CREDIT.name || entity.type == TxType.REFUND_CREDIT.name
            TxCandidate(
                txId = entity.id,
                amountCents = entity.amountCents,
                direction = directionOfType(entity.type),
                type = runCatching { TxType.valueOf(entity.type) }.getOrNull(),
                merchant = entity.merchant,
                occurredAt = entity.occurredAt,
                channels = setOfNotNull(entity.channel),
                roles = txSources.map { it.role }.toSet(),
                hasBankSource = txSources.any { it.role == TxSourceRole.BANK_APP.name || it.role == TxSourceRole.BANK_SMS.name },
                hasWalletSource = txSources.any { it.role == TxSourceRole.WALLET.name },
                hasCarrierSource = txSources.any { it.role == TxSourceRole.CARRIER_CONFIRMATION.name },
                sourceCount = txSources.size,
                // 无来源记录的交易视为手动补录/手动确认：通知/短信到达时在较短时间窗内按
                // 金额+方向+商户兼容关联为佐证，避免“手动记一笔 + 通知又记一笔”重复入账。
                isManualEntry = txSources.isEmpty(),
                creditAccountId = if (isCreditTx) entity.fundingAccountId else null
            )
        }
    }

    // ------------------------------------------------------------- 信用产品匹配 / 自动发现

    private suspend fun readProductMapping(): Map<String, Long> {
        val out = mutableMapOf<String, Long>()
        for (meta in db.appMetaDao().getAll()) {
            if (!meta.key.startsWith(META_PRODUCT_MAP_PREFIX)) continue
            val key = meta.key.removePrefix(META_PRODUCT_MAP_PREFIX).trim()
            val accountId = meta.value.trim().toLongOrNull() ?: continue
            if (key.isNotEmpty()) out[key] = accountId
        }
        return out
    }

    /** 按产品线索匹配已有信用账户：只考虑未归档信用账户；映射优先，多个相似账户返回 Ambiguous。 */
    internal suspend fun matchCreditProductAccount(accounts: List<Account>, productHint: String?): CreditAccountMatch {
        val credits = accounts.filter { it.kind == AccountKind.CREDIT && !it.archived }
        return matchCreditAccount(
            productHint = productHint,
            accounts = credits.map { CreditAccountRef(it.id, it.name) },
            mapping = readProductMapping()
        )
    }

    /** 用户确认一次后持久化“产品键 → 信用账户”映射；后续通知/短信直接复用，不再重复询问或重复创建。 */
    private suspend fun rememberProductAccount(productHint: String?, accountId: Long) {
        val key = CreditProductCatalog.productKey(productHint) ?: return
        db.appMetaDao().upsert(AppMetaEntity(META_PRODUCT_MAP_PREFIX + key, accountId.toString()))
    }

    private fun creditProductTypeOf(productHint: String?): CreditProductType = when (CreditProductCatalog.productKey(productHint)) {
        "花呗" -> CreditProductType.HUABEI
        "京东白条" -> CreditProductType.BAITIAO
        "美团月付" -> CreditProductType.MEITUAN
        else -> CreditProductType.CUSTOM
    }

    private suspend fun creditLegAccountId(tx: LedgerTransaction): Long? =
        tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId ?: tx.fundingAccountId

    private fun merchantCompatible(a: String?, b: String?): Boolean {
        val left = a?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        val right = b?.trim()?.takeIf { it.isNotEmpty() } ?: return true
        return left == right || left.contains(right) || right.contains(left)
    }

    /**
     * 自动发现待确认：把一笔无法唯一匹配已有信用账户的信用消费挂起，等待用户确认
     * “添加产品并记账 / 关联已有产品并记账”。只记录该笔金额，不推断历史欠款；
     * 候选账户列出所有相似账户（多个时由用户选），不取第一个。
     */
    internal suspend fun createCreditDiscoveryPending(
        parsed: ParsedNotification,
        captured: CapturedNotification,
        notificationId: Long,
        now: Long,
        reason: String
    ): Long {
        val product = parsed.creditProduct?.trim().orEmpty()
        val amount = parsed.amountCents?.takeIf { it > 0L }
        val accounts = db.accountDao().getAll().map { it.toDomain() }
        val match = matchCreditProductAccount(accounts, product)
        val role = roleFor(parsed, captured)
        val meta = CreditPendingMeta(
            scene = CreditPendingScene.DISCOVERY,
            product = product,
            productKey = CreditProductCatalog.productKey(product),
            candidateAccountIds = match.candidateIds,
            sourceLabels = listOf(creditSourceLabel(role.name)),
            sourceRoles = listOf(role.name),
            mergedCount = 1,
            merchant = parsed.merchant,
            channel = parsed.channel
        )
        val event = PendingEvent(
            kind = PendingKind.CREDIT_PRODUCT_DISCOVERY,
            status = PendingStatus.WAITING_FOR_CLASSIFICATION,
            directionHint = DirectionHint.EXPENSE,
            title = NotificationPayload.effectiveTitle(captured),
            text = NotificationPayload.effectiveText(captured),
            counterparty = parsed.merchant,
            sourcePackage = captured.packageName,
            notificationId = notificationId,
            occurredAt = if (captured.postTime > 0L) captured.postTime else now,
            discoveredAt = now,
            expiresAt = now + PENDING_TTL_MS,
            knownAmountCents = amount,
            note = meta.encode(),
            suggestedAccountId = match.uniqueAccountId
        )
        val pendingId = db.pendingDao().insert(event.toEntity())
        if (amount != null) {
            db.pendingDao().insertEvidence(
                AmountEvidenceEntity(
                    pendingEventId = pendingId,
                    source = AmountEvidenceSource.LATER_NOTIFICATION.name,
                    amountCents = amount,
                    confidence = parsed.confidence,
                    rawRef = "notification:$notificationId",
                    createdAt = now
                )
            )
        }
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.PENDING_CREATE.name, entityType = "pending",
                entityId = pendingId,
                detail = "credit discovery from notification $notificationId product=$product amount=$amount " +
                    "candidates=${meta.candidateAccountIds} : $reason"
            )
        )
        return pendingId
    }

    /**
     * 查找与同一笔消费对应的已有手动补录（无来源记录、同信用账户、同金额、时间窗内、商户兼容）。
     * 仅当唯一匹配时返回，避免把通知重复记到用户已经手动记录过的同一笔上；多笔同金额不猜。
     */
    private suspend fun findManualCreditExpenseMatch(
        accountId: Long,
        amountCents: Long,
        occurredAt: Long,
        merchant: String?
    ): LedgerTransaction? {
        val matches = db.transactionDao().findPostedByTypeAndAmount(TxType.EXPENSE_CREDIT.name, amountCents)
            .map { it.toDomain(db.transactionDao().postingsFor(it.id), db.transactionDao().allocationsFor(it.id)) }
            .filter { tx ->
                tx.status == TxStatus.POSTED &&
                    tx.source == TxSource.MANUAL &&
                    creditLegAccountId(tx) == accountId &&
                    TimeX.withinMillis(tx.occurredAt, occurredAt, 10 * 60_000L) &&
                    merchantCompatible(merchant, tx.merchant)
            }
        return matches.singleOrNull()
    }

    /**
     * 信用消费的入账时间必须晚于该账户最新余额快照，否则 LedgerEngine 会把它视为快照之前的历史而不计入欠款。
     * 典型场景：通知先到，用户稍后才创建产品并确认；产品初始快照 now-1 可能晚于通知时间。
     * 此时把该笔消费落在“快照之后/当前确认时刻”，既保证计入今天，也保证欠款/未出账正确增加。
     */
    private suspend fun effectiveCreditOccurredAt(accountId: Long, occurredAt: Long, now: Long): Long {
        val latest = db.snapshotDao().getAll().filter { it.accountId == accountId }.maxOfOrNull { it.asOf } ?: return occurredAt
        return if (latest >= occurredAt) maxOf(occurredAt, TimeX.plusClamped(latest, 1L), now) else occurredAt
    }

    /**
     * 从解析结果创建正式交易；账户/性质无法自动确定时返回 null，由调用方转待确认。
     * 不猜测：找不到对应账户或退款原交易时一律不建账。
     */
    private suspend fun createTransactionFromParsed(
        parsed: ParsedNotification,
        captured: CapturedNotification,
        now: Long,
        notificationId: Long
    ): Long? {
        val amount = parsed.amountCents ?: return null
        if (amount <= 0) return null
        val accounts = db.accountDao().getAll().map { it.toDomain() }
        // M6.1：短信 SMSC 时间戳可能比本机收到时间晚零点几秒（取整/时钟偏差）；若直接用作 occurredAt，
        // 紧接的 refresh(receivedAt) 会把这笔刚入账的还款/消费当作“未来交易”而不计入，首页首帧出现
        // 假“待核差额”（如还款 20 后 debt 36 + A 20 − 未出账 36 = Δ+20）。夹紧到 receivedAt，保证
        // 刚捕获的交易在事件观察时刻一定可见；次日/跨月仍按真实发生时间排序（postTime 不晚于 now 时不变）。
        val takenAt = if (captured.postTime > 0) minOf(captured.postTime, now) else now
        val tx = when (parsed.txKindHint) {
            TxKindHint.CASH_EXPENSE -> {
                val preferred = preferredExpenseAccount(accounts, captured, parsed.merchant, parsed.channel, takenAt)
                val account = preferred ?: selectCashAccount(accounts, parsed.channel, captured) ?: return null
                Transactions.expenseCash(
                    amount, account.id, listOf(Transactions.dailyAllocation(amount)),
                    takenAt, parsed.merchant, parsed.channel, source = TxSource.AUTO,
                    note = if (preferred != null) "按同一商户最近两次确认选择扣款账户" else ""
                )
            }
            TxKindHint.CREDIT_EXPENSE -> {
                val account = resolveCreditAccount(accounts, parsed.creditProduct) ?: return null
                val prepaid = minOf(amount, prepaidAt(account.id, takenAt))
                Transactions.creditExpense(
                    amount, account.id, prepaid, takenAt, parsed.merchant, parsed.channel,
                    note = "通知自动入账", source = TxSource.AUTO
                )
            }
            TxKindHint.INCOME -> {
                val account = selectCashAccount(accounts, parsed.channel, captured) ?: return null
                Transactions.income(amount, account.id, takenAt, parsed.merchant, source = TxSource.AUTO)
            }
            TxKindHint.REFUND -> {
                val creditHint = parsed.creditProduct?.trim()?.takeIf { it.isNotEmpty() }
                if (creditHint != null) {
                    // 信用退款：只对“未出账、无分期、无溢缴、累计退款不超原额”的原信用消费自动退款
                    // （未出账退款由 REFUND_CREDIT 同时降低欠款与未出账；已出账/分期需调整义务，
                    // 证据不足时返回 null 转待确认，绝不按现金退款或收入误记）。
                    val credit = resolveCreditAccount(accounts, creditHint) ?: return null
                    val originals = db.transactionDao()
                        .findPostedByTypeAndAmount(TxType.EXPENSE_CREDIT.name, amount)
                        .map { it.toDomain(db.transactionDao().postingsFor(it.id), db.transactionDao().allocationsFor(it.id)) }
                        .filter { originalTx ->
                            originalTx.status == TxStatus.POSTED &&
                                creditLegAccountId(originalTx) == credit.id &&
                                originalTx.prepaidAppliedCents == 0L &&
                                merchantCompatible(parsed.merchant, originalTx.merchant) &&
                                db.creditBillItemDao().getActiveByTx(originalTx.id) == null &&
                                db.creditPlanDao().getByPurchaseTx(originalTx.id) == null &&
                                db.creditFeeLinkDao().getByTx(originalTx.id) == null
                        }
                    if (originals.size != 1) return null
                    val original = originals.single()
                    val priorRefunds = db.transactionDao().getAll()
                        .filter {
                            it.refundOfTxId == original.id &&
                                it.type == TxType.REFUND_CREDIT.name &&
                                it.status == TxStatus.POSTED.name
                        }
                        .sumExactOf { it.amountCents }
                    if (priorRefunds + amount > original.amountCents) return null
                    Transactions.refund(original, amount, takenAt, note = "通知自动退款", source = TxSource.AUTO)
                } else {
                    // 现金退款：金额一致且商户兼容的原现金支出必须唯一；多笔同金额不取第一个，转待确认。
                    val originals = db.transactionDao()
                        .findPostedByTypeAndAmount(TxType.EXPENSE_CASH.name, amount)
                        .map { it.toDomain(db.transactionDao().postingsFor(it.id), db.transactionDao().allocationsFor(it.id)) }
                        .filter { originalTx ->
                            originalTx.status == TxStatus.POSTED &&
                                merchantCompatible(parsed.merchant, originalTx.merchant)
                        }
                    if (originals.size != 1) return null
                    if (m5RefundableCents(originals.single().id) < amount) return null
                    Transactions.refund(originals.single(), amount, takenAt, source = TxSource.AUTO)
                }
            }
            TxKindHint.REPAYMENT -> {
                val cash = selectCashAccount(accounts, parsed.channel, captured) ?: return null
                val credit = resolveCreditAccount(accounts, parsed.creditProduct) ?: return null
                Transactions.repayment(amount, cash.id, credit.id, takenAt, source = TxSource.AUTO)
            }
            TxKindHint.TRANSFER, TxKindHint.NONE -> return null
        }
        val txId = persistTransaction(tx, notificationId, roleFor(parsed, captured))
        if (tx.type == TxType.REPAYMENT) {
            val creditId = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
            if (creditId != null) allocateExistingRepayment(txId, creditId, tx.amountCents, now)
        }
        db.notificationDao().linkToTx(notificationId, txId, NotificationRecordStatus.LINKED.name, now)
        return txId
    }

    internal suspend fun createPending(
        parsed: ParsedNotification,
        captured: CapturedNotification,
        notificationId: Long,
        now: Long,
        forceAmbiguous: Boolean,
        reason: String,
        kindOverride: PendingKind? = null
    ): Long {
        val parsedAmount = parsed.amountCents
        var event = PendingStateMachine.create(parsed, captured, now, now + PENDING_TTL_MS)
        event = event.copy(notificationId = notificationId)
        if (parsedAmount != null && parsedAmount > 0) {
            event = event.copy(knownAmountCents = parsedAmount)
        }
        // 信用类待确认（消费缺金额 / 还款成功）写入结构化元数据：产品线索、候选账户、来源 role。
        // UI 据此展示目标产品/候选账户并支持确认入账；跨来源合并按不同 role 合并证据与补金额。
        val creditEligible = (parsed.txKindHint == TxKindHint.CREDIT_EXPENSE || parsed.txKindHint == TxKindHint.REPAYMENT) &&
            (parsed.directionHint == DirectionHint.EXPENSE || parsed.directionHint == DirectionHint.REPAYMENT)
        val creditHint = parsed.creditProduct?.trim()?.takeIf { it.isNotEmpty() }
        val creditMatch: CreditAccountMatch? = if (creditEligible && creditHint != null) {
            matchCreditProductAccount(db.accountDao().getAll().map { it.toDomain() }, creditHint)
        } else null
        val meta: CreditPendingMeta? = if (creditEligible && (creditHint != null || parsed.txKindHint == TxKindHint.REPAYMENT)) {
            val accounts = db.accountDao().getAll().map { it.toDomain() }
            val creditAccounts = accounts.filter { it.kind == AccountKind.CREDIT && !it.archived }
            val candidates = when {
                creditHint != null -> creditMatch?.candidateIds.orEmpty()
                // 缺少产品名的还款：列出全部信用账户供用户选择，不盲配（即使只有一个也不自动入账）。
                else -> creditAccounts.map { it.id }.sorted()
            }
            val role = roleFor(parsed, captured)
            CreditPendingMeta(
                scene = if (parsed.txKindHint == TxKindHint.REPAYMENT) CreditPendingScene.REPAYMENT else CreditPendingScene.CREDIT,
                product = creditHint,
                productKey = CreditProductCatalog.productKey(creditHint),
                candidateAccountIds = candidates,
                sourceLabels = listOf(creditSourceLabel(role.name)),
                sourceRoles = listOf(role.name),
                mergedCount = 1,
                merchant = parsed.merchant,
                channel = parsed.channel
            )
        } else null
        if (forceAmbiguous) {
            event = event.copy(
                kind = PendingKind.AMBIGUOUS_MATCH,
                status = PendingStatus.WAITING_FOR_CLASSIFICATION,
                note = if (meta != null) meta.encode() else "多个候选交易，需人工选择；$reason"
            )
        } else {
            if (meta != null) {
                event = event.copy(
                    note = meta.encode(),
                    suggestedAccountId = creditMatch?.uniqueAccountId
                )
            }
            val override = kindOverride ?: when {
                meta != null && meta.scene == CreditPendingScene.REPAYMENT && parsed.hasAmount -> PendingKind.CREDIT_REPAYMENT_PENDING
                else -> null
            }
            if (override != null) event = event.copy(kind = override)
        }
        val pendingId = db.pendingDao().insert(event.toEntity())
        if (parsedAmount != null && parsedAmount > 0) {
            db.pendingDao().insertEvidence(
                AmountEvidenceEntity(
                    pendingEventId = pendingId, source = AmountEvidenceSource.LATER_NOTIFICATION.name,
                    amountCents = parsedAmount, confidence = parsed.confidence,
                    rawRef = "notification:$notificationId", createdAt = now
                )
            )
        }
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.PENDING_CREATE.name, entityType = "pending",
                entityId = pendingId, detail = "from notification $notificationId: $reason"
            )
        )
        return pendingId
    }

    private suspend fun buildTransactionForPending(
        event: PendingEvent,
        txKind: TxKindHint,
        amount: Long,
        accounts: List<Account>,
        request: PendingConfirmRequest,
        classification: PendingClassification?
    ): LedgerTransaction? {
        val occurredAt = event.occurredAt
        fun validAccount(id: Long?, kind: AccountKind): Account? = id?.let { selected ->
            requireNotNull(accounts.singleOrNull { it.id == selected && it.kind == kind && !it.archived && it.currency == "CNY" }) {
                "所选账户已不可用，请重新选择"
            }
        }
        val cashAccounts = accounts.filter { it.kind == AccountKind.CASH && !it.archived && it.currency == "CNY" }
        return when (txKind) {
            TxKindHint.CASH_EXPENSE -> {
                val account = validAccount(request.cashAccountId, AccountKind.CASH)
                    ?: selectCashAccount(cashAccounts, event.sourcePackage)
                    ?: return null
                Transactions.expenseCash(
                    amount, account.id, listOf(Transactions.dailyAllocation(amount)), occurredAt,
                    request.merchant, note = request.note, source = TxSource.PENDING_CONFIRM
                )
            }
            TxKindHint.CREDIT_EXPENSE -> {
                val account = validAccount(request.creditAccountId, AccountKind.CREDIT)
                    ?: resolveCreditAccount(accounts.filter { !it.archived && it.currency == "CNY" }, null)
                    ?: return null
                // 与自动发现确认一致：若账户快照晚于通知时间（例如通知后才添加产品），
                // 消费落在快照之后的当前确认时刻，确保计入今天并正确增加欠款/未出账。
                val effectiveAt = effectiveCreditOccurredAt(account.id, occurredAt, System.currentTimeMillis())
                val prepaid = minOf(amount, prepaidAt(account.id, effectiveAt))
                Transactions.creditExpense(
                    amount, account.id, prepaid, effectiveAt,
                    request.merchant, note = request.note, source = TxSource.PENDING_CONFIRM
                )
            }
            TxKindHint.INCOME -> {
                val account = validAccount(request.cashAccountId, AccountKind.CASH)
                    ?: selectCashAccount(cashAccounts, event.sourcePackage)
                    ?: return null
                Transactions.income(amount, account.id, occurredAt, request.merchant, request.note, TxSource.PENDING_CONFIRM)
                    .copy(category = classificationCategory(classification))
            }
            TxKindHint.REPAYMENT -> {
                val cash = validAccount(request.cashAccountId, AccountKind.CASH) ?: return null
                val credit = validAccount(request.creditAccountId, AccountKind.CREDIT) ?: return null
                Transactions.repayment(amount, cash.id, credit.id, occurredAt, request.note, TxSource.PENDING_CONFIRM)
            }
            TxKindHint.TRANSFER -> {
                val from = validAccount(request.fromCashAccountId, AccountKind.CASH) ?: return null
                val to = validAccount(request.toCashAccountId, AccountKind.CASH) ?: return null
                Transactions.transfer(amount, from.id, to.id, occurredAt, request.note, TxSource.PENDING_CONFIRM)
            }
            TxKindHint.REFUND -> {
                val choice = request.refundTarget
                val original = if (choice != null) {
                    val current = db.refundTarget(choice.id, occurredAt)
                    require(current == choice && amount in 1..current.remainingCents) { "原支出或可退金额已变化，请重新核对" }
                    requireNotNull(loadTransaction(choice.id))
                } else {
                    // Compatibility path for older callers: never pick the first of several matches.
                    val row = db.transactionDao().findPostedByTypeAndAmount(TxType.EXPENSE_CASH.name, amount)
                        .singleOrNull() ?: return null
                    if (m5RefundableCents(row.id) < amount) return null
                    loadTransaction(row.id) ?: return null
                }
                Transactions.refund(original, amount, occurredAt, note = request.note, source = TxSource.PENDING_CONFIRM)
            }
            TxKindHint.NONE -> null
        }
    }

    internal suspend fun persistTransaction(
        tx: LedgerTransaction,
        notificationId: Long? = null,
        sourceRole: TxSourceRole? = null
    ): Long {
        val effective = applyFundingDefaults(if (tx.type == TxType.REFUND_CASH && tx.refundOfTxId != null)
            allocateRemainingRefund(tx,requireNotNull(tx.refundOfTxId)) else tx)
        val txId = db.transactionDao().insert(effective.toEntity())
        db.transactionDao().insertPostings(effective.postings.map { it.copy(txId = txId).toEntity() })
        db.transactionDao().insertAllocations(effective.allocations.map { it.copy(txId = txId).toEntity() })
        if (notificationId != null) {
            db.txSourceDao().insert(
                TxSourceEntity(
                    txId = txId, role = (sourceRole ?: TxSourceRole.MANUAL).name,
                    notificationId = notificationId, matchConfidence = 100
                )
            )
        }
        if (effective.refundOfTxId != null) {
            val emergencyAmount = effective.allocations.filter { it.funding == Funding.EMERGENCY }.sumExactOf { it.amountCents }
            if (emergencyAmount > 0) {
                db.emergencyDao().insertEvent(
                    EmergencyEventEntity(
                        at = effective.occurredAt, type = EmergencyEventType.REFUND.name,
                        amountCents = emergencyAmount, txId = txId
                    )
                )
            }
        }
        // M6.1：单一写入口核销/恢复“替该账户应还预留”的临时预留（与交易插入同事务；覆盖手工/自动/待确认/撤销/撤销并重记；历史导入跳过）。
        applyTempReserveSettlement(txId, effective)
        return txId
    }

    /** 为交易补全 fundingAccountId/fundingStatus；不改变既有显式设置。 */
    internal fun applyFundingDefaults(tx: LedgerTransaction): LedgerTransaction {
        if (tx.fundingAccountId != null || tx.fundingStatus != FundingStatus.UNKNOWN) return tx
        return when (tx.type) {
            TxType.EXPENSE_CREDIT, TxType.REFUND_CREDIT -> {
                val id = tx.postings.firstOrNull { it.role == PostingRole.CREDIT_LEG }?.accountId
                tx.copy(fundingAccountId = id, fundingStatus = FundingStatus.CONFIRMED)
            }
            TxType.EXPENSE_CASH, TxType.INCOME, TxType.REFUND_CASH -> {
                val id = tx.postings.firstOrNull { it.role == PostingRole.CASH_LEG }?.accountId
                val status = if (tx.source == TxSource.AUTO) FundingStatus.PROVISIONAL else FundingStatus.CONFIRMED
                tx.copy(fundingAccountId = id, fundingStatus = status)
            }
            TxType.REPAYMENT, TxType.TRANSFER -> tx.copy(fundingStatus = FundingStatus.NOT_APPLICABLE)
        }
    }

    internal suspend fun recreatePlan(now: Long) {
        val data = loadAll()
        val calendar = data.calendar(now,zone)
        val cycle = data.cycle ?: return
        val epochDay = TimeX.epochDay(now, zone)
        val creditInputs = loadCreditInputs(now)
        val budget = CashflowBudgetEngine.evaluate(
            CashflowBudgetEngine.Inputs(
                accounts = data.accounts, snapshots = data.snapshots, transactions = calendar.budgetTransactions(),
                emergency = data.emergency, fixedCosts = calendar.budgetRows(data.fixedCosts,data.cycle,zone), cycle = cycle,
                existingPlan = db.dayPlanDao().get(cycle.id, epochDay)?.toDomain(),
                credit = creditInputs,
                forcedResetAt = now, now = now, zone = zone,
                tempReserves = decodeTempReserves(db.appMetaDao().get(META_TEMP_RESERVES)),
                forward = data.preferences.context(calendar)
            )
        )
        if ((budget.status == BudgetStatus.ACTIVE || budget.status == BudgetStatus.ESTIMATED) && budget.plan != null) {
            db.dayPlanDao().upsert(budget.plan!!.copy(id = 0, cycleId = cycle.id).toEntity())
        }
    }

    internal suspend fun auditCreate(txId: Long, detail: String, at: Long) {
        db.auditDao().insert(
            AuditEventEntity(
                at = at, action = AuditAction.CREATE.name, entityType = "transaction",
                entityId = txId, detail = detail
            )
        )
    }

    internal suspend fun setMeta(key: String, value: String) {
        db.appMetaDao().upsert(AppMetaEntity(key, value))
    }

    private suspend fun readCreditCompleteness(): CreditCompleteness {
        val raw = db.appMetaDao().get(META_CREDIT_COMPLETENESS)
        return CreditCompleteness.entries.firstOrNull { it.name == raw } ?: CreditCompleteness.UNKNOWN
    }

    /**
     * 解析产品线索对应的唯一信用账户；无法唯一匹配（无产品名 / 多个相似账户 / 无匹配）一律返回 null，
     * 由调用方转待确认（自动发现或还款待确认），绝不取第一个相似账户。
     * 匹配规则见 core [matchCreditAccount]：已确认映射优先，多个相似账户视为歧义。
     */
    private suspend fun resolveCreditAccount(accounts: List<Account>, product: String?): Account? {
        val hint = product?.trim().orEmpty()
        if (hint.isEmpty()) return null
        val match = matchCreditProductAccount(accounts, hint)
        val id = (match as? CreditAccountMatch.Unique)?.accountId ?: return null
        return accounts.firstOrNull { it.id == id && it.kind == AccountKind.CREDIT && !it.archived }
    }

    /** 按通知记录推导来源 role（用于确认待确认时给附加佐证通知补 tx_sources，保持证据链完整）。 */
    internal fun roleForNotificationRecord(rec: NotificationRecordEntity): TxSourceRole = when {
        rec.evidenceType == EvidenceType.CARRIER_TOPUP_CONFIRMATION.name -> TxSourceRole.CARRIER_CONFIRMATION
        rec.evidenceType == EvidenceType.BANK_SMS.name ||
            rec.parseChannel == NotificationSourceClassifier.SMS_CHANNEL ||
            rec.packageName == "sms" ||
            (rec.packageName.isNotEmpty() && rec.packageName.all { it.isDigit() }) -> TxSourceRole.BANK_SMS
        (rec.parseChannel != null && NotificationSourceClassifier.isBankChannel(rec.parseChannel)) ||
            NotificationSourceClassifier.isBankAppPackage(rec.packageName) -> TxSourceRole.BANK_APP
        else -> TxSourceRole.WALLET
    }

    private fun roleFor(parsed: ParsedNotification, captured: CapturedNotification): TxSourceRole {
        val channel = parsed.channel ?: captured.channelHint ?: captured.packageName
        return when {
            channel.contains("短信") || captured.source == CaptureSource.SMS -> TxSourceRole.BANK_SMS
            parsed.evidenceType == EvidenceType.CARRIER_TOPUP_CONFIRMATION -> TxSourceRole.CARRIER_CONFIRMATION
            channel.contains("银行") -> TxSourceRole.BANK_APP
            else -> TxSourceRole.WALLET
        }
    }

    private fun directionOfKind(kind: TxKindHint): DirectionHint = when (kind) {
        TxKindHint.CASH_EXPENSE, TxKindHint.CREDIT_EXPENSE -> DirectionHint.EXPENSE
        TxKindHint.INCOME -> DirectionHint.INCOME
        TxKindHint.REFUND -> DirectionHint.REFUND
        TxKindHint.REPAYMENT -> DirectionHint.REPAYMENT
        TxKindHint.TRANSFER -> DirectionHint.TRANSFER
        TxKindHint.NONE -> DirectionHint.UNKNOWN
    }

    private fun classificationToTxKind(classification: PendingClassification): TxKindHint = when (classification) {
        PendingClassification.INCOME -> TxKindHint.INCOME
        PendingClassification.EXPENSE -> TxKindHint.CASH_EXPENSE
        PendingClassification.PERSONAL_TRANSFER -> TxKindHint.INCOME
        PendingClassification.LOAN_REPAYMENT -> TxKindHint.INCOME
        PendingClassification.REPAYMENT -> TxKindHint.REPAYMENT
        PendingClassification.INTERNAL_TRANSFER -> TxKindHint.TRANSFER
        PendingClassification.REFUND -> TxKindHint.REFUND
    }

    private fun classificationCategory(classification: PendingClassification?): String? = when (classification) {
        PendingClassification.PERSONAL_TRANSFER -> "资金往来"
        PendingClassification.LOAN_REPAYMENT -> "借款归还"
        PendingClassification.INCOME -> "收入"
        PendingClassification.REPAYMENT -> "还款"
        PendingClassification.INTERNAL_TRANSFER -> "内部转账"
        PendingClassification.REFUND -> "退款"
        else -> null
    }
}

/**
 * 自动发现确认请求（用户点击“添加 {产品}并记账 / 关联 {产品}并记账”时提交）。
 * - repaymentDay：次月还款日（1–31），默认 8；新建产品必写规则，关联已有产品时仅在其未设置时补写；
 * - linkAccountId：非空表示关联已有信用产品；为空表示新建（若已存在同名/映射产品则复用，不重复创建）；
 * - now：测试/可重现时间；金额与发生时间始终来自待确认本身，调用方不能改。
 */
data class CreditDiscoveryConfirmRequest(
    val repaymentDay: Int? = null,
    val linkAccountId: Long? = null,
    val now: Long = System.currentTimeMillis()
)

/** 自动发现确认结果：txId 为最终对应的消费交易；linkedExisting=true 表示关联到已有手动记录、未新建消费。 */
data class CreditDiscoveryResult(
    val txId: Long,
    val accountId: Long,
    val productName: String,
    val linkedExisting: Boolean,
    val createdProduct: Boolean
)

/** 撤销自动发现确认结果：refunded 表示本流程创建的消费已退款回退；reopened 表示关联已有记录已解除并恢复待确认。 */
data class CreditDiscoveryUndoResult(
    val refunded: Boolean,
    val reopened: Boolean
)
