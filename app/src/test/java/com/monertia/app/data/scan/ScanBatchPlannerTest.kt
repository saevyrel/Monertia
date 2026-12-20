package com.monertia.app.data.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class ScanBatchPlannerTest {
    private val options = ScanParseOptions(anchorYear = 2026, anchorMonth = 12)

    private fun schedule(text: String): ScanMergeResult =
        ScheduleMerger.mergeTexts(listOf(text), options)

    private fun page(
        index: Int,
        kind: ScreenshotKind,
        platform: String,
        hint: ScanProductHint? = null,
        schedule: ScanMergeResult? = null,
        installment: PartDraft? = null
    ) = ScanBatchPage(
        pageIndex = index,
        route = ScreenshotRoute(kind, platform, hint = hint, installment = installment),
        schedule = schedule
    )

    private fun itemInstallment(): PartDraft = PartDraft(
        bill = false,
        title = "相机",
        rows = listOf(
            PartRow(1, LocalDate.of(2027, 1, 22), 10_000, null, false),
            PartRow(2, LocalDate.of(2027, 2, 22), 10_000, null, false)
        ),
        principal = 20_000,
        fee = 0,
        discount = null,
        origin = "2026-12-01 12:00:00"
    )

    @Test
    fun samePlatformMonthlyPagesMergeWithoutLosingPageEvidence() {
        val first = schedule("未来账单\n2027年01月22日 ¥100.00")
        val second = schedule("未来账单\n2027年01月22日 ¥100.00\n2027年02月22日 ¥200.00")

        val plan = ScanBatchPlanner.plan(
            listOf(
                page(0, ScreenshotKind.SCHEDULE, "花呗", ScanProductHint.HUABEI, first),
                page(1, ScreenshotKind.SCHEDULE, "花呗", ScanProductHint.HUABEI, second)
            )
        )

        val group = plan.groups.single()
        assertEquals(ScanBatchRole.MONTHLY_CREDIT_BILL, group.role)
        assertEquals(listOf(0, 1), group.pages)
        assertNotNull(group.schedule)
        assertEquals(listOf("2027-01", "2027-02"), group.schedule!!.months.map { it.periodKey })
        assertEquals(30_000L, group.schedule!!.monthSumCents)
    }

    @Test
    fun routePlatformHintOverridesParserDefaultInMonthlyGroup() {
        // ScheduleMerger defaults a generic month table to JD Baitiao when the
        // platform label is absent. The route has already classified this page
        // as Huabei, so the group must preserve that stronger evidence.
        val genericSchedule = schedule("未来账单\n2027年1月22日 ¥100.00")
        assertEquals(ScanProductHint.JD_BAITIAO, genericSchedule.productHint)

        val plan = ScanBatchPlanner.plan(
            listOf(page(0, ScreenshotKind.SCHEDULE, "花呗", ScanProductHint.HUABEI, genericSchedule))
        )

        assertEquals(ScanProductHint.HUABEI, plan.groups.single().schedule?.productHint)
    }

    @Test
    fun parserProductHintFillsBlankBatchPlatformForGenericMonthlyPage() {
        // The real "全部待还账单" page can omit the product name. The parser
        // supplies its conservative structured hint, and the batch list must
        // show the same product that the review screen will use.
        val genericSchedule = schedule(
            "全部待还账单\n" +
                "全部待还 ¥4773.92\n" +
                "2026年12月22日 ¥0.00\n" +
                "2027年1月22日 ¥274.87"
        )
        assertEquals(ScanProductHint.JD_BAITIAO, genericSchedule.productHint)

        val plan = ScanBatchPlanner.plan(
            listOf(page(0, ScreenshotKind.SCHEDULE, "", hint = null, schedule = genericSchedule))
        )

        val group = plan.groups.single()
        assertEquals("京东白条", group.platform)
        assertEquals("京东白条", group.route.platform)
        assertEquals(ScanProductHint.JD_BAITIAO, group.route.hint)
    }

    @Test
    fun accountSummaryIsSeparateAndCannotBeImportedAsMonthlyBill() {
        val plan = ScanBatchPlanner.plan(
            listOf(page(0, ScreenshotKind.SUMMARY, "花呗", ScanProductHint.HUABEI))
        )

        val group = plan.groups.single()
        assertEquals(ScanBatchRole.CREDIT_SUMMARY, group.role)
        assertFalse(group.isReviewable)
        assertTrue(group.unavailableReason.orEmpty().contains("不会当作月表导入"))
    }

    @Test
    fun installmentGetsConservativeParentRelationOnSamePlatform() {
        val monthly = schedule("未来账单\n2027年01月22日 ¥100.00\n2027年02月22日 ¥100.00")
        val plan = ScanBatchPlanner.plan(
            listOf(
                page(0, ScreenshotKind.SCHEDULE, "花呗", ScanProductHint.HUABEI, monthly),
                page(1, ScreenshotKind.ITEM, "花呗", ScanProductHint.HUABEI, installment = itemInstallment())
            )
        )

        val child = plan.groups.first { it.role == ScanBatchRole.ITEM_INSTALLMENT }
        assertNotNull(child.relation)
        assertEquals("group-1", child.relationTargetId)
        assertTrue(child.relationConfidence >= 0.9f)
        assertTrue(plan.warnings.any { it.contains("不会自动相加") })
    }

    @Test
    fun differentPlatformDoesNotCreateContainmentRelation() {
        val monthly = schedule("未来账单\n2027年01月22日 ¥100.00\n2027年02月22日 ¥100.00")
        val plan = ScanBatchPlanner.plan(
            listOf(
                page(0, ScreenshotKind.SCHEDULE, "花呗", ScanProductHint.HUABEI, monthly),
                page(1, ScreenshotKind.ITEM, "美团月付", ScanProductHint.MEITUAN, installment = itemInstallment())
            )
        )

        val child = plan.groups.first { it.role == ScanBatchRole.ITEM_INSTALLMENT }
        assertNull(child.relation)
        assertEquals(0f, child.relationConfidence)
    }

    @Test
    fun ordinaryTransactionsRemainSeparateAndCountsIncludeUnreadImages() {
        fun receipt(cents: Long) = ReceiptDraft(false, cents, "", "", "", null)
        val plan = ScanBatchPlanner.plan(
            pages = listOf(
                ScanBatchPage(0, ScreenshotRoute(ScreenshotKind.CASH, "微信", receipt = receipt(1_000))),
                ScanBatchPage(1, ScreenshotRoute(ScreenshotKind.CASH, "微信", receipt = receipt(2_000)))
            ),
            imageCount = 3,
            pagesWithText = 2,
            emptyImageCount = 1
        )

        assertEquals(2, plan.groups.size)
        assertTrue(plan.groups.all { it.role == ScanBatchRole.ORDINARY_TRANSACTION })
        assertEquals(3, plan.imageCount)
        assertEquals(2, plan.pagesWithText)
        assertEquals(1, plan.emptyImageCount)
    }
}
