package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.credit.CreditEngine
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import com.monertia.core.notification.PendingStatus
import com.monertia.core.notification.PendingKind
import com.monertia.core.notification.WechatTransfer
import com.monertia.core.notification.wechatTransfer

/**
 * M3 计划/周期/固定支出/应急/账户管理。写操作全部在 Room 事务内；额度由活公式自动重算。
 */

// ------------------------------------------------------------------ 账户管理

suspend fun MonertiaRepository.accountDetailView(accountId: Long, now: Long = System.currentTimeMillis()): AccountDetailView? {
    val data = loadAll()
    val account = data.accounts.firstOrNull { it.id == accountId } ?: return null
    val entity = db.accountDao().getById(accountId) ?: return null
        val defaultId = db.appMetaDao().get(MonertiaRepository.META_DEFAULT_ACCOUNT)?.toLongOrNull()
    val postings = db.transactionDao().getAllPostings()
    return AccountDetailView(
        accountId = accountId,
        name = account.name,
        kind = account.kind.name,
        type = account.accountType,
        archived = account.archived,
        archivedAt = entity.archivedAt,
        isDefault = accountId == defaultId,
        balanceCents = LedgerEngine.balanceAt(accountId, data.snapshots, data.transactions, now),
        totalCount = postings.count { it.accountId == accountId }
    )
}

suspend fun MonertiaRepository.renameAccount(accountId: Long, newName: String, now: Long = System.currentTimeMillis()) {
    val name = newName.trim()
    require(name.isNotEmpty()) { "账户名称不能为空" }
    require(name.length <= 20) { "账户名称最多 20 个字" }
    db.withTransaction {
        val accounts = db.accountDao().getAll()
        val account = accounts.firstOrNull { it.id == accountId } ?: error("账户不存在")
        require(accounts.none { it.id != accountId && it.name.equals(name, ignoreCase = true) }) { "已有同名账户" }
        db.accountDao().update(account.copy(name = name))
        if (account.kind == AccountKind.CREDIT.name) {
            db.creditProfileDao().getByAccount(accountId)?.let { p ->
                db.creditProfileDao().update(p.copy(displayName = name, updatedAt = now))
            }
        }
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "account",
                entityId = accountId, detail = "rename ${account.name} -> $name"
            )
        )
    }
    refreshWithReason("重命名账户", now)
}

suspend fun MonertiaRepository.setDefaultCashAccount(accountId: Long, now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        val account = db.accountDao().getById(accountId) ?: error("账户不存在")
        require(account.kind == AccountKind.CASH.name) { "只有现金类账户可以设为默认资金账户" }
        require(!account.archived) { "已归档账户不能设为默认" }
        setMeta(MonertiaRepository.META_DEFAULT_ACCOUNT, accountId.toString())
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "account",
                entityId = accountId, detail = "set default account ${account.name}"
            )
        )
    }
    refresh(now)
}

/**
 * 归档账户。
 * - 现金：可先把全部余额转到另一个有效现金账户（moveBalanceToAccountId）；余额必须清零；
 *   默认账户或最后一个有效现金账户不能归档；
 * - 信用：必须 D=P=O=U=A=Δ=0，且无活动账单/分期/退款/还款分配；否则拒绝并列出未清项；
 * - 不删除历史流水/快照/来源；归档写审计；归档不改变总资产/负债。
 */
suspend fun MonertiaRepository.archiveAccount(
    accountId: Long,
    moveBalanceToAccountId: Long? = null,
    now: Long = System.currentTimeMillis()
) {
    db.withTransaction {
        val data = loadAll()
        val account = data.accounts.firstOrNull { it.id == accountId } ?: error("账户不存在")
        require(!account.archived) { "账户已归档" }
        val accounts = data.accounts
        if (account.kind == AccountKind.CASH) {
            val activeCash = accounts.filter { it.kind == AccountKind.CASH && !it.archived }
            require(activeCash.any { it.id != accountId }) { "这是最后一个有效的现金账户，不能归档；请先添加另一个现金账户" }
            val balance = LedgerEngine.balanceAt(accountId, data.snapshots, data.transactions, now)
            var targetId = moveBalanceToAccountId
            require(balance >= 0L) { "账户余额为负（${Money.format(balance)}），请先对账/补记使余额归零后再归档" }
            if (balance > 0L) {
                require(targetId != null && targetId != accountId) { "账户还有余额 ${Money.format(balance)}；请先选择要转入的其他现金账户（或先校准为 0）" }
            }
            if (targetId != null) {
                require(targetId != accountId) { "不能转入自己" }
                val target = accounts.firstOrNull { it.id == targetId } ?: error("转入账户不存在")
                require(target.kind == AccountKind.CASH && !target.archived) { "只能转入有效的现金账户" }
                if (balance != 0L) {
                    val tx = Transactions.transfer(balance, accountId, targetId, now, note = "归档前转出余额")
                    persistTransaction(tx)
                    db.auditDao().insert(
                        AuditEventEntity(
                            at = now, action = AuditAction.TRANSFER.name, entityType = "account",
                            entityId = accountId, detail = "archive transfer ${Money.format(balance)} -> ${target.name}"
                        )
                    )
                }
            }
            val defaultId = db.appMetaDao().get(MonertiaRepository.META_DEFAULT_ACCOUNT)?.toLongOrNull()
            if (defaultId == accountId) {
                val newDefault = targetId ?: activeCash.first { it.id != accountId }.id
                setMeta(MonertiaRepository.META_DEFAULT_ACCOUNT, newDefault.toString())
            }
            db.accountDao().update(
                db.accountDao().getById(accountId)!!.copy(archived = true, archivedAt = now)
            )
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "account",
                    entityId = accountId, detail = "archive cash account ${account.name}"
                )
            )
        } else {
            val engine = CreditEngine.evaluate(loadCreditInputs(now))
            val p = engine.products.firstOrNull { it.accountId == accountId }
            val blockers = mutableListOf<String>()
            if (p != null) {
                if (p.debtCents != 0L) blockers.add("待还 ${Money.format(p.debtCents)}")
                if (p.prepaidCents != 0L) blockers.add("溢缴 ${Money.format(p.prepaidCents)}")
                if (p.obligationCents != 0L) blockers.add("未清义务 ${Money.format(p.obligationCents)}")
                if (p.unbilledCents != 0L) blockers.add("未出账 ${Money.format(p.unbilledCents)}")
                if (p.unallocatedCents != 0L) blockers.add("待分配 ${Money.format(p.unallocatedCents)}")
                if (p.deltaCents != 0L) blockers.add("待核对差额 ${Money.format(p.deltaCents)}")
                if (p.bills.any { it.bill.status == CreditBillStatus.OPEN && it.outstandingCents > 0 }) blockers.add("未结清账单")
                if (p.plans.any { !it.voided && it.plan.status == InstallmentPlanStatus.ACTIVE && it.outstandingCents > 0 }) blockers.add("进行中的分期计划")
            }
            require(blockers.isEmpty()) {
                "信用账户还有未清项（${blockers.joinToString("、")}），不能归档；请先还清/处理这些义务，历史记录会保留"
            }
            db.accountDao().update(
                db.accountDao().getById(accountId)!!.copy(archived = true, archivedAt = now)
            )
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "account",
                    entityId = accountId, detail = "archive credit account ${account.name}"
                )
            )
        }
    }
    refreshWithReason("归档账户", now)
}

suspend fun MonertiaRepository.unarchiveAccount(accountId: Long, now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        val entity = db.accountDao().getById(accountId) ?: error("账户不存在")
        require(entity.archived) { "账户未归档" }
        db.accountDao().update(entity.copy(archived = false, archivedAt = null))
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "account",
                entityId = accountId, detail = "unarchive account ${entity.name}"
            )
        )
    }
    refreshWithReason("恢复账户", now)
}

/**
 * 对账：差额=0 只记录核对时间；差额≠0 可选补记漏记支出/收入（真实交易）或只校准余额。
 * 余额校准写 CALIBRATION 快照（不记为消费）；补记写真实交易。两者都自动重算今日额度并刷新。
 */
suspend fun MonertiaRepository.reconcileMissingTransaction(
    accountId: Long,
    actualBalanceCents: Long,
    occurredAt: Long = System.currentTimeMillis(),
    merchant: String? = null,
    note: String = "对账补记",
    now: Long = System.currentTimeMillis()
): Long? {
    val txId = db.withTransaction {
        val data = loadAll()
        val account = data.accounts.firstOrNull { it.id == accountId } ?: error("账户不存在")
        require(account.kind == AccountKind.CASH) { "只有现金账户可以通过补记对账；信用账户请在信用页补录账单/分期/调整" }
        require(!account.archived) { "已归档账户请先恢复再对账" }
        val book = LedgerEngine.balanceAt(accountId, data.snapshots, data.transactions, now)
        val diff = actualBalanceCents - book
        val createdTxId = if (diff == 0L) null else {
            val tx = if (diff < 0) {
                Transactions.expenseCash(
                    amountCents = -diff, cashAccountId = accountId,
                    allocations = listOf(Transactions.dailyAllocation(-diff)),
                    occurredAt = occurredAt, merchant = merchant ?: "漏记支出", note = note
                )
            } else {
                Transactions.income(diff, accountId, occurredAt, merchant ?: "漏记收入", note)
            }
            val id = persistTransaction(tx)
            auditCreate(id, if (diff < 0) "reconcile missing cash expense" else "reconcile missing income", occurredAt)
            id
        }
        setMeta(MonertiaRepository.META_LAST_RECONCILE, now.toString())
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CALIBRATE.name, entityType = "account", entityId = accountId,
                detail = "reconcile missing: book=$book actual=$actualBalanceCents diff=$diff tx=${createdTxId ?: "none"}"
            )
        )
        createdTxId
    }
    refreshWithReason("对账补记", now)
    return txId
}

// ------------------------------------------------------------------ 应急金

// ------------------------------------------------------------------ 偏好

/** 重新处理已忽略/已过期的待确认事件（已确认的不可直接重开，避免重复入账）。 */
suspend fun MonertiaRepository.reopenPending(pendingId: Long, now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        val current = db.pendingDao().getById(pendingId) ?: error("待确认事件不存在")
        require(current.status in setOf(PendingStatus.DISMISSED.name, PendingStatus.EXPIRED.name)) {
            "只能重新处理已忽略或已过期的提醒"
        }
        // An ignored request to collect money is still unclaimed. Older records
        // only have the audit entry, as claimedAt used to be left blank.
        val needsClaim = when (current.kind) {
            PendingKind.WECHAT_RED_PACKET.name -> true
            PendingKind.WECHAT_TRANSFER_PENDING.name ->
                wechatTransfer(current.sourcePackage, current.title, current.text) != WechatTransfer.SENT
            else -> false
        }
        val claimedAt = current.claimedAt ?: if (needsClaim)
            db.auditDao().forEntity("pending", pendingId).filter { it.action == AuditAction.PENDING_CLAIM.name }.maxOfOrNull { it.at }
            else null
        val status = when {
            needsClaim && claimedAt == null -> PendingStatus.WAITING_FOR_CLAIM
            current.knownAmountCents == null -> PendingStatus.WAITING_FOR_AMOUNT
            needsClaim || current.kind == PendingKind.WECHAT_TRANSFER_PENDING.name -> PendingStatus.WAITING_FOR_CLASSIFICATION
            else -> PendingStatus.READY_TO_CONFIRM
        }
        db.pendingDao().update(
            current.copy(status = status.name, resolvedTxId = null, expiresAt = null, claimedAt = claimedAt)
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "pending", entityId = pendingId,
                detail = "reopen pending"
            )
        )
    }
    refreshWithReason("重新处理待确认", now)
}

internal fun parseReminderMinimum(input: String): Long? {
    val value = input.trim()
    if (!Regex("[0-9]+([.][0-9]{1,2})?").matches(value)) return null
    return runCatching { value.toBigDecimal().movePointRight(2).longValueExact() }.getOrNull()
}

suspend fun MonertiaRepository.setReminderMinimum(cents: Long, now: Long = System.currentTimeMillis()) {
    require(cents >= 0) { "提醒金额不能为负数" }
    db.withTransaction {
        setMeta(MonertiaRepository.META_REMINDER_MINIMUM, cents.toString())
        db.auditDao().insert(AuditEventEntity(at = now, action = AuditAction.CONFIG_CHANGE.name,
            entityType = "settings", detail = "reminder minimum changed"))
    }
    refresh(now)
}

suspend fun MonertiaRepository.setReceiptEnabled(enabled: Boolean, now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        setMeta(MonertiaRepository.META_RECEIPT_ENABLED, enabled.toString())
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "settings",
                detail = "auto receipt enabled=$enabled"
            )
        )
    }
    refresh(now)
}

suspend fun MonertiaRepository.setHideAmounts(enabled: Boolean, now: Long = System.currentTimeMillis()) {
    db.withTransaction {
        setMeta(MonertiaRepository.META_HIDE_AMOUNTS, enabled.toString())
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "settings",
                detail = "hide amounts=$enabled"
            )
        )
    }
    refresh(now)
}

/** The existing net-worth cap still applies. Prepaid credit cannot fund a cash reserve. */
internal fun emergencyLimit(cash: Long, net: Long, held: Long, fixed: Long): Long =
    (minOf(cash, net).toBigInteger() - held.toBigInteger() - fixed.toBigInteger())
        .coerceIn(java.math.BigInteger.ZERO, Long.MAX_VALUE.toBigInteger()).toLong()

suspend fun MonertiaRepository.setEmergencyTarget(targetCents: Long, now: Long = System.currentTimeMillis()) {
    require(targetCents >= 0) { "应急金目标不能为负" }
    SafeMoneyMath.requireWithinCeiling(targetCents, "应急金目标")
    db.withTransaction {
        val existing = db.emergencyDao().getFund()
        if (existing == null) {
            db.emergencyDao().upsertFund(
                EmergencyFundEntity(targetCents = targetCents, initialBalanceCents = 0, initialAt = 0)
            )
        } else {
            db.emergencyDao().upsertFund(existing.copy(targetCents = targetCents))
        }
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "emergency",
                detail = "set emergency target=$targetCents"
            )
        )
    }
    refreshWithReason("调整应急金目标", now)
}

suspend fun MonertiaRepository.emergencyView(now: Long = System.currentTimeMillis()): EmergencyView {
    val fund = db.emergencyDao().getFund()
    val events = db.emergencyDao().getEvents().map { it.toDomain() }
    val state = fund?.toState(db.emergencyDao().getEvents()) ?: EmergencyState(0, 0, 0, events)
    val balance = state.balanceAt(now)
    val target = fund?.targetCents ?: 0L
    return EmergencyView(
        targetCents = target,
        balanceCents = balance,
        gapCents = (target - balance).coerceAtLeast(0L),
        events = events.sortedByDescending { it.at }
    )
}

// ------------------------------------------------------------------ 周期

/** Close, transfer the remaining obligations, top up and open as one Room transaction. */
suspend fun MonertiaRepository.startNewCycle(options: NewCycleOptions, reviewed: CycleProjection? = null): Long {
    val now = options.now
    val newId = db.withTransaction {
        val data = loadAll()
        val plan = projectCycle(data, now, options)
        require(reviewed == null || plan == reviewed) { "账本或日期已变化，请重新预览" }
        val closing = data.cycle
        check(db.cycleDao().latestActive()?.id == closing?.takeIf { it.status == BudgetCycleStatus.ACTIVE }?.id) {
            "周期记录冲突，请先检查账本"
        }
        if (closing?.status == BudgetCycleStatus.ACTIVE) {
            val snapshot = requireNotNull(plan.closing).statement(now, options.closeReason, options.carryFixed)
            db.cycleDao().update(closing.toEntity().copy(
                status = BudgetCycleStatus.CLOSED.name, closedAt = now,
                closeReason = options.closeReason, summaryJson = snapshot.toString()
            ))
        }
        val newCycleId = db.cycleDao().insert(BudgetCycleEntity(
            startEpochDay = plan.today, endEpochDay = plan.end, createdAt = now, rolloverFromCycleId = closing?.id
        ))
        for (cost in plan.closing?.unpaidFixed.orEmpty()) {
            val old = cost.toEntity()
            val revised = if (options.carryFixed) {
                val id = db.fixedCostDao().insert(FixedCostEntity(
                    cycleId = newCycleId, name = cost.name, plannedCents = cost.outstandingAtClose(),
                    dueAt = cost.dueAt, paidCents = 0, status = FixedCostStatus.PLANNED.name,
                    carriedFromId = cost.id, note = cost.note, updatedAt = now
                ))
                old.copy(status = FixedCostStatus.CARRIED.name, carriedToId = id, updatedAt = now)
            } else old.copy(status = FixedCostStatus.CANCELLED.name, cancelledAt = now, updatedAt = now)
            db.fixedCostDao().update(revised)
        }
        if (plan.topUp > 0) db.emergencyDao().insertEvent(EmergencyEventEntity(
            at = now, type = EmergencyEventType.TOPUP.name, amountCents = plan.topUp, note = "new cycle carry"
        ))
        val carried = if (options.carryFixed) plan.closing?.carriedFixedCents ?: 0 else 0
        db.auditDao().insert(AuditEventEntity(
            at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "budget_cycle", entityId = newCycleId,
            detail = "start new cycle days=${options.days}; closed=${closing?.id}; carryFixed=${options.carryFixed}; carried=$carried; emergencyTopUp=${plan.topUp}"
        ))
        newCycleId
    }
    refreshWithReason("开始新周期", now)
    return newId
}

/**
 * 只结束当前周期，不立即开始新周期；未付固定支出标记为 CYCLE_CLOSED：
 * 不再占用本周期预留（避免周期结束后仍压着额度），但保留“待承接”状态；
 * 之后 startNewCycle 时默认带入（carryFixed=true），也可在结算界面选择不带入（CANCELLED）。
 */
suspend fun MonertiaRepository.endCycleOnly(
    reason: String = "EARLY_ENDED", now: Long = System.currentTimeMillis(), reviewed: CycleClosingPreview? = null
) {
    db.withTransaction {
        val data = loadAll()
        val active = db.cycleDao().latestActive()?.toDomain() ?: error("当前没有进行中的周期")
        require(data.cycle == active) { "周期记录冲突，请先检查账本" }
        val facts = requireNotNull(closingFacts(data, now))
        require(reviewed == null || facts == reviewed) { "账本或日期已变化，请重新预览" }
        val summary = facts.statement(now, reason, null)
        val oldFixed = data.fixedCosts.filter { it.cycleId == active.id }
        for (cost in oldFixed) {
            if (cost.status == FixedCostStatus.PLANNED || cost.status == FixedCostStatus.PARTIAL) {
                db.fixedCostDao().update(
                    cost.toEntity().copy(status = FixedCostStatus.CYCLE_CLOSED.name, updatedAt = now)
                )
            }
        }
        db.cycleDao().update(
            active.toEntity().copy(
                status = BudgetCycleStatus.CLOSED.name, closedAt = now,
                closeReason = reason, summaryJson = summary.toString()
            )
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "budget_cycle",
                entityId = active.id, detail = "end cycle only reason=$reason"
            )
        )
    }
    refreshWithReason("结束周期", now)
}

suspend fun MonertiaRepository.updateCycleTargetDate(
    endEpochDay: Long, now: Long = System.currentTimeMillis(), reviewed: CycleProjection? = null
) {
    val today = TimeX.epochDay(now, zone)
    require(endEpochDay in today..(today + 3659)) { "剩余天数应为 1 至 3660 天" }
    db.withTransaction {
        val active = db.cycleDao().latestActive() ?: error("当前没有进行中的周期")
        val projection = projectCycle(loadAll(), now, target = endEpochDay)
        require(active.id == projection.closing?.cycle?.id && (reviewed == null || projection == reviewed)) {
            "账本或日期已变化，请重新预览"
        }
        db.cycleDao().update(active.copy(endEpochDay = endEpochDay))
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CONFIG_CHANGE.name, entityType = "budget_cycle",
                entityId = active.id, detail = "target date=${endEpochDay}"
            )
        )
    }
    refreshWithReason("修改周期目标日", now)
}

// ------------------------------------------------------------------ 固定支出

private fun fixedReserveRemaining(cost: FixedCost): Long = (cost.plannedCents - cost.paidCents).coerceAtLeast(0L)

suspend fun MonertiaRepository.addFixedCost(
    name: String,
    plannedCents: Long,
    dueAt: Long?,
    note: String = "",
    cycleId: Long? = null,
    now: Long = System.currentTimeMillis()
): Long {
    val trimmed = name.trim()
    require(trimmed.isNotEmpty()) { "固定支出名称不能为空" }
    require(plannedCents > 0) { "固定支出金额必须大于 0" }
    SafeMoneyMath.requireWithinCeiling(plannedCents, "固定支出金额")
    val id = db.withTransaction {
        val cycle = db.cycleDao().latestActive() ?: error("请先开始一个资金周期，再添加固定支出")
        val cid = cycleId ?: cycle.id
        require(cid == cycle.id && TimeX.epochDay(now, zone) in cycle.startEpochDay..cycle.endEpochDay) {
            "周期已变化，请返回周期记录"
        }
        val id = db.fixedCostDao().insert(
            FixedCostEntity(
                cycleId = cid, name = trimmed, plannedCents = plannedCents, dueAt = dueAt,
                paidCents = 0, status = FixedCostStatus.PLANNED.name, note = note, updatedAt = now
            )
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.CREATE.name, entityType = "fixed_cost", entityId = id,
                detail = "add fixed cost $trimmed planned=$plannedCents due=${dueAt ?: "none"}"
            )
        )
        id
    }
    refreshWithReason("添加固定支出", now)
    return id
}

suspend fun MonertiaRepository.updateFixedCost(
    id: Long,
    name: String,
    plannedCents: Long,
    dueAt: Long?,
    note: String = "",
    now: Long = System.currentTimeMillis(),
    reviewed: FixedCost? = null
) {
    val trimmed = name.trim()
    require(trimmed.isNotEmpty()) { "固定支出名称不能为空" }
    require(plannedCents > 0) { "固定支出金额必须大于 0" }
    SafeMoneyMath.requireWithinCeiling(plannedCents, "固定支出金额")
    db.withTransaction {
        val cost = db.fixedCostDao().getById(id) ?: error("固定支出不存在")
        require(reviewed == null || cost.toDomain() == reviewed) { "固定支出已变化，请重新核对" }
        require(db.cycleDao().latestActive()?.id == cost.cycleId) { "请先核对当前周期" }
        require(cost.status == FixedCostStatus.PLANNED.name || cost.status == FixedCostStatus.PARTIAL.name) {
            "已结清/取消/结转的固定支出不能修改；如需继续支付请在新周期添加"
        }
        require(plannedCents >= cost.paidCents) { "计划金额不能小于已支付 ${Money.format(cost.paidCents)}" }
        db.fixedCostDao().update(
            cost.copy(name = trimmed, plannedCents = plannedCents, dueAt = dueAt, note = note, updatedAt = now,
                status = if (plannedCents == cost.paidCents) FixedCostStatus.PAID.name else cost.status,
                paidAt = if (plannedCents == cost.paidCents) now else cost.paidAt)
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "fixed_cost", entityId = id,
                detail = "update fixed cost $trimmed planned=$plannedCents"
            )
        )
    }
    refreshWithReason("修改固定支出", now)
}

suspend fun MonertiaRepository.cancelFixedCost(
    id: Long, now: Long = System.currentTimeMillis(), reviewed: FixedCost? = null
) {
    db.withTransaction {
        val cost = db.fixedCostDao().getById(id) ?: error("固定支出不存在")
        require(reviewed == null || cost.toDomain() == reviewed) { "固定支出已变化，请重新核对" }
        require(db.cycleDao().latestActive()?.id == cost.cycleId) { "请先核对当前周期" }
        require(cost.status == FixedCostStatus.PLANNED.name || cost.status == FixedCostStatus.PARTIAL.name) {
            "这笔固定支出已结清/取消/结转，不能取消"
        }
        db.fixedCostDao().update(
            cost.copy(
                status = FixedCostStatus.CANCELLED.name, cancelledAt = now, updatedAt = now
            )
        )
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "fixed_cost", entityId = id,
                detail = "cancel fixed cost remaining=${fixedReserveRemaining(cost.toDomain())}"
            )
        )
    }
    refreshWithReason("取消固定支出", now)
}

/**
 * 支付固定支出（真实支付方式）：
 * - 现金：预留部分从 FIXED_RESERVE 释放；超付部分计入 DAILY（今日日常已用）；
 *   少付可选择"继续付"（保留剩余预留，PARTIAL）或"不再付"（释放剩余，结清）；
 * - 信用：不生成任何现金支出/不虚构成交；生成一笔未出账信用消费（待还+未出账），
 *   固定预留释放，后续账单/还款按 M2 信用规则处理；避免同时记现金支出和信用消费。
 *   与 recordCreditExpense 一致：先应用待分配款，再按支付时点可用溢缴抵扣
 *   （prepaidAppliedCents=min(actual, 支付时点溢缴)），溢缴抵扣部分不计入未出账/待还；
 *   未出账净额=actual-prepaidAppliedCents，信用净头寸完整减少 actual，Δ 守恒。
 * - 不允许重复支付结清项；overpay 不会重复计入固定预留。
 */
suspend fun MonertiaRepository.payFixedCostDetailed(
    fixedCostId: Long,
    actualCents: Long,
    accountId: Long,
    viaCredit: Boolean,
    occurredAt: Long = System.currentTimeMillis(),
    continueRemaining: Boolean = true,
    note: String = "",
    now: Long = System.currentTimeMillis(),
    reviewed: FixedCost? = null,
    reviewedBalance: Long? = null
): FixedCostPayResult {
    require(actualCents > 0) { "支付金额必须大于 0" }
    SafeMoneyMath.requireWithinCeiling(actualCents, "支付金额")
    require(occurredAt <= now + 5 * 60_000L) { "支付时间不能晚于现在" }
    val result = db.withTransaction {
        val data = loadAll()
        val cost = data.fixedCosts.firstOrNull { it.id == fixedCostId } ?: error("固定支出不存在")
        require(cost.status == FixedCostStatus.PLANNED || cost.status == FixedCostStatus.PARTIAL) {
            "这笔固定支出已结清/取消/结转，不能重复支付"
        }
        require(cost.cycleId == data.cycle?.id && data.cycle.status == BudgetCycleStatus.ACTIVE) { "周期已变化，请重新核对" }
        require(reviewed == null || cost == reviewed) { "固定支出已变化，请重新核对" }
        val remaining = fixedReserveRemaining(cost)
        require(remaining > 0) { "这笔固定支出已无剩余待付" }
        val account = data.accounts.firstOrNull { it.id == accountId } ?: error("账户不存在")
        require(!account.archived) { "已归档账户不能用于支付" }
        if (reviewedBalance != null) {
            val balance = LedgerEngine.balanceAt(accountId, data.snapshots, data.transactions, now)
            require(balance == reviewedBalance) { "账户余额已变化，请重新核对" }
            require(viaCredit || actualCents <= balance) { "所选账户余额不足" }
        }
        val reservePart = minOf(actualCents, remaining)
        val overage = actualCents - reservePart
        val settled = actualCents >= remaining || !continueRemaining
        val newPaid = Math.addExact(cost.paidCents, reservePart)
        val newStatus = if (settled) FixedCostStatus.PAID else FixedCostStatus.PARTIAL
        val tx: LedgerTransaction
        var prepaidApplied = 0L
        if (viaCredit) {
            require(account.kind == AccountKind.CREDIT) { "信用支付必须选择信用账户" }
            // 与 recordCreditExpense 同语义：先把 A_unallocated 应用到未清义务，避免与新消费叠加失衡；
            // 再按 occurredAt 时点的产品溢缴计算可抵扣额（超付/多还形成的 P 只由完整消费负记账消耗）。
            applyUnallocatedAuto(accountId, now)
            prepaidApplied = minOf(actualCents, prepaidAt(accountId, occurredAt))
            val purchase = Transactions.creditExpense(
                amountCents = actualCents,
                creditAccountId = accountId,
                prepaidAppliedCents = prepaidApplied,
                occurredAt = occurredAt,
                merchant = cost.name,
                note = "fixed cost #${cost.id} ${note}".trim()
            )
            tx = purchase.copy(allocations = purchase.allocations.map { it.copy(fixedCostId = fixedCostId) })
        } else {
            require(account.kind == AccountKind.CASH) { "现金支付必须选择现金账户" }
            val allocations = buildList {
                if (reservePart > 0) add(Transactions.reserveAllocation(reservePart, fixedCostId))
                if (overage > 0) add(Transactions.dailyAllocation(overage))
            }
            tx = Transactions.expenseCash(
                amountCents = actualCents,
                cashAccountId = accountId,
                allocations = allocations,
                occurredAt = occurredAt,
                merchant = cost.name,
                note = "fixed cost #${cost.id} ${note}".trim()
            )
        }
        val txId = persistTransaction(tx)
        db.fixedCostDao().update(
            cost.toEntity().copy(
                paidCents = newPaid,
                status = newStatus.name,
                paidAt = if (settled) now else null,
                paidTxId = txId,
                actualPaidCents = actualCents,
                updatedAt = now
            )
        )
        auditCreate(
            txId,
            if (viaCredit) "fixed cost credit payment #${cost.id} actual=$actualCents prepaid=$prepaidApplied reserve=$reservePart overage=$overage"
            else "fixed cost cash payment #${cost.id} actual=$actualCents reserve=$reservePart overage=$overage",
            now
        )
        FixedCostPayResult(txId, newPaid, overage, newStatus.name, viaCredit)
    }
    refreshWithReason(if (viaCredit) "固定支出信用支付" else "固定支出支付", now)
    return result
}

internal data class FixedPayment(
    val id: Long, val amount: Long, val credit: Boolean, val active: Boolean, val account: Long?
)

internal suspend fun MonertiaRepository.fixedPayments(id: Long): List<FixedPayment> =
    db.fixedCostDao().payments(id).map {
        FixedPayment(it.id, it.amountCents, it.type == TxType.EXPENSE_CREDIT.name,
            it.status == TxStatus.POSTED.name, it.fundingAccountId)
    }
