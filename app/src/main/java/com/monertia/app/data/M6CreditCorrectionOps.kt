package com.monertia.app.data

import androidx.room.withTransaction
import com.monertia.app.data.db.*
import com.monertia.core.credit.CreditEngine
import com.monertia.core.credit.MonthlyCreditSchedule
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import org.json.JSONArray
import org.json.JSONObject
import java.time.YearMonth

/**
 * M6 三类错账纠错（单事务、幂等、保留审计/修订）：
 *
 * - [CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE] 取消分期，保留消费：作废计划/期次，主消费退回未出账；欠款不变。
 * - [CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE] 记重了，撤销整笔：作废计划并撤销主消费（未出账消费则只撤销消费）；欠款减少。
 * - [CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY] 改为已有欠款明细：撤销重复主消费并把计划转为 legacy 无主消费补录（或为未出账消费建立 legacy 补录），
 *   并用期初本期应还/已导入聚合排期/未解释欠款吸收，保证 Δ 不为负。
 *
 * 预览与执行共用同一事务逻辑：预览在事务内执行后以回滚异常撤销全部写入（含审计/修订，不写文件/快照），
 * 得到与真实执行完全一致的 after 状态。
 */

enum class CreditCorrectionAction(val key: String, val label: String) {
    VOID_PLAN_KEEP_PURCHASE("VOID_PLAN_KEEP_PURCHASE", "取消分期，保留消费"),
    REVERSE_PLAN_AND_PURCHASE("REVERSE_PLAN_AND_PURCHASE", "记重了，撤销整笔"),
    CONVERT_PLAN_TO_LEGACY("CONVERT_PLAN_TO_LEGACY", "改为已有欠款明细")
}

data class CreditCorrectionRef(
    val kind: String,
    val refId: Long? = null,
    val label: String,
    val blocking: Boolean = true
)

data class CreditCorrectionPreview(
    val action: CreditCorrectionAction,
    val productId: Long,
    val productName: String,
    val planId: Long? = null,
    val purchaseTxId: Long? = null,
    val title: String = "",
    val allowed: Boolean,
    val blockers: List<String> = emptyList(),
    val relatedRefs: List<CreditCorrectionRef> = emptyList(),
    val debtBeforeCents: Long = 0L,
    val debtAfterCents: Long = 0L,
    val unbilledBeforeCents: Long = 0L,
    val unbilledAfterCents: Long = 0L,
    val obligationBeforeCents: Long = 0L,
    val obligationAfterCents: Long = 0L,
    val currentDueBeforeCents: Long = 0L,
    val currentDueAfterCents: Long = 0L,
    val cashBeforeCents: Long = 0L,
    val cashAfterCents: Long = 0L,
    /** 期初本期应还账单未还额（“改为已有欠款明细”可能冲减它）。 */
    val openingBeforeCents: Long = 0L,
    val openingAfterCents: Long = 0L,
    /** 已导入聚合排期未还额（“改为已有欠款明细”可能冲减它）。 */
    val aggregateBeforeCents: Long = 0L,
    val aggregateAfterCents: Long = 0L,
    val deltaBeforeCents: Long = 0L,
    val deltaAfterCents: Long = 0L,
    val alreadyApplied: Boolean = false,
    val resultPlanId: Long? = null,
    val message: String = "",
    val monthBeforeCents: Long = currentDueBeforeCents,
    val monthAfterCents: Long = currentDueAfterCents
) {
    val debtDeltaCents: Long get() = debtAfterCents - debtBeforeCents
    val unbilledDeltaCents: Long get() = unbilledAfterCents - unbilledBeforeCents
    val obligationDeltaCents: Long get() = obligationAfterCents - obligationBeforeCents
    val currentDueDeltaCents: Long get() = currentDueAfterCents - currentDueBeforeCents
    val cashDeltaCents: Long get() = cashAfterCents - cashBeforeCents
    val deltaDeltaCents: Long get() = deltaAfterCents - deltaBeforeCents
}

data class CreditCorrectionResult(
    val action: CreditCorrectionAction,
    val productId: Long,
    val planId: Long? = null,
    val purchaseTxId: Long? = null,
    val reversedPurchaseTxId: Long? = null,
    val alreadyApplied: Boolean = false,
    val message: String = "",
    val after: CreditCorrectionPreview
)

/** 纠错页“错误项”候选：活动计划 + 旧账核对发现的疑似未出账消费。 */
data class CreditFixCandidate(
    val key: String,
    val productId: Long,
    val title: String,
    val planId: Long? = null,
    val purchaseTxId: Long? = null,
    val amountCents: Long = 0L,
    val legacy: Boolean = false,
    val hasPurchaseTx: Boolean = false,
    val suggestedActions: List<CreditCorrectionAction> = emptyList(),
    val needsReview: Boolean = false,
    val hint: String = ""
)

private class M6CorrectionBlocked(
    val blockers: List<String>,
    val refs: List<CreditCorrectionRef>
) : RuntimeException(blockers.joinToString("；"))

internal data class M6CorrectionTarget(
    val productId: Long,
    val plan: CreditInstallmentPlanEntity?,
    val purchaseTxId: Long?,
    val title: String
)

internal suspend fun MonertiaRepository.m6ResolveCorrectionTarget(
    planId: Long?,
    purchaseTxId: Long?
): M6CorrectionTarget {
    require(planId != null || purchaseTxId != null) { "请指定分期计划或消费交易" }
    if (planId != null) {
        val plan = db.creditPlanDao().getById(planId) ?: error("分期计划不存在")
        return M6CorrectionTarget(plan.creditAccountId, plan, plan.purchaseTxId, plan.title)
    }
    val txId = purchaseTxId!!
    val tx = db.transactionDao().getById(txId) ?: error("消费交易不存在")
    val productId = db.transactionDao().postingsFor(txId)
        .firstOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId
        ?: tx.fundingAccountId ?: error("无法确定该消费的信用账户")
    val plan = db.creditPlanDao().getByPurchaseTx(txId)
    return M6CorrectionTarget(
        productId = productId, plan = plan, purchaseTxId = txId,
        title = plan?.title ?: tx.note.ifBlank { tx.merchant ?: "信用消费" }
    )
}

/** 计划/期次上已发生的还款、并入账单、手续费、退款/纠错调整 —— 全部作为拒绝关联项列出。 */
internal suspend fun MonertiaRepository.m6PlanUsageRefs(
    plan: CreditInstallmentPlanEntity,
    periods: List<CreditInstallmentPeriodEntity>
): List<CreditCorrectionRef> {
    val refs = mutableListOf<CreditCorrectionRef>()
    val activeAlloc = db.creditAllocationDao().getActive()
    val activeAdj = db.creditAdjustmentDao().getActive()
    val feeLinks = db.creditFeeLinkDao().getAll().filter {
        it.planId == plan.id && it.status == CreditRecordStatus.ACTIVE.name
    }
    val offset = MonthlyCreditSchedule.historicalPeriodsOf(plan.note).takeIf { it in 0..(120 - periods.size) } ?: 0
    for (p in periods) {
        if (p.paidCents > 0L) {
            refs += CreditCorrectionRef("REPAYMENT", p.id, "第 ${offset + p.periodIndex} 期已还 ${Money.format(p.paidCents)}")
        }
        if (p.includedInBillId != null) {
            refs += CreditCorrectionRef("BILL_INCLUSION", p.includedInBillId, "第 ${offset + p.periodIndex} 期已并入账单 #${p.includedInBillId}")
        }
        val pAlloc = activeAlloc.filter {
            it.kind == RepaymentAllocationKind.PERIOD.name && it.periodId == p.id
        }
        if (pAlloc.isNotEmpty()) {
            refs += CreditCorrectionRef(
                "PERIOD_ALLOCATION", pAlloc.first().id,
                "第 ${offset + p.periodIndex} 期存在活动还款分配 ${Money.format(pAlloc.sumExactOf { it.amountCents })}"
            )
        }
        val pAdj = activeAdj.filter { it.periodId == p.id }
        if (pAdj.isNotEmpty()) {
            refs += CreditCorrectionRef(
                "ADJUSTMENT", pAdj.first().id,
                "第 ${offset + p.periodIndex} 期存在退款/纠错调整 ${Money.format(pAdj.sumExactOf { it.amountCents })}"
            )
        }
    }
    val planAdj = activeAdj.filter { it.planId == plan.id && it.periodId == null }
    if (planAdj.isNotEmpty()) {
        refs += CreditCorrectionRef(
            "ADJUSTMENT", planAdj.first().id,
            "计划存在退款/纠错调整 ${Money.format(planAdj.sumExactOf { it.amountCents })}"
        )
    }
    for (f in feeLinks) {
        refs += CreditCorrectionRef("FEE_LINK", f.id, "计划存在手续费链接 #${f.id}（${Money.format(f.amountCents)}）")
    }
    return refs.distinctBy { it.kind to it.refId }
}

/** 主消费/未出账消费能否撤销：账单、手续费、退款、固定支出、状态、同产品校验。 */
internal suspend fun MonertiaRepository.m6PurchaseReversalBlockers(
    tx: TransactionEntity,
    productId: Long,
    checkBalance: Boolean = true
): List<CreditCorrectionRef> {
    val refs = mutableListOf<CreditCorrectionRef>()
    if (tx.type != TxType.EXPENSE_CREDIT.name) {
        refs += CreditCorrectionRef("OTHER", tx.id, "交易 #${tx.id} 不是信用消费，不能按消费撤销")
        return refs
    }
    if (tx.status != TxStatus.POSTED.name) {
        refs += CreditCorrectionRef("OTHER", tx.id, "主消费 #${tx.id} 已是 ${tx.status} 状态，不能重复撤销")
    }
    val creditAccountId = db.transactionDao().postingsFor(tx.id)
        .firstOrNull { it.role == PostingRole.CREDIT_LEG.name }?.accountId ?: tx.fundingAccountId
    if (creditAccountId != productId) {
        refs += CreditCorrectionRef("OTHER", tx.id, "主消费 #${tx.id} 不属于当前信用产品")
    }
    db.creditBillItemDao().getActiveByTx(tx.id)?.let { item ->
        refs += CreditCorrectionRef("BILL_ITEM", item.billId, "主消费已并入账单 #${item.billId}")
    }
    db.creditFeeLinkDao().getByTx(tx.id)?.takeIf { it.status == CreditRecordStatus.ACTIVE.name }?.let { link ->
        refs += CreditCorrectionRef("FEE_LINK", link.id, "主消费已关联分期手续费 #${link.id}")
    }
    val refunds = db.transactionDao().getAll().filter {
        it.refundOfTxId == tx.id && it.status == TxStatus.POSTED.name
    }
    for (r in refunds) {
        refs += CreditCorrectionRef("REFUND", r.id, "主消费已有退款交易 #${r.id}（${Money.format(r.amountCents)}）")
    }
    if (checkBalance && db.snapshotDao().latestForAccount(productId)?.let { tx.occurredAt <= it.asOf } == true) {
        refs += CreditCorrectionRef("BALANCE",productId,"消费已包含在信用余额核对中，请先核对账户")
    }
    db.fixedCostDao().forPayment(tx.id)?.let { f ->
        refs += CreditCorrectionRef("FIXED_COST", f.id, "主消费是固定支出支付记录 #${f.id}")
    }
    return refs.distinctBy { it.kind to it.refId }
}

/** 撤销一笔信用消费交易：保留原交易行（REVERSED）、写修订记录，不删除历史。 */
internal suspend fun MonertiaRepository.m6ReversePurchaseTx(
    tx: TransactionEntity,
    revisionKind: String,
    reason: String,
    impact: String,
    now: Long
): Long {
    require(tx.type == TxType.EXPENSE_CREDIT.name) { "只有信用消费交易可以撤销" }
    require(tx.status == TxStatus.POSTED.name) { "主消费已撤销，不能重复撤销" }
    val before = JSONObject().apply {
        put("status", tx.status)
        put("amount", Money.format(tx.amountCents))
        put("prepaidApplied", Money.format(tx.prepaidAppliedCents))
        put("note", tx.note)
    }
    val after = JSONObject().apply {
        put("status", TxStatus.REVERSED.name)
        put("reason", reason)
        put("kind", revisionKind)
    }
    db.transactionDao().update(
        tx.copy(
            status = TxStatus.REVERSED.name,
            reversedAt = now,
            revisionCount = tx.revisionCount + 1,
            editedAt = now
        )
    )
    db.transactionRevisionDao().insert(
        TransactionRevisionEntity(
            txId = tx.id, seq = db.transactionRevisionDao().nextSeq(tx.id), at = now,
            kind = revisionKind, reason = reason,
            beforeJson = before.toString(), afterJson = after.toString(),
            impactJson = JSONArray(listOf(impact)).toString()
        )
    )
    return tx.id
}

private fun m6PreviewOf(
    action: CreditCorrectionAction,
    target: M6CorrectionTarget,
    productName: String,
    before: M6MonthlySnapshot,
    after: M6MonthlySnapshot,
    allowed: Boolean,
    blockers: List<String>,
    refs: List<CreditCorrectionRef>,
    alreadyApplied: Boolean,
    resultPlanId: Long?,
    message: String
): CreditCorrectionPreview {
    val b = before.product
    val a = after.product ?: before.product
    return CreditCorrectionPreview(
        action = action,
        productId = target.productId,
        productName = productName,
        planId = target.plan?.id,
        purchaseTxId = target.purchaseTxId,
        title = target.title,
        allowed = allowed,
        blockers = blockers,
        relatedRefs = refs,
        debtBeforeCents = b?.debtCents ?: 0L,
        debtAfterCents = a?.debtCents ?: 0L,
        unbilledBeforeCents = b?.unbilledCents ?: 0L,
        unbilledAfterCents = a?.unbilledCents ?: 0L,
        obligationBeforeCents = b?.obligationCents ?: 0L,
        obligationAfterCents = a?.obligationCents ?: 0L,
        monthBeforeCents = before.calendarMonthDueCents,
        monthAfterCents = after.calendarMonthDueCents,
        currentDueBeforeCents = b?.qRawCents ?: 0L,
        currentDueAfterCents = a?.qRawCents ?: 0L,
        cashBeforeCents = before.cashCents,
        cashAfterCents = after.cashCents,
        openingBeforeCents = before.openingCents,
        openingAfterCents = after.openingCents,
        aggregateBeforeCents = before.aggregateCents,
        aggregateAfterCents = after.aggregateCents,
        deltaBeforeCents = b?.deltaCents ?: 0L,
        deltaAfterCents = a?.deltaCents ?: 0L,
        alreadyApplied = alreadyApplied,
        resultPlanId = resultPlanId,
        message = message
    )
}

/**
 * 预览三类纠错：返回欠款/未出账/当月待还/现金/Δ 的前后值、可执行性与关联拒绝原因。
 * 只读（内部执行后回滚，不产生任何持久化副作用）；重复预览已处理项返回 allowed=true、alreadyApplied=true、全部 delta=0。
 */
suspend fun MonertiaRepository.previewCreditCorrection(
    action: CreditCorrectionAction,
    planId: Long? = null,
    purchaseTxId: Long? = null,
    legacyTitle: String? = null,
    legacyFirstDueEpochDay: Long? = null,
    legacyPeriods: Int? = null,
    legacyAmounts: List<Long>? = null,
    now: Long = System.currentTimeMillis()
): CreditCorrectionPreview {
    try {
        db.withTransaction {
            val target = m6ResolveCorrectionTarget(planId, purchaseTxId)
            val before = m6Snapshot(target.productId, now)
            val preview = try {
                val result = m6CorrectionInTx(
                    action, target, legacyTitle, legacyFirstDueEpochDay, legacyPeriods, legacyAmounts,
                    reason = "", now = now
                )
                result.after.copy(alreadyApplied = result.alreadyApplied)
            } catch (e: M6CorrectionBlocked) {
                m6PreviewOf(
                    action = action, target = target, productName = before.product?.name.orEmpty(),
                    before = before, after = before, allowed = false, blockers = e.blockers, refs = e.refs,
                    alreadyApplied = false, resultPlanId = null, message = e.blockers.joinToString("；")
                )
            }
            throw M6PreviewRollback(preview)
        }
    } catch (e: M6PreviewRollback) {
        return e.payload as CreditCorrectionPreview
    }
}

/**
 * 执行三类纠错（单 Room 事务；失败整体回滚）。
 * 重复点击同一动作幂等：返回 alreadyApplied=true、不写任何数据；对已按其他动作处理的计划返回 IllegalArgumentException 并列出原因。
 */
suspend fun MonertiaRepository.applyCreditCorrection(
    action: CreditCorrectionAction,
    planId: Long? = null,
    purchaseTxId: Long? = null,
    legacyTitle: String? = null,
    legacyFirstDueEpochDay: Long? = null,
    legacyPeriods: Int? = null,
    legacyAmounts: List<Long>? = null,
    reason: String = "",
    now: Long = System.currentTimeMillis(),
    reviewed: CreditCorrectionPreview? = null,
    basis: InstallmentReviewBasis? = null
): CreditCorrectionResult {
    val result = db.withTransaction {
        applyCreditCorrectionInTx(action,planId,purchaseTxId,legacyTitle,legacyFirstDueEpochDay,legacyPeriods,
            legacyAmounts,reason,now,reviewed,basis)
    }
    if (!result.alreadyApplied) refreshWithReason("更正错账",now)
    return result
}

internal suspend fun MonertiaRepository.applyCreditCorrectionInTx(
    action: CreditCorrectionAction,
    planId: Long? = null,
    purchaseTxId: Long? = null,
    legacyTitle: String? = null,
    legacyFirstDueEpochDay: Long? = null,
    legacyPeriods: Int? = null,
    legacyAmounts: List<Long>? = null,
    reason: String = "",
    now: Long = System.currentTimeMillis(),
    reviewed: CreditCorrectionPreview? = null,
    basis: InstallmentReviewBasis? = null
): CreditCorrectionResult {
    check(db.inTransaction())
    return try {
        val target = m6ResolveCorrectionTarget(planId, purchaseTxId)
        checkInstallmentReview(basis, target.productId, now)
        val applied = m6CorrectionInTx(
            action, target, legacyTitle, legacyFirstDueEpochDay, legacyPeriods, legacyAmounts,
            reason = reason, now = now
        )
        // A mismatch aborts the transaction, including audit rows and plan replacements.
        require(reviewed == null || applied.alreadyApplied ||
            (reviewed.allowed && !reviewed.alreadyApplied && reviewed == applied.after)) {
            "纠正影响已变化，请重新预览"
        }
        applied
    } catch (e: M6CorrectionBlocked) {
        throw IllegalArgumentException(e.blockers.joinToString("；"))
    }
}

private suspend fun MonertiaRepository.m6CorrectionInTx(
    action: CreditCorrectionAction,
    target: M6CorrectionTarget,
    legacyTitle: String?,
    legacyFirstDueEpochDay: Long?,
    legacyPeriods: Int?,
    legacyAmounts: List<Long>?,
    reason: String,
    now: Long
): CreditCorrectionResult {
    val productId = target.productId
    val plan = target.plan
    val txId = target.purchaseTxId
    val tx = txId?.let { db.transactionDao().getById(it) }
    val before = m6Snapshot(productId, now)
    val product = before.product ?: error("信用产品不存在")
    val productName = product.name
    val reasonText = reason.trim().ifBlank { action.label }

    fun alreadyResult(message: String, resultPlanId: Long? = plan?.id): CreditCorrectionResult {
        val preview = m6PreviewOf(
            action, target, productName, before, before, allowed = true, blockers = emptyList(),
            refs = emptyList(), alreadyApplied = true, resultPlanId = resultPlanId, message = message
        )
        return CreditCorrectionResult(
            action = action, productId = productId, planId = resultPlanId ?: plan?.id,
            purchaseTxId = target.purchaseTxId, reversedPurchaseTxId = null,
            alreadyApplied = true, message = message, after = preview
        )
    }

    fun blocked(blockers: List<String>, refs: List<CreditCorrectionRef>): Nothing {
        throw M6CorrectionBlocked(blockers, refs)
    }

    fun success(
        after: M6MonthlySnapshot, message: String, resultPlanId: Long?, reversedTxId: Long?,
        refs: List<CreditCorrectionRef> = emptyList()
    ): CreditCorrectionResult {
        val preview = m6PreviewOf(
            action, target, productName, before, after, allowed = true, blockers = emptyList(),
            refs = refs, alreadyApplied = false, resultPlanId = resultPlanId, message = message
        )
        return CreditCorrectionResult(
            action = action, productId = productId, planId = resultPlanId ?: plan?.id,
            purchaseTxId = target.purchaseTxId, reversedPurchaseTxId = reversedTxId,
            alreadyApplied = false, message = message, after = preview
        )
    }

    when (action) {
        CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE -> {
            if (plan == null) {
                blocked(
                    listOf("该消费尚未建立分期计划，无法取消分期；可撤销整笔或改为已有欠款明细"),
                    emptyList()
                )
            }
            val fix = m6FixActionOf(plan.note)
            if (plan.status == InstallmentPlanStatus.VOIDED.name) {
                if (fix == action.key) {
                    return alreadyResult("该计划已按“取消分期，保留消费”处理，无重复变更")
                }
                blocked(listOf("计划已作废（${plan.voidReason ?: "无原因"}），不能再次取消分期"), emptyList())
            }
            val periods = db.creditPeriodDao().getByPlan(plan.id)
            val refs = mutableListOf<CreditCorrectionRef>()
            refs += m6PlanUsageRefs(plan, periods)
            if (tx != null) refs += m6PurchaseReversalBlockers(tx, productId, checkBalance = false)
            val dedup = refs.distinctBy { it.kind to it.refId }
            if (dedup.any { it.blocking }) blocked(dedup.map { it.label }, dedup)

            val origTx = plan.purchaseTxId
            for (p in periods) {
                if (p.status != InstallmentPeriodStatus.VOIDED.name) {
                    db.creditPeriodDao().update(
                        p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
                    )
                }
            }
            db.creditPlanDao().update(
                plan.copy(
                    status = InstallmentPlanStatus.VOIDED.name,
                    voidedAt = now,
                    voidReason = reasonText,
                    purchaseTxId = null,
                    note = m6AppendNote(plan.note, "$M6_FIX_TAG${action.key};origTx=${origTx ?: 0L}"),
                    updatedAt = now
                )
            )
            reconcileObligations(now)
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_plan",
                    entityId = plan.id,
                    detail = "M6_FIX=VOID_PLAN_KEEP_PURCHASE plan=${plan.id} keptTx=${origTx ?: 0L} reason=$reasonText"
                )
            )
            val after = m6Snapshot(productId, now)
            val msg = if (origTx != null) {
                "已取消分期，消费保留并退回未出账；欠款不变，待核差额不变"
            } else {
                "已作废无主消费的补录计划；欠款不变，该金额回到待核差额"
            }
            return success(after, msg, resultPlanId = plan.id, reversedTxId = null, refs = dedup)
        }

        CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE -> {
            if (plan == null) {
                // 未出账消费（无计划）：只撤销该消费。
                val t = tx ?: blocked(listOf("消费交易不存在"), emptyList())
                if (t.status == TxStatus.REVERSED.name) {
                    val revs = db.transactionRevisionDao().forTx(t.id)
                    if (revs.any { it.kind == "REVERSE_DUPLICATE_PURCHASE" }) {
                        return alreadyResult("该消费已按“记重了，撤销整笔”处理，无重复变更", resultPlanId = null)
                    }
                    if (revs.any { it.kind == "M6_CONVERT_TO_LEGACY" }) {
                        blocked(
                            listOf("该消费已改为已有欠款明细，不能再整笔撤销；如需回退请走退款/纠错调整"),
                            emptyList()
                        )
                    }
                    blocked(listOf("消费交易已撤销，不能再次处理"), emptyList())
                }
                val refs = m6PurchaseReversalBlockers(t, productId)
                if (refs.any { it.blocking }) blocked(refs.map { it.label }, refs)
                m6ReversePurchaseTx(
                    t, "REVERSE_DUPLICATE_PURCHASE", reasonText,
                    "记重了，撤销整笔：撤销未出账信用消费，保留修订历史", now
                )
                reconcileObligations(now)
                db.auditDao().insert(
                    AuditEventEntity(
                        at = now, action = AuditAction.REVERSE.name, entityType = "credit_installment_plan",
                        entityId = 0L,
                        detail = "M6_FIX=REVERSE_PLAN_AND_PURCHASE unbilledTx=${t.id} reason=$reasonText"
                    )
                )
                val after = m6Snapshot(productId, now)
                return success(
                    after, "已撤销整笔消费；欠款减少 ${Money.format(t.amountCents - t.prepaidAppliedCents)}，现金不变",
                    resultPlanId = null, reversedTxId = t.id, refs = refs
                )
            }
            val fix = m6FixActionOf(plan.note)
            if (plan.status == InstallmentPlanStatus.VOIDED.name) {
                if (fix == action.key) {
                    return alreadyResult("该计划已按“记重了，撤销整笔”处理，无重复变更")
                }
                blocked(listOf("计划已作废（${plan.voidReason ?: "无原因"}），不能再次撤销整笔"), emptyList())
            }
            if (plan.purchaseTxId == null) {
                blocked(
                    listOf("该计划没有主消费交易，不能整笔撤销；请选择“取消分期，保留消费”或“改为已有欠款明细”"),
                    emptyList()
                )
            }
            val t = tx ?: blocked(listOf("主消费交易 #${plan.purchaseTxId} 不存在"), emptyList())
            val periods = db.creditPeriodDao().getByPlan(plan.id)
            val refs = (m6PlanUsageRefs(plan, periods) + m6PurchaseReversalBlockers(t, productId))
                .distinctBy { it.kind to it.refId }
            if (refs.any { it.blocking }) blocked(refs.map { it.label }, refs)

            for (p in periods) {
                if (p.status != InstallmentPeriodStatus.VOIDED.name) {
                    db.creditPeriodDao().update(
                        p.copy(status = InstallmentPeriodStatus.VOIDED.name, voidedAt = now, updatedAt = now)
                    )
                }
            }
            db.creditPlanDao().update(
                plan.copy(
                    status = InstallmentPlanStatus.VOIDED.name,
                    voidedAt = now,
                    voidReason = reasonText,
                    purchaseTxId = null,
                    note = m6AppendNote(plan.note, "$M6_FIX_TAG${action.key};origTx=${t.id}"),
                    updatedAt = now
                )
            )
            m6ReversePurchaseTx(
                t, "REVERSE_DUPLICATE_PURCHASE", reasonText,
                "记重了，撤销整笔：作废计划 ${plan.id} 并撤销主消费 ${t.id}，保留修订历史", now
            )
            reconcileObligations(now)
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.REVERSE.name, entityType = "credit_installment_plan",
                    entityId = plan.id,
                    detail = "M6_FIX=REVERSE_PLAN_AND_PURCHASE plan=${plan.id} reversedTx=${t.id} reason=$reasonText"
                )
            )
            val after = m6Snapshot(productId, now)
            return success(
                after,
                "已作废计划并撤销主消费；欠款减少 ${Money.format(t.amountCents - t.prepaidAppliedCents)}，未出账与现金不变",
                resultPlanId = plan.id, reversedTxId = t.id, refs = refs
            )
        }

        CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY -> {
            if (plan == null) {
                // 未出账消费 → 撤销重复消费 + 建立 legacy 补录计划解释已有欠款。
                val t = tx ?: blocked(listOf("消费交易不存在"), emptyList())
                if (t.status == TxStatus.REVERSED.name) {
                    val revs = db.transactionRevisionDao().forTx(t.id)
                    if (revs.any { it.kind == "M6_CONVERT_TO_LEGACY" }) {
                        return alreadyResult("该消费已改为已有欠款明细，无重复变更", resultPlanId = null)
                    }
                    if (revs.any { it.kind == "REVERSE_DUPLICATE_PURCHASE" }) {
                        blocked(listOf("该消费已按“记重了，撤销整笔”处理；如需改为已有欠款明细请通过补录入口操作"), emptyList())
                    }
                    blocked(listOf("消费交易已撤销，不能再次处理"), emptyList())
                }
                val refs = m6PurchaseReversalBlockers(t, productId)
                if (refs.any { it.blocking }) blocked(refs.map { it.label }, refs)
                val net = t.amountCents - t.prepaidAppliedCents
                require(net > 0L) { "该消费净额不大于 0，无法改为已有欠款明细" }
                val absorb = m6ValidateConvertAbsorb(productId, net, before.deltaCents)
                // 校验补录计划参数
                val periods = legacyPeriods ?: 1
                require(periods in 1..120) { "总期数需为 1–120" }
                val amounts = legacyAmounts ?: MonthlyCreditSchedule.splitRemaining(net, periods)
                require(amounts.size == periods && amounts.all { it > 0L } && amounts.sumExactOf { it } == net) {
                    "逐月金额需覆盖全部期数且合计等于 ${Money.format(net)}"
                }
                val today = m6NowDay(zone, now)
                val profile = db.creditProfileDao().getByAccount(productId)?.toDomain()
                val defaultDue = MonthlyCreditSchedule.dueDateFor(
                    profileRule(profile), profile?.statementDay, profile?.repaymentDay, today
                ) ?: today
                val firstDue = legacyFirstDueEpochDay ?: defaultDue
                require(firstDue > 0L) { "请选择下次还款日" }
                val dueDates = MonthlyCreditSchedule.monthlyDueDates(firstDue, periods)
                val title = legacyTitle?.trim()?.ifBlank { null }
                    ?: t.note.ifBlank { t.merchant ?: "已有欠款明细" }
                // 执行：撤销消费 → 冲减期初应还/聚合排期 → 建立 legacy 补录计划
                m6ReversePurchaseTx(
                    t, "M6_CONVERT_TO_LEGACY", reasonText,
                    "改为已有欠款明细：撤销重复消费 ${t.id}，建立无主消费补录计划", now
                )
                val actualOpen = if (absorb.openingCents > 0L) m6ReduceOpeningBillBy(productId, absorb.openingCents, now) else 0L
                val actualAgg = if (absorb.aggregateCents > 0L) m6AbsorbAggregate(productId, absorb.aggregateCents, now) else 0L
                check(actualOpen == absorb.openingCents && actualAgg == absorb.aggregateCents) {
                    "改为已有欠款明细的冲减金额不一致"
                }
                val note = "$M6_BACKFILL_TAG:total=$periods;remain=$periods;past=0;" +
                    "$M6_FIX_TAG${action.key};origTx=${t.id};absorbedOpening=$actualOpen;absorbedAggregate=$actualAgg"
                val planId = db.creditPlanDao().insert(
                    CreditInstallmentPlanEntity(
                        creditAccountId = productId, purchaseTxId = null, title = title,
                        principalCents = net, feeTotalCents = 0, prepaidAppliedCents = 0,
                        totalDueCents = net, totalPeriods = periods,
                        startEpochDay = dueDates.first(), legacy = true,
                        status = InstallmentPlanStatus.ACTIVE.name, note = note,
                        createdAt = now, updatedAt = now
                    )
                )
                db.creditPeriodDao().insertAll(
                    amounts.mapIndexed { index, amount ->
                        CreditInstallmentPeriodEntity(
                            planId = planId, creditAccountId = productId, periodIndex = index + 1,
                            dueDate = dueDates[index], totalDueCents = amount, paidCents = 0,
                            status = InstallmentPeriodStatus.PENDING.name, createdAt = now, updatedAt = now
                        )
                    }
                )
                reconcileObligations(now)
                db.auditDao().insert(
                    AuditEventEntity(
                        at = now, action = AuditAction.REVERSE.name, entityType = "credit_installment_plan",
                        entityId = planId,
                        detail = "M6_FIX=CONVERT_PLAN_TO_LEGACY fromUnbilledTx=${t.id} newPlan=$planId net=$net " +
                            "absorbedOpening=$actualOpen absorbedAggregate=$actualAgg reason=$reasonText"
                    )
                )
                val after = m6Snapshot(productId, now)
                return success(
                    after,
                    "已撤销重复消费 ${Money.format(net)} 并转为已有欠款明细（${periods} 期）；欠款减少 ${Money.format(net)}，现金不变",
                    resultPlanId = planId, reversedTxId = t.id, refs = refs
                )
            }

            // plan != null
            val fix = m6FixActionOf(plan.note)
            if (plan.status == InstallmentPlanStatus.VOIDED.name) {
                if (fix == action.key) {
                    return alreadyResult("该计划已按“改为已有欠款明细”处理，无重复变更")
                }
                blocked(listOf("计划已作废（${plan.voidReason ?: "无原因"}），不能改为已有欠款明细"), emptyList())
            }
            if (fix == action.key && plan.legacy && plan.purchaseTxId == null) {
                return alreadyResult("该计划已是已有欠款明细，无重复变更")
            }
            val periods = db.creditPeriodDao().getByPlan(plan.id)
            if (plan.purchaseTxId != null) {
                val t = tx ?: blocked(listOf("主消费交易 #${plan.purchaseTxId} 不存在"), emptyList())
                val refs = (m6PlanUsageRefs(plan, periods) + m6PurchaseReversalBlockers(t, productId))
                    .distinctBy { it.kind to it.refId }
                if (refs.any { it.blocking }) blocked(refs.map { it.label }, refs)
                val net = t.amountCents - t.prepaidAppliedCents
                val absorb = m6ValidateConvertAbsorb(productId, net, before.deltaCents)
                // 执行：撤销重复主消费（计划保留并转 legacy，期次不变）→ 冲减期初/聚合
                m6ReversePurchaseTx(
                    t, "M6_CONVERT_TO_LEGACY", reasonText,
                    "改为已有欠款明细：撤销重复主消费 ${t.id}，计划 ${plan.id} 保留为 legacy 无主消费补录", now
                )
                val actualOpen = if (absorb.openingCents > 0L) m6ReduceOpeningBillBy(productId, absorb.openingCents, now) else 0L
                val actualAgg = if (absorb.aggregateCents > 0L) m6AbsorbAggregate(productId, absorb.aggregateCents, now) else 0L
                check(actualOpen == absorb.openingCents && actualAgg == absorb.aggregateCents) {
                    "改为已有欠款明细的冲减金额不一致"
                }
                val note = m6AppendNote(
                    plan.note,
                    "$M6_FIX_TAG${action.key};origTx=${t.id};absorbedOpening=$actualOpen;absorbedAggregate=$actualAgg"
                )
                db.creditPlanDao().update(
                    plan.copy(legacy = true, purchaseTxId = null, note = note, updatedAt = now)
                )
                reconcileObligations(now)
                db.auditDao().insert(
                    AuditEventEntity(
                        at = now, action = AuditAction.REVERSE.name, entityType = "credit_installment_plan",
                        entityId = plan.id,
                        detail = "M6_FIX=CONVERT_PLAN_TO_LEGACY plan=${plan.id} reversedTx=${t.id} net=$net " +
                            "absorbedOpening=$actualOpen absorbedAggregate=$actualAgg reason=$reasonText"
                    )
                )
                val after = m6Snapshot(productId, now)
                val absorbText = buildString {
                    if (actualOpen > 0L) append("冲减期初应还 ${Money.format(actualOpen)}")
                    if (actualAgg > 0L) append(if (isNotEmpty()) "、" else "").append("冲减已导入排期 ${Money.format(actualAgg)}")
                    if (isEmpty()) append("由未解释欠款吸收")
                }
                return success(
                    after,
                    "已撤销重复主消费并保留为已有欠款明细；欠款减少 ${Money.format(net)}，$absorbText，现金不变",
                    resultPlanId = plan.id, reversedTxId = t.id, refs = refs
                )
            }

            // legacy 无主消费计划：只修掉与期初应还/聚合排期的重复计入（Δ<0 时冲减）。
            if (before.deltaCents >= 0L) {
                return alreadyResult("该计划本就是已有欠款明细，无需变更；待核差额 ${Money.format(before.deltaCents)} 需用补录/期初应还说明")
            }
            val need = -before.deltaCents
            val absorb = m6ValidateConvertAbsorb(productId, need, before.deltaCents)
            // 上面的 helper 以 net=need、deltaBefore<0 计算可用冲减额。
            val actualOpen = if (absorb.openingCents > 0L) m6ReduceOpeningBillBy(productId, absorb.openingCents, now) else 0L
            val actualAgg = if (absorb.aggregateCents > 0L) m6AbsorbAggregate(productId, absorb.aggregateCents, now) else 0L
            check(actualOpen == absorb.openingCents && actualAgg == absorb.aggregateCents) {
                "改为已有欠款明细的冲减金额不一致"
            }
            db.creditPlanDao().update(
                plan.copy(
                    note = m6AppendNote(
                        plan.note,
                        "$M6_FIX_TAG${action.key};origTx=0;absorbedOpening=$actualOpen;absorbedAggregate=$actualAgg"
                    ),
                    updatedAt = now
                )
            )
            reconcileObligations(now)
            db.auditDao().insert(
                AuditEventEntity(
                    at = now, action = AuditAction.UPDATE.name, entityType = "credit_installment_plan",
                    entityId = plan.id,
                    detail = "M6_FIX=CONVERT_PLAN_TO_LEGACY legacyPlan=${plan.id} absorbedOpening=$actualOpen " +
                        "absorbedAggregate=$actualAgg reason=$reasonText"
                )
            )
            val after = m6Snapshot(productId, now)
            return success(
                after,
                "该计划已是补录明细；已冲减重复计入的期初应还/已导入排期 ${Money.format(actualOpen + actualAgg)}，现金与欠款不变",
                resultPlanId = plan.id, reversedTxId = null, refs = emptyList()
            )
        }
    }
}

private data class M6ConvertAbsorb(
    val openingCents: Long,
    val aggregateCents: Long
)

/**
 * 计算“改为已有欠款明细”可冲减的期初应还/聚合排期：
 * 需要吸收的金额 = net − 未解释欠款；先冲减期初应还，再冲减已导入聚合排期；
 * 不足时拒绝（避免负 Δ）。
 */
private suspend fun MonertiaRepository.m6ValidateConvertAbsorb(
    productId: Long,
    net: Long,
    deltaBefore: Long
): M6ConvertAbsorb {
    val unexplained = maxOf(0L, deltaBefore)
    var need = net - unexplained
    if (need <= 0L) return M6ConvertAbsorb(0L, 0L)
    val openOut = m6OpeningOutstanding(productId)
    val openTake = minOf(openOut, need)
    need -= openTake
    val aggOut = m6AggregateOutstanding(productId)
    val aggTake = minOf(aggOut, need)
    need -= aggTake
    if (need > 0L) {
        throw M6CorrectionBlocked(
            listOf(
                "改为已有欠款明细后，欠款多出 ${Money.format(net - maxOf(0L, deltaBefore))} 无法被现有账单/计划解释" +
                    "（还差 ${Money.format(need)} 没有对应期初本期应还、已导入排期或未解释欠款）；" +
                    "请先修正其他计划，或改用“记重了，撤销整笔”"
            ),
            emptyList()
        )
    }
    return M6ConvertAbsorb(openTake, aggTake)
}

/**
 * 纠错页候选列表：该产品下全部 ACTIVE 计划（含 legacy 与主消费计划）+ 旧账核对发现的疑似未出账消费。
 * 每个动作仍须调用 [previewCreditCorrection] 获取 allowed/blockers 后再展示/确认。
 */
suspend fun MonertiaRepository.creditFixCandidates(
    productId: Long,
    now: Long = System.currentTimeMillis()
): List<CreditFixCandidate> {
    val engine = creditEngineAt(now)
    val product = engine.products.firstOrNull { it.accountId == productId } ?: return emptyList()
    val out = mutableListOf<CreditFixCandidate>()
    val seenTx = mutableSetOf<Long>()
    for (ps in product.plans) {
        val plan = ps.plan
        if (ps.voided || plan.status == InstallmentPlanStatus.VOIDED) continue
        if (m6IsAggregatePlan(plan.note) && ps.outstandingCents <= 0L && ps.paidCents <= 0L) continue
        val hasPurchase = plan.purchaseTxId != null
        val actions = when {
            hasPurchase -> listOf(
                CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE,
                CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
                CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY
            )
            plan.legacy -> listOf(
                CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE,
                CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY
            )
            else -> listOf(CreditCorrectionAction.VOID_PLAN_KEEP_PURCHASE)
        }
        val hint = when {
            ps.needsReview -> "含历史未知期次，不按日期判逾期；可用“更正排期”填写剩余期数或逐月校正"
            hasPurchase -> "新购分期主消费：可取消分期保留消费、记重撤销整笔、或改为已有欠款明细"
            plan.legacy -> "已有欠款补录明细：可取消分期或改为已有欠款明细"
            else -> "分期计划"
        }
        out += CreditFixCandidate(
            key = "plan:${plan.id}", productId = productId, title = plan.title,
            planId = plan.id, purchaseTxId = plan.purchaseTxId,
            amountCents = ps.outstandingCents,
            legacy = plan.legacy, hasPurchaseTx = hasPurchase,
            suggestedActions = actions, needsReview = ps.needsReview, hint = hint
        )
    }
    // 疑似未出账消费（重复/已作废计划遗留）：只列候选，不自动认定。
    val findings = m6FindingsFor(productId, now)
    for (f in findings) {
        val txId = f.txId ?: continue
        if (txId in seenTx) continue
        if (f.kind != LegacyFindingKind.DUPLICATE_UNBILLED_PURCHASE &&
            f.kind != LegacyFindingKind.VOIDED_PLAN_LINGERING_PURCHASE
        ) continue
        seenTx += txId
        val tx = db.transactionDao().getById(txId) ?: continue
        val remaining = product.unbilled.firstOrNull { it.tx.id == txId }?.remainingCents
            ?: (tx.amountCents - tx.prepaidAppliedCents)
        out += CreditFixCandidate(
            key = "tx:$txId", productId = productId,
            title = f.title, planId = f.planId, purchaseTxId = txId,
            amountCents = remaining, legacy = false, hasPurchaseTx = false,
            suggestedActions = listOf(
                CreditCorrectionAction.REVERSE_PLAN_AND_PURCHASE,
                CreditCorrectionAction.CONVERT_PLAN_TO_LEGACY
            ),
            needsReview = false, hint = f.description
        )
    }
    return out
}
