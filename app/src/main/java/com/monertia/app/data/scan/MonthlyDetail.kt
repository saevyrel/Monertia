package com.monertia.app.data.scan

import java.time.LocalDate
import java.time.YearMonth
import com.monertia.core.model.SafeMoneyMath.sumExactOf

enum class DetailCredit { REFUND, PAYMENT }

data class DetailRow(val date: LocalDate?, val title: String, val cents: Long,
    val index: Int = 0, val count: Int = 0, val credit: DetailCredit? = null) {
    val installment get() = index > 0
    val label get() = if (installment) "第 $index/$count 期" else date.toString()
}

data class MonthlyDetail(val due: LocalDate, val total: Long, val rows: List<DetailRow>) {
    val month get() = YearMonth.from(due).minusMonths(1)
    val ordinary get() = rows.filter { !it.installment && it.credit == null }.sumExactOf { it.cents }
    val parts get() = rows.filter { it.installment }.sumExactOf { it.cents }

    val gross get() = ordinary + parts
    val refunds get() = rows.filter { it.credit == DetailCredit.REFUND }.sumExactOf { it.cents }
    val payments get() = rows.filter { it.credit == DetailCredit.PAYMENT }.sumExactOf { it.cents }

    internal fun validate() {
        require(rows.size in 1..300 && rows.all {
            it.title.isNotBlank() && it.cents in 1..99_999_999_999L &&
                if (it.installment) it.credit == null && it.date == null && it.index in 1..it.count && it.count <= 60
                else it.date != null && it.index == 0 && it.count == 0 &&
                    (YearMonth.from(it.date) == month || it.credit != null &&
                        YearMonth.from(it.date) == month.plusMonths(1) && it.date <= due)
        }) { "明细日期、名称或期号不完整，请核对原图。" }
        require(total > 0 && total == gross - refunds - payments) { "明细合计与账单总额不符，可能漏行或重复，请选完整清晰的截图。" }
    }
}

internal object MonthlyDetailParser {
    private val header = Regex("""(\d{1,2})月总计账单""")
    private val cycle = Regex("""入账.期[:：]?(\d{1,2})月1日.{1,2}?(\d{1,2})月(\d{1,2})日""")
    private val deadline = Regex("""还款日[:：]?(\d{1,2})月(\d{1,2})日""")
    private val date = Regex("""(20\d\d)年(\d{1,2})月(\d{1,2})日""")
    private val part = Regex("""^[^0-9年月第+¥-]?第(\d{1,2})[/／](\d{1,2})期""")
    private val money = Regex("""(?:\d{1,3}(?:,\d{3})+|\d+)\.\d{2}""")
    private val creditLine = Regex("""(退款成功|退款到账|已还款)[:：]?[+]?¥?($money)""")
    private fun Regex.only(text: String) = findAll(text).singleOrNull()?.groupValues
        ?: error("请选含入账周期、账单总额和还款日的完整花呗月度明细。")

    fun read(lines: List<String>) = parse(lines).also { it.validate() }

    // 第一页提供账期和总额，末页提供还款日。每页必须从完整日期开始，不能猜测断行的日期。
    fun stitch(pages: List<List<String>>): MonthlyDetail {
        require(pages.size in 2..10 && pages.distinct().size == pages.size) { "请按顺序选择 2 至 10 张不同的明细图。" }
        val top = pages.first().dropWhile { !header.containsMatchIn(it) }.takeWhile { !date.matches(it) }
        val bottom = pages.last().single { deadline.containsMatchIn(it) }
        require(top.isNotEmpty() && pages.flatten().filter { deadline.containsMatchIn(it) }.all {
            deadline.only(it) == deadline.only(bottom)
        }) { "缺少完整账单标题或还款日不一致。" }
        val fragments = pages.map { page ->
            val start = page.indexOfFirst { date.matches(it) }
            require(start >= 0) { "每张图需保留完整交易日期。" }
            val prefix = page.take(start)
            val head = if (prefix.any { header.containsMatchIn(it) }) prefix else {
                require(prefix.none { money.containsMatchIn(it) || "入账" in it || "账单" in it })
                top
            }
            val fragment = parse(head.filterNot { deadline.containsMatchIn(it) } +
                page.drop(start).filterNot { deadline.containsMatchIn(it) } + bottom)
            require(fragment.rows.isNotEmpty() && fragment.rows.size <= 300)
            require(fragment.rows.all { it.title.isNotBlank() })
            fragment
        }
        val first = fragments.first()
        val merged = first.rows.toMutableList()
        for (i in 1 until fragments.size) {
            val next = fragments[i]
            require(next.due == first.due && next.total == first.total) { "账期或总额不一致，请分开选择。" }
            val prev = fragments[i-1].rows
            val overlap = (1..minOf(prev.size,next.rows.size)).filter {
                prev.takeLast(it) == next.rows.take(it)
            }.singleOrNull() ?: error("相邻页缺少唯一重叠，请保留相同的完整交易和日期。")
            require(overlap < next.rows.size && overlap < prev.size) { "发现重复页或无法区分的同额行，请调整截图范围。" }
            merged.addAll(next.rows.drop(overlap))
            require(merged.size <= 300)
        }
        return first.copy(rows=merged).also { it.validate() }
    }

    private fun parse(lines: List<String>): MonthlyDetail {
        val text = lines.joinToString("\n")
        require(!Regex("退货|已退|冲抵|撤销|部分还款|已结清|减免|逾期|美元|外币").containsMatchIn(text)) {
            "含退款、还款或特殊金额，请单独核对原账单。"
        }
        require(lines.takeWhile { !date.matches(it) }.none {
            ("退款" in it || "已还款" in it) && money.containsMatchIn(it)
        }) { "退款或还款缺少日期，请核对。" }
        val due = deadline.only(text)
        val period = cycle.only(text)
        val dates = lines.mapNotNull { date.matchEntire(it) }.map {
            val (y,m,d) = it.destructured
            LocalDate.of(y.toInt(),m.toInt(),d.toInt())
        }
        val month = dates.map { YearMonth.from(it) }.filter { it.monthValue == period[1].toInt() }
            .distinct().singleOrNull()
            ?: error("无法确定唯一入账年月，请保留完整日期。")
        val next = month.plusMonths(1)
        require(period[1].toInt() == month.monthValue && period[2].toInt() == month.monthValue &&
            period[3].toInt() == month.lengthOfMonth() && header.only(text)[1].toInt() == next.monthValue &&
            due[1].toInt() == next.monthValue) { "入账月份与还款月份不一致，请核对。" }
        val dueDate = next.atDay(due[2].toInt())
        require(dates.all { it >= month.atDay(1) && it <= dueDate }) { "明细日期不在账期或还款日范围内。" }
        val first = lines.indexOfFirst { date.matches(it) }
        val top = lines.take(first).joinToString("\n").substringAfter("入账")
        val total = parseReceiptCents(money.only(top).first()) ?: error("未读到账单总额。")
        var day = 0
        var inParts = false
        val rows = mutableListOf<DetailRow>()
        for (line in lines.drop(first)) {
            if (date.matches(line)) {
                require(!inParts)
                day++
                continue
            }
            if (line == "分期") {
                inParts = true
                continue
            }
            // 只接收已完成、独立、带明确类型的抵扣。筛选标签与退款申请不参与计算。
            val credit = creditLine.matchEntire(line)
            if (credit != null) {
                require(!inParts)
                val (title,amount) = credit.destructured
                rows += DetailRow(dates[day-1],title,requireNotNull(parseReceiptCents(amount)),
                    credit = if (title == "已还款") DetailCredit.PAYMENT else DetailCredit.REFUND)
                continue
            }
            require("退款" !in line && "已还款" !in line && "还款成功" !in line) { "有未核实的退款或还款，请单独核对。" }
            val token = part.find(line)
            if (token == null && !money.containsMatchIn(line)) {
                require(!line.contains("第") && !line.contains("年") && !line.contains("月") || deadline.containsMatchIn(line))
                continue
            }
            require(inParts || YearMonth.from(dates[day-1]) == month) { "普通消费不属于本账期。" }
            val price = money.findAll(line).single()
            require(price.range.last == line.lastIndex && !line.contains('+') &&
                !line.startsWith("-") && !line.contains("-¥") && (token != null) == inParts)
            val title = line.substring(token?.value?.length ?: 0,price.range.first).trimEnd('¥','-')
            require(!Regex("""第|[/／]\d+期|分期$""").containsMatchIn(title))
            rows += DetailRow(if (inParts) null else dates[day-1], title.take(60),
                requireNotNull(parseReceiptCents(price.value)),
                token?.groupValues?.get(1)?.toInt() ?: 0, token?.groupValues?.get(2)?.toInt() ?: 0)
        }
        return MonthlyDetail(dueDate,total,rows)
    }
}
