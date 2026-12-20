package com.monertia.app.data.scan

import com.monertia.app.data.ScanDiffAction
import com.monertia.core.model.SafeMoneyMath.sumExactOf

/**
 * 导入前预览（M6.1 纯函数）：把合并/验算后的月份与已有产品的“其他分期/账单”“上次导入排期”对比。
 *
 * 状态口径（与 credit-data 数据层一致）：
 *  - 某月有**非导入**义务（分期期次/账单）：
 *      · 合计金额 == 导入金额且所有来源到期日一致并等于目标到期日 → [ScanPreviewStatus.MATCHED]（零新增，不写入）；
 *      · 否则 → [ScanPreviewStatus.DIFF]：默认 [ScanDiffAction.KEEP]（保留现有、不写）；可逐月选 [ScanDiffAction.CORRECT]
 *        原地改现有义务（需 `canCorrect`；最后一笔来源金额 = target - 其他来源合计，必须 > 0）；
 *  - 无其他义务、但有上次导入的聚合排期：金额相等 → [ScanPreviewStatus.SAME]；不同 → [ScanPreviewStatus.REPLACE]（替换旧聚合）；
 *  - 都无 → [ScanPreviewStatus.NEW]（写入聚合行）。
 *
 * 写入规则：仅 NEW 月写入聚合行（`importRows` = 无其他义务的输入月；上次导入存在时整体替换旧聚合）；CORRECT 原地改；
 * MATCHED/KEEP 不写。全部 MATCHED 或仅 KEEP 时 `noWrite=true`，确认前应禁用按钮并说明“无需写入”。
 * 数据层 `previewCreditScheduleImport`/`importCreditSchedule` 为最终裁决：其 `blocked/conflict/allowed/blockers/noWrite`
 * 与本地预览不一致时，以数据层为准（本预览的“总义务超欠款”为保守提示 `predictedConflict`）。
 */
data class ScanPreview(
    val rows: List<ScanPreviewMonth> = emptyList(),
    val newCount: Int = 0,
    val matchedCount: Int = 0,
    val diffCount: Int = 0,
    val sameCount: Int = 0,
    val replaceCount: Int = 0,
    val keepCount: Int = 0,
    val correctCount: Int = 0,
    /** 上次导入有、本次没有的月份（确认后将从导入排期中移除）。 */
    val removedPriorMonths: List<String> = emptyList(),
    /** 上次导入的聚合计划 id（预览提示；实际替换由数据层完成并返回 replacedPlanId）。 */
    val priorImportedPlanId: Long? = null,
    /** 已有导入排期 + 本次月份金额完全一致：确认后不会重复计入。 */
    val duplicatePredicted: Boolean = false,
    /** 其他在用分期/账单的月份（不含上次导入排期与期初应还）。 */
    val otherObligationMonths: List<String> = emptyList(),
    /** 本地保守提示：已有其他义务（校正后）+ 本次聚合会超过现有欠款；确认时由数据层裁决。 */
    val predictedConflict: Boolean = false,
    val predictedConflictMessage: String = "",
    /** 硬阻断：选了 CORRECT 但该月不可原地校正（数据层同样会 blocked/拒绝，不写库）。 */
    val blocked: Boolean = false,
    val blockedReasons: List<String> = emptyList(),
    /** DIFF 月的动作（KEEP/CORRECT）；非 DIFF 月不在其中。 */
    val diffActions: Map<String, ScanDiffAction> = emptyMap(),
    /** 本次有写入时会进入聚合排期的月份（无其他义务的输入月；NEW 月为其中无 prior 的部分）。 */
    val importRows: List<ScanRow> = emptyList(),
    val existingDebtCents: Long? = null,
    val newDebtCents: Long = 0L,
    /** 导入只解释已有欠款：不新增消费、不改现金。 */
    val newTodaySpendCents: Long = 0L,
    val cashChangeCents: Long = 0L
) {
    val hasChanges: Boolean
        get() = newCount > 0 || correctCount > 0 || replaceCount > 0 || removedPriorMonths.isNotEmpty()
    val allSame: Boolean
        get() = rows.isNotEmpty() && newCount == 0 && replaceCount == 0 && removedPriorMonths.isEmpty()
    /** 全部已一致/仅保留、无需写入（确认前应禁用按钮）。 */
    val noWrite: Boolean get() = rows.isNotEmpty() && !blocked && !hasChanges
    val allMatched: Boolean get() = rows.isNotEmpty() && matchedCount == rows.size
    val diffMonths: List<String> get() = rows.filter { it.status == ScanPreviewStatus.DIFF }.map { it.periodKey }
}

object ScanPreviewBuilder {

    fun build(
        merged: ScanMergeResult,
        verification: ScanVerification,
        existing: ScanExistingSchedule?,
        existingDebtCents: Long?,
        targetDueDay: Int? = null,
        diffActions: Map<String, ScanDiffAction> = emptyMap()
    ): ScanPreview {
        val inputRows = verification.rows
        val importedMonths = existing?.importedMonths.orEmpty()
        val otherMonths = existing?.otherMonths.orEmpty()

        var newCount = 0
        var matchedCount = 0
        var diffCount = 0
        var sameCount = 0
        var replaceCount = 0
        var keepCount = 0
        var correctCount = 0
        val previewRows = mutableListOf<ScanPreviewMonth>()
        val blockedReasons = mutableListOf<String>()
        val appliedActions = linkedMapOf<String, ScanDiffAction>()
        var correctionDelta = 0L

        fun targetDueOf(row: ScanRow): Int? =
            targetDueDay ?: merged.months.firstOrNull { it.periodKey == row.periodKey }?.dueDay

        for (row in inputRows) {
            val other = otherMonths[row.periodKey]?.takeIf { it.amountCents > 0L }
            val targetDue = targetDueOf(row)
            val prior = importedMonths[row.periodKey]
            when {
                other != null -> {
                    val matchedDue = targetDue == null ||
                        (other.dueDayConsistent && other.dueDay == targetDue)
                    if (other.amountCents == row.amountCents && matchedDue) {
                        matchedCount++
                        previewRows.add(
                            ScanPreviewMonth(
                                periodKey = row.periodKey,
                                amountCents = row.amountCents,
                                status = ScanPreviewStatus.MATCHED,
                                existingAmountCents = other.amountCents,
                                existingDueDay = other.dueDay,
                                existingDueDayConsistent = other.dueDayConsistent,
                                targetDueDay = targetDue,
                                sourceLabel = other.sourceLabel,
                                sourceCount = other.sourceCount,
                                canCorrect = other.canCorrect,
                                cannotCorrectReason = other.cannotCorrectReason
                            )
                        )
                    } else {
                        diffCount++
                        val action = diffActions[row.periodKey] ?: ScanDiffAction.KEEP
                        val structuralOk = other.canCorrect
                        val othersSum = if (other.sourceAmountsCents.isNotEmpty()) {
                            other.sourceAmountsCents.dropLast(1).sum()
                        } else 0L
                        val lastSourceOk = other.sourceAmountsCents.isEmpty() ||
                            row.amountCents - othersSum > 0L
                        val canCorrect = structuralOk && lastSourceOk
                        val reason: String? = when {
                            !structuralOk -> other.cannotCorrectReason
                                ?: "现有分期/账单含已还款、已并入账单或调整记录，不能原地校正"
                            !lastSourceOk -> "可分配到的最后来源金额不足（其余明细合计 ${scanYuan(othersSum)} 已不低于导入金额 ${scanYuan(row.amountCents)}）"
                            else -> null
                        }
                        if (action == ScanDiffAction.CORRECT) {
                            correctCount++
                            appliedActions[row.periodKey] = ScanDiffAction.CORRECT
                            if (canCorrect) {
                                correctionDelta += row.amountCents - other.amountCents
                            } else {
                                blockedReasons.add(
                                    "「${monthLabel(row.periodKey)}」无法原地校正：${reason ?: "现有明细不可安全修改"}；" +
                                        "请选择“保留现有”，或先到分期/账单页处理"
                                )
                            }
                        } else {
                            keepCount++
                            appliedActions[row.periodKey] = ScanDiffAction.KEEP
                        }
                        previewRows.add(
                            ScanPreviewMonth(
                                periodKey = row.periodKey,
                                amountCents = row.amountCents,
                                status = ScanPreviewStatus.DIFF,
                                existingAmountCents = other.amountCents,
                                existingDueDay = other.dueDay,
                                existingDueDayConsistent = other.dueDayConsistent,
                                targetDueDay = targetDue,
                                sourceLabel = other.sourceLabel,
                                sourceCount = other.sourceCount,
                                canCorrect = canCorrect,
                                cannotCorrectReason = reason,
                                action = action
                            )
                        )
                    }
                }
                prior != null -> {
                    if (prior == row.amountCents) {
                        sameCount++
                        previewRows.add(
                            ScanPreviewMonth(
                                periodKey = row.periodKey,
                                amountCents = row.amountCents,
                                status = ScanPreviewStatus.SAME,
                                existingAmountCents = prior,
                                targetDueDay = targetDue
                            )
                        )
                    } else {
                        replaceCount++
                        previewRows.add(
                            ScanPreviewMonth(
                                periodKey = row.periodKey,
                                amountCents = row.amountCents,
                                status = ScanPreviewStatus.REPLACE,
                                existingAmountCents = prior,
                                targetDueDay = targetDue
                            )
                        )
                    }
                }
                else -> {
                    newCount++
                    previewRows.add(
                        ScanPreviewMonth(
                            periodKey = row.periodKey,
                            amountCents = row.amountCents,
                            status = ScanPreviewStatus.NEW,
                            targetDueDay = targetDue
                        )
                    )
                }
            }
        }

        // 本次进入聚合排期的月份：无其他义务的输入月（NEW + prior 的 SAME/REPLACE）；有现有义务的月不新增聚合行。
        val importRows = inputRows.filter { otherMonths[it.periodKey]?.amountCents ?: 0L <= 0L }
        val removedPrior = if (existing?.hasImported == true) {
            importedMonths.keys.filter { key -> inputRows.none { it.periodKey == key } }.sorted()
        } else emptyList()
        val otherKeys = otherMonths.filterValues { it.amountCents > 0L }.keys.sorted()
        val otherTotal = otherMonths.values.sumExactOf { it.amountCents.coerceAtLeast(0L) }

        // 本地保守提示：已有其他义务（按 CORRECT 调整后）+ 本次聚合 > 现有欠款 → 数据层 likely 拒绝（不写库）。
        val otherAfter = otherTotal + correctionDelta
        val aggregateAfter = importRows.sumExactOf { it.amountCents }
        val willWrite = importRows.isNotEmpty() || correctionDelta != 0L
        var predictedConflict = false
        val messages = mutableListOf<String>()
        if (existingDebtCents != null && willWrite && otherAfter + aggregateAfter > existingDebtCents) {
            predictedConflict = true
            messages.add(
                "已有其他分期/账单（校正后合计 ${scanYuan(otherAfter)}）加上本次将导入的 ${scanYuan(aggregateAfter)} " +
                    "会超过现有欠款 ${scanYuan(existingDebtCents)}；确认时数据层会拒绝写入，请先核对/撤销现有明细，或选择“保留现有”"
            )
        }

        val duplicatePredicted = existing?.hasImported == true && inputRows.isNotEmpty() &&
            removedPrior.isEmpty() &&
            otherMonths.values.none { it.amountCents > 0L } &&
            inputRows.all { importedMonths[it.periodKey] == it.amountCents }

        return ScanPreview(
            rows = previewRows,
            newCount = newCount,
            matchedCount = matchedCount,
            diffCount = diffCount,
            sameCount = sameCount,
            replaceCount = replaceCount,
            keepCount = keepCount,
            correctCount = correctCount,
            removedPriorMonths = removedPrior,
            priorImportedPlanId = existing?.importedPlanId,
            duplicatePredicted = duplicatePredicted,
            otherObligationMonths = otherKeys,
            predictedConflict = predictedConflict,
            predictedConflictMessage = messages.joinToString("；"),
            blocked = blockedReasons.isNotEmpty(),
            blockedReasons = blockedReasons,
            diffActions = appliedActions,
            importRows = importRows,
            existingDebtCents = existingDebtCents,
            newDebtCents = verification.newDebtCents,
            newTodaySpendCents = 0L,
            cashChangeCents = 0L
        )
    }
}

/** 产品匹配：不取第一个；多个相似账户必须人工选择。 */
object ScanProductMatcher {

    fun match(
        products: List<ScanProductRef>,
        hint: ScanProductHint?,
        preferredId: Long? = null
    ): ScanProductMatch {
        val candidates = when (hint) {
            null -> emptyList()
            else -> {
                // A stored profile type can be stale after a user renames or edits an
                // account. An explicit product name is stronger evidence than that
                // mutable type field, so prefer name matches whenever they exist.
                val nameMatches = products.filter { p ->
                    hint.nameKeywords.any { kw -> p.name.contains(kw, ignoreCase = true) }
                }
                if (nameMatches.isNotEmpty()) {
                    nameMatches
                } else {
                    // Never silently map a product whose name clearly identifies a
                    // different platform merely because its old type field matches.
                    products.filter { p ->
                        p.productTypeKey.equals(hint.productTypeKey, ignoreCase = true) &&
                            !hasContradictoryPlatformName(p.name, hint)
                    }
                }
            }
        }
        val preferred = preferredId?.let { id -> products.firstOrNull { it.accountId == id } }
        val selected = when {
            preferred != null -> preferred
            hint != null && candidates.size == 1 -> candidates.single()
            else -> null
        }
        val ambiguous = preferred == null && candidates.size > 1
        return ScanProductMatch(
            hint = hint,
            candidates = candidates,
            selected = selected,
            ambiguous = ambiguous,
            exact = selected != null
        )
    }

    private fun hasContradictoryPlatformName(name: String, hint: ScanProductHint): Boolean {
        val markers = when (hint) {
            ScanProductHint.JD_BAITIAO -> listOf("花呗", "美团")
            ScanProductHint.HUABEI -> listOf("白条", "京东", "美团")
            ScanProductHint.MEITUAN -> listOf("花呗", "白条", "京东")
        }
        return markers.any { it in name }
    }
}

/** 推断导入用的到期日：优先月份行里出现最多的日（如 22 日），其次已有账户还款日，最后用数据层默认 22。 */
fun inferredDueDay(merged: ScanMergeResult, repaymentDay: Int?): Int {
    val fromRows = merged.months.mapNotNull { it.dueDay }
        .groupingBy { it }.eachCount()
        .maxWithOrNull(compareBy<Map.Entry<Int, Int>> { it.value }.thenByDescending { it.key })?.key
    return fromRows ?: repaymentDay?.takeIf { it in 1..31 } ?: 22
}
