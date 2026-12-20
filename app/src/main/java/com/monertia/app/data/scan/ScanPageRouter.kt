package com.monertia.app.data.scan

import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

internal val receiptClock = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
    .withResolverStyle(ResolverStyle.STRICT)

internal fun scanDigest(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

data class ReceiptDraft(
    val income: Boolean, val cents: Long, val time: String, val merchant: String,
    val imageHash: String, val orderHash: String?
)

enum class ScreenshotKind(val label: String) {
    SCHEDULE("月度待还账单"), CASH("普通收支"), SUMMARY("账户概览"),
    ITEM("商品分期"), BILL_PLAN("账单分期"), DETAIL("消费明细"),
    REFUND("退款"), REPAYMENT("还款"), CREDIT("信用消费"), UNKNOWN("类型待核对")
}

data class ScreenshotRoute(
    val kind: ScreenshotKind, val platform: String, val receipt: ReceiptDraft? = null,
    val hint: ScanProductHint? = null, val warning: String? = null, val installment: PartDraft? = null, val detail: MonthlyDetail? = null
) {
    val title get() = listOf(platform, kind.label).filter { it.isNotEmpty() }.joinToString(" · ")
}

internal object ScanPageRouter {
    private val number = """(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d{1,2})?"""
    private val money = Regex("""(?:实际支付|实付金额|实付|支付金额|付款金额|交易金额|到账金额|收款金额|入账金额|已支付|已收款|扣费金额|支出|收入|支付成功|收款成功|付款成功|到账成功|收钱到账|成功收款|消费金额)[:：]?(?=[+-]?[¥￥]?\d)""")
    private val standalone = Regex("""^[+-]?[¥￥]?($number)元?$""")
    private val date = Regex("""(?<!\d)(20\d\d)[年./-](\d{1,2})[月./-](\d{1,2})日?\s*(\d{1,2})[:：](\d{2})(?:[:：]?(\d{2}))?(?![\d:：])""")
    private val order = Regex("""(?:交易单号|交易号|支付单号|订单编号|订单号)[:：]?([A-Za-z0-9-]{8,64})(?![A-Za-z0-9*…])""")
    private val merchant = Regex("""^(?:商[户戶]全[称稱]|商[户戶]名[称稱]|商家名[称稱]|商[户戶]|交易对方|收款方|付款方)[:：]?(.{1,40})$""")

    fun classify(text: String, imageHash: String = ""): ScreenshotRoute {
        val lines = text.lines().map { JdBillParser.normalizeLine(it).replace(Regex("\\s+"), "") }
            .filter { it.isNotBlank() }
        val all = lines.joinToString("")
        fun has(vararg words: String) = words.any { it in all }
        val hints = buildList {
            if (has("京东白条","白条账单","白条")) add(ScanProductHint.JD_BAITIAO)
            if (has("花呗") || has("全部待还") && has("淘宝") && has("猫交易") && has("还款日")) add(ScanProductHint.HUABEI)
            // Meituan's "全部待还" overview often omits the product name. The paired labels
            // "待计入账单" + "分期待还" are stable in that layout and avoid guessing from a bare amount.
            if (has("美团月付","月付账单","月付分期") ||
                has("待计入账单","分期待还") ||
                // Meituan's installment detail pages may omit the product
                // name. These labels occur together in its bill-level layout
                // and distinguish it from a bare generic installment page.
                has("账单分期详情") && has("关联账单","分期服务费","支付方式","分期计划") ||
                // Its item-level detail uses the subsidy badge and a named
                // installment item even when the header has no platform name.
                has("国家贴息") && has("分期商品")) add(ScanProductHint.MEITUAN)
        }
        val hint = hints.singleOrNull()
        val platform = hint?.displayName ?: when {
            has("微信支付","微信收款","微信账单") -> "微信"
            has("支付宝") -> "支付宝"
            has("银行") -> "银行"
            else -> ""
        }
        fun route(kind: ScreenshotKind, warning: String? = null) =
            ScreenshotRoute(kind, platform, hint = hint, warning = warning)
        if (hints.size > 1) return route(ScreenshotKind.UNKNOWN, "同页包含多个信用产品，请分别选择。")
        val months = Regex("""\d{1,2}月(?:\d{1,2}日)?(?:待还|应还|需还)""").findAll(all).count()
        fun detail(kind: ScreenshotKind): ScreenshotRoute {
            return try {
                route(kind).copy(installment = InstallmentScan.read(text, kind == ScreenshotKind.BILL_PLAN))
            } catch (e: Exception) {
                route(kind, if (e is IllegalArgumentException || e is IllegalStateException) e.message
                    else "分期日期或金额不清晰，请重新选择完整详情。")
            }
        }
        if (has("账单分期详情","账单分期明细")) return detail(ScreenshotKind.BILL_PLAN)
        if (has("交易分期","商品分期详情","分期明细","分期详情","分期商品")) return detail(ScreenshotKind.ITEM)
        if (has("月总计账单","消费明细","交易明细列表","本月消费明细","入账周期") && months < 2)
            return try {
                require(hint == ScanProductHint.HUABEI)
                route(ScreenshotKind.DETAIL).copy(detail = MonthlyDetailParser.read(normalizedDetail(text)))
            } catch (e: Exception) {
                route(ScreenshotKind.DETAIL, detailWarning(e))
            }
        if (hint == ScanProductHint.MEITUAN && has("月付分期购","分期购") && has("可用","免息") && months < 2)
            return route(ScreenshotKind.SUMMARY)
        if (months < 2 && !has("剩余待还") &&
            (has("可用额度","可提现","总额度","剩余额度","总欠款","下月待还","本月待还","我的服务","总计额度") ||
                hint != null && has("我的账单","我的待还","查看我的","我的全部","我的借款","账单助手","花呗额度","花呗账单")))
            return route(ScreenshotKind.SUMMARY)
        if (has("全部待还","全部账单","未来待还","未来账单","未来还款","待还计划") ||
            months >= 2 || has("剩余待还") && has("还款日") ||
            Regex("""20\d{2}年\d{1,2}月\d{1,2}日""").containsMatchIn(all) && has("应还","待还"))
            return route(ScreenshotKind.SCHEDULE)
        if (has("退款","退回","已退","退货")) return route(ScreenshotKind.REFUND)
        if (has("可用额度","可提现","总额度","剩余额度","总欠款","下月待还","本月待还"))
            return route(ScreenshotKind.SUMMARY)
        if (has("还款","待还","已还清","应还")) return route(ScreenshotKind.REPAYMENT)
        if (hint != null || has("信用卡","分期","先用后付","月付")) return route(ScreenshotKind.CREDIT)
        if (has("失败","撤销","关闭","待支付","待付款","处理中","待收款","转账","提现","充值","美元","港币","外币","USD","$"))
            return route(ScreenshotKind.UNKNOWN, "交易状态、币种或资金流向不适合按普通收支导入。")
        val signed = lines.filter { (it.startsWith("-") || it.startsWith("+")) && standalone.matches(it) &&
            (it.contains('¥') || it.contains('.') || it.endsWith("元")) }.singleOrNull()
        val expense = has("已支付","支付成功","付款成功","交易成功支出","扣款成功","已付款","扣费成功","消费成功","交易类型支出") || has("交易成功") && signed?.startsWith("-") == true
        val income = has("已收款","收款成功","成功收款","收钱到账","到账成功","已到账","收入到账","入账成功","交易类型收入") || has("交易成功") && signed?.startsWith("+") == true
        if (expense == income || expense && signed?.startsWith("+") == true || income && signed?.startsWith("-") == true) return route(ScreenshotKind.UNKNOWN, "请选一张带有明确支付成功或收款成功信息的单笔凭证。")
        // Match the entire value after the label. For example, "2B.00" cannot
        // become ¥2 and a second amount cannot hide behind the first.
        val labelled = lines.mapNotNull { line ->
            val normalized = line.replace("金額", "金额")
            money.find(normalized)?.let { normalized.substring(it.range.last + 1) }
        }
        val values = labelled + lines.filter { line ->
            (line.contains('¥') || line.endsWith("元") || line.contains('.')) && standalone.matches(line)
        }
        val value = values.singleOrNull()
        val cents = value?.takeUnless {
            expense && it.startsWith("+") || income && it.startsWith("-")
        }?.let { standalone.matchEntire(it)?.groupValues?.get(1) }?.let(::parseReceiptCents)
        val dates = lines.flatMap { date.findAll(it).toList() }
        val orders = lines.flatMap { line -> order.findAll(line).map { it.groupValues[1] }.toList() }.distinct()
        if (orders.size > 1 || dates.size > 1 ||
            Regex("支付成功|收款成功|付款成功|已支付").findAll(all).count() > 1)
            return route(ScreenshotKind.UNKNOWN, "有多条交易信息，请裁剪到单笔详情。")
        if (cents == null) return route(ScreenshotKind.UNKNOWN, if (values.size > 1)
            "有多个金额，请保留一笔交易的实付或到账金额。" else "未读到有效金额，请选择含付款或到账金额的清晰凭证。")
        val clock = dates.singleOrNull()?.groupValues?.let { g ->
            runCatching { LocalDateTime.of(g[1].toInt(),g[2].toInt(),g[3].toInt(),
                g[4].toInt(),g[5].toInt(),g[6].toIntOrNull() ?: 0).format(receiptClock) }.getOrNull()
        }.orEmpty()
        val name = lines.firstNotNullOfOrNull { merchant.matchEntire(it)?.groupValues?.get(1) }.orEmpty()
        return ScreenshotRoute(ScreenshotKind.CASH, platform, ReceiptDraft(income, cents, clock,
            name, imageHash, orders.singleOrNull()?.let { scanDigest(it.toByteArray()) }))
    }

    fun routePages(routes: List<ScreenshotRoute>, pages: List<String>): ScreenshotRoute {
        if (pages.size < 2 || routes.none { it.kind == ScreenshotKind.DETAIL }) return routeBatch(routes)
        val result = ScreenshotRoute(ScreenshotKind.DETAIL,"花呗",hint = ScanProductHint.HUABEI)
        return try {
            require(routes.size == pages.size && routes.first().kind == ScreenshotKind.DETAIL &&
                routes.any { it.hint == ScanProductHint.HUABEI } &&
                routes.all { it.hint == null || it.hint == ScanProductHint.HUABEI })
            val lines = pages.map { page ->
                require(!Regex("""白条|美团月付|支付成功|收款成功|商品分期详情|账单分期详情""").containsMatchIn(page))
                normalizedDetail(page)
            }
            result.copy(detail = MonthlyDetailParser.stitch(lines))
        } catch (e: Exception) {
            result.copy(warning = detailWarning(e))
        }
    }

    private fun normalizedDetail(text: String) = JdBillParser.normalizeLines(text).map { raw ->
        val compact = raw.replace(Regex("""\s+"""), "")
        require(!Regex("""[-+]¥?\d+\.\d{2}$""").containsMatchIn(raw) ||
            compact.startsWith("退款成功+") || compact.startsWith("退款到账+") || compact.startsWith("已还款+"))
        compact
    }

    private fun detailWarning(e: Exception) =
        if ((e is IllegalStateException || e is IllegalArgumentException) &&
            e.message?.firstOrNull()?.let { it in '\u4e00'..'\u9fff' } == true) e.message
        else "请按顺序选择同一花呗账期的明细，保留总额、完整日期和还款日。"

    fun routeBatch(routes: List<ScreenshotRoute>): ScreenshotRoute {
        if (routes.size == 1) return routes.single()
        val hints = routes.mapNotNull { it.hint }.distinct()
        if (routes.any { it.kind != ScreenshotKind.SCHEDULE } || hints.size > 1)
            return ScreenshotRoute(ScreenshotKind.UNKNOWN, "", warning = "普通收支和分期详情请每次选择一张。多选请使用同一平台的月表，或按顺序选择同一期花呗明细。")
        return ScreenshotRoute(ScreenshotKind.SCHEDULE, hints.singleOrNull()?.displayName.orEmpty(), hint = hints.singleOrNull())
    }
}

internal fun parseReceiptCents(text: String): Long? {
    if (!Regex("""(?:\d{1,3}(?:,\d{3})+|\d{1,9})(?:\.\d{1,2})?""").matches(text.trim())) return null
    return runCatching { text.trim().replace(",", "").toBigDecimal().movePointRight(2).longValueExact() }
        .getOrNull()?.takeIf { it in 1..99_999_999_999L }
}
