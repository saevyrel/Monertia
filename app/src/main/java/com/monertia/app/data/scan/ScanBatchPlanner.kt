package com.monertia.app.data.scan

/** The semantic role of one screenshot in a mixed selection. */
enum class ScanBatchRole {
    MONTHLY_CREDIT_BILL,
    CREDIT_SUMMARY,
    BILL_INSTALLMENT,
    ITEM_INSTALLMENT,
    CONSUMPTION_DETAIL,
    ORDINARY_TRANSACTION,
    REPAYMENT,
    REFUND,
    UNKNOWN
}

data class ScanBatchPage(
    val pageIndex: Int,
    val route: ScreenshotRoute,
    val schedule: ScanMergeResult? = null
)

data class ScanBatchGroup(
    val id: String,
    val role: ScanBatchRole,
    val platform: String,
    val pages: List<Int>,
    val route: ScreenshotRoute,
    val schedule: ScanMergeResult? = null,
    val installment: PartDraft? = null,
    val relation: String? = null,
    val relationConfidence: Float = 0f,
    val relationTargetId: String? = null
) {
    val pageCount: Int get() = pages.size
    val label: String
        get() = when (role) {
            ScanBatchRole.MONTHLY_CREDIT_BILL -> "月度信用账单"
            ScanBatchRole.CREDIT_SUMMARY -> "信用账户摘要"
            ScanBatchRole.BILL_INSTALLMENT -> "账单分期"
            ScanBatchRole.ITEM_INSTALLMENT -> "商品分期"
            ScanBatchRole.CONSUMPTION_DETAIL -> "消费明细"
            ScanBatchRole.ORDINARY_TRANSACTION -> "普通收支凭证"
            ScanBatchRole.REPAYMENT -> "还款记录"
            ScanBatchRole.REFUND -> "退款记录"
            ScanBatchRole.UNKNOWN -> "待确认类型"
        }

    /** Whether this group has enough structured data to enter an existing review flow. */
    val isReviewable: Boolean
        get() = when (role) {
            ScanBatchRole.MONTHLY_CREDIT_BILL -> schedule != null &&
                (schedule.months.isNotEmpty() || schedule.totalCandidates.isNotEmpty())
            ScanBatchRole.BILL_INSTALLMENT, ScanBatchRole.ITEM_INSTALLMENT -> installment != null
            ScanBatchRole.CONSUMPTION_DETAIL -> route.detail != null
            ScanBatchRole.ORDINARY_TRANSACTION -> route.receipt != null
            else -> false
        }

    val unavailableReason: String?
        get() = when {
            isReviewable -> null
            role == ScanBatchRole.CREDIT_SUMMARY -> "这是额度/摘要页面，只用于核对，不会当作月表导入"
            role == ScanBatchRole.REPAYMENT -> "这是还款记录，请到信用管理登记，避免重复计入支出"
            role == ScanBatchRole.REFUND -> "这是退款记录，请在账本找到原消费登记退款"
            role == ScanBatchRole.UNKNOWN -> route.warning ?: "页面类型不明确，暂不写入账本"
            else -> route.warning ?: "结构化金额或期次不完整，暂不写入账本"
        }

    /** Only structured totals are exposed to the UI. Raw OCR text is never retained here. */
    val amountCents: Long?
        get() = when (role) {
            ScanBatchRole.MONTHLY_CREDIT_BILL -> schedule?.takeUnless {
                it.totalConflict || it.conflicts.isNotEmpty()
            }?.let { it.parsedTotalCents ?: it.monthSumCents }
            ScanBatchRole.BILL_INSTALLMENT, ScanBatchRole.ITEM_INSTALLMENT -> installment?.remaining
            ScanBatchRole.CONSUMPTION_DETAIL -> route.detail?.total
            ScanBatchRole.ORDINARY_TRANSACTION -> route.receipt?.cents
            else -> null
        }

    val itemCount: Int
        get() = when (role) {
            ScanBatchRole.MONTHLY_CREDIT_BILL -> schedule?.months?.size ?: 0
            ScanBatchRole.BILL_INSTALLMENT, ScanBatchRole.ITEM_INSTALLMENT -> installment?.open?.size ?: 0
            ScanBatchRole.CONSUMPTION_DETAIL -> route.detail?.rows?.size ?: 0
            else -> 0
        }
}

data class ScanBatchPlan(
    val groups: List<ScanBatchGroup>,
    val warnings: List<String> = emptyList(),
    val imageCount: Int = groups.sumOf { it.pages.size },
    val pagesWithText: Int = imageCount,
    val emptyImageCount: Int = 0,
    val failedImageCount: Int = 0
) {
    val isMixed: Boolean get() = groups.size > 1
    val pageCount: Int get() = groups.sumOf { it.pages.size }
}

/**
 * Plans a mixed screenshot selection without writing any account data.
 * Each group can later enter the existing review/import flow. The planner is
 * deliberately conservative. It reports likely parent/child relations and
 * never silently merges a product installment into a bill installment.
 */
internal object ScanBatchPlanner {
    fun role(route: ScreenshotRoute): ScanBatchRole = when (route.kind) {
        ScreenshotKind.SCHEDULE -> ScanBatchRole.MONTHLY_CREDIT_BILL
        ScreenshotKind.SUMMARY, ScreenshotKind.CREDIT -> ScanBatchRole.CREDIT_SUMMARY
        ScreenshotKind.BILL_PLAN -> ScanBatchRole.BILL_INSTALLMENT
        ScreenshotKind.ITEM -> ScanBatchRole.ITEM_INSTALLMENT
        ScreenshotKind.DETAIL -> ScanBatchRole.CONSUMPTION_DETAIL
        ScreenshotKind.CASH -> ScanBatchRole.ORDINARY_TRANSACTION
        ScreenshotKind.REPAYMENT -> ScanBatchRole.REPAYMENT
        ScreenshotKind.REFUND -> ScanBatchRole.REFUND
        ScreenshotKind.UNKNOWN -> ScanBatchRole.UNKNOWN
    }

    fun plan(
        pages: List<ScanBatchPage>,
        imageCount: Int = pages.size,
        pagesWithText: Int = pages.size,
        emptyImageCount: Int = 0,
        failedImageCount: Int = 0
    ): ScanBatchPlan {
        if (pages.isEmpty()) return ScanBatchPlan(
            emptyList(), listOf("没有读到可识别的页面"), imageCount,
            pagesWithText, emptyImageCount, failedImageCount
        )
        val buckets = linkedMapOf<String, MutableList<ScanBatchPage>>()
        pages.forEach { page ->
            val role = role(page.route)
            val platform = platformKey(page.route)
            val identity = when {
                role == ScanBatchRole.MONTHLY_CREDIT_BILL -> "${role.name}:$platform"
                role == ScanBatchRole.BILL_INSTALLMENT || role == ScanBatchRole.ITEM_INSTALLMENT ->
                    if (page.route.installment != null) "${role.name}:$platform:${page.route.installment.identity}"
                    else "page:${page.pageIndex}"
                else -> "page:${page.pageIndex}"
            }
            buckets.getOrPut(identity) { mutableListOf() }.add(page)
        }
        val groups = buckets.values.mapIndexed { index, bucket ->
            val first = bucket.first()
            val groupRole = role(first.route)
            val schedule = bucket.mapNotNull { page ->
                // The page route is classified from the full OCR text and is
                // stronger evidence than the schedule parser's legacy default.
                // The parser historically falls back to JD Baitiao for any
                // month rows, which can mislabel a Huabei or Meituan page when
                // the platform name is absent from the month table itself.
                page.schedule
                    ?.copy(productHint = page.route.hint ?: page.schedule.productHint)
                    ?.toSyntheticPage(page.pageIndex)
            }.takeIf { it.isNotEmpty() }?.let { synthetic ->
                ScheduleMerger.mergePages(synthetic, ScanParseOptions())
            }
            // A generic month-table page can have no visible product name. The
            // schedule parser still provides a conservative structured hint
            // (currently the legacy Baitiao fallback). Keep that evidence on
            // the group so the batch list and the selected review use the same
            // product instead of showing "unknown" and then switching later.
            val effectiveHint = first.route.hint ?: schedule?.productHint
            val effectivePlatform = first.route.platform.ifBlank {
                effectiveHint?.displayName.orEmpty()
            }.ifBlank { "未知平台" }
            val effectiveRoute = first.route.copy(
                platform = effectivePlatform,
                hint = effectiveHint
            )
            ScanBatchGroup(
                id = "group-${index + 1}",
                role = groupRole,
                platform = effectivePlatform,
                pages = bucket.map { it.pageIndex },
                route = effectiveRoute,
                schedule = schedule,
                installment = first.route.installment
            )
        }.toMutableList()

        val monthly = groups.filter { it.role == ScanBatchRole.MONTHLY_CREDIT_BILL }
        groups.indices.forEach { i ->
            val group = groups[i]
            if (group.role != ScanBatchRole.ITEM_INSTALLMENT && group.role != ScanBatchRole.BILL_INSTALLMENT) return@forEach
            val part = group.installment ?: return@forEach
            val parent = monthly
                .filter { samePlatform(it.platform, group.platform) }
                .mapNotNull { candidate ->
                    val schedule = candidate.schedule ?: return@mapNotNull null
                    val score = relationScore(part, schedule)
                    if (score <= 0f) null else candidate to score
                }
                .maxByOrNull { it.second }
            if (parent != null) {
                val (candidate, score) = parent
                val relation = if (group.role == ScanBatchRole.ITEM_INSTALLMENT)
                    "可能已包含在 ${candidate.label} 中，需确认是否重复"
                else "与 ${candidate.label} 同平台，可能是账单层分期"
                groups[i] = group.copy(
                    relation = relation,
                    relationConfidence = score,
                    relationTargetId = candidate.id
                )
            }
        }

        val warnings = buildList {
            if (groups.any { it.role == ScanBatchRole.UNKNOWN }) add("有页面无法可靠分类，未自动归入任何账单")
            if (groups.any { it.role == ScanBatchRole.CREDIT_SUMMARY }) add("账户摘要只用于核对，不会当作月表导入")
            if (groups.any { it.relation != null }) add("分期与月度账单存在可能包含关系，确认前不会自动相加")
            if (groups.count { it.role == ScanBatchRole.MONTHLY_CREDIT_BILL } > 1) add("发现多个月度账单组，请确认是否属于不同平台或重复截图")
        }
        return ScanBatchPlan(
            groups = groups,
            warnings = warnings,
            imageCount = imageCount,
            pagesWithText = pagesWithText,
            emptyImageCount = emptyImageCount,
            failedImageCount = failedImageCount
        )
    }

    private fun platformKey(route: ScreenshotRoute): String =
        route.hint?.productTypeKey ?: route.platform.trim().ifBlank { "UNKNOWN" }

    private fun samePlatform(a: String, b: String): Boolean =
        a == b || (a == "未知平台" && b == "未知平台")

    private fun relationScore(part: PartDraft, schedule: ScanMergeResult): Float {
        val months = schedule.months.map { it.periodKey }.toSet()
        val openRows = part.open
        val overlap = openRows.count { it.day.toString().substring(0, 7) in months }
        val total = schedule.parsedTotalCents ?: schedule.monthSumCents
        if (total <= 0L || part.principal <= 0L || openRows.isEmpty()) return 0f
        val rowAmounts = schedule.billMonths.map { it.amountCents }.toSet()
        val amountMatch = openRows.any { row -> row.cents in rowAmounts }
        val remainingFits = part.remaining <= total
        if (overlap == 0 || !remainingFits) return 0f
        return when {
            overlap >= 2 && amountMatch -> 0.95f
            overlap >= 2 -> 0.85f
            amountMatch -> 0.75f
            else -> 0.55f
        }
    }

    /** Keeps this file independent from OCR text. Only structured values are copied. */
    private fun ScanMergeResult.toSyntheticPage(pageIndex: Int): ParsedScanPage = ParsedScanPage(
        pageIndex = pageIndex,
        kind = if (months.isNotEmpty()) ScanPageKind.FUTURE_BILLS else ScanPageKind.SUMMARY,
        totalCandidates = totalCandidates,
        currentDueCandidates = currentDueCandidates,
        entries = months.flatMap { month ->
            val candidates = if (month.conflict) month.candidates.map { it.amountCents } else listOf(month.amountCents)
            candidates.map { amount ->
                ScanMonthEntry(month.periodKey, amount, month.dueDay,
                    if (amount == 0L) ScanMonthKind.ZERO else ScanMonthKind.BILL,
                    pageIndex = pageIndex)
            }
        },
        refunds = refunds,
        productHint = productHint,
        recognizedLines = rawEntryCount,
        ignoredLines = ignoredLines
    )
}
