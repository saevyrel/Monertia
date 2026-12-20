package com.monertia.app.data.scan

import org.junit.Assert.*
import org.junit.Test

class ReceiptParsingTest {
    private fun page(text: String) = ScanPageRouter.classify(text, "test")
    @Test fun singleConfirmedExpense() {
        val route = page("微信支付\n支付成功\n￥16.28\n商户名称 示例小店\n支付时间 2026-12-18 12:30:00\n交易单号 987654321001")
        assertEquals("微信", route.platform)
        val draft = requireNotNull(route.receipt)
        assertFalse(draft.income)
        assertEquals("示例小店", draft.merchant)
        assertEquals("2026-12-18 12:30:00", draft.time)
        assertEquals(1628L, draft.cents)
        assertEquals(64, draft.orderHash?.length)
    }

    @Test fun mixedGlyphsInLabelsDoNotChangeTheAmountOrMerchant() {
        val text = "微信支付\n支付成功\n付款金額¥28.00\n商戶名称咖啡店\n交易时间 2026-12-19 08:42:10\n交易单号 2026121908421023"
        val draft = requireNotNull(page(text).receipt)
        assertEquals(2800L, draft.cents)
        assertEquals("咖啡店", draft.merchant)
        assertEquals("2026-12-19 08:42:10", draft.time)
        assertEquals(draft, page(text.replace("金額", "金额").replace("商戶", "商户")).receipt)
        assertNull(page(text + "\n交易金额 40.00").receipt)
        assertNull(page(text + "\n退款成功").receipt)
        for (bad in listOf("2B.00", "2B", "28.00交易金额45.00", "28.00\n¥35.40", "28.001"))
            assertNull(bad, page(text.replace("28.00", bad)).receipt)
        assertNull(page("收款成功\n到账金额-68.20").receipt)
        assertNull(page("支付成功\n付款金额+68.20").receipt)
    }

    @Test fun incomeAndMissingTime() {
        val draft = requireNotNull(page("支付宝\n收款成功\n到账金额 1,234.50元").receipt)
        assertTrue(draft.income)
        assertEquals(123450L, draft.cents)
        assertEquals("", draft.time)
        assertNull(page("支付成功 ¥0.00").receipt)
        assertNull(page("支付成功 ¥3.147").receipt)
        assertNull(page("支付成功 ¥5.00\n已支付 ¥6.00").receipt)
        assertNull(page("支付成功 ¥5.00\n收款成功 ¥5.00").receipt)
        assertNull(page("支付成功 ¥5.00\n交易失败").receipt)
    }

    @Test fun nonCashPagesCannotBecomeCash() {
        for (word in listOf("退款成功","还款成功","转账","提现","充值","信用卡","花呗","美团月付","白条","美元","分期"))
            assertNull(word, page("支付成功 ¥5.00\n$word").receipt)
        assertEquals(ScreenshotKind.ITEM, page("交易分期明细详情\n支付成功 ¥15").kind)
        assertEquals(ScreenshotKind.BILL_PLAN, page("账单分期详情\n还款日").kind)
        assertEquals(ScreenshotKind.SUMMARY, page("美团月付\n可用额度 120.00\n1月3日待还").kind)
        assertEquals(ScreenshotKind.DETAIL, page("1月总计账单\n支付成功 ¥5").kind)
    }

    @Test fun accountOverviewAndBareYearSchedule() {
        val overview = page("美团月付\n1月3日待还\n可用\n全部账单\n月付分期购")
        assertEquals(ScreenshotKind.SUMMARY, overview.kind)
        val schedule = "全部待还(元)\n45.30\n部分淘宝天猫交易\n2029\n1月待还\n剩余待还20.10元，还款日1月8日\n2月待还\n剩余待还25.20元，还款日2月8日"
        assertEquals(ScanProductHint.HUABEI, page(schedule).hint)
        val result = ScheduleMerger.mergeTexts(listOf(schedule))
        assertEquals(listOf("2029-01","2029-02"), result.billMonths.map { it.periodKey })
        assertEquals(4530L, result.monthSumCents)
        assertEquals(result.parsedTotalCents, result.monthSumCents)
    }

    @Test fun meituanInstallmentLayoutsKeepPlatformHintWhenHeaderOmitsName() {
        val bill = page("""
            账单分期详情
            剩余待还(元) 123.97
            关联账单 7月账单分期还351.89元（2026年）
            分期服务费 20.04 21.12
            支付方式 账单分期
            分期计划
            1/2期已还清 61.99 还款日2026-09-03
            2/2期 61.98 还款日2026-10-03
        """.trimIndent())
        assertEquals(ScreenshotKind.BILL_PLAN, bill.kind)
        assertEquals(ScanProductHint.MEITUAN, bill.hint)

        val item = page("""
            交易分期明细详情
            分期剩余应还(元) 60.81
            国家贴息 已享利息减免0.36
            分期商品 智谱
            分期总额 121.71
            含利息 3.71
            分期时间 2026年9月8日 22:28:44
            1/2期已结清 20.36 还款日2026-10-08
            2/2期进行中 20.27 还款日2026-11-08
        """.trimIndent())
        assertEquals(ScreenshotKind.ITEM, item.kind)
        assertEquals(ScanProductHint.MEITUAN, item.hint)
    }

    @Test fun signedAmountAndNoYearAsMoney() {
        val receipt = requireNotNull(page("支付宝\n交易成功\n-12.40\n支付时间 2026-12-18 12:3000").receipt)
        assertFalse(receipt.income)
        assertEquals("2026-12-18 12:30:00", receipt.time)
        assertNull(page("支付成功\n2026-12-18 12:30:00").receipt)
        assertNull(page("收款成功\n-12.40").receipt)
        assertNull(page("交易成功\n12.40").receipt)
    }

    @Test fun platformsAndMixedPages() {
        val routes = ScanProductHint.entries.map {
            val result = page(it.displayName + "\n全部待还 30.00\n1月待还 30.00")
            assertEquals(ScreenshotKind.SCHEDULE, result.kind)
            assertEquals(it, result.hint)
            result
        }
        assertEquals(ScreenshotKind.UNKNOWN, ScanPageRouter.routeBatch(routes).kind)
        assertNull(page("全部待还 30.00").hint)
        assertEquals(ScreenshotKind.SCHEDULE, ScanPageRouter.routeBatch(listOf(routes.first(),page("全部待还 30.00"))).kind)
        assertEquals(ScreenshotKind.UNKNOWN, ScanPageRouter.routeBatch(listOf(routes.first(),page("支付成功 ¥5.00"))).kind)
    }
}
