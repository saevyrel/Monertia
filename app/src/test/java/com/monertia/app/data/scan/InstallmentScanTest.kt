package com.monertia.app.data.scan

import org.junit.Assert.*
import org.junit.Test

class InstallmentScanTest {
    private val bill = """账单分期详情
        剩余待还(元)
        32.00
        分期本金 90.00
        分期服务费 6.00 7.00
        分期时间 2026-09-16 11:23:45
        1/3期已还清 32.00
        还款日2026-11-03 含服务费2.00 2.33
        2/3期已还清 32.00
        还款日2026-12-03 含服务费2.00 2.33
        3/3期 32.00
        还款日2027-01-03 含服务费2.00 2.34""".trimIndent()

    private val item = """交易分期明细详情
        分期剩余应还(元)
        20.00
        分期总额 30.10
        含利息 1.10
        已享利息减免0.50
        分期商品 示例商品…
        分期时间 2026年11月10日 12:00:00
        1/3期已结清 10.10 (含利息0.40)
        还款日2026-12-08
        2/3期进行中 10.00 (含利息0.35)
        还款日2027-01-08
        3/3期进行中 10.00 (含利息0.35)
        还款日2027-02-08""".trimIndent()

    @Test fun billFeeAlreadyIncludedAcrossCrops() {
        val full = requireNotNull(ScanPageRouter.classify(bill).installment)
        val crop = InstallmentScan.read(bill.substringAfter("32.00"), true)
        assertEquals(full.identity,crop.identity)
        assertEquals(9000L,full.principal)
        assertEquals(600L,full.fee)
        assertEquals(3200L,full.remaining)
        assertEquals(3,full.open.single().index)
    }

    @Test fun itemKeepsVisibleNameAndNoDoubleDiscount() {
        val parsed = requireNotNull(ScanPageRouter.classify(item).installment)
        assertEquals("示例商品…",parsed.title)
        assertEquals(2900L,parsed.principal)
        assertEquals(110L,parsed.fee)
        assertEquals(50L,parsed.discount)
        assertEquals(2000L,parsed.remaining)
        assertEquals(listOf(2,3),parsed.open.map { it.index })
        assertEquals(parsed,InstallmentScan.read(item+"\n"+item.substringAfter("还款日2026-12-08\n"),false))
    }

    @Test fun inconsistentRowsNeverProduceALinkableDraft() {
        for (bad in listOf(item.replace("20.00","21.00"), item.replace("0.40","0.41"),
            item.replace("2/3期","缺期"),item.replace("2027-02","2027-03"),
            item.replace("已结清","进行中"),item+"\n3/3期 9.99\n还款日2027-02-08")) {
            val route = ScanPageRouter.classify(bad)
            assertNull(route.installment)
            assertNull(route.receipt)
            assertNotNull(route.warning)
        }
    }
}
