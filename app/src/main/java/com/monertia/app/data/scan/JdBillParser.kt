package com.monertia.app.data.scan

import java.time.YearMonth

/**
 * 京东白条账单文本解析（纯函数，无 Android / DB / OCR 依赖）。
 *
 * 支持版式：
 *  - 全部账单 / 账单汇总页：全部待还、待还总额、当前待还、本期应还（仅作参考，不当作全部待还）；
 *  - 未来账单 / 还款计划 / 逐月表：`2027年1月22日 100.00`、`2027-01 100.00`、`1月22日 100.00`、
 *    以及“月份单独一行、金额下一行”的换行版式；跨年长图按年份/月份顺序推断；
 *  - 消费明细 / 消费记录 / 交易明细 / 退款记录：只提取退款/已退/全退信号，不生成待还月份，
 *    也不把消费明细计入当前欠款；
 *  - 负数金额、已退/退款/全退/取消/交易关闭：只记录退款提示（不再冲减待还，避免重复扣减）。
 *
 * 重要规则：
 *  - 未来账单中“无需还款/已还清/0.00”记为零金额月份（不导入为 0 元期次）；
 *  - 同一条款多处重复（长图底部重复月份）由 [ScheduleMerger] 按年月去重；
 *  - 解析结果只保留结构化金额/年月/到期日/计数与脱敏诊断，不保留任何原始文本/商户名。
 */
object JdBillParser {

    // ------------------------------------------------------------------ 文本归一化

    /** 归一化整段文字为逐行文本：全角数字/斜杠标点、全角空格、常见负号。 */
    internal fun normalizeLines(raw: String): List<String> =
        raw.replace("\r\n", "\n").replace('\r', '\n')
            .split('\n')
            .map { normalizeLine(it) }
            .filter { it.isNotBlank() }

    internal fun normalizeLine(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            sb.append(
                when (ch) {
                    in '０'..'９' -> '0' + (ch - '０')
                    '．' -> '.'
                    '，' -> ','
                    '￥' -> '¥'
                    '　' -> ' '
                    '－', '−' -> '-'
                    else -> ch
                }
            )
        }
        // 仅对带金额及明确还款日期的白条详情纠正形近字，不改动金额、日期或普通交易描述。
        return sb.toString().trim()
            .replace(jdDetailPrefix, "剩余待还")
            .replace(jdHeading, "待还")
    }

    private val jdDetailPrefix = Regex(
        """^[|丨]?\s*[剩利]\s*余\s*[待侍传]\s*还(?=\s*[:：]?\s*¥?\s*\d[\d, ]*[.,]\s*\d{2}\s*[元无兀]?\s*[,、]?\s*还\s*款\s*日\s*\d{1,2}\s*月\s*\d{1,2}\s*[日号])"""
    )
    private val jdHeading = Regex("""(?:(?<=月)|(?<=全部))[侍传]还(?=\s*(?:[（(]元[)）])?\s*$)""")

    // ------------------------------------------------------------------ 关键词/版式

    private val FUTURE_HINTS = listOf(
        "未来账单", "未来还款", "还款计划", "待还计划", "待还账单", "未来应还", "后续账单", "分期账单", "账单计划", "未来待还"
    )
    private val SUMMARY_HINTS = listOf(
        "全部账单", "账单汇总", "账单总览", "账单概览", "待还总览", "全部待还", "当前待还", "待还总额", "总待还", "账单总金额"
    )
    private val CONSUMPTION_PAGE_HINTS = listOf(
        "消费明细", "消费记录", "交易明细", "账单明细", "消费账单", "退款记录", "已退记录", "消费/退款", "已退/退款", "消费及退款"
    )

    private val FUTURE_SECTION_HINTS = listOf(
        "未来账单", "未来还款", "还款计划", "待还计划", "待还账单", "未来应还", "后续账单", "分期账单", "账单计划", "未来待还"
    )
    private val SUMMARY_SECTION_HINTS = listOf(
        "全部账单", "账单汇总", "账单总览", "账单概览", "待还总览", "账单总金额"
    )
    private val CONSUMPTION_SECTION_HINTS = listOf(
        "消费明细", "消费记录", "交易明细", "账单明细", "消费账单", "退款记录", "已退记录", "消费/退款", "已退/退款", "消费及退款"
    )

    /** “全部待还”类关键词（合计总额）。按长度倒序匹配，避免短词抢先。 */
    private val TOTAL_KEYWORDS = listOf(
        "全部待还", "待还总额", "总待还", "全部应还", "应还总额", "账单总额", "总应还", "待还金额", "待还合计",
        "合计待还", "当前待还", "总欠款", "全部欠款", "欠款总额", "账单总金额", "全部账单", "账单汇总", "账单总览", "账单概览", "待还总览"
    )
    /** “本期应还”类关键词：只是当前期，不用作全部待还。 */
    private val CURRENT_DUE_KEYWORDS = listOf(
        "本期应还", "本月应还", "当前应还", "本期剩余应还", "本期需还", "本月需还"
    )

    private val ZERO_MARKERS = listOf(
        "无需还款", "无需偿还", "暂无需还款", "无需还", "无待还", "不用还款", "不用还", "已还清", "已结清", "无需支付", "无应还", "无需还款"
    )
    private val REFUND_KEYWORDS = listOf(
        "已退", "退款", "退货", "退还", "全退", "全额退", "已取消", "交易关闭", "已撤销", "已冲正", "已退回"
    )
    private val FULL_REFUND_KEYWORDS = listOf(
        "全退", "全额退", "全部退", "已取消", "交易关闭", "已撤销"
    )

    private val YEAR_HEADER = Regex("""^\s*(\d{4})\s*年(?:\s*(?:账单|全部账单|待还|账单明细|还款计划|未来账单))?\s*$""")
    /** 真实京东版式标题行：`N月D日待还 (元)`，可后随 `记账周期 11.13-12.12` 等噪声；值可能在下一行。 */
    private val DUE_ROW_HEADER = Regex("""^\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]\s*待还\s*(?:[（(]\s*元\s*[)）])?\s*(?:记账周期.*)?$""")
    /**
     * 真实京东版式详情行：`剩余待还260.05元，还款日1月22日`（金额与到期日同行；`元` 可省略）。
     * 容错：允许字间空格、`元/无/兀` 误识、以及 OCR 把小数点读成逗号（如 `274,82`，当逗号后仅 1–2 位时按小数处理；
     * 千分位 `4,560.05` 仍按千分位优先）。
     */
    private val REMAIN_DUE = Regex(
        """剩\s*余\s*待\s*还\s*[:：]?\s*(?:[¥￥]\s*)?(-?)(\d{1,3}(?:,\s*\d{3})+|\d+)(?:\s*[.,]\s*(\d{1,2}))?\s*[元无兀]?(?:[，,、\s]*还\s*款\s*日\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号])?"""
    )
    /** 仅“还款日M月D日”一行：承接上一行“剩余待还X元”（金额先于到期日）。 */
    private val REPAY_DAY_LINE = Regex("""^\s*还款日\s*(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]\s*$""")

    private val FULL_DATE = Regex("""(?<![\d.])(\d{4})\s*年\s*(\d{1,2})\s*月(?:\s*(\d{1,2})\s*[日号])?""")
    private val ISO_DATE = Regex("""(?<![\d.])(\d{4})\s*[-/.]\s*(\d{1,2})(?:\s*[-/.]\s*(\d{1,2}))?(?!\d)""")
    private val MD_DATE = Regex("""(?<![\d.])(\d{1,2})\s*月\s*(\d{1,2})\s*[日号]""")
    private val M_ONLY = Regex("""(?<![\d.])(\d{1,2})\s*月""")

    /** 金额 token：符号/币种/小数/元块；负号必须紧贴币种或数字（避免把 “- 100.00” 当负数）。 */
    private val AMOUNT_TOKEN = Regex(
        """(?<![\d.])(-?)([¥￥]?)\s*(-?)(\d{1,3}(?:,\s*\d{3})+|\d+)(?:\s*[.,]\s*(\d{1,2}))?\s*(元|块)?"""
    )
    private val PURE_AMOUNT = Regex(
        """^\s*(-?)([¥￥]?)\s*(-?)(\d{1,3}(?:,\s*\d{3})+|\d+)(?:\s*[.,]\s*(\d{1,2}))?\s*(元|块)?\s*$"""
    )

    private val DAY_ONLY = Regex("""^\s*(\d{1,2})\s*[日号]\s*$""")
    private val CURRENCY_ONLY = Regex("""^[\s¥￥元()（）:：,，.。]*$""")
    private val ANNOTATION_LINES = setOf(
        "应还", "待还", "还款", "本期", "账单", "金额", "元", "¥", "人民币", "rmb", "应还金额", "待还金额", "本期应还", "本期待还",
        "共", "笔", "明细", "全部", "合计", "总计", "（元）", "(元)"
    )

    /** 账单行里允许出现的“非金额/非日期”噪声（状态词、币种、期次、标点等）。 */
    private val NOISE = Regex(
        """(?:应还|待还|还款|本期|合计|小计|金额|账单|到期|需还|剩余|每期|月供|人民币|RMB|rmb|第\s*\d+\s*期|[¥￥元块（）()\[\]【】:：,，.。\-—–~·/|、\s])+"""
    )

    private val UNRESOLVED_YEAR_NOTE = "有部分月份缺少年份且无法推断，已忽略；请手填或使用含年份的截图"

    // ------------------------------------------------------------------ 内部结构

    private data class LabelMatch(
        val year: Int?,
        val month: Int,
        val day: Int?,
        val start: Int,
        val endExclusive: Int,
        val explicitYear: Boolean,
        /** 是否来自 `YYYY-MM` 这类 ISO 写法；ISO 行尾的裸整数可安全视为金额（元）。 */
        val iso: Boolean = false
    )

    private data class AmountToken(
        val cents: Long,
        val negative: Boolean,
        val qualified: Boolean,
        val start: Int,
        val endExclusive: Int
    )

    private data class PendingMonth(
        val year: Int?,
        val month: Int,
        val day: Int?
    )

    /** 已读到“剩余待还X元”但还没拿到到期日（真实京东版式：金额行与“还款日M月D日”分行）。 */
    private data class PendingRemain(
        val year: Int?,
        val month: Int,
        val amountCents: Long,
        val lineIndex: Int,
        val day: Int? = null
    )

    private enum class Section { SUMMARY, FUTURE, CONSUMPTION, GENERAL }

    private class YearCursor(var lastYear: Int? = null, var lastMonth: Int? = null)

    // ------------------------------------------------------------------ 对外入口

    /** 解析多张图片（每张图片的 OCR 文本一页）；页序按传入顺序。 */
    fun parsePages(texts: List<String>, options: ScanParseOptions = ScanParseOptions()): List<ParsedScanPage> =
        texts.mapIndexed { index, text -> parsePage(text, index, options) }

    /** 解析单页文本。只返回结构化结果与脱敏诊断，不保留原文。 */
    fun parsePage(text: String, pageIndex: Int = 0, options: ScanParseOptions = ScanParseOptions()): ParsedScanPage {
        val raw = normalizeLines(text)
        // 花呗等月表的年份标题可能只有四位数字。仅在紧邻月标题和还款明细时解释为年。
        val lines = raw.mapIndexed { i, line ->
            if (line.matches(Regex("20[0-9]{2}")) &&
                raw.getOrNull(i + 1)?.replace(" ", "")?.matches(Regex("[0-9]{1,2}月待还")) == true &&
                raw.getOrNull(i + 2)?.replace(" ", "")?.contains("剩余待还") == true &&
                raw.getOrNull(i - 1)?.contains("全部待还") != true) line + "年" else line
        }
        val compactAll = lines.joinToString("").replace(Regex("\\s+"), "")
        val kind = detectPageKind(compactAll)
        val hint = detectProductHint(compactAll)
        val dominantDay = detectDominantDay(lines, options.defaultDueDay)

        var section: Section = when (kind) {
            ScanPageKind.FUTURE_BILLS -> Section.FUTURE
            ScanPageKind.CONSUMPTION_DETAIL -> Section.CONSUMPTION
            ScanPageKind.SUMMARY -> Section.SUMMARY
            ScanPageKind.UNKNOWN -> Section.GENERAL
        }
        val cursor = YearCursor()
        var pendingMonth: PendingMonth? = null
        var pendingRemain: PendingRemain? = null
        var pendingTotal = false
        var pendingCurrentDue = false
        var pendingRefund = false
        var pendingRefundFull = false
        var orphanAmount: AmountToken? = null

        val totals = mutableListOf<Long>()
        val currentDues = mutableListOf<Long>()
        val entries = mutableListOf<ScanMonthEntry>()
        val refunds = mutableListOf<ScanRefundRecord>()
        val notes = mutableListOf<String>()
        var unresolvedYear = 0
        var recognized = 0
        var ignored = 0
        // 截图里常见“首行带日、后续行只写年月”：后续月份未写日时沿用最近一次出现/推断的到期日（如 22 日）。
        var lastDueDay: Int? = options.defaultDueDay

        // 一条 OCR 行里可能并排两个“月份+金额”列；按月份标签切成子行分别处理。
        val work = mutableListOf<Pair<String, Int>>()
        lines.forEachIndexed { lineIndex, line ->
            splitMultiLabelLine(line).forEach { work.add(it to lineIndex) }
        }

        fun clearPending() {
            pendingMonth = null
            pendingTotal = false
            pendingCurrentDue = false
            pendingRefund = false
            pendingRefundFull = false
            orphanAmount = null
        }

        fun emitEntry(pm: PendingMonth, amountCents: Long, day: Int?, exactLine: Int) {
            val y = pm.year ?: run {
                unresolvedYear++
                return
            }
            val effectiveAmount = amountCents.coerceAtLeast(0L)
            val outDay = day ?: lastDueDay
            if (outDay != null) lastDueDay = outDay
            entries.add(
                ScanMonthEntry(
                    periodKey = YearMonth.of(y, pm.month).toString(),
                    amountCents = effectiveAmount,
                    dueDay = outDay,
                    kind = if (effectiveAmount == 0L) ScanMonthKind.ZERO else ScanMonthKind.BILL,
                    origin = ScanMonthOrigin.BILL_ROW,
                    pageIndex = pageIndex,
                    lineIndex = exactLine
                )
            )
            cursor.lastYear = y
            cursor.lastMonth = pm.month
        }

        fun emitRefund(amountCents: Long, full: Boolean, lineIdx: Int) {
            refunds.add(
                ScanRefundRecord(
                    amountCents = amountCents.coerceAtLeast(0L),
                    pageIndex = pageIndex,
                    fullRefund = full,
                    lineIndex = lineIdx
                )
            )
        }

        fun emitZero(pm: PendingMonth, day: Int?, lineIdx: Int) {
            val y = pm.year ?: run {
                unresolvedYear++
                return
            }
            val outDay = day ?: lastDueDay
            if (outDay != null) lastDueDay = outDay
            entries.add(
                ScanMonthEntry(
                    periodKey = YearMonth.of(y, pm.month).toString(),
                    amountCents = 0L,
                    dueDay = outDay,
                    kind = ScanMonthKind.ZERO,
                    origin = ScanMonthOrigin.BILL_ROW,
                    pageIndex = pageIndex,
                    lineIndex = lineIdx
                )
            )
            cursor.lastYear = y
            cursor.lastMonth = pm.month
        }

        fun flushPendingRemain(dayOverride: Int?) {
            val pr = pendingRemain ?: return
            pendingRemain = null
            val y = pr.year
            if (y == null) {
                unresolvedYear++
                ignored++
                return
            }
            val dayForEntry = dayOverride ?: pr.day ?: lastDueDay
            emitEntry(PendingMonth(y, pr.month, dayForEntry), pr.amountCents, dayForEntry, pr.lineIndex)
            recognized++
        }

        for ((line, origLineIndex) in work) {
            if (line.isBlank()) continue

            // 只有币种/单位/标点的行：保留 pending 状态（例如“全部待还”/“2027年1月”后单独一行的“（元）”）。
            if (CURRENCY_ONLY.matches(line)) continue
            // 真实京东汇总页的“记账周期 11.13-12.12”噪声行：跳过且不清 pending（“12月22日待还”的下一行）。
            if (line.replace(Regex("\\s+"), "").startsWith("记账周期")) continue

            // 0) 上一行是“剩余待还X元”且尚未拿到到期日：本行若是“还款日M月D日”则补齐；否则用已有到期日冲刷后再处理本行。
            if (pendingRemain != null) {
                val repay = REPAY_DAY_LINE.matchEntire(line)
                if (repay != null) {
                    val d = repay.groupValues[2].toIntOrNull()
                    if (d != null && d in 1..31) {
                        flushPendingRemain(d)
                        continue
                    }
                }
                flushPendingRemain(null)
            }

            // Monthly-payment overview pages place the repayment date on the line after
            // the month amount. Attach it to the already emitted row for cross-checking.
            val standaloneRepay = REPAY_DAY_LINE.matchEntire(line)
            if (standaloneRepay != null) {
                val dueDay = standaloneRepay.groupValues[2].toIntOrNull()
                val last = entries.lastIndex
                if (dueDay != null && dueDay in 1..31 && last >= 0 && entries[last].dueDay == null) {
                    entries[last] = entries[last].copy(dueDay = dueDay)
                    lastDueDay = dueDay
                    recognized++
                    continue
                }
            }

            // 0b) 真实京东“N月D日待还 (元)”标题行（值可能在下一行；后随“无需还款”时记为 0 月）
            val dueHeader = DUE_ROW_HEADER.matchEntire(line)
            if (dueHeader != null) {
                val mo = dueHeader.groupValues[1].toIntOrNull()
                val d = dueHeader.groupValues[2].toIntOrNull()
                if (mo != null && mo in 1..12 && d != null && d in 1..31) {
                    val y = resolveYear(LabelMatch(null, mo, d, 0, 0, explicitYear = false), cursor, options)
                    pendingMonth = PendingMonth(y, mo, d)
                    pendingTotal = false
                    pendingCurrentDue = false
                    pendingRefund = false
                    pendingRefundFull = false
                    orphanAmount = null
                    recognized++
                    continue
                }
            }

            // 1) 版式小节标题（消费明细/未来账单/全部账单…）
            val headerSection = detectSectionHeader(line)
            if (headerSection != null) {
                section = headerSection
                pendingMonth = null
                pendingRefund = false
                pendingRefundFull = false
                pendingCurrentDue = false
                orphanAmount = null
                // 汇总标题后紧跟的大数字可作为全部待还；“全部账单”标题本身也期望紧随总额。
                pendingTotal = headerSection == Section.SUMMARY
                if (headerSection != Section.SUMMARY) pendingTotal = false
                recognized++
                continue
            }

            // 2) 年份标题行（如“2027年”“2027年账单”）
            val yearHeader = YEAR_HEADER.matchEntire(line)
            if (yearHeader != null && findLabel(line) == null && findTokens(line).none { it.qualified }) {
                val y = yearHeader.groupValues[1].toIntOrNull()
                if (y != null && y in 2000..2100) {
                    cursor.lastYear = y
                    cursor.lastMonth = null
                    pendingMonth = null
                    orphanAmount = null
                    recognized++
                    continue
                }
            }

            // 2b) 真实京东详情行：“剩余待还X元，还款日M月D日”（金额与到期日同行；到期日也可在下一行）。
            // OCR 几何分组在个别行框异常时，可能把“上一行金额行 + 下一行月份行 + 下一行金额行”拼成一条 OCR 行；
            // 这里按出现顺序处理行内**所有**“剩余待还…”片段，避免只取第一段而整行丢掉后续月份（如 2027-02/07/12）。
            val remains = REMAIN_DUE.findAll(line).toList()
            if (remains.isNotEmpty()) {
                var prevEnd = 0
                for ((idx, remain) in remains.withIndex()) {
                    val gap = line.substring(prevEnd, remain.range.first)
                    prevEnd = remain.range.last + 1
                    val whole = remain.groupValues[2].replace(",", "").replace(" ", "").toLongOrNull()
                    val fracRaw = remain.groupValues[3]
                    val frac = if (fracRaw.isEmpty()) 0L else fracRaw.padEnd(2, '0').toLongOrNull() ?: 0L
                    val amount = if (whole != null) whole * 100 + frac else 0L
                    val repayMonth = remain.groupValues[4].toIntOrNull()?.takeIf { it in 1..12 }
                    val repayDay = remain.groupValues[5].toIntOrNull()?.takeIf { it in 1..31 }
                    // 第一段沿用上一行“N月待还”的月份；后续段的月份取自己“还款日M月D日”或两段之间的“M月”标签。
                    val pm = if (idx == 0) pendingMonth else null
                    val gapMonth = M_ONLY.find(gap)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 1..12 }
                    val month = pm?.month ?: repayMonth ?: gapMonth
                    if (month == null) {
                        clearPending()
                        ignored++
                        continue
                    }
                    val year = pm?.year
                        ?: resolveYear(LabelMatch(null, month, repayDay, 0, 0, explicitYear = false), cursor, options)
                    val explicitDay = pm?.day ?: repayDay
                    val isLast = idx == remains.lastIndex
                    if (explicitDay != null) {
                        emitEntry(PendingMonth(year, month, explicitDay), amount, explicitDay, origLineIndex)
                        pendingRemain = null
                        clearPending()
                        recognized++
                    } else if (!isLast) {
                        // 中间段没有到期日：沿用最近到期日直接入账，避免被后续段吞掉。
                        val fallbackDay = lastDueDay
                        if (fallbackDay != null) {
                            emitEntry(PendingMonth(year, month, fallbackDay), amount, fallbackDay, origLineIndex)
                            clearPending()
                            recognized++
                        } else {
                            ignored++
                        }
                    } else {
                        pendingRemain = PendingRemain(year, month, amount, origLineIndex, day = null)
                        pendingMonth = null
                        pendingTotal = false
                        pendingCurrentDue = false
                        pendingRefund = false
                        pendingRefundFull = false
                        orphanAmount = null
                    }
                }
                continue
            }

            // 3) 带月份标签的行
            val label = findLabel(line)
            if (label != null) {
                val zeroMarker = isZeroMarker(line)
                val refundKw = isRefundKeyword(line)
                val rest = line.removeRange(label.start, label.endExclusive)
                val tokens = findTokens(rest)
                val refundToken = if (refundKw) pickRefundToken(rest, tokens) else null
                val qualifiedToken = tokens.firstOrNull { it.qualified }
                // 行尾裸整数（无 ¥/小数/元）：在“到期日已明确 / ISO 写法 / 数值大于 31 不可能是日”时按元接受
                val bareAmount = if (qualifiedToken == null && !zeroMarker && !refundKw) {
                    val bare = tokens.filter { !it.qualified && !it.negative }
                    if (bare.size == 1) {
                        val b = bare.single()
                        val tailClean = NOISE.replace(rest.substring(b.endExclusive), "").isEmpty()
                        val valueYuan = b.cents / 100
                        // 0 元也要保留为月份行。标签带日期时前面的分支已经覆盖，
                        // 不再重复判断 day 是否为空。
                        if (tailClean && (label.day != null || label.iso || valueYuan > 31 || valueYuan == 0L)) b else null
                    } else null
                } else null
                val token = qualifiedToken ?: bareAmount
                val resolvedLabelYear = if (label.explicitYear) label.year else resolveYear(label, cursor, options)
                val dayForLabel = label.day

                // 该行是否为“只有月份、金额在下一行”的标题行
                if (token == null && !zeroMarker && !refundKw) {
                    val leftover = NOISE.replace(rest, "")
                    if (leftover.isEmpty()) {
                        pendingMonth = PendingMonth(resolvedLabelYear, label.month, dayForLabel)
                        pendingTotal = false
                        pendingCurrentDue = false
                        pendingRefund = false
                        pendingRefundFull = false
                        orphanAmount = null
                    } else {
                        // 含商户/说明文字且没有金额：消费/明细行，忽略
                        clearPending()
                        ignored++
                    }
                    continue
                }

                // 3a) 无需还款/已还清：零金额月份
                if (zeroMarker) {
                    val y = resolvedLabelYear
                    if (y == null) {
                        unresolvedYear++
                        clearPending()
                        ignored++
                    } else {
                        emitZero(PendingMonth(y, label.month, dayForLabel), dayForLabel, origLineIndex)
                        clearPending()
                        recognized++
                    }
                    continue
                }

                // 3b) 退款/已退/负数行：只记退款提示，不生成待还月份、不冲减待还
                if (refundKw) {
                    if (resolvedLabelYear != null && section != Section.CONSUMPTION) {
                        cursor.lastYear = resolvedLabelYear
                        cursor.lastMonth = label.month
                    }
                    if (refundToken != null) {
                        emitRefund(kotlin.math.abs(refundToken.cents), isFullRefund(line), origLineIndex)
                        clearPending()
                        recognized++
                    } else {
                        // 金额可能在下一行：留待 pendingRefund 捕获
                        pendingMonth = null
                        pendingTotal = false
                        pendingCurrentDue = false
                        pendingRefund = true
                        pendingRefundFull = isFullRefund(line)
                        orphanAmount = null
                        recognized++
                    }
                    continue
                }

                if (token == null) {
                    clearPending()
                    ignored++
                    continue
                }

                // 负数月份行（如 “2027年3月 -50.00”）：退款/冲减已反映在待还里，不再重复扣
                if (token.negative) {
                    if (resolvedLabelYear != null && section != Section.CONSUMPTION) {
                        cursor.lastYear = resolvedLabelYear
                        cursor.lastMonth = label.month
                    }
                    emitRefund(kotlin.math.abs(token.cents), isFullRefund(line), origLineIndex)
                    clearPending()
                    recognized++
                    continue
                }

                // 3c) 清洗剩余文本，区分“账单行”与“带商户名的消费/明细行”
                val beforeToken = rest.substring(0, token.start)
                val afterToken = rest.substring(token.endExclusive)
                var effectiveDay = dayForLabel
                var beforeNoise = beforeToken
                if (effectiveDay == null) {
                    val dm = Regex("""^\s*(\d{1,2})\s*[日号]?\s*$""").find(beforeToken)
                    val d = dm?.groupValues?.getOrNull(1)?.toIntOrNull()
                    if (d != null && d in 1..31) {
                        effectiveDay = d
                        beforeNoise = ""
                    }
                }
                val leftover = NOISE.replace(beforeNoise + afterToken, "")
                if (leftover.isNotEmpty()) {
                    // 含商户名/说明等非金额文本：不当作待还月份行
                    clearPending()
                    ignored++
                    continue
                }

                val allowed = when (section) {
                    Section.CONSUMPTION -> false
                    Section.FUTURE, Section.GENERAL -> true
                    Section.SUMMARY ->
                        label.explicitYear || dayForLabel == null || dayForLabel == options.defaultDueDay ||
                            dayForLabel == dominantDay
                }
                if (!allowed) {
                    clearPending()
                    ignored++
                    continue
                }

                val y = resolvedLabelYear
                if (y == null) {
                    unresolvedYear++
                    clearPending()
                    ignored++
                    continue
                }
                emitEntry(PendingMonth(y, label.month, effectiveDay), token.cents, effectiveDay, origLineIndex)
                clearPending()
                recognized++
                continue
            }

            // 4) 纯金额行（没有月份标签）
            val pure = parsePureAmount(line)
            if (pure != null) {
                val pm = pendingMonth
                val totalPending = pendingTotal
                val duePending = pendingCurrentDue
                val refundPending = pendingRefund
                val refundFull = pendingRefundFull
                orphanAmount = null
                when {
                    totalPending -> {
                        if (!pure.negative) totals.add(pure.cents)
                        pendingTotal = false
                        recognized++
                    }
                    duePending -> {
                        if (!pure.negative) currentDues.add(pure.cents)
                        pendingCurrentDue = false
                        recognized++
                    }
                    refundPending -> {
                        if (pure.qualified) {
                            emitRefund(kotlin.math.abs(pure.cents), refundFull, origLineIndex)
                            recognized++
                        } else {
                            ignored++
                        }
                        pendingRefund = false
                        pendingRefundFull = false
                    }
                    pm != null -> {
                        val y = pm.year
                        // “2027年1月” 换行后单独一行 “22”：若月份还没有日，且是 1–31 的纯整数，视为到期日
                        if (y != null && pm.day == null && !pure.negative && !pure.qualified &&
                            pure.cents % 100 == 0L && (pure.cents / 100) in 1L..31L
                        ) {
                            pendingMonth = pm.copy(day = (pure.cents / 100).toInt())
                            continue
                        }
                        if (y == null || !pure.qualified) {
                            if (y == null) unresolvedYear++
                            pendingMonth = null
                            ignored++
                        } else if (pure.negative) {
                            emitRefund(kotlin.math.abs(pure.cents), false, origLineIndex)
                            if (section != Section.CONSUMPTION) {
                                cursor.lastYear = y
                                cursor.lastMonth = pm.month
                            }
                            pendingMonth = null
                            recognized++
                        } else {
                            val day = pm.day
                            emitEntry(PendingMonth(y, pm.month, day), pure.cents, day, origLineIndex)
                            pendingMonth = null
                            recognized++
                        }
                    }
                    pure.negative -> {
                        // 单独的负数金额行：退款/冲减提示（不参与待还）
                        emitRefund(kotlin.math.abs(pure.cents), false, origLineIndex)
                        recognized++
                    }
                    else -> {
                        // 还没遇到标签的“孤立大数字”：可能下一行才出现“全部待还”标签
                        orphanAmount = pure
                        ignored++
                    }
                }
                continue
            }

            // 5) 只有日期日的行（如 “22日”）：补全待定月份的到期日
            val dayOnly = DAY_ONLY.matchEntire(line)
            if (dayOnly != null && pendingMonth != null) {
                val d = dayOnly.groupValues[1].toIntOrNull()
                if (d != null && d in 1..31) {
                    pendingMonth = pendingMonth!!.copy(day = d)
                    continue
                }
            }

            // 6) 汇总/本期关键词行
            val totalKw = findKeyword(line, TOTAL_KEYWORDS)
            val dueKw = findKeyword(line, CURRENT_DUE_KEYWORDS)
            if (totalKw != null || dueKw != null) {
                val tokens = findTokens(line)
                val used = mutableSetOf<Int>()
                if (totalKw != null) {
                    val pick = pickToken(tokens, used, totalKw.second)
                    if (pick != null) {
                        used.add(pick.first)
                        val t = pick.second
                        if (!t.negative) totals.add(t.cents)
                        pendingTotal = false
                    } else if (orphanAmount != null) {
                        val t = orphanAmount!!
                        if (!t.negative) totals.add(t.cents)
                        orphanAmount = null
                        pendingTotal = false
                    } else {
                        pendingTotal = true
                    }
                } else {
                    pendingTotal = false
                }
                if (dueKw != null) {
                    val pick = pickToken(tokens, used, dueKw.second)
                    if (pick != null) {
                        used.add(pick.first)
                        val t = pick.second
                        if (!t.negative) currentDues.add(t.cents)
                        pendingCurrentDue = false
                    } else if (orphanAmount != null && totalKw == null) {
                        val t = orphanAmount!!
                        if (!t.negative) currentDues.add(t.cents)
                        orphanAmount = null
                        pendingCurrentDue = false
                    } else {
                        pendingCurrentDue = true
                    }
                } else {
                    pendingCurrentDue = false
                }
                pendingMonth = null
                pendingRefund = false
                pendingRefundFull = false
                orphanAmount = if (totalKw == null && dueKw == null) orphanAmount else null
                recognized++
                continue
            }

            // 7) 退款/已退状态行（无月份标签、无金额或金额在下一行）
            if (isRefundKeyword(line)) {
                val tokens = findTokens(line)
                val refundToken = pickRefundToken(line, tokens)
                if (refundToken != null) {
                    emitRefund(kotlin.math.abs(refundToken.cents), isFullRefund(line), origLineIndex)
                    clearPending()
                    recognized++
                } else {
                    pendingRefund = true
                    pendingRefundFull = isFullRefund(line)
                    pendingMonth = null
                    pendingTotal = false
                    pendingCurrentDue = false
                    orphanAmount = null
                    recognized++
                }
                continue
            }

            // 8) 无标签的“无需还款”行（通常承接上一行月份标签）
            if (isZeroMarker(line)) {
                val pm = pendingMonth
                if (pm != null) {
                    val y = pm.year
                    if (y == null) {
                        unresolvedYear++
                    } else {
                        emitZero(PendingMonth(y, pm.month, pm.day), pm.day, origLineIndex)
                        recognized++
                    }
                } else {
                    ignored++
                }
                clearPending()
                continue
            }

            // 9) 无标签的负数金额/退款金额行（如 “-¥133.60”“已退 ¥133.60”）
            val tokens = findTokens(line)
            val negative = tokens.firstOrNull { it.qualified && it.negative }
            if (negative != null) {
                emitRefund(kotlin.math.abs(negative.cents), isFullRefund(line), origLineIndex)
                clearPending()
                recognized++
                continue
            }

            // 10) 注释行（“应还”“（元）”等）：保留 pending；否则清理 pending 并计入未分类
            val compact = line.replace(Regex("\\s+"), "")
            if (compact in ANNOTATION_LINES || ANNOTATION_LINES.any { compact == it }) {
                continue
            }
            clearPending()
            ignored++
        }

        if (pendingRemain != null) flushPendingRemain(null)
        if (pendingMonth != null || pendingTotal || pendingCurrentDue || pendingRefund) {
            // 末尾没有等到金额的标签/标题：仅提示，不编造金额
            notes.add("末尾有个别标题未识别到对应金额，已忽略")
        }
        if (unresolvedYear > 0) notes.add(UNRESOLVED_YEAR_NOTE)
        if (recognized == 0 && entries.isEmpty() && totals.isEmpty() && currentDues.isEmpty() && refunds.isEmpty()) {
            notes.add("未识别到账单月份或金额")
        }

        // 版式关键词（未来账单/全部账单/全部待还等）明显是白条账单语境：即使页面没出现“白条/京东”字样，
        // 也给出京东白条线索用于匹配/建议新建名称；消费明细页不猜产品，避免误导。
        val effectiveHint = hint ?: if (
            entries.isNotEmpty() || totals.isNotEmpty() ||
            kind == ScanPageKind.FUTURE_BILLS || kind == ScanPageKind.SUMMARY
        ) ScanProductHint.JD_BAITIAO else null

        return ParsedScanPage(
            pageIndex = pageIndex,
            kind = kind,
            totalCandidates = totals.distinct(),
            currentDueCandidates = currentDues.distinct(),
            entries = entries,
            refunds = refunds,
            productHint = effectiveHint,
            recognizedLines = recognized,
            ignoredLines = ignored,
            notes = notes
        )
    }

    // ------------------------------------------------------------------ 版式/关键词识别

    internal fun detectPageKind(compactAll: String): ScanPageKind = when {
        FUTURE_HINTS.any { compactAll.contains(it) } -> ScanPageKind.FUTURE_BILLS
        SUMMARY_HINTS.any { compactAll.contains(it) } -> ScanPageKind.SUMMARY
        CONSUMPTION_PAGE_HINTS.any { compactAll.contains(it) } -> ScanPageKind.CONSUMPTION_DETAIL
        else -> ScanPageKind.UNKNOWN
    }

    internal fun detectProductHint(compactAll: String): ScanProductHint? = when {
        compactAll.contains("白条") || compactAll.contains("京东") -> ScanProductHint.JD_BAITIAO
        compactAll.contains("花呗") -> ScanProductHint.HUABEI
        compactAll.contains("美团") -> ScanProductHint.MEITUAN
        else -> null
    }

    private fun detectSectionHeader(line: String): Section? {
        val compact = line.replace(Regex("\\s+"), "")
        if (compact.length > 20) return null
        // 带“¥/小数/元”的行是金额行，不是标题
        if (findTokens(line).any { it.qualified }) return null
        // 先判 SUMMARY：真实版式“全部待还账单 (元)”含“待还账单”子串，不能被误当成 FUTURE 标题。
        return when {
            SUMMARY_SECTION_HINTS.any { compact.contains(it) } -> Section.SUMMARY
            totalKeywordRegex.containsMatchIn(compact) -> Section.SUMMARY
            FUTURE_SECTION_HINTS.any { compact.contains(it) } -> Section.FUTURE
            CONSUMPTION_SECTION_HINTS.any { compact.contains(it) } -> Section.CONSUMPTION
            else -> null
        }
    }

    private fun isZeroMarker(line: String): Boolean {
        val compact = line.replace(Regex("\\s+"), "")
        return ZERO_MARKERS.any { compact.contains(it) }
    }

    private fun isRefundKeyword(line: String): Boolean {
        val compact = line.replace(Regex("\\s+"), "")
        return REFUND_KEYWORDS.any { compact.contains(it) }
    }

    private fun isFullRefund(line: String): Boolean {
        val compact = line.replace(Regex("\\s+"), "")
        return FULL_REFUND_KEYWORDS.any { compact.contains(it) }
    }

    private fun keywordRegex(keywords: List<String>): Regex =
        Regex(
            keywords.sortedByDescending { it.length }.joinToString("|") { kw ->
                kw.map { Regex.escape(it.toString()) }.joinToString("\\s*")
            }
        )

    private val totalKeywordRegex = keywordRegex(TOTAL_KEYWORDS)
    private val currentDueKeywordRegex = keywordRegex(CURRENT_DUE_KEYWORDS)
    private val refundKeywordRegex = keywordRegex(REFUND_KEYWORDS)

    /** 返回 (匹配文本, 结束下标)。 */
    private fun findKeyword(line: String, keywords: List<String>): Pair<String, Int>? {
        val regex = if (keywords === TOTAL_KEYWORDS) totalKeywordRegex else currentDueKeywordRegex
        val m = regex.find(line) ?: return null
        return m.value to m.range.last + 1
    }

    /**
     * 退款行金额：优先取“退款/已退/全退”关键词之后的第一个金额（如 “某商品 ¥360.05 退款 ¥133.60”→133.60、
     * “已退 ¥59.90”→59.90）；关键词后没有则取关键词前最后一个金额（如 “¥59.90 已退”“¥21.00 全退”）。
     * 这样不会把被退商品原价误当退款额。
     */
    private fun pickRefundToken(rest: String, tokens: List<AmountToken>): AmountToken? {
        val kw = refundKeywordRegex.find(rest)
        val qualified = tokens.filter { it.qualified }
        if (kw == null) return qualified.firstOrNull()
        val kwEnd = kw.range.last + 1
        val after = qualified.filter { it.start >= kwEnd }
        if (after.isNotEmpty()) return after.first()
        val before = qualified.filter { it.start < kwEnd }
        return before.lastOrNull()
    }

    // ------------------------------------------------------------------ 月份标签

    private fun findLabel(line: String, from: Int = 0): LabelMatch? {
        // 完整年月日 / 年月
        FULL_DATE.find(line, from)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues.getOrNull(3)?.toIntOrNull()
            if (y != null && y in 2000..2100 && mo != null && mo in 1..12 && (d == null || d in 1..31)) {
                return LabelMatch(y, mo, d, m.range.first, m.range.last + 1, explicitYear = true)
            }
        }
        // ISO 年月 / 年月日
        ISO_DATE.find(line, from)?.let { m ->
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues.getOrNull(3)?.toIntOrNull()
            if (y != null && y in 2000..2100 && mo != null && mo in 1..12 && (d == null || d in 1..31)) {
                return LabelMatch(y, mo, d, m.range.first, m.range.last + 1, explicitYear = true, iso = true)
            }
        }
        // 无年份：X月Y日
        MD_DATE.find(line, from)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull()
            val d = m.groupValues[2].toIntOrNull()
            if (mo != null && mo in 1..12 && d != null && d in 1..31) {
                return LabelMatch(null, mo, d, m.range.first, m.range.last + 1, explicitYear = false)
            }
        }
        // 无年份：X月
        M_ONLY.find(line, from)?.let { m ->
            val mo = m.groupValues[1].toIntOrNull()
            if (mo != null && mo in 1..12) {
                return LabelMatch(null, mo, null, m.range.first, m.range.last + 1, explicitYear = false)
            }
        }
        return null
    }

    private fun resolveYear(label: LabelMatch, cursor: YearCursor, options: ScanParseOptions): Int? {
        if (label.explicitYear) return label.year
        val ly = cursor.lastYear
        val lm = cursor.lastMonth
        return when {
            // 只有“12月 → 次年1月”才跨年；其余月份回退（如长图底部重复 2028-02..09 无年份头，出现在 2028-09 之后）
            // 视为同年重复行，由 [ScheduleMerger] 按年月+金额去重/冲突，不凭空滚到 2029 年。
            ly != null && lm != null -> if (lm == 12 && label.month < lm) ly + 1 else ly
            ly != null -> ly
            options.anchorYear != null -> {
                val am = options.anchorMonth
                if (am != null && label.month < am) options.anchorYear + 1 else options.anchorYear
            }
            else -> null
        }
    }

    /** 一条行里若并排多个“月份+金额”列，按月份标签拆成子行（保留首个标签前的前缀）。 */
    private fun splitMultiLabelLine(line: String): List<String> {
        val starts = mutableListOf<Int>()
        var from = 0
        var guard = 0
        while (guard++ < 8) {
            val lm = findLabel(line, from) ?: break
            // “还款日M月D日”里的日期不是并排的第二列起始点；若把它当列边界，会把同一行里的
            // “剩余待还X元，还款日M月D日 剩余待还Y元，还款日N月D日”拆坏（第二段丢失到期日/月份）。
            val prefix = line.substring(0, lm.start).trimEnd()
            val isRepayDueLabel = prefix.endsWith("还款日") || prefix.endsWith("还款")
            if (!isRepayDueLabel) starts.add(lm.start)
            from = lm.endExclusive
            if (from >= line.length) break
        }
        if (starts.size <= 1) return listOf(line)
        val boundaries = mutableListOf(0)
        boundaries.addAll(starts.drop(1))
        boundaries.add(line.length)
        return boundaries.zipWithNext { a, b -> line.substring(a, b).trim() }.filter { it.isNotBlank() }
    }

    private fun detectDominantDay(lines: List<String>, defaultDueDay: Int?): Int? {
        val counts = mutableMapOf<Int, Int>()
        defaultDueDay?.let { counts[it] = (counts[it] ?: 0) + 1 }
        for (line in lines) {
            val label = findLabel(line) ?: continue
            val day = label.day ?: continue
            var good = isZeroMarker(line)
            if (!good && !isRefundKeyword(line)) {
                val rest = line.removeRange(label.start, label.endExclusive)
                val token = findTokens(rest).firstOrNull { it.qualified }
                if (token != null) {
                    val before = rest.substring(0, token.start)
                    val after = rest.substring(token.endExclusive)
                    if (NOISE.replace(before + after, "").isEmpty()) good = true
                }
            }
            if (good) counts[day] = (counts[day] ?: 0) + 1
        }
        return counts.maxWithOrNull(compareBy<Map.Entry<Int, Int>> { it.value }.thenByDescending { it.key })?.key
    }

    // ------------------------------------------------------------------ 金额

    private fun findTokens(text: String): List<AmountToken> =
        AMOUNT_TOKEN.findAll(text).mapNotNull { m ->
            val sign1 = m.groupValues[1]
            val currency = m.groupValues[2]
            val sign2 = m.groupValues[3]
            val whole = m.groupValues[4].replace(",", "").replace(" ", "").toLongOrNull() ?: return@mapNotNull null
            val fracRaw = m.groupValues[5]
            val frac = if (fracRaw.isEmpty()) 0L else fracRaw.padEnd(2, '0').toLongOrNull() ?: return@mapNotNull null
            val suffix = m.groupValues[6]
            val cents = whole * 100 + frac
            AmountToken(
                cents = cents,
                negative = sign1.isNotEmpty() || sign2.isNotEmpty(),
                qualified = (sign1 + currency + sign2).isNotEmpty() || fracRaw.isNotEmpty() || suffix.isNotEmpty(),
                start = m.range.first,
                endExclusive = m.range.last + 1
            )
        }.toList()

    /**
     * 纯金额行：整行只有一个金额（可带 ¥/元）。
     * 裸整数（无 ¥、无小数、无 元）不算 qualified；仅当它是“下一行金额”时由上层按待定标签决定是否接受。
     */
    private fun parsePureAmount(line: String): AmountToken? {
        val m = PURE_AMOUNT.matchEntire(line) ?: return null
        val sign1 = m.groupValues[1]
        val currency = m.groupValues[2]
        val sign2 = m.groupValues[3]
        val whole = m.groupValues[4].replace(",", "").replace(" ", "").toLongOrNull() ?: return null
        val fracRaw = m.groupValues[5]
        val frac = if (fracRaw.isEmpty()) 0L else fracRaw.padEnd(2, '0').toLongOrNull() ?: return null
        val suffix = m.groupValues[6]
        return AmountToken(
            cents = whole * 100 + frac,
            negative = sign1.isNotEmpty() || sign2.isNotEmpty(),
            qualified = (sign1 + currency + sign2).isNotEmpty() || fracRaw.isNotEmpty() || suffix.isNotEmpty(),
            start = 0,
            endExclusive = line.length
        )
    }

    /**
     * 关键词行选金额：优先取关键词之后的第一个未用金额；否则取关键词之前最近的未用金额；
 * 再否则仅当行尾是裸整数时接受为元（如 “全部待还 1000”）。
     * 返回 (token 下标, token)。
     */
    private fun pickToken(tokens: List<AmountToken>, used: Set<Int>, keywordEnd: Int): Pair<Int, AmountToken>? {
        val indexed = tokens.withIndex().filter { it.index !in used }
        val after = indexed.filter { it.value.qualified && it.value.start >= keywordEnd }
        if (after.isNotEmpty()) return after.first().let { it.index to it.value }
        val qualified = indexed.filter { it.value.qualified }
        if (qualified.isNotEmpty()) return qualified.last().let { it.index to it.value }
        // 裸整数：仅接受位于行尾的单个裸整数（把 1000 视作 1000 元）
        val bare = indexed.filter { !it.value.qualified }
        if (bare.size == 1) {
            val only = bare.single()
            val tail = only.value.start >= keywordEnd
            if (tail) return only.index to only.value
        }
        return null
    }
}
