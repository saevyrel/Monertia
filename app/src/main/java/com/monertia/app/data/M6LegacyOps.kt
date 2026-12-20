package com.monertia.app.data

import android.content.Context
import androidx.room.withTransaction
import com.monertia.app.data.backup.createLocalSnapshotNow
import com.monertia.app.data.db.AppMetaEntity
import com.monertia.app.data.db.AuditEventEntity
import com.monertia.core.credit.CreditEngine
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CancellationException

/**
 * M6 旧账核对（升级后安全核对入口）：
 *
 * 只读发现 + 逐项处理，绝不按“同名同价”批量认定或批量删除：
 * 1. 已作废但遗留消费：作废计划的原始主消费仍为 POSTED 未出账消费（新数据读计划备注 origTx；旧数据按备注/金额匹配未出账消费）；
 * 2. 疑似重复消费：同账户未出账消费中“同日 + 同额 + 同商户/备注”的多笔，仅把除最早一笔外的各笔列为候选证据，逐项撤回；
 * 3. 历史分期待核：legacy 计划存在历史未知期次（不按日期判逾期，仍计待还合计）；
 * 4. 待核差额：产品 Δ≠0（对账提示，不可撤回/不可忽略，修正后自动消失）。
 *
 * 撤回前应先生成本地快照：调用 [legacyReview]（createBackup=true）或现有 `createLocalSnapshotNow(context, "legacy-review")`。
 */

enum class LegacyFindingKind(val key: String, val label: String) {
    VOIDED_PLAN_LINGERING_PURCHASE("VOIDED_PLAN_LINGERING_PURCHASE", "已作废分期仍遗留消费"),
    DUPLICATE_UNBILLED_PURCHASE("DUPLICATE_UNBILLED_PURCHASE", "疑似重复消费"),
    LEGACY_PLAN_HISTORY("LEGACY_PLAN_HISTORY", "历史分期待核"),
    UNEXPLAINED_DELTA("UNEXPLAINED_DELTA", "待核差额"),
    MANUAL_PURCHASE("MANUAL_PURCHASE","未出账消费"),
    MANUAL_SCHEDULE("MANUAL_SCHEDULE","已补录分期")
}

enum class LegacyFindingAction(val key: String, val label: String) {
    RETRACT("RETRACT", "撤回/撤销该笔"),
    KEEP("KEEP", "保留并忽略")
}

data class LegacyReviewFinding(
    val id: String,
    val productId: Long,
    val productName: String,
    val kind: LegacyFindingKind,
    val title: String,
    val description: String,
    val planId: Long? = null,
    val txId: Long? = null,
    val relatedPlanIds: List<Long> = emptyList(),
    val relatedTxIds: List<Long> = emptyList(),
    val amountCents: Long = 0L,
    val suggestedAction: CreditCorrectionAction? = null,
    val retractable: Boolean = false,
    val keepable: Boolean = true,
    val reasons: List<String> = emptyList()
)

data class LegacyReviewBackup(
    val fileName: String,
    val path: String,
    val createdAt: Long,
    val reason: String,
    val sizeBytes: Long
)

data class LegacyReviewResult(
    val productId: Long? = null,
    val generatedAt: Long,
    val backup: LegacyReviewBackup? = null,
    val backupError: String? = null,
    val findings: List<LegacyReviewFinding> = emptyList(),
    val debtCents: Long = 0L,
    val unbilledCents: Long = 0L,
    val obligationCents: Long = 0L,
    val currentDueCents: Long = 0L,
    val deltaCents: Long = 0L,
    val summary: String = "",
    val calendarMonthDueCents: Long = 0L,
    val products: List<CreditProductState> = emptyList(),
    val reviewable: List<LegacyReviewFinding> = emptyList()
)

data class LegacyFindingActionResult(
    val findingId: String,
    val action: LegacyFindingAction,
    val applied: Boolean,
    val alreadyApplied: Boolean,
    val message: String,
    val correction: CreditCorrectionResult? = null,
    val debtAfterCents: Long = 0L,
    val unbilledAfterCents: Long = 0L,
    val obligationAfterCents: Long = 0L,
    val deltaAfterCents: Long = 0L
)

internal suspend fun MonertiaRepository.m6FindingsFor(
    productId: Long?,
    now: Long,
    ignoreKept: Boolean = false,
    includeManual: Boolean = false
): List<LegacyReviewFinding> {
    val engine = creditEngineAt(now)
    val products = engine.products.filter { productId == null || it.accountId == productId }
    if (products.isEmpty()) return emptyList()
    val allPlans = db.creditPlanDao().getAll()
    val allTxs = db.transactionDao().getAll()
    val kept: Set<String> = if (ignoreKept) emptySet() else db.appMetaDao().getAll()
        .filter { it.key.startsWith(M6_LEGACY_KEEP_PREFIX) && it.value == "1" }
        .map { it.key.removePrefix(M6_LEGACY_KEEP_PREFIX) }
        .toSet()
    val out = mutableListOf<LegacyReviewFinding>()
    for (product in products) {
        val pid = product.accountId
        val pname = product.name
        val unbilled = product.unbilled.filter { it.remainingCents > 0L }
        val unbilledById = unbilled.associateBy { it.tx.id }
        val voidedPlans = allPlans
            .filter { it.creditAccountId == pid && it.status == InstallmentPlanStatus.VOIDED.name }
            .sortedByDescending { it.id }
        val matchedTx = mutableSetOf<Long>()

        // 1) 已作废但遗留消费：只作候选，逐项确认。
        for (plan in voidedPlans) {
            val noteTx = m6NoteValue(plan.note, "origTx")?.toLongOrNull()?.takeIf { it > 0L }
            var txId: Long? = null
            var how = ""
            for (candidate in listOfNotNull(plan.purchaseTxId, noteTx).distinct()) {
                val u = unbilledById[candidate]
                if (u != null && u.tx.type == TxType.EXPENSE_CREDIT && u.tx.status == TxStatus.POSTED) {
                    txId = candidate
                    how = "按计划记录的主消费"
                    break
                }
            }
            if (txId == null) {
                // 旧版 voidPlan 会清空 purchaseTxId：只在未出账消费里按备注/金额找线索，作为候选。
                val candidates = unbilled.filter { it.tx.id !in matchedTx }
                val byTitle = candidates.firstOrNull { u ->
                    plan.title.isNotBlank() && u.tx.note.contains(plan.title)
                }
                val byNotePrefix = candidates.firstOrNull { u ->
                    u.tx.note.startsWith("分期：") &&
                        (u.tx.amountCents - u.tx.prepaidAppliedCents) == plan.totalDueCents
                }
                val matched = byTitle ?: byNotePrefix
                if (matched != null) {
                    txId = matched.tx.id
                    how = "按分期备注/金额匹配到的未出账消费（旧版作废未记录主消费，需人工核对）"
                }
            }
            if (txId == null || txId in matchedTx) continue
            val u = unbilledById[txId] ?: continue
            matchedTx += txId
            val id = "legacy:voided-plan:$pid:${plan.id}:$txId"
            if (id in kept) continue
            val refs = db.transactionDao().getById(u.tx.id)?.let { m6PurchaseReversalBlockers(it, pid) } ?: emptyList()
            out += LegacyReviewFinding(
                id = id,
                productId = pid, productName = pname,
                kind = LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE,
                title = "已作废分期仍遗留消费：${plan.title.ifBlank { "计划 #${plan.id}" }}",
                description = "计划 #${plan.id} 已作废（${plan.voidReason ?: "无作废原因"}），但主消费 #${u.tx.id} " +
                    "仍为入账的未出账消费 ${Money.format(u.remainingCents)}（$how）；可能造成重复欠款。" +
                    "请逐项核对后决定撤回该消费或保留。",
                planId = plan.id, txId = txId,
                relatedPlanIds = listOf(plan.id), relatedTxIds = listOf(txId),
                amountCents = u.remainingCents,
                suggestedAction = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
                retractable = refs.isEmpty(),
                keepable = true,
                reasons = refs.map { it.label }
            )
        }

        // 2) 疑似重复消费：同日 + 同额 + 同商户/备注 的多笔，只把除最早一笔外的各笔列为候选。
        val duplicateGroups = unbilled
            .filter { it.tx.id !in matchedTx }
            .groupBy { u ->
                val day = TimeX.epochDay(u.tx.occurredAt, zone)
                Triple(
                    u.remainingCents,
                    day,
                    (u.tx.merchant ?: "").trim() + "|" + u.tx.note.trim()
                )
            }
            .filter { it.value.size >= 2 }
        for ((key, group) in duplicateGroups) {
            val (amount, day, label) = key
            val sorted = group.sortedBy { it.tx.id }
            val first = sorted.first()
            val dateText = LocalDate.ofEpochDay(day).toString()
            for (u in sorted.drop(1)) {
                val id = "legacy:duplicate:$pid:${u.tx.id}"
                if (id in kept) continue
                val refs = db.transactionDao().getById(u.tx.id)?.let { m6PurchaseReversalBlockers(it, pid) } ?: emptyList()
                val merchantOrNote = label.substringBefore('|').ifBlank { label.substringAfter('|') }.ifBlank { "无商户/备注" }
                out += LegacyReviewFinding(
                    id = id,
                    productId = pid, productName = pname,
                    kind = LegacyFindingKind.DUPLICATE_UNBILLED_PURCHASE,
                    title = "疑似重复消费：${Money.format(amount)} × ${sorted.size} 笔（$dateText）",
                    description = "消费 #${u.tx.id} 与 #${first.tx.id} 等 ${sorted.size} 笔为同日同额同商户/备注" +
                        "（$dateText，$merchantOrNote，各 ${Money.format(amount)}）。同日同额只作为候选证据，不自动认定重复；" +
                        "请逐项核对后决定撤回或保留。",
                    txId = u.tx.id,
                    relatedTxIds = sorted.map { it.tx.id },
                    amountCents = u.remainingCents,
                    suggestedAction = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
                    retractable = refs.isEmpty(),
                    keepable = true,
                    reasons = refs.map { it.label }
                )
            }
        }

        // 3) 历史分期待核（informational，不可撤回；可用更正排期/逐月校正处理）。
        for (ps in product.plans) {
            if (!ps.needsReview) continue
            val reviewPeriods = ps.periods.filter { it.needsReview }
            val reviewCents = reviewPeriods.sumExactOf { it.outstandingCents }
            val id = "legacy:review:$pid:${ps.plan.id}"
            if (id in kept) continue
            out += LegacyReviewFinding(
                id = id,
                productId = pid, productName = pname,
                kind = LegacyFindingKind.LEGACY_PLAN_HISTORY,
                title = "历史分期待核：${ps.plan.title.ifBlank { "计划 #${ps.plan.id}" }}",
                description = "计划 #${ps.plan.id} 含 ${reviewPeriods.size} 期历史未知期次（到期日已过，但无法确认当时是否已还），" +
                    "合计 ${Money.format(reviewCents)}；系统不按日期判逾期、不计入当月待还，但仍计入待还合计。" +
                    "请用“更正排期”填写剩余期数/首期日，或逐月校正金额；本项不可撤回。",
                planId = ps.plan.id,
                relatedPlanIds = listOf(ps.plan.id),
                amountCents = reviewCents,
                suggestedAction = null,
                retractable = false,
                keepable = true,
                reasons = listOf("历史未知只做待核标记，不按日期判逾期；如需消除请更正排期或逐月校正")
            )
        }

        // Manual checks are user-selected records, never counted as detected discrepancies.
        if (includeManual) {
            val duplicateIds = duplicateGroups.values.flatMap { rows -> rows.sortedBy { it.tx.id }.drop(1) }
                .map { it.tx.id }.toSet()
            val refunds = allTxs.filter { it.status == TxStatus.POSTED.name }.mapNotNull { it.refundOfTxId }.toSet()
            val feeIds = product.plans.flatMap { it.activeFeeLinkTxIds }.toSet()
            val snapshot = db.snapshotDao().latestForAccount(pid)?.asOf
            val fixed = db.fixedCostDao().getAll().flatMap { db.fixedCostDao().payments(it.id) }.map { it.id }.toSet()
            for (plan in product.plans) {
                val key = "legacy:schedule:$pid:${plan.plan.id}"
                if (key in kept || !plan.plan.legacy || plan.voided || plan.needsReview || plan.outstandingCents <= 0L) continue
                out += LegacyReviewFinding(key,pid,pname,LegacyFindingKind.MANUAL_SCHEDULE,
                    plan.plan.title,"核对剩余期数、金额和到期日",planId = plan.plan.id,
                    relatedPlanIds = listOf(plan.plan.id),amountCents = plan.outstandingCents)
            }
            for (row in unbilled) {
                val tx = row.tx
                val key = "legacy:purchase:$pid:${tx.id}"
                if (key in kept || tx.id in matchedTx || tx.id in duplicateIds || tx.id in refunds ||
                    tx.id in feeIds || tx.id in fixed || tx.prepaidAppliedCents != 0L ||
                    tx.status != TxStatus.POSTED || tx.type != TxType.EXPENSE_CREDIT || tx.occurredAt > now ||
                    (snapshot != null && tx.occurredAt <= snapshot)) continue
                out += LegacyReviewFinding(key,pid,pname,LegacyFindingKind.MANUAL_PURCHASE,
                    tx.merchant?.takeIf { it.isNotBlank() } ?: "信用消费","请与原始账单核对这笔未出账消费。",
                    txId = tx.id,relatedTxIds = listOf(tx.id),amountCents = row.remainingCents,retractable = true)
            }
        }

        // 4) 待核差额（informational，不可撤回、不可忽略）。
        if (product.deltaCents != 0L) {
            out += LegacyReviewFinding(
                id = "legacy:delta:$pid",
                productId = pid, productName = pname,
                kind = LegacyFindingKind.UNEXPLAINED_DELTA,
                title = "待核差额 ${Money.format(product.deltaCents)}",
                description = "欠款 ${Money.format(product.debtCents)} 与账单/计划/未出账合计相差 ${Money.format(product.deltaCents)}" +
                    "（未出账 ${Money.format(product.unbilledCents)}、已入义务 ${Money.format(product.obligationCents)}）；" +
                    "请核对期初本期应还、补录排期或旧账遗留消费，修正后自动消失。本项不可撤回/忽略。",
                planId = null,
                txId = null,
                amountCents = product.deltaCents,
                suggestedAction = null,
                retractable = false,
                keepable = false,
                reasons = listOf("系统对账提示，不能忽略；请修正对应账单/计划/消费后自动消失")
            )
        }
    }
    return out
}

/**
 * 旧账核对入口：先生成本地安全快照（复用 BackupManager，reason="legacy-review"），再返回差异清单与汇总。
 * 只读（除快照文件外不写财务数据）；不会自动撤回/删除任何项。
 */
suspend fun MonertiaRepository.legacyReview(
    context: Context,
    productId: Long? = null,
    createBackup: Boolean = true,
    now: Long = System.currentTimeMillis(),
    previous: LegacyReviewBackup? = null
): LegacyReviewResult {
    var error: String? = null
    val proof = if (createBackup) {
        legacySnapshotProof = null
        try {
            inspectLegacyBackup(context,createLocalSnapshotNow(context,"legacy-review",now),now)
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            error = "本地快照未通过核验，请检查存储空间并重建"
            null
        }
    } else legacySnapshotProof?.takeIf { previous != null && previous == it.info }
    return db.withTransaction {
        val mismatch = proof?.mismatch(this@legacyReview,now)
        val backup = proof?.info?.takeIf { mismatch == null }
        if (backup != null) legacySnapshotProof = proof
        else if (mismatch != null) error = mismatch
        else if (previous != null && error == null) error = "请重新生成本地快照"
        val products = creditEngineAt(now).products.filter { productId == null || it.accountId == productId }
        val (reviewable,findings) = m6FindingsFor(productId,now,includeManual = true).partition {
            it.kind == LegacyFindingKind.MANUAL_PURCHASE || it.kind == LegacyFindingKind.MANUAL_SCHEDULE
        }
        val month = YearMonth.from(LocalDate.ofEpochDay(TimeX.epochDay(now,zone)))
        val summary = buildString {
            append("共 ${findings.size} 项待核对")
            if (findings.isNotEmpty()) append(" · 可逐项撤回 ${findings.count { it.retractable }} 项")
            backup?.let { append(" · 本地快照 ${it.fileName}") }
            error?.let { append(" · $it") }
        }
        LegacyReviewResult(productId,now,backup,error,findings,
            debtCents = products.sumExactOf { it.debtCents },
            unbilledCents = products.sumExactOf { it.unbilledCents },
            obligationCents = products.sumExactOf { it.obligationCents },
            currentDueCents = products.sumExactOf { it.qRawCents },
            deltaCents = products.sumExactOf { it.deltaCents },
            summary = summary, products = products, reviewable = reviewable,
            calendarMonthDueCents = products.sumExactOf { it.legacyCalendarMonthDue(month) })
    }
}

internal fun CreditProductState.legacyCalendarMonthDue(month: YearMonth): Long {
    fun inMonth(day: Long) = YearMonth.from(LocalDate.ofEpochDay(day)) == month
    val billDue = bills.filter { it.bill.status != CreditBillStatus.VOIDED && inMonth(it.bill.dueDate) }
        .sumExactOf { it.outstandingCents }
    val periodDue = periods.filter { !it.includedInBill && !it.needsReview &&
        it.period.status != InstallmentPeriodStatus.VOIDED && inMonth(it.period.dueDate) }.sumExactOf { it.outstandingCents }
    return Math.addExact(billDue,periodDue)
}

/**
 * 对单条旧账核对项执行动作（逐项、幂等、写审计）：
 * - RETRACT：仅对可撤回的“遗留消费/疑似重复消费”执行撤销消费（走 [applyCreditCorrection] 的 REVERSE_PLAN_AND_PURCHASE，单事务）；
 * - KEEP：持久化忽略标记（app_meta），后续不再提示；informational 项（待核差额）不可忽略。
 */
suspend fun MonertiaRepository.applyLegacyFinding(
    findingId: String,
    action: LegacyFindingAction,
    reason: String = "",
    now: Long = System.currentTimeMillis(),
    reviewed: LegacyReviewFinding? = null,
    backup: LegacyReviewBackup? = null,
    preview: CreditCorrectionPreview? = null
): LegacyFindingActionResult {
    val result = db.withTransaction {
        applyLegacyFindingInTx(findingId,action,reason,now,reviewed,backup,preview)
    }
    if (result.applied && action == LegacyFindingAction.RETRACT) {
        legacySnapshotProof = null
        refreshWithReason("旧账核对",now)
    }
    return result
}

private suspend fun MonertiaRepository.applyLegacyFindingInTx(
    findingId: String, action: LegacyFindingAction, reason: String, now: Long, reviewed: LegacyReviewFinding?,
    backup: LegacyReviewBackup?, preview: CreditCorrectionPreview?
): LegacyFindingActionResult {
    require(findingId.isNotBlank()) { "待核项 id 不能为空" }
    val keepKey = "$M6_LEGACY_KEEP_PREFIX$findingId"
    val alreadyKept = db.appMetaDao().get(keepKey) == "1"
    val manual = reviewed?.kind == LegacyFindingKind.MANUAL_PURCHASE || reviewed?.kind == LegacyFindingKind.MANUAL_SCHEDULE
    val findings = m6FindingsFor(reviewed?.productId,now,ignoreKept = true,includeManual = manual)
    val finding = findings.firstOrNull { it.id == findingId }

    suspend fun snapshotResult(
        applied: Boolean, alreadyApplied: Boolean, message: String,
        correction: CreditCorrectionResult? = null
    ): LegacyFindingActionResult {
        val engine = creditEngineAt(now)
        val products = engine.products
        return LegacyFindingActionResult(
            findingId = findingId, action = action,
            applied = applied, alreadyApplied = alreadyApplied, message = message,
            correction = correction,
            debtAfterCents = products.sumExactOf { it.debtCents },
            unbilledAfterCents = products.sumExactOf { it.unbilledCents },
            obligationAfterCents = products.sumExactOf { it.obligationCents },
            deltaAfterCents = products.sumExactOf { it.deltaCents }
        )
    }

    if (alreadyKept) return snapshotResult(false,true,"该项已保留并忽略，无重复变更")
    if (finding != null && reviewed != null && reviewed != finding) {
        return snapshotResult(false,false,"差异或关联记录已变化，请重新扫描")
    }
    if (action == LegacyFindingAction.KEEP) {
        if (finding == null) {
            return snapshotResult(false, false, "未找到该待核项（可能已处理）")
        }
        if (!finding.keepable) {
            return snapshotResult(false, false, "该项为系统对账提示，不能忽略；修正对应账单/计划/消费后会自动消失")
        }
        db.appMetaDao().upsert(AppMetaEntity(keepKey, "1"))
        db.auditDao().insert(
            AuditEventEntity(
                at = now, action = AuditAction.UPDATE.name, entityType = "legacy_review",
                entityId = finding.txId ?: finding.planId ?: 0L,
                detail = "KEEP legacy finding=$findingId kind=${finding.kind.key} amount=${finding.amountCents} " +
                    "reason=${reason.ifBlank { "用户确认保留" }}"
            )
        )
        return snapshotResult(true, false, "已保留并忽略该项，后续不再提示")
    }

    // RETRACT
    val txIdFromId = when {
        findingId.startsWith("legacy:voided-plan:") || findingId.startsWith("legacy:duplicate:") ||
            findingId.startsWith("legacy:purchase:") ->
            findingId.substringAfterLast(':').toLongOrNull()
        else -> null
    }
    if (finding == null) {
        val tx = txIdFromId?.let { db.transactionDao().getById(it) }
        if (tx != null && tx.status == TxStatus.REVERSED.name) {
            return snapshotResult(false, true, "该疑似项已撤回，无重复变更")
        }
        return snapshotResult(false, false, "未找到该待核项（可能已处理）")
    }
    if (!finding.retractable) {
        val why = finding.reasons.joinToString("；").ifBlank { "存在关联记录，不能安全撤回；请先处理关联项" }
        return snapshotResult(false, false, "不可撤回：$why")
    }
    if (finding.kind != LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE &&
        finding.kind != LegacyFindingKind.DUPLICATE_UNBILLED_PURCHASE &&
        finding.kind != LegacyFindingKind.MANUAL_PURCHASE
    ) {
        return snapshotResult(false, false, "该项为提示信息，不可撤回；请用更正排期/补录/账单修正处理")
    }
    val txId = finding.txId ?: return snapshotResult(false, false, "该待核项没有可撤回的交易")
    val proof = legacySnapshotProof
    if (proof == null || (backup != null && proof.info != backup) ||
        (reviewed != null && (backup == null || preview == null)) || !proof.matches(this,now)) {
        return snapshotResult(false,false,"请先生成与当前账本一致的本地快照，重新核对后再撤回")
    }
    val correction = applyCreditCorrectionInTx(
        action = CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE, purchaseTxId = txId,
        reason = reason.trim().ifBlank { "旧账核对：撤回疑似项" },now = now,reviewed = preview
    )
    if (correction.alreadyApplied) {
        return snapshotResult(false,true,"该疑似项已撤回，无重复变更",correction)
    }
    db.auditDao().insert(
        AuditEventEntity(
            at = now, action = AuditAction.REVERSE.name, entityType = "legacy_review",entityId = txId,
            detail = "RETRACT legacy finding=$findingId kind=${finding.kind.key} tx=$txId " +
                "amount=${finding.amountCents} reason=${reason.ifBlank { "用户确认撤回" }}"
        )
    )
    check(proof.fileMatches()) { "本地快照已变化，撤回未保存" }
    return snapshotResult(true,false,"已撤回：${correction.message}",correction)
}
