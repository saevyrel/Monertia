package com.monertia.app.data.scan

import java.time.LocalDate
import java.time.YearMonth
import com.monertia.core.model.SafeMoneyMath.sumExactOf

data class PartRow(val index: Int, val day: LocalDate, val cents: Long, val fee: Long?, val paid: Boolean)
data class PartDraft(
    val bill: Boolean, val title: String, val rows: List<PartRow>, val principal: Long,
    val fee: Long, val discount: Long?, val origin: String
) {
    val open get() = rows.filterNot { it.paid }
    val remaining get() = open.sumExactOf { it.cents }
    // 只取合同属性。不把截图大小、标题、还款进度或用户修改过的名称当成新订单。
    val identity get() = scanDigest("$bill|$origin|$principal|$fee|${rows.size}|${rows.first().day}".toByteArray())
}

internal object InstallmentScan {
    private val part = Regex("""^(\d{1,2})[/／](\d{1,2})([^\d.]{0,12})(\d{1,8}\.\d{2})(?!\d)""")
    private val due = Regex("""还款日[:：]?(\d{4}-\d{2}-\d{2})""")
    private val stamp = Regex("""(20\d{2})[年-](\d{1,2})[月-](\d{1,2})日?(\d{2}:\d{2}:\d{2})""")
    private val price = Regex("""(\d{1,8}\.\d{2})""")
    private fun amount(s: String) = price.find(s)?.value?.let(::parseFee)
    private fun parseFee(s: String) = if (s == "0.00") 0L else parseReceiptCents(s)

    fun read(text: String, bill: Boolean): PartDraft {
        val lines = text.lines().map { JdBillParser.normalizeLine(it).replace(Regex("\\s+"), "") }
            .filter { it.isNotBlank() }
        val positions = lines.indices.filter { part.containsMatchIn(lines[it]) }
        require(positions.isNotEmpty()) { "未读到期号，请选择包含每期金额与还款日的完整详情。" }
        val head = lines.take(positions.first())
        val origin = head.mapNotNull { stamp.find(it) }.map {
            val (y,m,d,t) = it.destructured
            LocalDate.of(y.toInt(),m.toInt(),d.toInt()).toString() + " " + t
        }.distinct().singleOrNull() ?: error("缺少唯一分期时间，请选择含下单时间的详情。")
        val rows = linkedMapOf<Int,PartRow>()
        var count = 0
        for ((i,pos) in positions.withIndex()) {
            val line = lines[pos]
            val (num,total,status,value) = part.find(line)!!.destructured
            val idx = num.toInt()
            if (count == 0) count = total.toInt()
            require(count in 1..60 && total.toInt() == count && idx in 1..count) { "期号不一致，暂不能关联。" }
            val section = lines.subList(pos,positions.getOrNull(i+1) ?: lines.size).joinToString("")
            val date = due.find(section)?.groupValues?.get(1)
            // 重叠分片可能只有上半行，完整行由相邻分片提供。
            if (date == null) {
                require(positions.any { it != pos && lines[it] == line }) { "期次缺少还款日，请重新选择完整详情。" }
                continue
            }
            val paid = status.contains("已结清") || status.contains("已还清") ||
                (status.contains("还清") && !status.contains("未") && !status.contains("待"))
            require(!status.contains("逾期") && !status.contains("部分") && !status.contains("退款")) {
                "存在逾期、部分还款或退款，请先核对原账单。"
            }
            val feeText = Regex(if (bill) """含服.?务费""" else """含.{0,2}息""").find(section)
            val fee = feeText?.let { amount(section.substring(it.range.last+1).takeWhile { ch -> ch.isDigit() || ch == '.' }) }
            val row = PartRow(idx, LocalDate.parse(date), requireNotNull(parseReceiptCents(value)), fee, paid)
            val old = rows[idx]
            require(old == null || old == row) { "同一期出现冲突，请重选清晰截图。" }
            rows[idx] = row
        }
        val sorted = rows.values.sortedBy { it.index }
        require(sorted.size == count) { "只读到 ${sorted.size}/$count 期，需包含已还和未还的完整列表。" }
        require(sorted.zipWithNext().all { (a,b) ->
            YearMonth.from(a.day).plusMonths(1) == YearMonth.from(b.day) && (a.paid || !b.paid)
        }) { "期次不连续或还款状态冲突，请核对原图。" }
        val sum = sorted.sumExactOf { it.cents }
        val fees = sorted.mapNotNull { it.fee }
        val feeHeader = head.firstOrNull {
            if (bill) it.contains(Regex("""分期.务费\d""")) else it.contains(Regex("""含.{0,2}息\d"""))
        }?.let(::amount)
        val fee = feeHeader ?: fees.takeIf { it.size == count }?.sum() ?: error("未读全分期费用，请补充完整详情。")
        require(fee < sum && (fees.size != count || fees.sum() == fee) &&
            sorted.none { it.fee != null && it.fee > it.cents }) { "分期费用与每期明细不符。" }
        val principal = sum - fee
        val declared = head.firstNotNullOfOrNull { line ->
            if (bill && (line.contains("分期本金") || line.contains("分期金额") || line.contains("月账单") && line.contains("对应")))
                amount(line)
            else if (!bill && line.startsWith("分期总")) amount(line) else null
        }
        require(declared != null && declared == if (bill) principal else sum) { "分期总额与逐期金额不符，请核对本金和已含费用。" }
        val remainingIndex = head.indexOfFirst { it.contains("剩余应还") || it.contains("剩余待还") }
        val remaining = sorted.filterNot { it.paid }.sumExactOf { it.cents }
        if (remainingIndex >= 0) {
            val value = amount(head[remainingIndex]) ?: head.getOrNull(remainingIndex+1)?.let(::amount)
            require(value == remaining) { "剩余应还与未结清期次不符，暂不能关联。" }
        } else require(bill && sorted.any { it.paid }) { "缺少剩余应还或结清标记，请选完整详情。" }
        val discount = head.firstOrNull { it.contains("减免") }?.substringAfter("减免")?.let(::amount)
        val name = if (bill) origin.take(7) + " 账单分期" else head.firstOrNull { it.startsWith("分期商品") }
            ?.removePrefix("分期商品")?.trim('>', '›', '》', '：', ':')?.take(48).orEmpty()
        return PartDraft(bill, name, sorted, principal, fee, discount, origin)
    }
}
