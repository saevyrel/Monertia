package com.monertia.app.data.scan

import org.junit.Assert.*
import org.junit.Test

class MonthlyDetailTest {
    private val sample = """
        花呗 1月总计账单
        入账周期：12月1日到12月31日
        1月账单累计(元)
        90.00
        全部 消费 退款 分期
        2028年12月20日
        城市交通 10.00
        城市交通 10.00
        2028年12月3日
        示例文具 20.00
        示例餐厅 15.00
        分期
        第2/5期 示例配件 30.00
        花呗分期
        第3/7期 会员 5.00
        花呗分期
        还款日1月9日
    """.trimIndent()
    @Test fun separatesPostingAndDueAndKeepsIdenticalRows() {
        val route = ScanPageRouter.classify(sample)
        assertEquals(ScreenshotKind.DETAIL,route.kind)
        val detail = requireNotNull(route.detail)
        assertEquals("2029-01-09",detail.due.toString())
        assertEquals("2028-12",detail.month.toString())
        assertEquals(5500L,detail.ordinary)
        assertEquals(3500L,detail.parts)
        assertEquals(6,detail.rows.size)
        assertEquals(detail.rows[0],detail.rows[1])
        assertEquals(3,detail.rows.last().index)
        assertEquals(7,detail.rows.last().count)
        assertNull(detail.rows.last().date)
        assertEquals(ScreenshotKind.UNKNOWN,ScanPageRouter.routeBatch(listOf(route,route)).kind)
    }
    private fun batch(vararg pages: String) =
        ScanPageRouter.routePages(pages.map { ScanPageRouter.classify(it) },pages.toList())

    @Test fun pagesJoinOnDatedTransactionAndRetainRepeatedFares() {
        val first = sample.substringBefore("示例餐厅")
        val second = sample.substringAfter("城市交通 10.00\n城市交通 10.00\n")
        assertEquals(ScanPageRouter.classify(sample).detail, batch(first,second).detail)
        assertNotNull(batch(first,second).detail)
        assertNull(batch(first,first).detail)
        assertNull(batch(second,first).detail)
        assertNull(batch(first,second.replace("文具","其他")).detail)
        assertNull(batch(first,second.replace("2028","2029")).detail)
        assertNull(batch(first,second.replace("1月9日","2月9日")).detail)
        assertNull(batch(first,second.replace("15.00","14.00")).detail)
        assertNull(batch(first,"微信支付成功 5.00").detail)
    }

    @Test fun nextYearRepaymentCannotMoveOrdinaryExpensesToNextCycle() {
        val paid = sample.replace("90.00","87.00")
            .replace("2028年12月20日","2029年1月5日\n已还款 3.00\n2028年12月20日")
        val detail = requireNotNull(ScanPageRouter.classify(paid).detail)
        assertEquals("2029-01-05",detail.rows.first().date.toString())
        assertEquals(300L,detail.payments)
        assertEquals("2028-12",detail.month.toString())
        assertNull(ScanPageRouter.classify(paid.replace("1月5日","1月10日")).detail)
        assertNull(ScanPageRouter.classify(paid.replace("已还款","文具店")).detail)
    }

    @Test fun repeatedBoundaryCannotHideMissingSamePriceOrders() {
        val first = sample.substringBefore("2028年12月3日")
        assertNull(batch(first,sample.substringAfter("全部 消费 退款 分期\n")).detail)
    }

    @Test fun explicitCreditsRequireNetTotalAndCompletedStatus() {
        val page = sample.replace("90.00","83.00")
            .replace("示例餐厅","退款成功 +2.00\n已还款 5.00\n示例餐厅")
        val d = requireNotNull(ScanPageRouter.classify(page).detail)
        assertEquals(9000L,d.gross)
        assertEquals(200L,d.refunds)
        assertEquals(500L,d.payments)
        assertEquals(8300L,d.total)
        assertNull(ScanPageRouter.classify(page.replace("83.00","90.00")).detail)
        assertNull(ScanPageRouter.classify(page.replace("退款成功","退款中")).detail)
        assertNull(ScanPageRouter.classify(page.replace("已还款","部分还款")).detail)
    }

    @Test fun inconsistentOrSpecialRowsNeverBecomeCashOrPlans() {
        listOf("90.00" to "89.99","10.00" to "10.0","文具" to "退款","2/5" to "6/5",
            "1月9日" to "2月9日","2028年" to "","第3/7期" to "","31日" to "30日",
            "城市交通" to "已还款","20.00" to "-20.00","餐厅" to "已退").forEach { (from,to) ->
            val route = ScanPageRouter.classify(sample.replace(from,to))
            assertEquals(ScreenshotKind.DETAIL,route.kind)
            assertNull(from,route.detail)
            assertNotNull(route.warning)
            assertNull(route.receipt)
        }
    }
}
