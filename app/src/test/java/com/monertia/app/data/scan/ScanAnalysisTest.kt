package com.monertia.app.data.scan

import com.monertia.app.data.ScanDiffAction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M6 截图导入纯解析/合并/验算/预览层测试（JVM，无 Android/DB/OCR）。
 * 全部使用合成文本；其中“验收样例”使用验收文档记录的京东白条排期数字（无商户名/截图/真实账单原文），
 * 锁定 21 个非零月份、12 月无需还款、首月差额、长图底部重复去重、合计 4,560.05 与未拆余额口径。
 */
class ScanAnalysisTest {

    private val options = ScanParseOptions(anchorYear = 2026, anchorMonth = 12)

    @Test
    fun mixedScreenshotBatchIsRejectedWithActionableWarning() {
        val route = ScanPageRouter.routeBatch(
            listOf(
                ScreenshotRoute(ScreenshotKind.SCHEDULE, "花呗", hint = ScanProductHint.HUABEI),
                ScreenshotRoute(ScreenshotKind.DETAIL, "花呗", hint = ScanProductHint.HUABEI),
                ScreenshotRoute(ScreenshotKind.BILL_PLAN, "美团月付", hint = ScanProductHint.MEITUAN),
                ScreenshotRoute(ScreenshotKind.CASH, "微信支付")
            )
        )
        assertEquals(ScreenshotKind.UNKNOWN, route.kind)
        assertTrue(route.warning.orEmpty().isNotBlank())
    }

    @Test
    fun meituanMonthlyPayAllDueLayoutIsRecognizedAsMonthlyBill() {
        // Sanitized OCR fixture for the "全部待还" overview. The app name is not present in this layout,
        // so the combination of "待计入账单" and "分期待还" identifies Meituan Monthly Pay.
        val text = """
            全部待还
            全部待还（元）
            191.34
            待计入账单（元）
            0.00
            暂无需还款，消费后才计入账单
            2025年11月账单
            123.45
            还款日12月3日
            2025年12月账单
            67.89
            还款日1月3日
            分期待还
        """.trimIndent()

        val route = ScanPageRouter.classify(text)
        assertEquals(ScreenshotKind.SCHEDULE, route.kind)
        assertEquals(ScanProductHint.MEITUAN, route.hint)
        assertEquals("美团月付", route.platform)

        val page = JdBillParser.parsePages(listOf(text), options).single()
        assertEquals(2, page.entries.size)
        assertEquals(listOf("2025-11", "2025-12"), page.entries.map { it.periodKey })
        assertEquals(listOf(12345L, 6789L), page.entries.map { it.amountCents })
        assertEquals(listOf(3, 3), page.entries.map { it.dueDay })
    }

    @Test
    fun meituanAllDueRealOcrShapeKeepsZeroMonthAndMonthlyRows() {
        val text = """
            全部待还账单
            待还账单 历史账单
            全部待还（元）
            4,773.92
            含未来账单待还金额
            2026年
            12月待还
            剩余待还0.00元，还款日12月22日
            2027年
            1月待还
            剩余待还274.87元，还款日1月22日
            2月待还
            剩余待还274.82元，还款日2月22日
            分期待还
        """.trimIndent()

        val route = ScanPageRouter.classify(text)
        assertEquals(ScreenshotKind.SCHEDULE, route.kind)
        assertEquals(ScanProductHint.MEITUAN, route.hint)

        val page = JdBillParser.parsePages(listOf(text), options).single()
        assertEquals(3, page.entries.size)
        assertEquals(listOf("2026-12", "2027-01", "2027-02"), page.entries.map { it.periodKey })
        assertEquals(listOf(0L, 27487L, 27482L), page.entries.map { it.amountCents })
        assertEquals(listOf(22, 22, 22), page.entries.map { it.dueDay })
    }

    @Test
    fun standaloneRepayDayBackfillsOnlyMissingMonthDay() {
        val text = """
            2027年
            1月待还
            剩余待还100.00元，还款日1月22日
            还款日1月25日
            2月待还
            剩余待还200.00元
            还款日2月25日
        """.trimIndent()

        val entries = JdBillParser.parsePages(listOf(text), options).single().entries
        assertEquals(listOf("2027-01", "2027-02"), entries.map { it.periodKey })
        assertEquals(listOf(22, 25), entries.map { it.dueDay })
    }

    @Test
    fun repeatedAllDuePagesRemainIdempotentAcrossAmountFormatting() {
        fun page(decimalSeparator: String) = buildString {
            appendLine("全部待还账单")
            appendLine("含未来账单待还金额")
            for (month in 1..6) {
                val amount = "${month + 10}$decimalSeparator${month}"
                appendLine("2027年")
                appendLine("${month}月待还")
                appendLine("剩余待还${amount}元，还款日${month}月22日")
            }
            appendLine("分期待还")
        }

        val first = JdBillParser.parsePages(listOf(page(".")), options).single()
        val repeated = JdBillParser.parsePages(listOf(page("."), page(",")), options)
        val merged = ScheduleMerger.mergePages(repeated, options)

        assertEquals(6, first.entries.size)
        assertEquals(6, merged.billMonths.size)
        assertEquals(merged.billMonths.size, merged.billMonths.map { it.periodKey }.toSet().size)
        assertTrue(merged.billMonths.all { it.dueDay == 22 })
        assertEquals(first.entries.sumOf { it.amountCents }, merged.monthSumCents)
        assertTrue(merged.months.all { it.duplicateRowsDropped >= 1 })
    }

    @Test
    fun mixedBatchMessageReportsReadCountAndNoImport() {
        val outcome = ScanOcrOutcome.Success(
            merged = ScanMergeResult.EMPTY,
            route = ScreenshotRoute(ScreenshotKind.UNKNOWN, ""),
            imageCount = 11,
            pagesWithText = 11,
            emptyImageCount = 0,
            failedImageCount = 0
        )
        val message = outcome.mixedBatchMessage()
        assertTrue(message.contains("11/11"))
        assertTrue(message.contains("未导入任何账目"))
    }

    private fun acceptanceFutureText(): String = buildString {
        appendLine("未来账单")
        appendLine("2026年12月22日 无需还款")
        appendLine("2027年01月22日 ¥260.05")
        for (m in 2..6) appendLine("2027年%02d月22日 ¥260.00".format(m))
        for (m in 7..12) appendLine("2027年%02d月22日 ¥200.00".format(m))
        for (m in 1..9) appendLine("2028年%02d月22日 ¥200.00".format(m))
    }

    private fun acceptanceSummaryText(): String = """
        全部账单
        全部待还
        ¥4,560.05
        本期应还 ¥0.00
    """.trimIndent()

    /** 纯合成金额（与验收样例不同），验证算法不依赖任何具体金额。 */
    private fun syntheticFutureText(): String = buildString {
        appendLine("未来账单")
        appendLine("2026年12月22日 无需还款")
        appendLine("2027年01月22日 ¥100.00")
        for (m in 2..4) appendLine("2027年%02d月22日 ¥99.95".format(m))
        for (m in 5..10) appendLine("2027年%02d月22日 ¥50.00".format(m))
    }

    // ------------------------------------------------------------------ 真实京东版式（ReviewScan.java 转写，纯合成金额/无商户）

    /** 京东真实分组长图的一行：「N月待还」+「剩余待还X元，还款日N月22日」。 */
    private fun realRow(j: Int): String {
        val mo = if (j == 0) 12 else (j - 1) % 12 + 1
        val amt = when {
            j == 0 -> "0.00"
            j == 1 -> "260.05"
            j <= 6 -> "260.00"
            else -> "200.00"
        }
        return "${mo}月待还\n剩余待还${amt}元，还款日${mo}月22日\n"
    }

    /** 长图：2026-12 无需还款；2027 年 1–12 月；2028 年 1–9 月；底部重复 2028-02..09（同图重复行）。 */
    private fun realLongText(): String = buildString {
        append("全部待还账单\n待还账单 历史账单\n全部待还 (元)\n4,560.05\n")
        append("含未来账单待还余额（但不包含预授权冻结待扣款金额）\n2026年\n")
        append(realRow(0))
        for (j in 1..21) {
            if (j == 1) append("2027年\n")
            if (j == 13) append("2028年\n")
            append(realRow(j))
        }
        for (j in 14..21) append(realRow(j))
    }

    /** 汇总页：「N月D日待还 (元)」+ 记账周期噪声 + 下一行值；「全部待还账单 (元)」+ 下一行总额。 */
    private fun realBriefText(): String =
        "全部账单\n12月22日待还 (元) 记账周期 11.13-12.12\n无需还款\n1月22日待还 (元)\n260.05\n" +
            "全部待还账单 (元)\n4,560.05\n消费记录\n退款记录\n还款记录\n预授权记录"

    // ------------------------------------------------------------------ 验收样例

    @Test
    fun `acceptance future bills parse into 21 nonzero months and one zero month`() {
        val pages = JdBillParser.parsePages(listOf(acceptanceFutureText()), options)
        val page = pages.single()
        assertEquals(ScanPageKind.FUTURE_BILLS, page.kind)
        assertEquals(ScanProductHint.JD_BAITIAO, page.productHint)
        assertEquals(22, page.entries.size)
        assertEquals(1, page.entries.count { it.kind == ScanMonthKind.ZERO })
        assertEquals(21, page.entries.count { it.kind == ScanMonthKind.BILL })
        assertEquals("2026-12", page.entries.first { it.kind == ScanMonthKind.ZERO }.periodKey)
        assertEquals(26005L, page.entries.first { it.periodKey == "2027-01" }.amountCents)
        assertEquals(26000L, page.entries.first { it.periodKey == "2027-02" }.amountCents)
        assertEquals(26000L, page.entries.first { it.periodKey == "2027-06" }.amountCents)
        assertEquals(20000L, page.entries.first { it.periodKey == "2027-07" }.amountCents)
        assertEquals(20000L, page.entries.first { it.periodKey == "2028-09" }.amountCents)
        assertTrue(page.entries.all { it.dueDay == 22 })
        // 解析结果不含原始文本/商户；诊断只含计数/金额
        assertTrue(page.notes.none { it.contains("2027") })
    }

    @Test
    fun `acceptance summary and future pages merge to 4560_05 with 21 nonzero months`() {
        val merged = ScheduleMerger.mergeTexts(
            listOf(acceptanceSummaryText(), acceptanceFutureText()), options
        )
        assertEquals(listOf(456005L), merged.totalCandidates)
        assertEquals(listOf(0L), merged.currentDueCandidates)
        assertEquals(21, merged.nonzeroMonthCount)
        assertEquals(1, merged.zeroMonths.size)
        assertEquals("2026-12", merged.zeroMonths.single().periodKey)
        assertEquals(456005L, merged.monthSumCents)
        assertTrue(merged.conflicts.isEmpty())
        assertEquals(456005L, merged.parsedTotalCents)
        assertFalse(merged.totalConflict)
        val rows = merged.billMonths.associate { it.periodKey to it.amountCents }
        assertEquals(26005L, rows["2027-01"])
        assertEquals(26000L, rows["2027-02"])
        assertEquals(26000L, rows["2027-06"])
        assertEquals(20000L, rows["2027-07"])
        assertEquals(20000L, rows["2028-09"])
        assertEquals(21, rows.size)

        val verification = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertEquals(21, verification.rows.size)
        assertTrue(verification.rows.none { it.periodKey == "2026-12" })
        assertTrue(verification.canConfirm)
        assertEquals(456005L, verification.monthSumCents)
        assertEquals(0L, verification.unsplitCents)
        assertEquals(456005L, verification.baseTotalCents)
        assertEquals(0L, verification.newDebtCents) // 匹配已有白条：本次不新增欠款
        assertEquals(ScanCheckLevel.OK, verification.level)
        assertTrue(verification.checks.any { it.code == ScanCheckCode.TOTAL_MATCH })
        assertTrue(verification.checks.any { it.code == ScanCheckCode.EXISTING_MATCH })
        assertTrue(verification.checks.any { it.code == ScanCheckCode.ZERO_MONTHS })
    }

    @Test
    fun `long image bottom repeated months are deduped by year month`() {
        val text = acceptanceFutureText() +
            "2028年08月22日 ¥200.00\n" +
            "2028年09月22日 ¥200.00\n" +
            "2028年09月22日 ¥200.00\n"
        val pages = JdBillParser.parsePages(listOf(acceptanceSummaryText(), text), options)
        assertEquals(2, pages.size)
        assertEquals(25, pages[1].entries.size)
        val merged = ScheduleMerger.mergePages(pages, options)
        assertEquals(21, merged.nonzeroMonthCount)
        assertEquals(456005L, merged.monthSumCents)
        val sep = merged.months.first { it.periodKey == "2028-09" }
        assertEquals(20000L, sep.amountCents)
        assertEquals(3, sep.rawEntryCount)
        assertEquals(2, sep.duplicateRowsDropped)
        assertEquals(2, merged.months.first { it.periodKey == "2028-08" }.rawEntryCount)
        assertTrue(merged.notes.any { it.contains("已合并重复月份") })
        val verification = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertTrue(verification.canConfirm)
        assertTrue(verification.checks.any { it.code == ScanCheckCode.TOTAL_MATCH })
        assertTrue(verification.checks.any { it.code == ScanCheckCode.MONTHS_MERGED && it.level == ScanCheckLevel.OK })
    }

    // ------------------------------------------------------------------ 同月多行 / 重复

    @Test
    fun `same month different amounts on one page is a conflict not accumulated`() {
        val text = """
            未来账单
            2027年01月 100.00
            2027年01月 50.00
            2027年02月 30.00
        """.trimIndent()
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        val jan = merged.months.first { it.periodKey == "2027-01" }
        assertTrue("同月不同额必须冲突，不得相加", jan.conflict)
        assertEquals(listOf(5000L, 10000L), jan.candidates.map { it.amountCents })
        assertEquals(2, jan.rawEntryCount)
        assertEquals(0, jan.duplicateRowsDropped)
        assertEquals(3000L, merged.monthSumCents) // 仅 2027-02 的 30.00 确定；冲突月不计入
        assertFalse(merged.monthSumCents == 18000L)
        assertTrue(merged.notes.any { it.contains("出现不同金额") })
    }

    @Test
    fun `same month same amount repeated on one page is deduped not accumulated`() {
        val text = """
            未来账单
            2027年01月 100.00
            2027年01月 100.00
            2027年02月 30.18
        """.trimIndent()
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        val jan = merged.months.first { it.periodKey == "2027-01" }
        assertEquals(10000L, jan.amountCents)
        assertEquals(1, jan.duplicateRowsDropped)
        assertEquals(13018L, merged.monthSumCents)
    }

    // ------------------------------------------------------------------ 跨年 / 无年份

    @Test
    fun `yearless rows use year header and roll over across years`() {
        val text = """
            未来账单
            2027年
            1月22日 100.00
            2月22日 50.00
            12月22日 40.00
            1月22日 30.00
        """.trimIndent()
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertEquals(listOf("2027-01", "2027-02", "2027-12", "2028-01"), merged.billMonths.map { it.periodKey })
        assertEquals(listOf(10000L, 5000L, 4000L, 3000L), merged.billMonths.map { it.amountCents })
    }

    @Test
    fun `yearless rows use anchor year and rollover when page has no year context`() {
        val text = """
            未来账单
            12月22日 无需还款
            1月22日 260.05
            2月22日 260.00
        """.trimIndent()
        val merged = ScheduleMerger.mergeTexts(listOf(text), ScanParseOptions(anchorYear = 2026, anchorMonth = 12))
        assertEquals(listOf("2026-12", "2027-01", "2027-02"), merged.months.map { it.periodKey })
        assertEquals(26005L + 26000L, merged.monthSumCents)
    }

    @Test
    fun `yearless rows without any year context are ignored and reported not guessed`() {
        val text = """
            未来账单
            1月22日 260.05
            2月22日 260.00
        """.trimIndent()
        val pages = JdBillParser.parsePages(listOf(text), ScanParseOptions())
        assertTrue(pages.single().entries.isEmpty())
        val merged = ScheduleMerger.mergePages(pages, ScanParseOptions())
        assertTrue(merged.months.isEmpty())
        val verification = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertFalse(verification.canConfirm)
        assertTrue(verification.checks.any { it.code == ScanCheckCode.NO_ROWS && it.level == ScanCheckLevel.BLOCK })
        assertTrue(verification.checks.any { it.code == ScanCheckCode.MISSING_YEAR_IGNORED })
        assertEquals(0L, verification.newDebtCents)
    }

    // ------------------------------------------------------------------ 多图

    @Test
    fun `overlapping multi images with same month amounts are deduped`() {
        val pageA = "未来账单\n2027年01月22日 ¥260.05\n2027年02月22日 ¥260.00"
        val pageB = "未来账单\n2027年02月22日 ¥260.00\n2027年03月22日 ¥260.00"
        val merged = ScheduleMerger.mergeTexts(listOf(pageA, pageB), options)
        assertEquals(listOf("2027-01", "2027-02", "2027-03"), merged.billMonths.map { it.periodKey })
        assertEquals(listOf(26005L, 26000L, 26000L), merged.billMonths.map { it.amountCents })
        assertEquals(2, merged.months.first { it.periodKey == "2027-02" }.rawEntryCount)
        assertEquals(1, merged.months.first { it.periodKey == "2027-02" }.duplicateRowsDropped)
        assertEquals(1, merged.months.first { it.periodKey == "2027-01" }.rawEntryCount)
        assertEquals(78005L, merged.monthSumCents)
        assertEquals(listOf(0, 1), merged.months.first { it.periodKey == "2027-02" }.pages)
    }

    @Test
    fun `same month different amounts across images is a conflict requiring manual choice`() {
        val pageA = "未来账单\n2027年01月22日 ¥260.05\n2027年02月22日 ¥260.00"
        val pageB = "未来账单\n2027年01月22日 ¥260.00\n2027年02月22日 ¥260.01\n2027年03月22日 ¥100.00"
        val merged = ScheduleMerger.mergeTexts(listOf(pageA, pageB), options)
        assertEquals(2, merged.conflicts.size)
        val jan = merged.months.first { it.periodKey == "2027-01" }
        assertTrue(jan.conflict)
        assertEquals(listOf(26000L, 26005L), jan.candidates.map { it.amountCents })
        assertEquals(0L, jan.amountCents)
        assertEquals(listOf(0, 1), jan.pages)
        assertTrue(merged.months.first { it.periodKey == "2027-03" }.isBill)

        val blocked = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertFalse(blocked.canConfirm)
        assertTrue(blocked.checks.any { it.code == ScanCheckCode.CONFLICT_MONTHS && it.level == ScanCheckLevel.BLOCK })
        assertEquals(2, blocked.conflictCount)

        val resolved = ScheduleMerger.resolveMonthConflicts(merged, mapOf("2027-01" to 26005L, "2027-02" to 26000L))
        assertTrue(resolved.conflicts.isEmpty())
        val janResolved = resolved.months.first { it.periodKey == "2027-01" }
        assertFalse(janResolved.conflict)
        assertTrue(janResolved.resolvedByUser)
        assertEquals(26005L, janResolved.amountCents)
        val ok = ScheduleVerifier.verify(resolved, existingDebtCents = 456005L)
        assertFalse(ok.canConfirm)
        assertNotNull(ok.incompleteReason)
        assertTrue(ScheduleVerifier.verify(resolved, existingDebtCents = 62005L, overrideTotalCents = 62005L).canConfirm)
        assertEquals(26005L + 26000L + 10000L, ok.monthSumCents)
        assertEquals(
            listOf(ScanRow("2027-01", 26005L), ScanRow("2027-02", 26000L), ScanRow("2027-03", 10000L)),
            ok.rows
        )
    }

    @Test
    fun `zero marker versus positive bill for same month is a conflict not silently added`() {
        val pageA = "未来账单\n2026年12月22日 无需还款\n2027年01月22日 ¥100.00"
        val pageB = "未来账单\n2026年12月22日 ¥200.00\n2027年01月22日 ¥100.00"
        val merged = ScheduleMerger.mergeTexts(listOf(pageA, pageB), options)
        val dec = merged.months.first { it.periodKey == "2026-12" }
        assertTrue(dec.conflict)
        assertEquals(listOf(0L, 20000L), dec.candidates.map { it.amountCents })
        val jan = merged.months.first { it.periodKey == "2027-01" }
        assertFalse(jan.conflict)
        assertEquals(10000L, jan.amountCents)
        assertEquals(2, jan.rawEntryCount)
        // 选择 0 后该月成为无需还款月，不进入导入行
        val resolved = ScheduleMerger.resolveMonthConflicts(merged, mapOf("2026-12" to 0L))
        assertTrue(resolved.months.first { it.periodKey == "2026-12" }.isZero)
        assertEquals(1, resolved.zeroMonths.size)
    }

    // ------------------------------------------------------------------ 消费明细 / 退款 / 负数

    @Test
    fun `consumption detail never adds debt and full refund rows are excluded`() {
        val detail = """
            消费记录
            2026年11月15日 某日用商品 ¥59.90 已退
            2026年11月16日 某服饰商品 ¥360.05 退款 ¥133.60
            2026年11月18日 某小商品 ¥21.00 全退
        """.trimIndent()
        val pages = JdBillParser.parsePages(listOf(detail), options)
        val page = pages.single()
        assertEquals(ScanPageKind.CONSUMPTION_DETAIL, page.kind)
        assertTrue(page.entries.isEmpty()) // 消费明细不产生待还月份
        assertEquals(3, page.refunds.size)
        // 59.90（已退整行）+ 133.60（退款金额，而非商品原价 360.05）+ 21.00（全退）
        assertEquals(5990L + 13360L + 2100L, page.refunds.sumOf { it.amountCents })
        assertTrue(page.refunds.any { it.fullRefund })
        val merged = ScheduleMerger.mergePages(pages, options)
        assertTrue(merged.months.isEmpty())
        assertEquals(21450L, merged.refundPendingCents)
        assertEquals(1, merged.fullRefundCount)
        val verification = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertFalse(verification.canConfirm)
        assertEquals(0L, verification.newDebtCents)
        assertEquals(456005L, verification.existingDebtCents)
        assertTrue(verification.checks.any { it.code == ScanCheckCode.CONSUMPTION_NOT_ADDED })
        assertTrue(verification.checks.any { it.code == ScanCheckCode.REFUND_NOT_NETTED })
        assertTrue(verification.checks.any { it.code == ScanCheckCode.NO_ROWS })
        assertEquals(0L, verification.monthSumCents)
    }

    @Test
    fun `negative month rows and refund tags are recorded but never netted from owed months`() {
        val text = """
            未来账单
            2027年03月22日 ¥200.00
            2027年03月22日 -¥60.00
            2027年04月22日 ¥200.00 已退
            2027年05月22日 ¥200.00
        """.trimIndent()
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertEquals(20000L, merged.months.first { it.periodKey == "2027-03" }.amountCents)
        assertNull(merged.months.firstOrNull { it.periodKey == "2027-04" && it.isBill })
        assertEquals(20000L, merged.months.first { it.periodKey == "2027-05" }.amountCents)
        assertEquals(2, merged.refunds.size)
        assertEquals(6000L + 20000L, merged.refundPendingCents)
        val verification = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertEquals(20000L * 2, verification.monthSumCents)
        assertTrue(verification.checks.any { it.code == ScanCheckCode.REFUND_NOT_NETTED })
        assertFalse(verification.canConfirm)
        assertNotNull(verification.incompleteReason)
        assertTrue(ScheduleVerifier.verify(merged, existingDebtCents = 40000L).canConfirm)
    }

    // ------------------------------------------------------------------ 汇总页

    @Test
    fun `summary page parses total and current due without month rows`() {
        val page = JdBillParser.parsePages(listOf(acceptanceSummaryText()), options).single()
        assertEquals(ScanPageKind.SUMMARY, page.kind)
        assertEquals(listOf(456005L), page.totalCandidates)
        assertEquals(listOf(0L), page.currentDueCandidates)
        assertTrue(page.entries.isEmpty())
    }

    @Test
    fun `summary page with title then big number then current due`() {
        val text = "全部账单\n¥4,560.05\n本期应还\n¥0.00"
        val page = JdBillParser.parsePages(listOf(text), options).single()
        assertEquals(listOf(456005L), page.totalCandidates)
        assertEquals(listOf(0L), page.currentDueCandidates)
    }

    @Test
    fun `two different summary totals are a total conflict until user chooses`() {
        val summary = "全部账单\n全部待还 ¥4,560.05\n全部待还 ¥4,800.00"
        val merged = ScheduleMerger.mergeTexts(listOf(summary, acceptanceFutureText()), options)
        assertEquals(listOf(456005L, 480000L), merged.totalCandidates)
        assertTrue(merged.totalConflict)
        assertNull(merged.parsedTotalCents)
        val blocked = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertFalse(blocked.canConfirm)
        assertTrue(blocked.checks.any { it.code == ScanCheckCode.TOTAL_CONFLICT && it.level == ScanCheckLevel.BLOCK })
        val chosen = ScheduleVerifier.verify(merged, existingDebtCents = 456005L, overrideTotalCents = 456005L)
        assertTrue(chosen.canConfirm)
        assertFalse(chosen.totalConflict)
        assertEquals(456005L, chosen.chosenTotalCents)
        assertTrue(chosen.checks.any { it.code == ScanCheckCode.EXISTING_MATCH })
    }

    @Test
    fun `detail OCR variants recover independent equal instalments across a year boundary`() {
        val merged = ScheduleMerger.mergeTexts(listOf("""
            全部侍还(元)
            60.00
            2027年
            12月侍还
            剩余传还20.00元,还款日12月22日
            2028年
            1月侍还
            |利余传还20.00元,还款日1月22日
            2月待还
            剩余侍还20.00元,还款日2月22 日|
            2月待还
            剩余待还20.00元,还款日2月22日
        """.trimIndent()), options)
        assertEquals(listOf("2027-12", "2028-01", "2028-02"), merged.billMonths.map { it.periodKey })
        assertEquals(6000L, merged.monthSumCents)
        assertTrue(ScheduleVerifier.verify(merged, fromScreenshot = true).canConfirm)
        assertFalse(ScheduleVerifier.verify(merged.copy(totalCandidates = emptyList()), fromScreenshot = true).canConfirm)
    }

    @Test
    fun `screenshot distinguishes an unseen month from explicit zero even at equal total`() {
        val gap = "全部待还 20.00\n未来账单\n2027年12月22日 10.00\n2028年02月22日 10.00"
        val incomplete = ScheduleMerger.mergeTexts(listOf(gap), options)
        val rejected = ScheduleVerifier.verify(incomplete, fromScreenshot = true)
        assertFalse(rejected.canConfirm)
        assertTrue(rejected.incompleteReason!!.contains("2028年1月"))
        val complete = ScheduleMerger.mergeTexts(
            listOf(gap, "未来账单\n2028年01月22日 无需还款"), options
        )
        val verified = ScheduleVerifier.verify(complete, fromScreenshot = true)
        assertTrue(verified.canConfirm)
        assertEquals(2, verified.rows.size)
        assertEquals(1, verified.zeroMonthCount)
    }

    @Test
    fun `missing months preserve unsplit balance relative to existing debt`() {
        val partialFuture = buildString {
            appendLine("未来账单")
            appendLine("2027年01月22日 ¥260.05")
            for (m in 2..6) appendLine("2027年%02d月22日 ¥260.00".format(m))
        }
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), partialFuture), options)
        val expectedSum = 26005L + 26000L * 5
        assertEquals(6, merged.nonzeroMonthCount)
        assertEquals(expectedSum, merged.monthSumCents)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertFalse(v.canConfirm)
        assertEquals(456005L, v.baseTotalCents)
        assertEquals(456005L - expectedSum, v.unsplitCents)
        assertEquals(1, v.checks.count { it.code == ScanCheckCode.TOTAL_UNSPLIT })
        assertTrue(v.checks.any { it.code == ScanCheckCode.TOTAL_UNSPLIT && it.level == ScanCheckLevel.WARN })
        assertTrue(v.checks.any { it.code == ScanCheckCode.EXISTING_MATCH })
        assertEquals(6, v.rows.size)
    }

    // ------------------------------------------------------------------ 现有欠款验算

    @Test
    fun `existing debt higher than parsed total warns and keeps gap as unsplit`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 500000L)
        assertTrue(v.canConfirm)
        assertEquals(500000L, v.baseTotalCents)
        assertEquals(500000L - 456005L, v.unsplitCents)
        assertEquals(500000L - 456005L, v.existingVsParsedDiffCents)
        assertTrue(v.checks.any { it.code == ScanCheckCode.EXISTING_HIGHER && it.level == ScanCheckLevel.WARN })
        assertTrue(v.checks.any { it.code == ScanCheckCode.TOTAL_MATCH })
        assertEquals(0L, v.newDebtCents)
    }

    @Test
    fun `incomplete screenshot blocked even when existing debt exceeds parsed months`() {
        // 缺页场景：截图全部待还 4560.05 高于现有欠款 3000.00，但月份合计 1648.97 ≤ 3000.00，可导入且只解释已有欠款
        val partialFuture = buildString {
            appendLine("未来账单")
            appendLine("2027年01月22日 ¥260.05")
            for (m in 2..6) appendLine("2027年%02d月22日 ¥260.00".format(m))
        }
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), partialFuture), options)
        val monthSum = 26005L + 26000L * 5
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 300000L)
        assertFalse(v.canConfirm)
        assertEquals(300000L, v.baseTotalCents)
        assertEquals(300000L - monthSum, v.unsplitCents)
        assertEquals(300000L - 456005L, v.existingVsParsedDiffCents)
        assertTrue(v.checks.any { it.code == ScanCheckCode.EXISTING_LOWER && it.level == ScanCheckLevel.WARN })
        assertEquals(0L, v.newDebtCents)
    }

    @Test
    fun `months exceeding existing debt blocks confirmation - never writes`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 100000L)
        assertFalse(v.canConfirm)
        assertTrue(v.monthSumOverTotal)
        assertTrue(v.checks.any { it.code == ScanCheckCode.MONTHS_OVER_TOTAL && it.level == ScanCheckLevel.BLOCK })
        assertTrue(v.checks.any { it.code == ScanCheckCode.EXISTING_LOWER })
        assertEquals(0L, v.newDebtCents)
    }

    @Test
    fun `no existing product computes new debt from parsed total`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = null)
        assertTrue(v.canConfirm)
        assertEquals(456005L, v.baseTotalCents)
        assertEquals(456005L, v.newDebtCents)
        assertNull(v.existingDebtCents)
        assertTrue(v.checks.any { it.code == ScanCheckCode.NEW_PRODUCT })
        assertEquals(ScanCheckLevel.OK, v.level)
    }

    @Test
    fun `no summary total uses existing debt when matched and month sum when new`() {
        val merged = ScheduleMerger.mergeTexts(listOf(syntheticFutureText()), options)
        assertTrue(merged.totalCandidates.isEmpty())
        val matched = ScheduleVerifier.verify(merged, existingDebtCents = 500000L)
        assertFalse(matched.canConfirm)
        assertEquals(500000L, matched.baseTotalCents)
        assertEquals(500000L - merged.monthSumCents, matched.unsplitCents)
        assertTrue(matched.checks.any { it.code == ScanCheckCode.NO_TOTAL_USE_EXISTING })
        val fresh = ScheduleVerifier.verify(merged, existingDebtCents = null)
        assertTrue(fresh.canConfirm)
        assertEquals(merged.monthSumCents, fresh.baseTotalCents)
        assertEquals(merged.monthSumCents, fresh.newDebtCents)
        assertTrue(fresh.checks.any { it.code == ScanCheckCode.NO_TOTAL_USE_MONTHS })
    }

    // ------------------------------------------------------------------ 手填共用流程

    @Test
    fun `manual rows accumulate same month and share verification`() {
        val manual = "全部待还 150.00\n2027-01 100.00\n2027-01 20.00\n2027-02 30.00"
        val merged = ScheduleMerger.parseManual(manual, options)
        assertEquals(listOf(15000L), merged.totalCandidates)
        val jan = merged.months.first { it.periodKey == "2027-01" }
        assertEquals(12000L, jan.amountCents)
        assertEquals(2, jan.rawEntryCount)
        assertEquals(15000L, merged.monthSumCents)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = null)
        assertTrue(v.canConfirm)
        assertEquals(15000L, v.newDebtCents)
        assertEquals(listOf(ScanRow("2027-01", 12000L), ScanRow("2027-02", 3000L)), v.rows)
        assertTrue(v.checks.any { it.code == ScanCheckCode.TOTAL_MATCH })
    }

    @Test
    fun `manual supports chinese month format integers and zero month`() {
        val manual = "2026年12月 0\n2027年1月 100\n2027-02-22 50.5\n"
        val merged = ScheduleMerger.parseManual(manual, options)
        assertEquals(listOf("2026-12", "2027-01", "2027-02"), merged.months.map { it.periodKey })
        assertEquals(1, merged.zeroMonths.size)
        assertEquals(10000L, merged.months.first { it.periodKey == "2027-01" }.amountCents)
        assertEquals(5050L, merged.months.first { it.periodKey == "2027-02" }.amountCents)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = null)
        assertTrue(v.canConfirm)
        assertEquals(15050L, v.newDebtCents)
        assertEquals(2, v.nonzeroMonthCount)
    }

    @Test
    fun `manual garbage yields blocking no rows and keeps existing debt untouched`() {
        val merged = ScheduleMerger.parseManual("hello world\nnot a bill", options)
        assertTrue(merged.months.isEmpty())
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertFalse(v.canConfirm)
        assertTrue(v.checks.any { it.code == ScanCheckCode.NO_ROWS && it.level == ScanCheckLevel.BLOCK })
        assertEquals(456005L, v.existingDebtCents)
    }

    @Test fun manualReviewKeepsDatesAndRequiresAnAmountOnEveryLine() {
        val prior = ScheduleMerger.mergeTexts(listOf("花呗\n全部待还 125\n2027年1月8日 125.00"), options)
        val text = "全部待还 125.00\n2026年12月 0；2027-01 100;2027-01 25.00"
        val draft = readManualSchedule(text, options, prior)
        assertEquals(ScanProductHint.HUABEI, draft.productHint)
        assertEquals(8, draft.billMonths.single().dueDay)
        assertEquals(12500L, draft.parsedTotalCents)
        assertEquals(12500L, draft.monthSumCents)
        assertEquals(1, draft.zeroMonths.size)
        assertNull(readManualSchedule("2027-01-22 50.5", options).productHint)
        assertEquals(22, readManualSchedule("2027-01-22 50.5", options).billMonths.single().dueDay)
        for (invalid in listOf("2027-01", "2027年1月", "2027-01 1.235", "2027-01 -1", "2027-01 12x",
            "2027-01-22", "2027-13 23", "2027-01 1.23 2.34")) {
            assertTrue(invalid, runCatching { readManualSchedule("2026-12 12\n$invalid\n2027-02 20", options) }.isFailure)
        }
    }

    @Test fun manualEditCannotLoseConflictingTotals() {
        val draft = ScanMergeResult(totalCandidates = listOf(100L, 200L))
        assertTrue(runCatching { readManualSchedule("2027-02 1.00", options, draft) }.isFailure)
        assertEquals(100L, readManualSchedule("2027-02 1.00\n全部待还 1.00", options, draft).parsedTotalCents)
    }

    // ------------------------------------------------------------------ 账户匹配

    private val products = listOf(
        ScanProductRef(1, "花呗", "HUABEI", 18500L, 10),
        ScanProductRef(2, "白条", "BAITIAO", 456005L, 22),
        ScanProductRef(3, "京东白条", "BAITIAO", 0L, 22)
    )

    @Test
    fun `product match does not pick first among similar accounts`() {
        val ambiguous = ScanProductMatcher.match(products, ScanProductHint.JD_BAITIAO, null)
        assertTrue(ambiguous.ambiguous)
        assertNull(ambiguous.selected)
        assertEquals(2, ambiguous.candidates.size)

        val chosen = ScanProductMatcher.match(products, ScanProductHint.JD_BAITIAO, preferredId = 2)
        assertFalse(chosen.ambiguous)
        assertEquals(2L, chosen.selected?.accountId)
        assertEquals(456005L, chosen.selected?.debtCents)

        val hua = ScanProductMatcher.match(products, ScanProductHint.HUABEI, null)
        assertFalse(hua.ambiguous)
        assertEquals(1L, hua.selected?.accountId)
        assertEquals(18500L, hua.selected?.debtCents)
    }

    @Test
    fun `product match single candidate and no candidates`() {
        val single = ScanProductMatcher.match(products.take(1), ScanProductHint.HUABEI, null)
        assertFalse(single.ambiguous)
        assertEquals(1L, single.selected?.accountId)
        val none = ScanProductMatcher.match(listOf(products[0]), ScanProductHint.JD_BAITIAO, null)
        assertTrue(none.candidates.isEmpty())
        assertNull(none.selected)
        assertFalse(none.ambiguous)
    }

    @Test
    fun `product name wins over stale profile type`() {
        val staleProfiles = listOf(
            ScanProductRef(10, "京东白条", "HUABEI", 10000L, 22),
            ScanProductRef(11, "花呗", "CUSTOM", 20000L, 10)
        )

        val match = ScanProductMatcher.match(staleProfiles, ScanProductHint.HUABEI, null)

        assertEquals(11L, match.selected?.accountId)
        assertEquals(listOf(11L), match.candidates.map { it.accountId })
        assertFalse(match.ambiguous)
    }

    @Test
    fun `contradictory typed account is not silently selected`() {
        val staleOnly = listOf(ScanProductRef(10, "京东白条", "HUABEI", 10000L, 22))

        val match = ScanProductMatcher.match(staleOnly, ScanProductHint.HUABEI, null)

        assertNull(match.selected)
        assertTrue(match.candidates.isEmpty())
        assertFalse(match.ambiguous)
    }

    // ------------------------------------------------------------------ 预览：已一致/差异/校正/新增（M6.1）

    private fun fullVerification(existingDebt: Long? = 456005L): ScanVerification =
        ScheduleVerifier.verify(
            ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options),
            existingDebtCents = existingDebt
        )

    private fun otherMonth(
        key: String,
        amountCents: Long,
        dueDay: Int? = 22,
        sourceAmounts: List<Long> = listOf(amountCents),
        canCorrect: Boolean = true,
        reason: String? = null,
        label: String = "1 笔分期 · 相机"
    ): ScanExistingMonth = ScanExistingMonth(
        periodKey = key,
        amountCents = amountCents,
        sourceCount = sourceAmounts.size,
        sourceLabel = label,
        dueDays = dueDay?.let { listOf(it) } ?: emptyList(),
        dueDay = dueDay,
        dueDayConsistent = dueDay != null,
        canCorrect = canCorrect,
        cannotCorrectReason = reason,
        sourceAmountsCents = sourceAmounts
    )

    private fun allOther(cameraOnly: Boolean = false): Map<String, ScanExistingMonth> =
        fullVerification().rows.associate { row ->
            row.periodKey to otherMonth(row.periodKey, if (cameraOnly) 20000L else row.amountCents)
        }

    @Test
    fun `preview with no existing schedule marks all months new and new debt only when creating product`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = null)
        val p = ScanPreviewBuilder.build(merged, v, existing = null, existingDebtCents = null)
        assertEquals(21, p.newCount)
        assertEquals(0, p.replaceCount)
        assertEquals(0, p.sameCount)
        assertEquals(0, p.matchedCount)
        assertEquals(0, p.diffCount)
        assertEquals(21, p.importRows.size)
        assertEquals(456005L, p.newDebtCents)
        assertEquals(0L, p.newTodaySpendCents)
        assertEquals(0L, p.cashChangeCents)
        assertFalse(p.predictedConflict)
        assertFalse(p.duplicatePredicted)
        assertFalse(p.blocked)
        assertTrue(p.hasChanges)
        assertFalse(p.noWrite)
    }

    @Test
    fun `preview against prior imported schedule shows same duplicate prediction and no write`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = fullVerification()
        val priorMonths = merged.billMonths.associate { it.periodKey to it.amountCents }
        val existing = ScanExistingSchedule(importedPlanId = 7L, importedMonths = priorMonths)
        val p = ScanPreviewBuilder.build(merged, v, existing, 456005L)
        assertEquals(21, p.sameCount)
        assertEquals(0, p.newCount)
        assertEquals(0, p.replaceCount)
        assertEquals(0, p.matchedCount)
        assertEquals(0, p.diffCount)
        assertTrue(p.removedPriorMonths.isEmpty())
        assertTrue(p.duplicatePredicted)
        assertEquals(7L, p.priorImportedPlanId)
        assertEquals(0L, p.newDebtCents)
        assertFalse(p.predictedConflict)
        assertTrue("全部已存在 → 无需写入", p.noWrite)
        assertFalse(p.hasChanges)
    }

    @Test
    fun `preview against prior imported schedule shows replace and removed months`() {
        val merged = ScheduleMerger.mergeTexts(
            listOf("全部账单\n全部待还 ¥374.87", "未来账单\n2027年01月22日 ¥260.05\n2027年02月22日 ¥100.00"),
            options
        )
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 37487L)
        val existing = ScanExistingSchedule(
            importedPlanId = 9L,
            importedMonths = mapOf("2026-11" to 10000L, "2027-01" to 26005L, "2027-02" to 9000L)
        )
        val p = ScanPreviewBuilder.build(merged, v, existing, 37487L)
        assertEquals(1, p.sameCount) // 2027-01
        assertEquals(1, p.replaceCount) // 2027-02 9000 → 10000
        assertEquals(0, p.newCount)
        assertEquals(listOf("2026-11"), p.removedPriorMonths)
        assertFalse(p.duplicatePredicted)
        assertEquals(9L, p.priorImportedPlanId)
        assertEquals(2, p.importRows.size)
        assertTrue(p.hasChanges)
        assertFalse(p.noWrite)
        assertFalse(p.blocked)
    }

    @Test
    fun `preview marks existing non-import obligations matched as zero write and no conflict`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = fullVerification(existingDebt = 456005L)
        val existing = ScanExistingSchedule(otherMonths = allOther())
        val p = ScanPreviewBuilder.build(merged, v, existing, 456005L, targetDueDay = 22)
        assertEquals(21, p.matchedCount)
        assertEquals(0, p.diffCount)
        assertEquals(0, p.newCount)
        assertEquals(0, p.keepCount)
        assertEquals(0, p.correctCount)
        assertTrue(p.allMatched)
        assertTrue("全部与现有排期一致 → 零写入", p.noWrite)
        assertFalse(p.hasChanges)
        assertFalse(p.blocked)
        assertFalse(p.predictedConflict)
        assertTrue(p.importRows.isEmpty())
        assertTrue(p.rows.all { it.status == ScanPreviewStatus.MATCHED && it.existingAmountCents == it.amountCents })
        assertTrue(p.rows.all { it.sourceLabel == "1 笔分期 · 相机" })
    }

    @Test
    fun `preview marks differing existing obligations as diff keep by default and allows correct`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = fullVerification(existingDebt = 456005L)
        val existing = ScanExistingSchedule(otherMonths = allOther(cameraOnly = true))
        val keep = ScanPreviewBuilder.build(merged, v, existing, 456005L, targetDueDay = 22)
        assertEquals(15, keep.matchedCount)
        assertEquals(6, keep.diffCount)
        assertEquals(6, keep.keepCount)
        assertEquals(0, keep.correctCount)
        assertEquals(0, keep.newCount)
        assertTrue("仅保留现有且无新增 → 无需写入", keep.noWrite)
        assertFalse(keep.hasChanges)
        assertFalse(keep.blocked)
        assertFalse(keep.predictedConflict)
        assertEquals(6, keep.diffMonths.size)
        val jan = keep.rows.first { it.periodKey == "2027-01" }
        assertEquals(ScanPreviewStatus.DIFF, jan.status)
        assertEquals(20000L, jan.existingAmountCents)
        assertEquals(26005L, jan.amountCents)
        assertEquals(22, jan.existingDueDay)
        assertEquals(22, jan.targetDueDay)
        assertTrue(jan.canCorrect)
        assertEquals(ScanDiffAction.KEEP, jan.action)

        val actions = keep.diffMonths.associateWith { ScanDiffAction.CORRECT }
        val correct = ScanPreviewBuilder.build(merged, v, existing, 456005L, targetDueDay = 22, diffActions = actions)
        assertEquals(15, correct.matchedCount)
        assertEquals(6, correct.diffCount)
        assertEquals(6, correct.correctCount)
        assertEquals(0, correct.keepCount)
        assertEquals(0, correct.newCount)
        assertTrue("仅校正不新增聚合行", correct.importRows.isEmpty())
        assertTrue(correct.hasChanges)
        assertFalse(correct.noWrite)
        assertFalse(correct.blocked)
        assertFalse(correct.predictedConflict)
        assertEquals(actions, correct.diffActions)
        assertTrue(correct.rows.filter { it.status == ScanPreviewStatus.DIFF }.all { it.action == ScanDiffAction.CORRECT })
    }

    @Test
    fun `preview blocks correct when existing obligation cannot be corrected in place`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = fullVerification(existingDebt = 456005L)
        val other = mapOf(
            "2027-01" to otherMonth("2027-01", 20000L, canCorrect = false, reason = "该期已有还款，不能原地校正")
        )
        val existing = ScanExistingSchedule(otherMonths = other)
        val p = ScanPreviewBuilder.build(
            merged, v, existing, 456005L, targetDueDay = 22,
            diffActions = mapOf("2027-01" to ScanDiffAction.CORRECT)
        )
        assertEquals(1, p.diffCount)
        assertEquals(1, p.correctCount)
        assertEquals(20, p.newCount)
        assertTrue(p.blocked)
        assertFalse(p.noWrite)
        assertTrue(p.hasChanges)
        assertEquals(1, p.blockedReasons.size)
        assertTrue(p.blockedReasons.single().contains("无法原地校正"))
        val jan = p.rows.first { it.periodKey == "2027-01" }
        assertFalse(jan.canCorrect)
        assertEquals(ScanDiffAction.CORRECT, jan.action)
        assertTrue(jan.cannotCorrectReason?.contains("已有还款") == true)
    }

    @Test
    fun `preview blocks correct when last source cannot absorb target amount`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = fullVerification(existingDebt = 456005L)
        val other = mapOf(
            "2027-01" to otherMonth(
                "2027-01", 35000L, sourceAmounts = listOf(30000L, 5000L), label = "2 笔分期 · 相机+示例外套"
            )
        )
        val existing = ScanExistingSchedule(otherMonths = other)
        val p = ScanPreviewBuilder.build(
            merged, v, existing, 456005L, targetDueDay = 22,
            diffActions = mapOf("2027-01" to ScanDiffAction.CORRECT)
        )
        val jan = p.rows.first { it.periodKey == "2027-01" }
        assertFalse(jan.canCorrect)
        assertTrue(jan.cannotCorrectReason?.contains("最后来源金额不足") == true)
        assertTrue(p.blocked)
        assertTrue(p.blockedReasons.single().contains("无法原地校正"))
    }

    @Test
    fun `preview treats same amount but different due day as diff not matched`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceSummaryText(), acceptanceFutureText()), options)
        val v = fullVerification(existingDebt = 456005L)
        val existing = ScanExistingSchedule(
            otherMonths = mapOf("2027-01" to otherMonth("2027-01", 26005L, dueDay = 15))
        )
        val p = ScanPreviewBuilder.build(merged, v, existing, 456005L, targetDueDay = 22)
        val jan = p.rows.first { it.periodKey == "2027-01" }
        assertEquals(ScanPreviewStatus.DIFF, jan.status)
        assertEquals(15, jan.existingDueDay)
        assertEquals(22, jan.targetDueDay)
        assertTrue(jan.canCorrect)
        assertEquals(1, p.diffCount)
        assertEquals(1, p.keepCount)
        assertEquals(20, p.newCount)
        assertFalse(p.noWrite)
        assertFalse(p.blocked)
    }

    @Test
    fun `preview predicts conflict when other obligations plus schedule exceed debt`() {
        val merged = ScheduleMerger.mergeTexts(
            listOf("未来账单\n2027年01月22日 ¥100.00\n2027年02月22日 ¥100.00"), options
        )
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 25000L)
        val existing = ScanExistingSchedule(
            otherMonths = mapOf("2027-05" to otherMonth("2027-05", 20000L))
        )
        val p = ScanPreviewBuilder.build(merged, v, existing, 25000L, targetDueDay = 22)
        assertEquals(2, p.newCount)
        assertFalse(p.blocked)
        assertTrue(p.predictedConflict)
        assertTrue(p.predictedConflictMessage.contains("超过现有欠款"))
        assertEquals(listOf("2027-05"), p.otherObligationMonths)
    }

    // ------------------------------------------------------------------ 常见 OCR 版式

    @Test
    fun `month label and amount on separate lines are paired`() {
        val text = """
            未来账单
            2027年1月
            22日
            260.05
            2027年2月
            ¥260.00
            2027年3月
            260.00
        """.trimIndent()
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertEquals(listOf("2027-01", "2027-02", "2027-03"), merged.billMonths.map { it.periodKey })
        assertEquals(listOf(26005L, 26000L, 26000L), merged.billMonths.map { it.amountCents })
        assertTrue(merged.billMonths.all { it.dueDay == 22 })
    }

    @Test
    fun `two columns on one ocr line are split`() {
        val text = "未来账单\n2027年1月22日 ¥100.00 2027年2月22日 ¥200.00\n"
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertEquals(
            listOf("2027-01" to 10000L, "2027-02" to 20000L),
            merged.billMonths.map { it.periodKey to it.amountCents }
        )
    }

    @Test
    fun `iso dates and comma amounts parse`() {
        val text = "未来账单\n2027-01-22 ¥1,234.56\n2027-02 ¥2,000\n"
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertEquals(listOf(123456L, 200000L), merged.billMonths.map { it.amountCents })
    }

    @Test
    fun `summary title followed by rows without separate total uses month rows`() {
        val text = "全部账单\n2027年01月22日 ¥100.00\n2027年02月22日 ¥200.00"
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertTrue(merged.totalCandidates.isEmpty())
        assertEquals(30000L, merged.monthSumCents)
        val v = ScheduleVerifier.verify(merged, existingDebtCents = null)
        assertTrue(v.canConfirm)
        assertEquals(30000L, v.newDebtCents)
    }

    // ------------------------------------------------------------------ ReviewScan 8 组真实京东版式（M6.1 P0）

    @Test
    fun `review real JD long layout parses 21 nonzero months with total and dedupes bottom repeats`() {
        val merged = ScheduleMerger.mergeTexts(listOf(realLongText()), options)
        assertEquals(listOf(456005L), merged.totalCandidates)
        assertEquals(0, merged.conflicts.size)
        assertEquals(21, merged.nonzeroMonthCount)
        assertEquals(456005L, merged.monthSumCents)
        val months = merged.billMonths.associate { it.periodKey to it.amountCents }
        assertEquals(21, months.size)
        assertEquals(26005L, months["2027-01"])
        for (m in 2..6) assertEquals(26000L, months["2027-%02d".format(m)])
        for (m in 7..12) assertEquals(20000L, months["2027-%02d".format(m)])
        for (m in 1..9) assertEquals(20000L, months["2028-%02d".format(m)])
        val zero = merged.months.first { it.periodKey == "2026-12" }
        assertTrue(zero.isZero)
        assertTrue(merged.billMonths.all { it.dueDay == 22 })
        // 底部重复：2028-02..09 各有 2 行同额 → 去重 1 行；2028-01 只有 1 行
        for (m in 2..9) {
            assertEquals(2, merged.months.first { it.periodKey == "2028-%02d".format(m) }.rawEntryCount)
            assertEquals(1, merged.months.first { it.periodKey == "2028-%02d".format(m) }.duplicateRowsDropped)
        }
        assertEquals(1, merged.months.first { it.periodKey == "2028-01" }.rawEntryCount)
        assertEquals(0, merged.months.first { it.periodKey == "2027-01" }.duplicateRowsDropped)
    }

    @Test
    fun `review real JD brief layout parses zero month one bill and total without treating total as month`() {
        val merged = ScheduleMerger.mergeTexts(listOf(realBriefText()), options)
        assertEquals(listOf(456005L), merged.totalCandidates)
        assertEquals(0, merged.conflicts.size)
        assertEquals(1, merged.nonzeroMonthCount)
        assertEquals(26005L, merged.months.first { it.periodKey == "2027-01" }.amountCents)
        // 2026-12 在 brief 中被识别为无需还款（若个别 OCR 缺失则允许不含该月）
        val dec = merged.months.firstOrNull { it.periodKey == "2026-12" }
        assertTrue(dec == null || dec.isZero)
        // 汇总页只有 1 月待还 260.05 有金额；全部待还 4560.05 是总额，不是月份合计
        assertEquals(26005L, merged.monthSumCents)
        assertFalse(merged.monthSumCents == 456005L)
        // “全部待还/全部待还账单”绝不能成为月份
        assertTrue(merged.months.none { it.periodKey.contains("全部") || it.amountCents == 456005L })
    }

    @Test
    fun `review real JD summary plus long merge has 21 months sum and zero conflicts`() {
        val merged = ScheduleMerger.mergeTexts(listOf(realBriefText(), realLongText()), options)
        assertEquals(listOf(456005L), merged.totalCandidates)
        assertEquals(0, merged.conflicts.size)
        assertEquals(21, merged.nonzeroMonthCount)
        assertEquals(456005L, merged.monthSumCents)
        assertEquals(26005L, merged.months.first { it.periodKey == "2027-01" }.amountCents)
        assertEquals(20000L, merged.months.first { it.periodKey == "2028-09" }.amountCents)
        // 跨页同月同额去重（不累加）：2027-01 在 brief 和 long 各出现 → 金额仍 26005
        val jan = merged.months.first { it.periodKey == "2027-01" }
        assertEquals(26005L, jan.amountCents)
        assertEquals(2, jan.pages.distinct().size)
        assertTrue(jan.duplicateRowsDropped >= 1)
    }

    @Test
    fun `review real JD one row with year group and remaining due line parses 2027-01`() {
        val merged = ScheduleMerger.mergeTexts(
            listOf("2027年\n1月待还\n剩余待还260.05元，还款日1月22日"),
            options
        )
        assertEquals(26005L, merged.months.single().amountCents)
        assertEquals("2027-01", merged.months.single().periodKey)
        assertEquals(22, merged.months.single().dueDay)
        assertEquals(1, merged.nonzeroMonthCount)
    }

    @Test
    fun `review real JD plain row still parses 2027-01`() {
        val merged = ScheduleMerger.mergeTexts(listOf("未来账单\n2027年01月22日 ¥260.05"), options)
        assertEquals("2027-01", merged.months.single().periodKey)
        assertEquals(26005L, merged.months.single().amountCents)
    }

    @Test
    fun `review real JD DSH control parses 21 months sum 456005`() {
        val merged = ScheduleMerger.mergeTexts(listOf(acceptanceFutureText()), options)
        assertEquals(21, merged.nonzeroMonthCount)
        assertEquals(456005L, merged.monthSumCents)
        assertEquals(0, merged.conflicts.size)
        assertEquals(1, merged.zeroMonths.size)
    }

    @Test
    fun `review real JD same page inconsistent amounts must conflict and never sum to 54969`() {
        val text = "全部待还账单\n2027年\n" + realRow(1) + realRow(1).replace("260.05", "260.00")
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        val jan = merged.months.first { it.periodKey == "2027-01" }
        assertTrue("同页同月不同额必须冲突", jan.conflict)
        assertEquals(listOf(26000L, 26005L), jan.candidates.map { it.amountCents })
        assertEquals(0L, merged.monthSumCents)
        assertFalse(merged.monthSumCents == 54969L)
        assertEquals(0, merged.nonzeroMonthCount)
        // 即使人工前/验算前，也不允许把冲突月当 549.69；验算必须阻断
        val v = ScheduleVerifier.verify(merged, existingDebtCents = 456005L)
        assertFalse(v.canConfirm)
        assertTrue(v.checks.any { it.code == ScanCheckCode.CONFLICT_MONTHS && it.level == ScanCheckLevel.BLOCK })
    }

    @Test
    fun `review real JD same month same due date two different amounts is conflict not sum`() {
        val text = "未来账单\n2027年01月22日 ¥260.05\n2027年01月22日 ¥260.00"
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        val jan = merged.months.single()
        assertTrue(jan.conflict)
        assertEquals("2027-01", jan.periodKey)
        assertEquals(listOf(26000L, 26005L), jan.candidates.map { it.amountCents })
        assertEquals(0L, merged.monthSumCents)
        assertFalse(merged.monthSumCents == 54969L)
        assertEquals(0, merged.nonzeroMonthCount)
    }

    // ------------------------------------------------------------------ OCR 变体容错（真实长图 OCR 行框/输出差异）

    @Test
    fun `OCR variant - swallowed rows 2 7 12 by merged amount lines still parse 21 months`() {
        // 部分行被几何分组拼成“上一行金额行 + 下一行月份行 + 下一行金额行”；旧实现只处理第一段，
        // 导致 2027-02/07/12 整行丢失（未拆余额 691.48）。按行内所有“剩余待还…”分段处理后全部恢复。
        val text = buildString {
            append("全部待还账单\n待还账单 历史账单\n全部待还 (元)\n4,560.05\n")
            append("含未来账单待还余额（但不包含预授权冻结待扣款金额）\n2026年\n")
            append(realRow(0))
            append("2027年\n")
            append("1月待还\n剩余待还260.05元，还款日1月22日 2月待还 剩余待还260.00元，还款日2月22日\n")
            for (j in 3..5) append(realRow(j))
            append("6月待还\n剩余待还260.00元，还款日6月22日 7月待还 剩余待还200.00元，还款日7月22日\n")
            for (j in 8..10) append(realRow(j))
            append("11月待还\n剩余待还200.00元，还款日11月22日 12月待还 剩余待还200.00元，还款日12月22日\n")
            append("2028年\n")
            for (j in 13..21) append(realRow(j))
            for (j in 14..21) append(realRow(j))
        }
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertEquals(0, merged.conflicts.size)
        assertEquals(1, merged.zeroMonths.size)
        assertEquals(21, merged.nonzeroMonthCount)
        assertEquals(456005L, merged.monthSumCents)
        val amounts = merged.billMonths.associate { it.periodKey to it.amountCents }
        assertEquals(26000L, amounts["2027-02"])
        assertEquals(20000L, amounts["2027-07"])
        assertEquals(20000L, amounts["2027-12"])
    }

    @Test
    fun `OCR variant - merged row lines and decimal comma amounts still parse 21 months`() {
        // 每行被并成一行（“N月待还 剩余待还X元，还款日N月22日”）；其中 2/7/12 月小数点被识别成逗号（274,82 / 208,33）。
        val text = buildString {
            append("全部待还账单\n全部待还 (元)\n4,560.05\n2026年\n")
            for (j in 0..21) {
                val mo = if (j == 0) 12 else (j - 1) % 12 + 1
                val amt = when {
                    j == 0 -> "0.00"
                    j == 1 -> "260.05"
                    j <= 6 -> "260.00"
                    else -> "200.00"
                }
                if (j == 1) append("2027年\n")
                if (j == 13) append("2028年\n")
                val shown = if (j in setOf(2, 7, 12)) amt.replace('.', ',') else amt
                append("${mo}月待还 剩余待还${shown}元，还款日${mo}月22日\n")
            }
            for (j in 14..21) append(realRow(j))
        }
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertEquals(0, merged.conflicts.size)
        assertEquals(21, merged.nonzeroMonthCount)
        assertEquals(456005L, merged.monthSumCents)
        val amounts = merged.billMonths.associate { it.periodKey to it.amountCents }
        assertEquals(26000L, amounts["2027-02"])
        assertEquals(20000L, amounts["2027-07"])
        assertEquals(20000L, amounts["2027-12"])
    }

    @Test
    fun `OCR variant - two remain segments in one line without month label both parse`() {
        // 上一行金额行与下一行金额行被并成一行（没有中间的“2月待还”）；不能只取第一段而丢掉 2027-02。
        val text = buildString {
            append("全部待还账单\n全部待还 (元)\n4,560.05\n2026年\n")
            append(realRow(0))
            append("2027年\n")
            append("1月待还\n剩余待还260.05元，还款日1月22日 剩余待还260.00元，还款日2月22日\n")
            append("2月待还\n")
            for (j in 3..21) {
                if (j == 13) append("2028年\n")
                append(realRow(j))
            }
            for (j in 14..21) append(realRow(j))
        }
        val merged = ScheduleMerger.mergeTexts(listOf(text), options)
        assertEquals(0, merged.conflicts.size)
        assertEquals(21, merged.nonzeroMonthCount)
        assertEquals(456005L, merged.monthSumCents)
        assertEquals(26000L, merged.billMonths.first { it.periodKey == "2027-02" }.amountCents)
    }

    @Test fun missingJuneNeedsIndependentRowAndExactTotal() {
        val full = ScheduleMerger.mergeTexts(listOf(realLongText()), options)
        val truncated = full.copy(totalCandidates = listOf(77_392L))
        val offered = truncated.offerAlternateTotal(full)!!
        assertTrue(offered.totalConflict)
        assertNull(offered.parsedTotalCents)
        assertEquals(listOf(77_392L, 456_005L), offered.totalCandidates)
        assertNull(truncated.offerAlternateTotal(full.copy(months = full.months.drop(1))))
        val lost = full.copy(months = full.months.filterNot { it.periodKey == "2027-06" })
        assertEquals("2027-06", lost.singleGap())
        assertEquals(430_005L, lost.monthSumCents)
        assertNull(lost.recoverGap(lost))
        // 两次漏行都不能推算金额，第三轮提供独立明细后才可补回。
        val evidence = full.copy(months = full.months.filter { it.periodKey in "2027-05".."2027-07" })
        assertEquals(full.months, lost.recoverGap(evidence)?.months)
        assertNull(lost.recoverGap(evidence.copy(months = evidence.months.dropLast(1))))
        val fixed = lost.recoverGap(full)!!
        assertEquals(456_005L, fixed.monthSumCents)
        assertEquals(21, fixed.billMonths.size)
        assertEquals(full.months, fixed.months)
        assertEquals(20, lost.billMonths.size)
        assertNull(fixed.singleGap())
        assertNull(lost.copy(totalCandidates = emptyList()).recoverGap(full))
        assertNull(lost.copy(totalCandidates = listOf(477_391L)).recoverGap(full))
        assertNull(lost.copy(months = lost.months.filterNot { it.periodKey == "2027-09" }).singleGap())
        assertNull(lost.recoverGap(full.copy(months = full.months.filterNot { it.periodKey == "2027-05" })))
        for (key in listOf("2027-05", "2027-06", "2027-10")) {
            fun variant(f: (MergedMonth) -> MergedMonth) =
                full.copy(months = full.months.map { if (it.periodKey == key) f(it) else it })
            assertNull(lost.recoverGap(variant { it.copy(amountCents = it.amountCents + 1) }))
            assertNull(lost.recoverGap(variant { it.copy(dueDay = 17) }))
        }
    }
}
