package com.monertia.app.data.scan

import com.monertia.core.model.CreditBillStatus
import com.monertia.core.model.CreditProductState
import com.monertia.core.model.CreditRecordStatus
import com.monertia.core.model.InstallmentPlanStatus
import com.monertia.core.model.InstallmentPeriodStatus
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import com.monertia.core.model.RepaymentAllocationKind
import java.time.LocalDate
import java.time.YearMonth

/**
 * DashboardState/CreditProductState 与 scan 纯模型之间的映射（只读，不写库）。
 * 这些助手让 UI 能在确认前预览“新增/替换/冲突”，实际导入仍由数据层 `importCreditSchedule` 裁决。
 */
object ScanStateMapping {

    /** 聚合排期计划标记（credit-data 的 M6 导入排期）：`M6_AGGREGATE=1` 或历史 `M6_SCHEDULE_HASH=`。 */
    private fun isAggregateSchedulePlan(note: String): Boolean =
        note.contains("M6_AGGREGATE=1") || note.contains("M6_SCHEDULE_HASH=")

    /**
     * 被补录明细吸收后的“0 元聚合计划壳”：credit-data 会保留 ACTIVE 壳（principal/totalDue=0，期次全部作废）
     * 以便重复导入仍可由 app_meta hash 判重、并保留撤销恢复期初应还的能力。它不是一份仍生效的导入排期：
     * 预览（[existingScheduleOf]）必须排除它，避免把 0 元壳当成已有导入月份；
     * 但“上次导入”撤销入口（[activeImportedPlanIds]）会保留它——撤销 0 元壳是验收“撤销一次”的路径。
     */
    private fun isAbsorbedAggregateShell(note: String): Boolean =
        note.contains("M6_ABSORBED_BY_BACKFILL=1")

    private fun isOpeningDueBill(note: String): Boolean = note.startsWith("M6_OPENING_DUE")

    private fun monthOf(epochDay: Long): String =
        YearMonth.from(LocalDate.ofEpochDay(epochDay)).toString()

    private fun dayOf(epochDay: Long): Int =
        LocalDate.ofEpochDay(epochDay).dayOfMonth

    /** 某月已有非导入义务的来源（账单或分期期次），用于来源说明、到期日一致性与 canCorrect 判断。 */
    private data class ExistingSource(
        val month: String,
        val outstandingCents: Long,
        val dueEpochDay: Long,
        val dueDay: Int,
        /** 稳定排序：账单=0 优先于分期=1。 */
        val kindRank: Int,
        val id: Long,
        val periodIndex: Int,
        val label: String,
        val canCorrect: Boolean,
        val cannotCorrectReason: String?
    )

    fun productRefs(products: List<CreditProductState>): List<ScanProductRef> =
        products.map { p ->
            ScanProductRef(
                accountId = p.accountId,
                name = p.name,
                productTypeKey = p.profile?.productType?.name ?: "CUSTOM",
                debtCents = p.debtCents,
                repaymentDay = p.profile?.repaymentDay
            )
        }

    /**
     * “上次导入”撤销入口用的导入排期 id：包含仍 ACTIVE 的聚合计划——**包括被补录吸收后的 0 元壳**。
     * 原因（credit-data 最终语义）：验收顺序“补录两件商品 → 重复导入 → 撤销一次”要求此时仍可撤销导入；
     * 对 0 元壳调用 `undoImportedSchedule` 会成功（壳作废、hash 清除、恢复未被明细吸收的期初应还、不改补录明细）。
     * 预览用的 [existingScheduleOf] 则另行排除该壳，避免把 0 元壳当作仍生效的导入月份。
     */
    fun activeImportedPlanIds(products: List<CreditProductState>): List<Long> =
        products.flatMap { p ->
            p.plans.filter { !it.voided && it.plan.status != InstallmentPlanStatus.VOIDED }
                .filter { isAggregateSchedulePlan(it.plan.note) }
                .map { it.plan.id }
        }

    /** 被补录吸收后的 0 元壳计划 id（仅用于撤销入口文案提示；撤销后壳变 VOIDED，不再列出）。 */
    fun absorbedAggregateShellIds(products: List<CreditProductState>): Set<Long> =
        products.flatMap { p ->
            p.plans.filter {
                !it.voided &&
                    it.plan.status != InstallmentPlanStatus.VOIDED &&
                    isAggregateSchedulePlan(it.plan.note) &&
                    (isAbsorbedAggregateShell(it.plan.note) || it.plan.totalDueCents <= 0L)
            }.map { it.plan.id }
        }.toSet()

    /**
     * 构造某产品的已有排期视图（M6.1 明细版）：
     *  - importedPlanId/importedMonths：仍生效的聚合排期（上次导入）按到期年月汇总的原始应还（prior 行，用于 SAME/REPLACE/移除）；
     *    被补录吸收的 0 元壳/已作废计划不计入；
     *  - otherMonths：其他在用分期/账单（未并入账单的期次 + 非期初应还账单）按到期年月汇总的**未还**金额明细
     *    （用于 MATCHED/DIFF、来源说明、到期日一致性与 canCorrect；期初应还会被导入冲减，故不计入）。
     *
     * canCorrect 镜像 credit-data 规则：该月所有来源都可安全原地改金额/到期日——无已还、未并入账单、无活动还款分配、
     * 无活动退款/调整、无手续费链接、非“历史待核”/作废计划/期初账单；含 purchaseTxId 的分期允许校正（保留计划/期次/已还记录）。
     */
    fun existingScheduleOf(product: CreditProductState): ScanExistingSchedule {
        val activePlans = product.plans.filter {
            !it.voided && it.plan.status != InstallmentPlanStatus.VOIDED
        }
        val imported = activePlans.filter {
            isAggregateSchedulePlan(it.plan.note) &&
                !isAbsorbedAggregateShell(it.plan.note) &&
                it.plan.totalDueCents > 0L
        }.maxByOrNull { it.plan.id }
        val importedMonths = sortedMapOf<String, Long>()
        if (imported != null) {
            for (per in imported.periods) {
                val p = per.period
                if (p.status == InstallmentPeriodStatus.VOIDED) continue
                val ym = monthOf(p.dueDate)
                importedMonths[ym] = (importedMonths[ym] ?: 0L) + per.effectiveDueCents.coerceAtLeast(0L)
            }
        }
        val sources = mutableListOf<ExistingSource>()
        // 账单（非期初应还、未作废、仍有未还）
        for (b in product.bills) {
            val bill = b.bill
            if (bill.status == CreditBillStatus.VOIDED) continue
            if (isOpeningDueBill(bill.note)) continue
            if (b.outstandingCents <= 0L) continue
            val reason: String? = when {
                bill.paidCents > 0L -> "该账单已有还款，不能原地校正"
                product.activeAllocations.any {
                    it.status == CreditRecordStatus.ACTIVE &&
                        it.kind == RepaymentAllocationKind.BILL && it.billId == bill.id
                } -> "该账单存在活动还款分配，不能原地校正"
                product.refundAdjustments.any {
                    it.status == CreditRecordStatus.ACTIVE && it.billId == bill.id
                } -> "该账单存在退款/调整记录，不能原地校正"
                else -> null
            }
            sources.add(
                ExistingSource(
                    month = monthOf(bill.dueDate),
                    outstandingCents = b.outstandingCents,
                    dueEpochDay = bill.dueDate,
                    dueDay = dayOf(bill.dueDate),
                    kindRank = 0,
                    id = bill.id,
                    periodIndex = 0,
                    label = "账单",
                    canCorrect = reason == null,
                    cannotCorrectReason = reason
                )
            )
        }
        // 分期期次（非聚合、未作废、未并入账单、仍有未还）
        for (plan in activePlans) {
            if (isAggregateSchedulePlan(plan.plan.note)) continue
            for (per in plan.periods) {
                val p = per.period
                if (p.status == InstallmentPeriodStatus.VOIDED) continue
                if (p.includedInBillId != null) continue
                if (per.outstandingCents <= 0L) continue
                val reason: String? = when {
                    p.paidCents > 0L -> "该期已有还款，不能原地校正"
                    plan.needsReview || per.needsReview -> "该分期标为“历史待核”，不能原地校正"
                    plan.activeFeeLinksCents > 0L -> "该分期含手续费链接，不能原地校正"
                    product.refundAdjustments.any {
                        it.status == CreditRecordStatus.ACTIVE &&
                            (it.planId == plan.plan.id || it.periodId == p.id)
                    } -> "该分期存在退款/调整记录，不能原地校正"
                    product.activeAllocations.any {
                        it.status == CreditRecordStatus.ACTIVE &&
                            it.kind == RepaymentAllocationKind.PERIOD && it.periodId == p.id
                    } -> "该期存在活动还款分配，不能原地校正"
                    else -> null
                }
                sources.add(
                    ExistingSource(
                        month = monthOf(p.dueDate),
                        outstandingCents = per.outstandingCents,
                        dueEpochDay = p.dueDate,
                        dueDay = dayOf(p.dueDate),
                        kindRank = 1,
                        id = plan.plan.id,
                        periodIndex = p.periodIndex,
                        label = per.planTitle.ifBlank { plan.plan.title }.ifBlank { "分期" },
                        canCorrect = reason == null,
                        cannotCorrectReason = reason
                    )
                )
            }
        }
        val otherMonths = sortedMapOf<String, ScanExistingMonth>()
        for ((month, list) in sources.groupBy { it.month }.toSortedMap()) {
            // 稳定顺序：到期日 → 账单先于分期 → id → 期次序号；CORRECT 时最后一笔来源吸收差额。
            val sorted = list.sortedWith(
                compareBy<ExistingSource>({ it.dueEpochDay }, { it.kindRank }, { it.id }, { it.periodIndex })
            )
            val dueDays = sorted.map { it.dueDay }.distinct().sorted()
            val periodSources = sorted.filter { it.kindRank == 1 }
            val billSources = sorted.filter { it.kindRank == 0 }
            val labels = mutableListOf<String>()
            if (periodSources.isNotEmpty()) {
                val names = periodSources.map { it.label }.distinct()
                labels.add(
                    buildString {
                        append("${periodSources.size} 笔分期")
                        if (names.isNotEmpty()) {
                            append(" · ")
                            append(names.take(3).joinToString("+"))
                            if (names.size > 3) append(" 等")
                        }
                    }
                )
            }
            if (billSources.isNotEmpty()) labels.add("${billSources.size} 张账单")
            val firstBlocked = sorted.firstOrNull { !it.canCorrect }
            otherMonths[month] = ScanExistingMonth(
                periodKey = month,
                amountCents = sorted.sumExactOf { it.outstandingCents },
                sourceCount = sorted.size,
                sourceLabel = labels.joinToString(" + "),
                dueDays = dueDays,
                dueDay = dueDays.singleOrNull(),
                dueDayConsistent = dueDays.size == 1,
                canCorrect = firstBlocked == null,
                cannotCorrectReason = firstBlocked?.cannotCorrectReason,
                sourceAmountsCents = sorted.map { it.outstandingCents }
            )
        }
        return ScanExistingSchedule(
            importedPlanId = imported?.plan?.id,
            importedMonths = importedMonths,
            otherMonths = otherMonths
        )
    }
}
