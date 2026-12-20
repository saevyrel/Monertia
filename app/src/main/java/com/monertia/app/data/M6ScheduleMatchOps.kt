package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.credit.CreditRepaymentRule
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.credit.MonthlyScheduleItem
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.YearMonth

/**
 * M6.1：
 * 1) 已有账单/分期与截图导入的逐月匹配（MATCHED / DIFF / NEW）、原地校正（CORRECT / KEEP）
 *    与按批次可回退的撤销；
 * 2) 普通月付自动出账（到期日自动把未出账消费转实际账单并归集未分配还款）。
 *
 * 语义要点：
 * - 匹配对象是“非导入义务”（排除旧聚合导入排期、期初本期应还账单）：账单按未还 outstanding，
 *   期次排除已并入账单/作废/历史待核；金额与到期日全部一致 → MATCHED（零写）；有义务但金额或
 *   到期日不同 → DIFF；无义务 → NEW（只有 NEW 月才新建导入聚合行）。
 * - DIFF 默认 KEEP（不写）；用户选 CORRECT 才原地改已有来源：除稳定顺序最后一个来源外金额不变，
 *   最后一个来源 = 导入金额 - 其他来源合计（<=0 不可校正）；所有来源到期日改为导入到期日。
 *   保留 planId/purchaseTxId/期次 id/已还记录/账单明细关联，仅同步金额、到期日与计划合计。
 * - 总账约束：校正后义务变化 Δcorr + 新增聚合 newSum ≤ 未解释欠款 + 旧聚合 + 期初应还；否则冲突不写。
 * - 任何写入都写批次元数据 `m6_schedule_import_batch:<productId>`；撤销按批次校验“仍可回退”后
 *   恢复旧金额/到期日/计划合计、作废本次新增聚合行、恢复期初（仅恢复未被补录明细吸收的部分）。
 */
enum class ScanDiffAction { KEEP, CORRECT }

enum class ScheduleMonthStatus { MATCHED, DIFF, NEW }

/** 单月匹配结果（只读；UI/测试可用）。 */
data class ScheduleMonthMatch(
    val periodKey: String,
    val importAmountCents: Long,
    val importDueEpochDay: Long,
    val status: ScheduleMonthStatus,
    val existingTotalCents: Long = 0L,
    val existingDueEpochDays: List<Long> = emptyList(),
    val sourceCount: Int = 0,
    val canCorrect: Boolean = false,
    val cannotCorrectReason: String? = null,
    val action: ScanDiffAction? = null
)

/** 撤销导入的结果（保留历史行，不物理删除）。 */
data class ScheduleUndoResult(
    val undone: Boolean = true,
    val productId: Long = 0L,
    val planId: Long? = null,
    val restoredMonths: Int = 0,
    val correctedRestored: Int = 0,
    val restoredOpeningCents: Long = 0L,
    val clearedHash: String? = null,
    val message: String = ""
)

internal const val M6_SCHEDULE_BATCH_PREFIX = "m6_schedule_import_batch:"
internal const val M6_AUTO_ISSUE_TAG = "M6_AUTO_ISSUE"

internal fun m6BatchMetaKey(productId: Long): String = "$M6_SCHEDULE_BATCH_PREFIX$productId"

// ====================================================================== B1 自动出账

/**
 * 普通月付到期自动出账：对已设规则（NATURAL_MONTH / STATEMENT_CYCLE）的产品，
 * 把“预测到期日 <= 今天”的未出账消费按到期日归组生成实际账单，并把未分配还款 A 自动归集到新账单。
 *
 * - 以传入 [now] 判定跨月/跨日；幂等（已出账的消费不再未出账；重复调用零写入）；
 * - 只在内部事务中写库，不调用 refresh（由 refresh 开头调用）；
 * - 不吞异常：校验失败会回滚并抛出，便于测试与排查。
 */
internal suspend fun MonertiaRepository.m6AutoIssueDueBills(now: Long) {
    val today = m6NowDay(zone, now)
    val engine = creditEngineAt(now)
    val dueGroups = mutableListOf<Triple<Long, Long, List<CreditUnbilledState>>>()
    for (product in engine.products) {
        val profile = product.profile ?: continue
        val rule = profileRule(profile)
        if (rule == CreditRepaymentRule.UNSET) continue
        val repaymentDay = profile.repaymentDay ?: continue
        if (repaymentDay !in 1..31) continue
        if (rule == CreditRepaymentRule.STATEMENT_CYCLE &&
            (profile.statementDay == null || profile.statementDay !in 1..31)
        ) continue
        val byDue = sortedMapOf<Long, MutableList<CreditUnbilledState>>()
        for (u in product.unbilled) {
            if (u.remainingCents <= 0L) continue
            val occurredDay = m6NowDay(zone, u.tx.occurredAt)
            val due = MonthlyCreditSchedule.dueDateFor(
                rule, profile.statementDay, repaymentDay, occurredDay
            ) ?: continue
            if (today >= due) byDue.getOrPut(due) { mutableListOf() }.add(u)
        }
        for ((due, items) in byDue) {
            dueGroups.add(Triple(product.accountId, due, items))
        }
    }
    if (dueGroups.isEmpty()) return
    db.withTransaction {
        for ((productId, due, items) in dueGroups) {
            val account = db.accountDao().getById(productId) ?: continue
            if (account.kind != AccountKind.CREDIT.name) continue
            // 事务内再校验：仍未归属账单/计划/手续费（防止并发或重复）。
            val drafts = items.filter { u ->
                db.creditBillItemDao().getActiveByTx(u.tx.id) == null &&
                    db.creditPlanDao().getByPurchaseTx(u.tx.id) == null &&
                    db.creditFeeLinkDao().getByTx(u.tx.id) == null
            }.mapNotNull { u ->
                // 未出账剩余 = 净贡献 - 已退款（与引擎 unbilled.remainingCents 同口径；这里事务内重算一次）。
                val tx = u.tx
                val refunded = db.transactionDao().getAll().filter {
                    it.type == TxType.REFUND_CREDIT.name && it.status == TxStatus.POSTED.name &&
                        it.refundOfTxId == tx.id
                }.sumExactOf { it.amountCents }
                val contribution = maxOf(0L, tx.amountCents - tx.prepaidAppliedCents)
                val remaining = maxOf(0L, contribution - refunded)
                if (remaining > 0L) u.tx.id to remaining else null
            }
            if (drafts.isEmpty()) continue
            val amount = drafts.sumExactOf { it.second }
            if (amount <= 0L) continue
            val billId = db.creditBillDao().insert(
                CreditBillEntity(
                    creditAccountId = productId, billDate = null, dueDate = due,
                    billAmountCents = amount, paidCents = 0, status = CreditBillStatus.OPEN.name,
                    note = M6_AUTO_ISSUE_TAG + " 到期自动出账（" + due + "）",
                    createdAt = now, updatedAt = now
                )
            )
            db.creditBillItemDao().insertAll(
                drafts.map { (txId, cents) ->
                    CreditBillItemEntity(
                        billId = billId, txId = txId, amountCents = cents,
                        status = CreditRecordStatus.ACTIVE.name, createdAt = now
                    )
                }
            )
            reconcileObligations(now)
            // 自动把已有未分配还款/退款信用归集到当前未清义务（含刚生成的账单）。
            applyUnallocatedAuto(productId, now)
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.CREATE.name, entityType = "credit_bill",
                    entityId = billId,
                    detail = M6_AUTO_ISSUE_TAG + " 自动出账 amount=" + amount + " due=" + due +
                        " items=" + drafts.size + " txs=" + drafts.joinToString(",") { it.first.toString() }
                )
            )
        }
    }
}

// ====================================================================== A 来源收集与匹配

private enum class SrcKind { BILL, PERIOD }

private data class ImportSource(
    val kind: SrcKind,
    val refId: Long,
    val planId: Long?,
    val periodIndex: Int,
    val amountCents: Long,
    val dueEpochDay: Long,
    val canCorrect: Boolean,
    val reason: String?,
    val label: String
)

private data class MonthPlan(
    val periodKey: String,
    val importAmountCents: Long,
    val importDueEpochDay: Long,
    val status: ScheduleMonthStatus,
    val sources: List<ImportSource>,
    val canCorrect: Boolean,
    val cannotCorrectReason: String?,
    val selected: Boolean,
    val targetShares: List<Pair<ImportSource, Long>> // 仅 selected 且可校正时非空（每个来源的新金额）
)

private data class MonthAnalysis(
    val plans: List<MonthPlan>,
    val newRows: List<Pair<ScheduleImportRow, Long>>, // row + targetDue
    val oldAggPlans: List<CreditInstallmentPlanEntity>
)

private fun m6SourceComparator(): Comparator<ImportSource> = compareBy<ImportSource>(
    { it.dueEpochDay },
    { if (it.kind == SrcKind.BILL) 0 else 1 },
    { it.planId ?: it.refId },
    { it.periodIndex },
    { it.refId }
)

private suspend fun MonertiaRepository.m6CollectImportSources(
    product: CreditProductState
): List<ImportSource> {
    val activeAllocs = db.creditAllocationDao().getActive()
    val activeAdjs = db.creditAdjustmentDao().getActive()
    val activeFees = db.creditFeeLinkDao().getAll().filter { it.status == CreditRecordStatus.ACTIVE.name }
    val out = mutableListOf<ImportSource>()
    // 账单：排除作废与期初本期应还账单；按未还金额参与匹配。
    for (b in product.bills) {
        val bill = b.bill
        if (bill.status == CreditBillStatus.VOIDED) continue
        if (bill.note.startsWith(M6_OPENING_DUE_PREFIX)) continue
        if (b.outstandingCents <= 0L) continue
        val allocBlocked = activeAllocs.any { it.kind == RepaymentAllocationKind.BILL.name && it.billId == bill.id }
        val adjBlocked = activeAdjs.any { it.billId == bill.id }
        val can = bill.paidCents == 0L && !allocBlocked && !adjBlocked
        val reason = when {
            bill.paidCents > 0L -> "该账单已有还款"
            allocBlocked -> "该账单有还款分配"
            adjBlocked -> "该账单有退款或调整"
            else -> null
        }
        out.add(
            ImportSource(
                kind = SrcKind.BILL, refId = bill.id, planId = null, periodIndex = 0,
                amountCents = b.outstandingCents, dueEpochDay = bill.dueDate,
                canCorrect = can, reason = reason, label = "账单 #${bill.id}"
            )
        )
    }
    // 期次：跳过作废/聚合导入计划、已并入账单、历史待核、未还 0 的期次。
    val planStateById = product.plans.associateBy { it.plan.id }
    for (ps in product.periods) {
        val period = ps.period
        if (ps.includedInBill) continue
        if (ps.needsReview) continue
        if (ps.outstandingCents <= 0L) continue
        if (period.status == InstallmentPeriodStatus.VOIDED) continue
        val planState = planStateById[period.planId] ?: continue
        if (planState.voided || planState.plan.status == InstallmentPlanStatus.VOIDED) continue
        if (m6IsAggregatePlan(planState.plan.note)) continue
        val plan = planState.plan
        val planAdj = activeAdjs.any { it.planId == plan.id }
        val feeBlocked = activeFees.any { it.planId == plan.id }
        val allocBlocked = activeAllocs.any {
            it.kind == RepaymentAllocationKind.PERIOD.name && it.periodId == period.id
        }
        val can = plan.status == InstallmentPlanStatus.ACTIVE &&
            !planState.needsReview && !planAdj && !feeBlocked &&
            period.paidCents == 0L && period.includedInBillId == null && !allocBlocked
        val reason = when {
            planState.needsReview -> "分期计划含历史待核期次"
            feeBlocked -> "分期计划有手续费链接"
            planAdj -> "分期计划有退款或调整"
            period.paidCents > 0L -> "该期已有还款"
            allocBlocked -> "该期有还款分配"
            else -> null
        }
        out.add(
            ImportSource(
                kind = SrcKind.PERIOD, refId = period.id, planId = plan.id, periodIndex = period.periodIndex,
                amountCents = ps.outstandingCents, dueEpochDay = period.dueDate,
                canCorrect = can, reason = reason, label = "第 ${period.periodIndex} 期（${plan.title}）"
            )
        )
    }
    return out.sortedWith(m6SourceComparator())
}

private suspend fun MonertiaRepository.m6AnalyzeMonths(
    product: CreditProductState,
    merged: List<ScheduleImportRow>,
    dueDay: Int,
    diffActions: Map<String, ScanDiffAction>,
    oldAggPlans: List<CreditInstallmentPlanEntity>
): MonthAnalysis {
    val allSources = m6CollectImportSources(product)
    val sourcesByMonth = allSources.groupBy { MonthlyCreditSchedule.periodKey(it.dueEpochDay) }
    val plans = mutableListOf<MonthPlan>()
    val newRows = mutableListOf<Pair<ScheduleImportRow, Long>>()
    for (row in merged) {
        val ym = YearMonth.parse(row.periodKey)
        val targetDue = MonthlyCreditSchedule.clampDay(ym.year, ym.monthValue, dueDay).toEpochDay()
        val sources = (sourcesByMonth[row.periodKey] ?: emptyList()).sortedWith(m6SourceComparator())
        val existingTotal = sources.sumExactOf { it.amountCents }
        val status: ScheduleMonthStatus
        if (sources.isEmpty()) {
            status = ScheduleMonthStatus.NEW
        } else if (existingTotal == row.amountCents && sources.all { it.dueEpochDay == targetDue }) {
            status = ScheduleMonthStatus.MATCHED
        } else {
            status = ScheduleMonthStatus.DIFF
        }
        // 多来源分摊：稳定顺序前面来源保持金额，最后一个来源 = 目标 - 前面合计。
        val shares = mutableListOf<Pair<ImportSource, Long>>()
        var lastShare = row.amountCents
        var shareOk = true
        if (sources.isNotEmpty()) {
            var others = 0L
            for (i in sources.indices) {
                if (i < sources.size - 1) {
                    shares.add(sources[i] to sources[i].amountCents)
                    others += sources[i].amountCents
                }
            }
            lastShare = row.amountCents - others
            if (lastShare <= 0L) shareOk = false
            if (shareOk) shares.add(sources.last() to lastShare)
        }
        val baseReason = sources.firstOrNull { !it.canCorrect }?.let { s -> "${s.label}：${s.reason ?: "不可校正"}" }
        val cannotReason = baseReason ?: if (!shareOk) {
            "可分配到的最后来源金额不足（其他来源合计 ${Money.format(row.amountCents - lastShare)} ≥ 目标 ${Money.format(row.amountCents)}）"
        } else null
        val canCorrect = sources.isNotEmpty() && shareOk && baseReason == null
        val selected = status == ScheduleMonthStatus.DIFF && diffActions[row.periodKey] == ScanDiffAction.CORRECT
        if (status == ScheduleMonthStatus.NEW) {
            newRows.add(row to targetDue)
        }
        plans.add(
            MonthPlan(
                periodKey = row.periodKey, importAmountCents = row.amountCents, importDueEpochDay = targetDue,
                status = status, sources = sources, canCorrect = canCorrect, cannotCorrectReason = cannotReason,
                selected = selected,
                targetShares = if (selected && canCorrect) shares else emptyList()
            )
        )
    }
    return MonthAnalysis(plans, newRows, oldAggPlans)
}

private fun MonthAnalysis.toMatches(): List<ScheduleMonthMatch> = plans.map { p ->
    ScheduleMonthMatch(
        periodKey = p.periodKey,
        importAmountCents = p.importAmountCents,
        importDueEpochDay = p.importDueEpochDay,
        status = p.status,
        existingTotalCents = p.sources.sumExactOf { it.amountCents },
        existingDueEpochDays = p.sources.map { it.dueEpochDay }.distinct().sorted(),
        sourceCount = p.sources.size,
        canCorrect = p.canCorrect,
        cannotCorrectReason = p.cannotCorrectReason,
        action = if (p.status == ScheduleMonthStatus.DIFF) {
            if (p.selected) ScanDiffAction.CORRECT else ScanDiffAction.KEEP
        } else null
    )
}

// ====================================================================== A 导入事务体（v2）

private data class CorrPlanDelta(val planId: Long, val oldTotal: Long, val newTotal: Long, val oldPrincipal: Long, val newPrincipal: Long)

private fun m6ConflictResult(
    v: M6ScheduleValidated,
    message: String,
    matches: List<ScheduleMonthMatch> = emptyList(),
    undoable: Boolean = false,
    undoToken: String? = null
): ScheduleImportResult = ScheduleImportResult(
    planId = null, importedMonths = 0, scheduleCents = v.scheduleSum, unsplitCents = v.unsplit,
    duplicate = false, message = message, conflict = true, conflictReason = message,
    newMonths = 0, matchedMonths = 0, keptMonths = 0, correctedMonths = 0, diffMonths = 0,
    noWrite = true, undoable = undoable, undoToken = undoToken, monthMatches = matches
)

internal suspend fun MonertiaRepository.importScheduleV2InTx(
    productId: Long,
    totalCents: Long,
    v: M6ScheduleValidated,
    diffActions: Map<String, ScanDiffAction>,
    now: Long
): ScheduleImportResult {
    val account = db.accountDao().getById(productId) ?: error("信用账户不存在")
    require(account.kind == AccountKind.CREDIT.name && !account.archived) { "请选择可用的信用账户" }
    val batchKey = m6BatchMetaKey(productId)
    val existingBatch = db.appMetaDao().get(batchKey)?.takeIf { it.isNotBlank() }
    val existingUndoToken = existingBatch?.let { raw ->
        val pid = runCatching { JSONObject(raw).optLong("planId", 0L) }.getOrDefault(0L)
        if (pid > 0L) "plan:$pid" else "product:$productId"
    }
    val metaKey = m6ScheduleMetaKey(productId, v.hash)
    val metaPlanId = db.appMetaDao().get(metaKey)?.toLongOrNull()?.takeIf { it > 0L }
    val metaPlanActive = metaPlanId != null &&
        db.creditPlanDao().getById(metaPlanId)?.status == InstallmentPlanStatus.ACTIVE.name
    val hashPlans = db.creditPlanDao().getByAccount(productId).filter { it.note.contains("$M6_SCHEDULE_HASH_TAG${v.hash}") }
    val activeHashPlan = hashPlans.firstOrNull { it.status == InstallmentPlanStatus.ACTIVE.name }
    if (metaPlanActive || activeHashPlan != null) {
        val planId = (if (metaPlanActive) metaPlanId else null) ?: activeHashPlan?.id
        return ScheduleImportResult(
            planId = planId, importedMonths = 0, scheduleCents = v.scheduleSum, unsplitCents = v.unsplit,
            duplicate = true, message = "相同月份与金额已导入，未重复添加",
            newMonths = 0, matchedMonths = 0, keptMonths = 0, correctedMonths = 0, diffMonths = 0,
            noWrite = true, undoable = planId != null || existingBatch != null,
            undoToken = planId?.let { "plan:$it" } ?: existingUndoToken,
            monthMatches = emptyList()
        )
    }
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == productId } ?: error("信用产品不存在")
    val oldAggPlans = m6AggregatePlans(productId)
    val analysis = m6AnalyzeMonths(product, v.merged, v.dueDay, diffActions, oldAggPlans)
    val matches = analysis.toMatches()
    for (p in analysis.plans) {
        if (p.selected && !p.canCorrect) {
            return m6ConflictResult(
                v, "无法按导入校正 ${p.periodKey}：${p.cannotCorrectReason ?: "现有账单/分期不可安全修改"}；本次不会写入任何改动",
                matches, existingBatch != null, existingUndoToken
            )
        }
    }
    // 旧聚合排期：任何写入都会整体替换旧聚合行；先校验可替换。
    for (plan in oldAggPlans) {
        val periods = db.creditPeriodDao().getByPlan(plan.id)
        val blockedByPaid = periods.any { it.paidCents > 0L || it.includedInBillId != null }
        val blockedByAlloc = db.creditAllocationDao().getActive().any {
            it.kind == RepaymentAllocationKind.PERIOD.name && periods.any { p -> p.id == it.periodId }
        }
        val linked = db.creditFeeLinkDao().getAll().any {
            it.planId == plan.id && it.status == CreditRecordStatus.ACTIVE.name
        } || db.creditAdjustmentDao().getActive().any { a ->
            a.planId == plan.id || periods.any { it.id == a.periodId }
        }
        if (linked) return m6ConflictResult(v, "原排期有退款、调整或手续费关联，请先核对，未覆盖原排期", matches)
        if (blockedByPaid || blockedByAlloc) {
            return m6ConflictResult(
                v, "上次导入的排期已有还款或并入账单，不能替换；请先撤销还款或拆出账单",
                matches, existingBatch != null, existingUndoToken
            )
        }
    }
    val oldAgg = m6AggregateOutstanding(productId)
    val openOut = m6OpeningOutstanding(productId)
    val deltaBefore = product.deltaCents
    val newRows = analysis.newRows
    val newSum = newRows.sumExactOf { it.first.amountCents }
    val corrMonths = analysis.plans.filter { it.selected }
    var corrDelta = 0L
    for (p in corrMonths) {
        val old = p.sources.sumExactOf { it.amountCents }
        corrDelta = SafeMoneyMath.addExact(corrDelta, SafeMoneyMath.subExact(p.importAmountCents, old))
    }
    // 预计算被校正计划的合计与本金变化（本金不得为负）。
    val planDeltas = mutableListOf<CorrPlanDelta>()
    val periodOpsByPlan = corrMonths.flatMap { it.targetShares }
        .filter { it.first.kind == SrcKind.PERIOD }
        .groupBy { it.first.planId!! }
    for ((pid, ops) in periodOpsByPlan) {
        val plan = db.creditPlanDao().getById(pid) ?: error("分期计划不存在")
        var delta = 0L
        for ((src, newAmount) in ops) {
            delta = SafeMoneyMath.addExact(delta, SafeMoneyMath.subExact(newAmount, src.amountCents))
        }
        val oldTotal = plan.totalDueCents
        val newTotal = SafeMoneyMath.addExact(oldTotal, delta)
        val oldPrincipal = plan.principalCents
        val newPrincipal = SafeMoneyMath.addExact(oldPrincipal, delta)
        if (newPrincipal < 0L || newTotal < 0L) {
            return m6ConflictResult(
                v, "无法按导入校正 ${plan.title}：校正后计划金额无效；本次不会写入任何改动",
                matches, existingBatch != null, existingUndoToken
            )
        }
        planDeltas.add(CorrPlanDelta(pid, oldTotal, newTotal, oldPrincipal, newPrincipal))
    }
    val writes = newSum > 0L || corrMonths.isNotEmpty()
    if (!writes) {
        // 全部 MATCHED / KEEP：零写入（不建计划、不动期初、不写 meta/audit）。
        val matched = analysis.plans.count { it.status == ScheduleMonthStatus.MATCHED }
        val kept = analysis.plans.count { it.status == ScheduleMonthStatus.DIFF }
        val msg = when {
            kept == 0 && matched > 0 -> "已与现有账单/分期一致，无需写入"
            kept > 0 -> "按当前选择保留现有 $kept 个月（未写入任何改动）"
            else -> "无需写入"
        }
        return ScheduleImportResult(
            planId = null, importedMonths = 0, scheduleCents = v.scheduleSum, unsplitCents = v.unsplit,
            duplicate = false, message = msg,
            newMonths = 0, matchedMonths = matched, keptMonths = kept, correctedMonths = 0,
            diffMonths = kept, noWrite = true,
            undoable = existingBatch != null, undoToken = existingUndoToken, monthMatches = matches
        )
    }
    // 总账约束：corrDelta + newSum 不得超过 未解释 + 旧聚合 + 期初应还。
    val available = SafeMoneyMath.subExact(SafeMoneyMath.addExact(deltaBefore, oldAgg), corrDelta)
    if (newSum > SafeMoneyMath.addExact(available, openOut)) {
        val need = SafeMoneyMath.addExact(corrDelta, newSum)
        val msg = "冲突：本次校正与新增合计需解释 ${Money.format(need)}，超过当前可解释的欠款" +
            "（未解释 ${Money.format(maxOf(0L, deltaBefore))}、上次导入排期 ${Money.format(oldAgg)}、" +
            "期初本期应还 ${Money.format(openOut)}）；不会写入任何改动"
        return m6ConflictResult(v, msg, matches, existingBatch != null, existingUndoToken)
    }
    val actualOpen = minOf(openOut, maxOf(0L, newSum - available))
    val deltaAfter = available + actualOpen - newSum
    if (deltaAfter < 0L) {
        return m6ConflictResult(
            v, "冲突：校正与新增后会超过当前欠款解释 ${Money.format(-deltaAfter)}；不会写入任何改动",
            matches, existingBatch != null, existingUndoToken
        )
    }
    // 写前复核：来源当前值与快照一致（未并发改动）。
    for (p in corrMonths) {
        for ((src, _) in p.targetShares) {
            when (src.kind) {
                SrcKind.PERIOD -> {
                    val period = db.creditPeriodDao().getById(src.refId) ?: error("期次不存在")
                    check(period.totalDueCents == src.amountCents && period.dueDate == src.dueEpochDay) {
                        "期次 ${src.refId} 在导入期间发生变化，请重试"
                    }
                    check(period.paidCents == 0L && period.includedInBillId == null) {
                        "期次 ${src.refId} 已有还款或并入账单，无法校正"
                    }
                    val plan = db.creditPlanDao().getById(src.planId!!) ?: error("计划不存在")
                    check(plan.status == InstallmentPlanStatus.ACTIVE.name) { "计划已作废，无法校正" }
                }
                SrcKind.BILL -> {
                    val bill = db.creditBillDao().getById(src.refId) ?: error("账单不存在")
                    check(bill.billAmountCents == src.amountCents && bill.dueDate == src.dueEpochDay) {
                        "账单 ${src.refId} 在导入期间发生变化，请重试"
                    }
                    check(bill.status != CreditBillStatus.VOIDED.name && bill.paidCents == 0L) {
                        "账单 ${src.refId} 已有还款或已作废，无法校正"
                    }
                }
            }
        }
    }
    // 记录期初应还账单（供撤销恢复）。
    val opening = m6OpeningBillOf(db.creditBillDao().getByAccount(productId))
    val openingBillId = opening?.id
    val openingDueDay = opening?.dueDate
    // 旧行保留在库。只记录本次作废的行及其原状态，不复活更早作废或已被补录吸收的期次。
    val replaced = JSONArray()
    // 1) 替换：作废旧聚合排期及其期次。
    for (plan in oldAggPlans) {
        val periods = db.creditPeriodDao().getByPlan(plan.id)
        val states = JSONObject()
        periods.filter { it.status != InstallmentPeriodStatus.VOIDED.name }.forEach {
            states.put(it.id.toString(), it.status)
        }
        replaced.put(JSONObject().put("id", plan.id).put("status", plan.status).put("periods", states))
        periods.forEach { p ->
            if (p.status != InstallmentPeriodStatus.VOIDED.name) {
                db.creditPeriodDao().update(
                    p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
                )
            }
        }
        db.creditPlanDao().update(
            plan.copy(
                status = InstallmentPlanStatus.VOIDED.name, voidedAt = now,
                voidReason = "被新的月度排期导入替换", updatedAt = now
            )
        )
    }
    // 2) 原地校正已有来源（金额/到期日/计划合计），逐项审计。
    val corrJson = JSONArray()
    for (p in corrMonths) {
        for ((src, newAmount) in p.targetShares) {
            val newDue = p.importDueEpochDay
            // 多来源分摊时前面的来源金额可能不变；到期日一致且金额一致的来源是真正“无改动”，
            // 不写审计、不写入撤销批次（撤销只恢复确实被改动的来源）。
            if (newAmount == src.amountCents && newDue == src.dueEpochDay) continue
            when (src.kind) {
                SrcKind.PERIOD -> {
                    val period = db.creditPeriodDao().getById(src.refId) ?: error("期次不存在")
                    db.creditPeriodDao().update(
                        period.copy(totalDueCents = newAmount, dueDate = newDue, updatedAt = now)
                    )
                    corrJson.put(
                        JSONObject().apply {
                            put("kind", "period"); put("refId", src.refId); put("planId", src.planId ?: 0L)
                            put("label", src.label)
                            put("oldAmountCents", src.amountCents); put("oldDueEpochDay", src.dueEpochDay)
                            put("newAmountCents", newAmount); put("newDueEpochDay", newDue)
                        }
                    )
                }
                SrcKind.BILL -> {
                    val bill = db.creditBillDao().getById(src.refId) ?: error("账单不存在")
                    db.creditBillDao().update(
                        bill.copy(billAmountCents = newAmount, dueDate = newDue, updatedAt = now)
                    )
                    corrJson.put(
                        JSONObject().apply {
                            put("kind", "bill"); put("refId", src.refId); put("label", src.label)
                            put("oldAmountCents", src.amountCents); put("oldDueEpochDay", src.dueEpochDay)
                            put("newAmountCents", newAmount); put("newDueEpochDay", newDue)
                        }
                    )
                }
            }
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.UPDATE.name,
                    entityType = if (src.kind == SrcKind.PERIOD) "credit_installment_period" else "credit_bill",
                    entityId = src.refId,
                    detail = "schedule import correct ${src.label} amount=${src.amountCents}->$newAmount " +
                        "due=${src.dueEpochDay}->$newDue"
                )
            )
        }
    }
    // 3) 计划合计/本金同步（保留 purchaseTxId、期次 id、已还记录与历史）。
    val planTotalsJson = JSONArray()
    for (d in planDeltas) {
        if (d.oldTotal == d.newTotal && d.oldPrincipal == d.newPrincipal) continue
        val plan = db.creditPlanDao().getById(d.planId) ?: error("计划不存在")
        db.creditPlanDao().update(
            plan.copy(
                principalCents = d.newPrincipal, totalDueCents = d.newTotal, updatedAt = now
            )
        )
        planTotalsJson.put(
            JSONObject().apply {
                put("planId", d.planId)
                put("oldTotalCents", d.oldTotal); put("newTotalCents", d.newTotal)
                put("oldPrincipalCents", d.oldPrincipal); put("newPrincipalCents", d.newPrincipal)
            }
        )
    }
    // 4) 冲减期初本期应还（仅当新增聚合或校正推高义务时）。
    val actualOpenCents = if (actualOpen > 0L) m6ReduceOpeningBillBy(productId, actualOpen, now) else 0L
    check(actualOpenCents == actualOpen) {
        "期初本期应还冲减金额不一致：计划 ${Money.format(actualOpen)} / 实际 ${Money.format(actualOpenCents)}"
    }
    // 5) 只为 NEW 月新建聚合导入行。
    var planId: Long? = null
    if (newRows.isNotEmpty()) {
        val note = "$M6_BACKFILL_TAG:total=${newRows.size};remain=${newRows.size};$M6_AGGREGATE_TAG;" +
            "$M6_SCHEDULE_HASH_TAG${v.hash};dueDay=${v.dueDay};absorbedOpening=$actualOpenCents;" +
            "openingBillId=${openingBillId ?: 0L};openingDueDay=${openingDueDay ?: 0L}"
        planId = db.creditPlanDao().insert(
            CreditInstallmentPlanEntity(
                creditAccountId = productId, purchaseTxId = null, title = v.title,
                principalCents = newSum, feeTotalCents = 0, prepaidAppliedCents = 0,
                totalDueCents = newSum, totalPeriods = newRows.size,
                startEpochDay = newRows.first().second, legacy = true,
                status = InstallmentPlanStatus.ACTIVE.name, note = note,
                createdAt = now, updatedAt = now
            )
        )
        db.creditPeriodDao().insertAll(
            newRows.mapIndexed { index, (row, targetDue) ->
                CreditInstallmentPeriodEntity(
                    planId = planId, creditAccountId = productId, periodIndex = index + 1,
                    dueDate = targetDue, totalDueCents = row.amountCents, paidCents = 0,
                    status = InstallmentPeriodStatus.PENDING.name, createdAt = now, updatedAt = now
                )
            }
        )
        db.appMetaDao().upsert(AppMetaEntity(metaKey, planId.toString()))
    }
    // 6) 批次元数据（供撤销恢复）。
    val batch = JSONObject().apply {
        put("productId", productId)
        put("planId", planId ?: 0L)
        put("hash", v.hash)
        put("newSumCents", newSum)
        put("absorbedOpeningCents", actualOpenCents)
        put("openingBillId", openingBillId ?: 0L)
        put("openingDueEpochDay", openingDueDay ?: 0L)
        put("replacedPlanId", oldAggPlans.lastOrNull()?.id ?: 0L)
        if (replaced.length() > 0) {
            put("replacedRows", replaced)
            existingBatch?.let { put("previousBatch", JSONObject(it)) }
        }
        put("corrections", corrJson)
        put("planTotals", planTotalsJson)
        put("createdAt", now)
    }
    db.appMetaDao().upsert(AppMetaEntity(batchKey, batch.toString()))
    reconcileObligations(now)
    val matched = analysis.plans.count { it.status == ScheduleMonthStatus.MATCHED }
    val kept = analysis.plans.count { it.status == ScheduleMonthStatus.DIFF && !it.selected }
    val corrected = corrMonths.size
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.CREATE.name, entityType = "credit_installment_plan",
            entityId = planId ?: 0L,
            detail = "schedule import months=${v.merged.size} new=$newSum corrected=$corrected matched=$matched " +
                "kept=$kept schedule=${v.scheduleSum} total=$totalCents unsplit=${v.unsplit} hash=${v.hash} " +
                "replaced=${oldAggPlans.lastOrNull()?.id ?: 0L} absorbedOpening=$actualOpenCents " +
                "deltaBefore=$deltaBefore deltaAfter=$deltaAfter"
        )
    )
    val token = planId?.let { "plan:$it" } ?: "product:$productId"
    val parts = mutableListOf<String>()
    if (newRows.isNotEmpty()) parts.add("新增 ${newRows.size} 个月")
    if (corrected > 0) parts.add("校正 $corrected 个月")
    if (matched > 0) parts.add("与现有账单/分期一致 $matched 个月")
    if (kept > 0) parts.add("保留现有 $kept 个月")
    if (oldAggPlans.isNotEmpty()) parts.add("替换上次导入排期")
    if (actualOpenCents > 0L) parts.add("冲减期初应还 ${Money.format(actualOpenCents)}")
    return ScheduleImportResult(
        planId = planId, importedMonths = newRows.size, scheduleCents = v.scheduleSum,
        unsplitCents = v.unsplit, duplicate = false,
        message = parts.joinToString("，").ifBlank { "已处理" },
        replacedPlanId = oldAggPlans.lastOrNull()?.id,
        absorbedOpeningCents = actualOpenCents,
        newMonths = newRows.size, matchedMonths = matched, keptMonths = kept,
        correctedMonths = corrected, diffMonths = kept + corrected,
        noWrite = false, undoable = true, undoToken = token, monthMatches = matches
    )
}

// ====================================================================== A 预览（v2）

private fun m6EmptyPreview(
    beforeProduct: CreditProductState?,
    before: M6MonthlySnapshot,
    message: String,
    matches: List<ScheduleMonthMatch> = emptyList(),
    undoable: Boolean = false,
    undoToken: String? = null
): ScheduleImportPreview = ScheduleImportPreview(
    allowed = false, conflict = false, blocked = true, blockers = listOf(message),
    existingPlanId = null,
    debtBeforeCents = beforeProduct?.debtCents ?: 0L, debtAfterCents = beforeProduct?.debtCents ?: 0L,
    obligationBeforeCents = beforeProduct?.obligationCents ?: 0L,
    obligationAfterCents = beforeProduct?.obligationCents ?: 0L,
    openingBeforeCents = before.openingCents, openingAfterCents = before.openingCents,
    aggregateBeforeCents = before.aggregateCents, aggregateAfterCents = before.aggregateCents,
    currentDueBeforeCents = before.currentDueCents, currentDueAfterCents = before.currentDueCents,
    nextDueBeforeEpochDay = before.nextDueEpochDay, nextDueAfterEpochDay = before.nextDueEpochDay,
    nextDueBeforeCents = before.nextDueCents, nextDueAfterCents = before.nextDueCents,
    monthlyBefore = before.monthly, monthlyAfter = before.monthly, predictedAfter = before.predicted,
    deltaBeforeCents = before.deltaCents, deltaAfterCents = before.deltaCents,
    noWrite = true, undoable = undoable, undoToken = undoToken,
    monthMatches = matches, message = message
)

internal suspend fun MonertiaRepository.previewScheduleImportV2(
    productId: Long,
    totalCents: Long,
    rows: List<ScheduleImportRow>,
    title: String,
    dueDay: Int,
    diffActions: Map<String, ScanDiffAction>,
    now: Long
): ScheduleImportPreview {
    val before = m6Snapshot(productId, now)
    val beforeProduct = before.product
    if (beforeProduct == null) return m6EmptyPreview(null, before, "信用账户不存在")
    val existingBatch = db.appMetaDao().get(m6BatchMetaKey(productId))?.takeIf { it.isNotBlank() }
    val existingToken = existingBatch?.let { raw ->
        val pid = runCatching { JSONObject(raw).optLong("planId", 0L) }.getOrDefault(0L)
        if (pid > 0L) "plan:$pid" else "product:$productId"
    }
    val validated = try {
        m6ValidateSchedule(productId, totalCents, rows, title, dueDay)
    } catch (e: IllegalArgumentException) {
        return m6EmptyPreview(beforeProduct, before, e.message ?: "导入参数不正确", undoable = existingBatch != null, undoToken = existingToken)
    }
    val actions = diffActions.toMap()
    val beforeResult = ScheduleImportPreview(
        basis = ScheduleImportBasis(beforeProduct, java.time.Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay(),
            validated.hash, validated.title, actions),
        allowed = true, importMonths = validated.merged.size, scheduleCents = validated.scheduleSum,
        unsplitCents = validated.unsplit,
        debtBeforeCents = beforeProduct.debtCents,
        obligationBeforeCents = beforeProduct.obligationCents,
        openingBeforeCents = before.openingCents, aggregateBeforeCents = before.aggregateCents,
        currentDueBeforeCents = before.currentDueCents,
        nextDueBeforeEpochDay = before.nextDueEpochDay, nextDueBeforeCents = before.nextDueCents,
        monthlyBefore = before.monthly, deltaBeforeCents = before.deltaCents
    )
    return try {
        db.withTransaction {
            require(m6Snapshot(productId, now).product == beforeProduct) { "月表已变化，请重新核对" }
            val result = importScheduleV2InTx(productId, totalCents, validated, actions, now)
            val after = m6Snapshot(productId, now)
            val afterProduct = after.product
            val preview = beforeResult.copy(
                allowed = !result.conflict,
                duplicate = result.duplicate,
                conflict = result.conflict,
                blocked = result.conflict,
                conflictReason = result.conflictReason,
                blockers = if (result.conflict) listOf(result.message) else emptyList(),
                existingPlanId = if (result.duplicate) result.planId else null,
                replacedPlanId = result.replacedPlanId,
                importMonths = result.importedMonths,
                absorbedOpeningCents = result.absorbedOpeningCents,
                debtAfterCents = afterProduct?.debtCents ?: 0L,
                obligationAfterCents = afterProduct?.obligationCents ?: 0L,
                openingAfterCents = after.openingCents,
                aggregateAfterCents = after.aggregateCents,
                currentDueAfterCents = after.currentDueCents,
                nextDueAfterEpochDay = after.nextDueEpochDay,
                nextDueAfterCents = after.nextDueCents,
                monthlyAfter = after.monthly,
                predictedAfter = after.predicted,
                deltaAfterCents = after.deltaCents,
                newMonths = result.newMonths,
                matchedMonths = result.matchedMonths,
                keptMonths = result.keptMonths,
                correctedMonths = result.correctedMonths,
                diffMonths = result.diffMonths,
                noWrite = result.noWrite,
                undoable = result.undoable,
                undoToken = result.undoToken,
                monthMatches = result.monthMatches,
                message = result.message
            )
            throw M6PreviewRollback(preview)
        }
        @Suppress("UNREACHABLE_CODE")
        m6EmptyPreview(beforeProduct, before, "导入无法完成", undoable = existingBatch != null, undoToken = existingToken)
    } catch (e: M6PreviewRollback) {
        e.payload as ScheduleImportPreview
    } catch (e: IllegalArgumentException) {
        m6EmptyPreview(beforeProduct, before, e.message ?: "导入参数不正确", undoable = existingBatch != null, undoToken = existingToken)
    } catch (e: IllegalStateException) {
        m6EmptyPreview(beforeProduct, before, e.message ?: "导入无法完成", undoable = existingBatch != null, undoToken = existingToken)
    }
}

// ====================================================================== A 撤销（批次 + 旧格式兼容）

private fun m6SourceLabel(kind: String, refId: Long): String =
    if (kind == "bill") "账单 #$refId" else "期次 #$refId"

/**
 * 撤销最近一次有写入的排期导入：
 * - `undoImportedSchedule(planId, now)`（旧调用兼容）或 `undoImportedSchedule(planId = null, now = ..., productId = pid)`；
 * - 有批次元数据时按批次整体回退（恢复被校正的金额/到期日/计划合计、作废本次聚合行、恢复期初、清 hash/batch）；
 * - 被改行若已有新还款/退款/并入账单/调整，整体拒绝并说明，不做半截撤销；
 * - 旧版（无批次）导入计划回退为按备注恢复期初的兼容路径。
 */
internal suspend fun MonertiaRepository.undoScheduleImportV2(
    planId: Long?,
    now: Long,
    productId: Long?
): ScheduleUndoResult {
    var result: ScheduleUndoResult? = null
    db.withTransaction {
        val batchKey: String
        val batchRaw: String?
        if (planId != null) {
            // 优先找 planId 匹配的批次（仅最新批次可撤销）。
            var foundKey: String? = null
            var foundRaw: String? = null
            for (meta in db.appMetaDao().getAll()) {
                if (!meta.key.startsWith(M6_SCHEDULE_BATCH_PREFIX)) continue
                val raw = meta.value.takeIf { it.isNotBlank() } ?: continue
                val p = runCatching { JSONObject(raw).optLong("planId", 0L) }.getOrDefault(0L)
                if (p == planId) {
                    foundKey = meta.key; foundRaw = raw
                }
            }
            if (foundKey != null) {
                batchKey = foundKey; batchRaw = foundRaw
            } else {
                // 无匹配批次：按旧格式（note 含 hash 的导入计划）回退；若计划已作废则报错。
                val old = undoSchedulePlanLegacy(planId, now)
                result = old
                return@withTransaction
            }
        } else {
            val pid = productId ?: error("请指定要撤销的导入计划或产品")
            batchKey = m6BatchMetaKey(pid)
            batchRaw = db.appMetaDao().get(batchKey)?.takeIf { it.isNotBlank() }
            if (batchRaw == null) {
                error("没有可撤销的导入记录（仅与现有账单/分期一致或已保留的导入不会写入，也无可撤销改动）")
            }
        }
        result = undoScheduleBatch(batchKey, batchRaw!!, now)
    }
    val r = result ?: error("撤销未完成")
    refreshWithReason("撤销排期导入", now)
    return r
}

private suspend fun MonertiaRepository.undoScheduleBatch(
    batchKey: String,
    raw: String,
    now: Long
): ScheduleUndoResult {
    val batch = JSONObject(raw)
    val productId = batch.optLong("productId", 0L)
    val batchPlanId = batch.optLong("planId", 0L).takeIf { it > 0L }
    val hash = batch.optString("hash").takeIf { it.isNotBlank() }
    val newSum = batch.optLong("newSumCents", 0L)
    val absorbedOpening = batch.optLong("absorbedOpeningCents", 0L)
    val openingBillId = batch.optLong("openingBillId", 0L).takeIf { it > 0L }
    val openingDueDay = batch.optLong("openingDueEpochDay", 0L).takeIf { it > 0L }
    val corrections = batch.optJSONArray("corrections") ?: JSONArray()
    val planTotals = batch.optJSONArray("planTotals") ?: JSONArray()

    // 1) 校验所有被校正来源仍可回退。
    val corrList = (0 until corrections.length()).map { corrections.getJSONObject(it) }
    for (c in corrList) {
        val kind = c.optString("kind")
        val refId = c.optLong("refId", 0L)
        val label = c.optString("label").ifBlank { m6SourceLabel(kind, refId) }
        val newAmount = c.optLong("newAmountCents", 0L)
        val newDue = c.optLong("newDueEpochDay", 0L)
        if (kind == "period") {
            val period = db.creditPeriodDao().getById(refId)
                ?: throw IllegalArgumentException("无法撤销：$label 已不存在；请先核对后再处理")
            val planId = c.optLong("planId", 0L)
            val plan = db.creditPlanDao().getById(planId)
            val changed = period.paidCents > 0L || period.includedInBillId != null ||
                period.totalDueCents != newAmount || period.dueDate != newDue ||
                plan == null || plan.status == InstallmentPlanStatus.VOIDED.name ||
                activePeriodAllocationCount(refId) > 0 ||
                db.creditFeeLinkDao().getAll().any { it.planId == planId && it.status == CreditRecordStatus.ACTIVE.name } ||
                db.creditAdjustmentDao().getActive().any { it.planId == planId }
            if (changed) {
                throw IllegalArgumentException(
                    "无法撤销：$label 已有新的还款、并入账单、退款/调整或计划变更，请先处理对应记录后再撤销；本次不会改动任何数据"
                )
            }
        } else if (kind == "bill") {
            val bill = db.creditBillDao().getById(refId)
                ?: throw IllegalArgumentException("无法撤销：$label 已不存在；请先核对后再处理")
            val changed = bill.status == CreditBillStatus.VOIDED.name || bill.paidCents > 0L ||
                bill.billAmountCents != newAmount || bill.dueDate != newDue ||
                activeBillAllocationCount(refId) > 0 ||
                db.creditAdjustmentDao().getActive().any { it.billId == refId }
            if (changed) {
                throw IllegalArgumentException(
                    "无法撤销：$label 已有新的还款、退款/调整或已作废，请先处理对应记录后再撤销；本次不会改动任何数据"
                )
            }
        }
    }
    // 2) 校验本次新增的聚合行可撤销（允许被补录吸收的 0 元壳；有还款/并入/分配/调整则拒绝）。
    var currentAggregateOutstanding = 0L
    if (batchPlanId != null) {
        val plan = db.creditPlanDao().getById(batchPlanId)
            ?: throw IllegalArgumentException("无法撤销：本次导入的排期计划已不存在")
        if (plan.status == InstallmentPlanStatus.VOIDED.name) {
            throw IllegalArgumentException("无法撤销：本次导入的排期计划已作废或被后续导入替换；请核对当前账目")
        }
        val periods = db.creditPeriodDao().getByPlan(batchPlanId)
        val blocked = periods.any { it.paidCents > 0L || it.includedInBillId != null } ||
            db.creditAllocationDao().getActive().any {
                it.kind == RepaymentAllocationKind.PERIOD.name && periods.any { p -> p.id == it.periodId }
            } ||
            db.creditFeeLinkDao().getAll().any { it.planId == batchPlanId && it.status == CreditRecordStatus.ACTIVE.name } ||
            db.creditAdjustmentDao().getActive().any { it.planId == batchPlanId || periods.any { p -> p.id == it.periodId } }
        if (blocked) {
            throw IllegalArgumentException("无法撤销：本次导入的排期已有还款、并入账单、退款/调整或手续费链接，请先处理对应记录；本次不会改动任何数据")
        }
        currentAggregateOutstanding = periods.sumExactOf { p ->
            if (p.status == InstallmentPeriodStatus.VOIDED.name) 0L
            else {
                val adj = activePeriodAdjustment(p.id)
                maxOf(0L, maxOf(0L, p.totalDueCents - adj) - p.paidCents)
            }
        }
    }
    val replaced = batch.optJSONArray("replacedRows") ?: JSONArray()
    require(replaced.length() == 0 || currentAggregateOutstanding == newSum) {
        "本次排期已被后续明细调整，不能安全恢复旧排期"
    }
    // 3) 恢复被校正来源的旧金额/到期日与旧计划合计。
    for (c in corrList) {
        val kind = c.optString("kind")
        val refId = c.optLong("refId", 0L)
        val oldAmount = c.optLong("oldAmountCents", 0L)
        val oldDue = c.optLong("oldDueEpochDay", 0L)
        if (kind == "period") {
            val period = db.creditPeriodDao().getById(refId) ?: error("期次不存在")
            db.creditPeriodDao().update(period.copy(totalDueCents = oldAmount, dueDate = oldDue, updatedAt = now))
        } else if (kind == "bill") {
            val bill = db.creditBillDao().getById(refId) ?: error("账单不存在")
            db.creditBillDao().update(bill.copy(billAmountCents = oldAmount, dueDate = oldDue, updatedAt = now))
        }
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name,
                entityType = if (kind == "period") "credit_installment_period" else "credit_bill",
                entityId = refId,
                detail = "undo schedule import restore ${c.optString("label")} amount=$oldAmount due=$oldDue"
            )
        )
    }
    for (i in 0 until planTotals.length()) {
        val pt = planTotals.getJSONObject(i)
        val pid = pt.optLong("planId", 0L)
        val plan = db.creditPlanDao().getById(pid) ?: continue
        db.creditPlanDao().update(
            plan.copy(
                totalDueCents = pt.optLong("oldTotalCents", plan.totalDueCents),
                principalCents = pt.optLong("oldPrincipalCents", plan.principalCents),
                updatedAt = now
            )
        )
    }
    // 4) 作废本次新增聚合行（保留历史行）。
    if (batchPlanId != null) {
        val periods = db.creditPeriodDao().getByPlan(batchPlanId)
        periods.forEach { p ->
            if (p.status != InstallmentPeriodStatus.VOIDED.name) {
                db.creditPeriodDao().update(
                    p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
                )
            }
        }
        val plan = db.creditPlanDao().getById(batchPlanId)!!
        db.creditPlanDao().update(
            plan.copy(
                status = InstallmentPlanStatus.VOIDED.name, voidedAt = now,
                voidReason = "撤销排期导入", updatedAt = now
            )
        )
    }
    // 5) 恢复期初本期应还：未被聚合/补录明细吸收的部分 + 剩余聚合可承担的部分。
    val unbacked = maxOf(0L, absorbedOpening - newSum)
    val backed = absorbedOpening - unbacked
    val restoreOpening = unbacked + minOf(backed, currentAggregateOutstanding)
    m6RestoreOpeningBill(productId, restoreOpening, openingBillId, openingDueDay, now)
    // 6) 清 hash / 批次元数据（仅校正的批次此前未写 hash meta 时不额外创建 "0" 记录）。
    if (hash != null) {
        val hashKey = m6ScheduleMetaKey(productId, hash)
        if (db.appMetaDao().get(hashKey) != null) {
            db.appMetaDao().upsert(AppMetaEntity(hashKey, "0"))
        }
    }
    var restoredPeriods = 0
    for (index in 0 until replaced.length()) {
        val saved = replaced.getJSONObject(index)
        val plan = requireNotNull(db.creditPlanDao().getById(saved.getLong("id")))
        val replacedAt = batch.getLong("createdAt")
        require(plan.creditAccountId == productId && plan.status == InstallmentPlanStatus.VOIDED.name &&
            plan.voidedAt == replacedAt) { "原排期状态已变化，撤销已取消" }
        val states = saved.getJSONObject("periods")
        for (key in states.keys()) {
            val period = requireNotNull(db.creditPeriodDao().getById(key.toLong()))
            require(period.planId == plan.id && period.voidedAt == replacedAt &&
                period.status == InstallmentPeriodStatus.VOIDED.name && period.paidCents == 0L &&
                period.includedInBillId == null) { "原期次状态已变化，撤销已取消" }
            db.creditPeriodDao().update(period.copy(status = states.getString(key), voidedAt = null, updatedAt = now))
            restoredPeriods++
        }
        db.creditPlanDao().update(plan.copy(status = saved.getString("status"), voidedAt = null,
            voidReason = null, updatedAt = now))
    }
    db.appMetaDao().upsert(AppMetaEntity(batchKey, batch.optJSONObject("previousBatch")?.toString().orEmpty()))
    reconcileObligations(now)
    val restored = corrList.size
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_plan",
            entityId = batchPlanId ?: 0L,
            detail = "UNDO schedule import batch product=$productId plan=${batchPlanId ?: 0L} " +
                "restoredCorrections=$restored restoreOpening=$restoreOpening " +
                "(absorbedOpening=$absorbedOpening newSum=$newSum aggOutstanding=$currentAggregateOutstanding) hash=$hash"
        )
    )
    return ScheduleUndoResult(
        undone = true, productId = productId, planId = batchPlanId,
        restoredMonths = restoredPeriods, correctedRestored = restored,
        restoredOpeningCents = restoreOpening, clearedHash = hash,
        message = "已撤销本次导入" +
            (if (restoredPeriods > 0) "，已恢复原排期 $restoredPeriods 期" else "") +
            (if (restored > 0) "（恢复 $restored 处校正）" else "") +
            (if (restoreOpening > 0L) "，恢复期初应还 ${Money.format(restoreOpening)}" else "") +
            "；补录明细与历史记录保留"
    )
}

private suspend fun MonertiaRepository.activePeriodAllocationCount(periodId: Long): Int =
    db.creditAllocationDao().getActive().count {
        it.kind == RepaymentAllocationKind.PERIOD.name && it.periodId == periodId
    }

private suspend fun MonertiaRepository.activeBillAllocationCount(billId: Long): Int =
    db.creditAllocationDao().getActive().count {
        it.kind == RepaymentAllocationKind.BILL.name && it.billId == billId
    }

/** 旧格式（M6 导入计划，无批次元数据）撤销：仅作废计划/期次并按备注恢复期初。 */
private suspend fun MonertiaRepository.undoSchedulePlanLegacy(planId: Long, now: Long): ScheduleUndoResult {
    val plan = db.creditPlanDao().getById(planId) ?: error("导入的分期计划不存在")
    require(plan.note.contains(M6_SCHEDULE_HASH_TAG)) { "只有排期导入计划支持此撤销" }
    require(plan.status != InstallmentPlanStatus.VOIDED.name) {
        "该排期已作废或已被后续补录明细替换，不能单独撤销；请先撤销对应补录"
    }
    val periods = db.creditPeriodDao().getByPlan(planId)
    require(periods.none { it.paidCents > 0L }) { "排期已有还款，不能撤销；请先撤销还款" }
    require(periods.none { it.includedInBillId != null }) { "排期已并入账单，请先拆出/作废账单" }
    require(db.creditAllocationDao().getActive().none {
        it.kind == RepaymentAllocationKind.PERIOD.name && periods.any { p -> p.id == it.periodId }
    }) { "排期存在活动还款分配，不能撤销" }
    require(db.creditFeeLinkDao().getAll().none {
        it.planId == planId && it.status == CreditRecordStatus.ACTIVE.name
    }) { "排期存在手续费链接，不能撤销" }
    require(db.creditAdjustmentDao().getActive().none {
        it.planId == planId || periods.any { p -> p.id == it.periodId }
    }) { "排期存在退款/纠错调整，不能撤销" }
    val note = m6NoteMap(plan.note)
    val hash = note["M6_SCHEDULE_HASH"]
    val absorbedOpening = note["absorbedOpening"]?.toLongOrNull() ?: 0L
    val openingBillId = note["openingBillId"]?.toLongOrNull()?.takeIf { it > 0L }
    val openingDueDay = note["openingDueDay"]?.toLongOrNull()?.takeIf { it > 0L }
    val currentAggregateOutstanding = periods.sumExactOf { p ->
        if (p.status == InstallmentPeriodStatus.VOIDED.name) 0L
        else {
            val adj = activePeriodAdjustment(p.id)
            maxOf(0L, maxOf(0L, p.totalDueCents - adj) - p.paidCents)
        }
    }
    val restoreOpening = minOf(absorbedOpening, currentAggregateOutstanding)
    periods.forEach { p ->
        if (p.status != InstallmentPeriodStatus.VOIDED.name) {
            db.creditPeriodDao().update(
                p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
            )
        }
    }
    db.creditPlanDao().update(
        plan.copy(
            status = InstallmentPlanStatus.VOIDED.name, voidedAt = now,
            voidReason = "撤销排期导入", updatedAt = now
        )
    )
    m6RestoreOpeningBill(plan.creditAccountId, restoreOpening, openingBillId, openingDueDay, now)
    if (hash != null) {
        db.appMetaDao().upsert(AppMetaEntity(m6ScheduleMetaKey(plan.creditAccountId, hash), "0"))
    }
    reconcileObligations(now)
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_plan",
            entityId = planId,
            detail = "UNDO imported schedule plan=$planId restoreOpening=$restoreOpening " +
                "(absorbedOpening=$absorbedOpening aggregateOutstanding=$currentAggregateOutstanding) hash=$hash"
        )
    )
    return ScheduleUndoResult(
        undone = true, productId = plan.creditAccountId, planId = planId,
        restoredOpeningCents = restoreOpening, clearedHash = hash,
        message = "已撤销本次导入" + (if (restoreOpening > 0L) "，恢复期初应还 ${Money.format(restoreOpening)}" else "") +
            "；历史记录保留"
    )
}
