package com.monertia.app.data.scan

import com.monertia.app.data.ScanDiffAction
import com.monertia.core.model.SafeMoneyMath.sumExactOf

/**
 * M6 截图导入：纯数据模型（不依赖 Android / DB / OCR 引擎）。
 *
 * 隐私边界：本包只保留解析后的结构化结果（年月、金额、到期日、计数、脱敏诊断码），
 * 不保存原始 OCR 文本、原图、商户名、订单号或账户号。诊断文案只含金额/月份/计数。
 */

/** 页面版式；仅用于解析与脱敏诊断。 */
enum class ScanPageKind { SUMMARY, FUTURE_BILLS, CONSUMPTION_DETAIL, UNKNOWN }

/** 月份行类型：有待还金额，或明确“无需还款”（0 元）。 */
enum class ScanMonthKind { BILL, ZERO }

/** 原始行的来源：截图识别出的账单行 / 用户手填行。手填同月多行按“相同年月累加”合并。 */
enum class ScanMonthOrigin { BILL_ROW, MANUAL_ROW }

/** 从文本里识别出的产品线索（仅用于匹配已有产品或建议新建名称）。 */
enum class ScanProductHint(
    val displayName: String,
    val nameKeywords: List<String>,
    val productTypeKey: String
) {
    JD_BAITIAO("京东白条", listOf("白条", "京东"), "BAITIAO"),
    HUABEI("花呗", listOf("花呗"), "HUABEI"),
    MEITUAN("美团月付", listOf("美团"), "MEITUAN");

    companion object {
        fun fromProductTypeKey(key: String?): ScanProductHint? =
            entries.firstOrNull { it.productTypeKey == key }
    }
}

/** 解析选项。anchor* 仅在页面完全没有年份线索时作为“未来账单”兜底；有年份上下文时以页面为准。 */
data class ScanParseOptions(
    val anchorYear: Int? = null,
    val anchorMonth: Int? = null,
    val defaultDueDay: Int? = null
)

/** 一条原始月份行（仅内存/测试使用；不落库）。 */
data class ScanMonthEntry(
    val periodKey: String,
    val amountCents: Long,
    val dueDay: Int? = null,
    val kind: ScanMonthKind = ScanMonthKind.BILL,
    val origin: ScanMonthOrigin = ScanMonthOrigin.BILL_ROW,
    val pageIndex: Int = 0,
    val lineIndex: Int = 0
)

/** 退款/已退/负数/取消记录；只用于提示“不重复冲减待还”，不参与月份计算。 */
data class ScanRefundRecord(
    val amountCents: Long,
    val pageIndex: Int = 0,
    val fullRefund: Boolean = false,
    val lineIndex: Int = 0
)

/** 单页解析结果（已丢弃原始文本）。 */
data class ParsedScanPage(
    val pageIndex: Int,
    val kind: ScanPageKind,
    val totalCandidates: List<Long> = emptyList(),
    val currentDueCandidates: List<Long> = emptyList(),
    val entries: List<ScanMonthEntry> = emptyList(),
    val refunds: List<ScanRefundRecord> = emptyList(),
    val productHint: ScanProductHint? = null,
    val recognizedLines: Int = 0,
    val ignoredLines: Int = 0,
    /** 仅脱敏诊断（计数/月份/金额），不含原始文本。 */
    val notes: List<String> = emptyList()
)

/** 脱敏后的单页摘要，供 UI/诊断展示。 */
data class ScanPageSummary(
    val pageIndex: Int,
    val kind: ScanPageKind,
    val monthRows: Int,
    val zeroRows: Int,
    val refundRows: Int,
    val totalCents: Long?,
    val recognizedLines: Int,
    val ignoredLines: Int
)

/** 同一个年月出现过的候选金额（来自不同页面/不同行）。 */
data class MonthCandidate(
    val amountCents: Long,
    val pages: List<Int>,
    val rawRows: Int
)

/** 合并后的月份。 */
data class MergedMonth(
    val periodKey: String,
    /** 已确定的金额；未解决冲突时为 0，UI 必须看 [conflict] / [candidates]。 */
    val amountCents: Long,
    val kind: ScanMonthKind,
    val dueDay: Int? = null,
    val candidates: List<MonthCandidate> = emptyList(),
    val conflict: Boolean = false,
    val resolvedByUser: Boolean = false,
    val pages: List<Int> = emptyList(),
    val rawEntryCount: Int = 0,
    /** 该月份内被识别为重复而丢弃的原始行数（长图底部重复 / 多图重叠 / 同页重复）。 */
    val duplicateRowsDropped: Int = 0
) {
    val isZero: Boolean get() = kind == ScanMonthKind.ZERO && !conflict
    val isBill: Boolean get() = kind == ScanMonthKind.BILL && !conflict
}

/**
 * 多页/多图合并结果。是 OCR 与手填共用的“草稿”，后续验算、预览、确认都基于它。
 * 不可变；冲突人工选择后通过 [resolveMonthConflicts] 生成新对象。
 */
data class ScanMergeResult(
    val months: List<MergedMonth> = emptyList(),
    val totalCandidates: List<Long> = emptyList(),
    val currentDueCandidates: List<Long> = emptyList(),
    val refunds: List<ScanRefundRecord> = emptyList(),
    val productHint: ScanProductHint? = null,
    val pageSummaries: List<ScanPageSummary> = emptyList(),
    val pageKinds: List<ScanPageKind> = emptyList(),
    val rawEntryCount: Int = 0,
    val duplicateRowsDropped: Int = 0,
    val ignoredLines: Int = 0,
    /** 仅脱敏诊断（计数/月份/金额），不含原始文本。 */
    val notes: List<String> = emptyList()
) {
    val conflicts: List<MergedMonth> get() = months.filter { it.conflict }
    val billMonths: List<MergedMonth> get() = months.filter { it.isBill }
    val zeroMonths: List<MergedMonth> get() = months.filter { it.isZero }
    /** 全部待还：只有一个候选值时确定；多个候选值视为冲突（需人工选择）。 */
    val parsedTotalCents: Long? get() = totalCandidates.singleOrNull()
    val totalConflict: Boolean get() = totalCandidates.size > 1
    val refundPendingCents: Long get() = refunds.sumExactOf { it.amountCents }
    val refundUnknownAmountCount: Int get() = refunds.count { it.amountCents <= 0L }
    val fullRefundCount: Int get() = refunds.count { it.fullRefund }
    val hasConsumptionDetailPage: Boolean get() = pageKinds.any { it == ScanPageKind.CONSUMPTION_DETAIL }
    val monthSumCents: Long get() = billMonths.sumExactOf { it.amountCents }
    val nonzeroMonthCount: Int get() = billMonths.count { it.amountCents > 0L }

    companion object {
        val EMPTY = ScanMergeResult()
    }
}

/** 可直接写入手填表单/测试的简单行；确认导入时再映射为 data 包的 ScheduleImportRow。 */
data class ScanRow(
    val periodKey: String,
    val amountCents: Long
)

/** 总额验算级别。 */
enum class ScanCheckLevel { OK, WARN, BLOCK }

enum class ScanCheckCode {
    MONTHS_MERGED,
    CONFLICT_MONTHS,
    TOTAL_CONFLICT,
    TOTAL_MATCH,
    TOTAL_UNSPLIT,
    INCOMPLETE_SCHEDULE,
    MONTHS_OVER_TOTAL,
    NO_TOTAL_USE_EXISTING,
    NO_TOTAL_USE_MONTHS,
    NO_ROWS,
    EXISTING_MATCH,
    EXISTING_HIGHER,
    EXISTING_LOWER,
    NEW_PRODUCT,
    REFUND_NOT_NETTED,
    CONSUMPTION_NOT_ADDED,
    ZERO_MONTHS,
    MISSING_YEAR_IGNORED
}

data class ScanCheck(
    val code: ScanCheckCode,
    val level: ScanCheckLevel,
    val message: String
)

/**
 * 总额验算结果：解析总额 vs 月份合计 vs 现有欠款；缺失月份保留未拆余额。
 * 金额全部为分。确认导入时把 [rows] 与 [baseTotalCents] 交给数据层。
 */
data class ScanVerification(
    /** 用户选择/唯一识别到的“全部待还”；无汇总时 null。 */
    val chosenTotalCents: Long? = null,
    val totalCandidates: List<Long> = emptyList(),
    val totalConflict: Boolean = false,
    /** 已解决冲突后的月份合计。 */
    val monthSumCents: Long = 0L,
    val nonzeroMonthCount: Int = 0,
    val zeroMonthCount: Int = 0,
    val conflictCount: Int = 0,
    /** 当前匹配到的已有产品欠款；未匹配/未选择产品时 null。 */
    val existingDebtCents: Long? = null,
    /** 现有欠款 - 截图全部待还；>0 表示账户欠款高于截图总额；任一缺失时 null。 */
    val existingVsParsedDiffCents: Long? = null,
    /** 现有欠款 - 月份合计；>0 表示按月份仍有未覆盖余额（可能未拆/缺页/旧计划多列）。 */
    val existingVsMonthsGapCents: Long? = null,
    /** 验算基准总额 - 月份合计（>=0），即缺失月份保留的未拆余额。 */
    val unsplitCents: Long = 0L,
    /** 确认时传给数据层的“全部待还”。 */
    val baseTotalCents: Long? = null,
    /** 未匹配产品时新建产品将新增的欠款（= baseTotal）；匹配已有产品时恒为 0。 */
    val newDebtCents: Long = 0L,
    val monthSumOverTotal: Boolean = false,
    val incompleteReason: String? = null,
    val canConfirm: Boolean = false,
    val level: ScanCheckLevel = ScanCheckLevel.BLOCK,
    val checks: List<ScanCheck> = emptyList(),
    val rows: List<ScanRow> = emptyList()
)

/**
 * 预览状态（M6.1）：与已有产品/已有义务/上次导入排期对比。
 * - MATCHED/DIFF 针对“已有非导入义务”（分期期次/账单）；SAME/REPLACE 仅针对上次导入的聚合排期；
 * - 全部 MATCHED 或仅 KEEP 时零写入；仅 NEW 或 CORRECT 才写；无法校正却选 CORRECT 或总义务超欠款 → blocked。
 */
enum class ScanPreviewStatus {
    /** 该月没有任何已有义务与上次导入排期：将新增聚合行。 */
    NEW,
    /** 已有非导入义务的到期日与金额与本次导入完全一致：零新增，不写入。 */
    MATCHED,
    /** 已有非导入义务，但金额或到期日不同：默认保留（KEEP）；可原地校正（CORRECT，需 canCorrect）。 */
    DIFF,
    /** 上次导入的聚合排期同月金额一致：已存在（不写入）。 */
    SAME,
    /** 上次导入的聚合排期同月金额不同：确认后替换旧聚合排期。 */
    REPLACE
}

/** 某月已有非导入义务明细（分期期次/账单；不含上次导入的聚合排期与期初应还）。 */
data class ScanExistingMonth(
    val periodKey: String,
    /** 该月已有义务未还合计（分）。 */
    val amountCents: Long,
    /** 来源笔数。 */
    val sourceCount: Int,
    /** 脱敏来源说明，如“2 笔分期 · 相机+示例外套”“1 张账单”。 */
    val sourceLabel: String,
    /** 所有来源到期日（去重升序；可能与目标到期日不同）。 */
    val dueDays: List<Int> = emptyList(),
    /** 所有来源到期日一致时的该日；不一致为 null。 */
    val dueDay: Int? = null,
    val dueDayConsistent: Boolean = false,
    /** 所有来源都可安全原地改金额/到期日（不含目标金额分摊校验；最后一笔来源分摊不足由预览按 target 计算）。 */
    val canCorrect: Boolean = false,
    val cannotCorrectReason: String? = null,
    /** 按稳定顺序（dueDate, bill=0/period=1, id, periodIndex）的来源金额；CORRECT 时最后一笔来源吸收差额。 */
    val sourceAmountsCents: List<Long> = emptyList()
)

data class ScanPreviewMonth(
    val periodKey: String,
    val amountCents: Long,
    val status: ScanPreviewStatus,
    /** 已有金额（其他义务合计或上次导入排期）；无则 null。 */
    val existingAmountCents: Long? = null,
    /** 已有其他义务的统一到期日（仅所有来源一致时有值）。 */
    val existingDueDay: Int? = null,
    val existingDueDayConsistent: Boolean = true,
    /** 本次导入的目标到期日（由 UI 传入 inferredDueDay；未知为 null）。 */
    val targetDueDay: Int? = null,
    val sourceLabel: String? = null,
    val sourceCount: Int = 0,
    /** DIFF 行是否可原地校正（已含“最后来源分摊后金额必须 > 0”的校验）；非 DIFF 忽略。 */
    val canCorrect: Boolean = false,
    val cannotCorrectReason: String? = null,
    /** DIFF 行当前动作：KEEP/CORRECT；非 DIFF 为 null。 */
    val action: ScanDiffAction? = null,
    /** 上次导入有、本次没有而被移除的旧月（用于逐月展示）。 */
    val removed: Boolean = false
)

/** 产品匹配结果（不取第一个；多个相似账户时要求人工选择）。 */
data class ScanProductRef(
    val accountId: Long,
    val name: String,
    val productTypeKey: String = "CUSTOM",
    val debtCents: Long = 0L,
    val repaymentDay: Int? = null
)

data class ScanProductMatch(
    val hint: ScanProductHint?,
    val candidates: List<ScanProductRef>,
    val selected: ScanProductRef?,
    val ambiguous: Boolean,
    val exact: Boolean
) {
    val hasCandidate: Boolean get() = candidates.isNotEmpty()
}

/** 已有产品上的导入排期信息，用于预览“已一致/需核对差异/新增/替换”。 */
data class ScanExistingSchedule(
    /** 上一次由本页导入的排期计划 id（若有；被补录吸收的 0 元壳不计）。 */
    val importedPlanId: Long? = null,
    /** 上一次导入排期覆盖的月份 -> 金额（prior 行）。 */
    val importedMonths: Map<String, Long> = emptyMap(),
    /** 该产品上其他在用分期/账单的月份 -> 明细（不含上一次导入排期与期初应还）。 */
    val otherMonths: Map<String, ScanExistingMonth> = emptyMap()
) {
    val hasImported: Boolean get() = importedPlanId != null
    val hasOtherObligations: Boolean get() = otherMonths.values.any { it.amountCents > 0L }
    fun otherAmountCents(periodKey: String): Long = otherMonths[periodKey]?.amountCents ?: 0L
}

/** 确认导入后的结果摘要（来自数据层返回值）。 */
data class ScanApplyOutcome(
    val planId: Long?,
    val createdProductId: Long? = null,
    val productId: Long? = null,
    val importedMonths: Int = 0,
    val scheduleCents: Long = 0L,
    val unsplitCents: Long = 0L,
    val duplicate: Boolean = false,
    /** 数据层判定会与已有分期/账单叠加造成负差额：未写库，展示 conflictReason。 */
    val conflict: Boolean = false,
    val blocked: Boolean = false,
    val conflictReason: String? = null,
    val replacedPriorPlanId: Long? = null,
    val absorbedOpeningCents: Long = 0L,
    val newDebtCents: Long = 0L,
    val matchedMonths: Int = 0,
    val keptMonths: Int = 0,
    val correctedMonths: Int = 0,
    val newMonths: Int = 0,
    val diffMonths: Int = 0,
    val noWrite: Boolean = false,
    val undoable: Boolean = false,
    val undoToken: String? = null,
    val message: String = ""
)

/** 扫描/手填草稿的来源，用于文案（是否展示“已合并重复月份/退款”等）。 */
enum class ScanDraftSource { OCR, MANUAL }
