/*
 * Classification rules ported and adapted from SmartLedger's BillImport.kt
 * (isCredit / isFundMovement / skipReason / refund matching) — MIT License,
 * Copyright (c) 2026 SmartLedger. See StatementParser.kt for the full notice.
 */
package com.monertia.core.importing

import com.monertia.core.model.TimeX

/** 账单「收/支」列（或自导出「类型」）的原始语义。 */
internal enum class RawDirection { EXPENSE, INCOME, NONE, UNKNOWN }

/**
 * 行分类纯函数。移植上游规则，并按 Monertia M3 契约把「跳过原因」提升为可区分的 direction：
 * - 上游 skipReason 中的 信贷消费 → CREDIT（productHint 保留产品线索）；
 * - 交易未成功 → IGNORE（保留行与 status）；
 * - 不计收支 / 资金划转 → IGNORE / TRANSFER；
 * - 信用还款 → REPAYMENT_CREDIT（无产品线索的还款 → REPAYMENT）；
 * - 退款 → REFUND。
 */
internal object StatementClassifier {

    private const val SEVEN_DAYS_MS = 7L * 24 * 60 * 60 * 1000

    /** 信用产品规范词（与上游 isCredit 的关键词表一致，并补充信用卡/美团月付/裸「月付」）。 */
    private val CREDIT_KEYWORDS: List<String> = listOf(
        "花呗",
        "借呗",
        "白条",
        "信用购",
        "分付",
        "抖音月付",
        "美团月付",
        "月付",
        "先用后付",
        "有钱花",
        "分期乐",
        "任性付"
    )

    private fun textOf(vararg parts: String?): String =
        parts.filterNot { it.isNullOrBlank() }.joinToString(" ")

    /**
     * 识别信用产品线索。
     * - 上游规则：方向/类型/商品/状态/支付方式/交易对方全文匹配 花呗/白条/信用购/借呗/分付/
     *   抖音月付/先用后付/有钱花/分期乐/任性付，以及 京东金条/金条支付/使用金条 三种金条写法
     *   （裸「金条」不算，避免「黄金金条旗舰店」被误判）。
     * - 信用卡：只看 类型/商品/状态/支付方式，不扫交易对方，避免商户名「信用卡店」全额误判；
     *   交易对方里的「信用卡」仅在还款语境下由 [repaymentCreditHint] 兜底。
     * - 裸「月付」沿用上游的全文扫描风格，覆盖美团月付/微信月付等变体。
     */
    fun creditProductHint(
        kind: String,
        product: String,
        status: String,
        payMethod: String,
        counterparty: String
    ): String? {
        val full = textOf(kind, product, status, payMethod, counterparty)
        if (full.contains("京东金条") || full.contains("金条支付") || full.contains("使用金条")) {
            return "京东金条"
        }
        for (keyword in CREDIT_KEYWORDS) {
            if (full.contains(keyword)) return keyword
        }
        val cardText = textOf(kind, product, status, payMethod)
        if (cardText.contains("信用卡")) return "信用卡"
        return null
    }

    /** 还款语境下允许从交易对方识别「信用卡」（如 交易对方=招商银行信用卡、商品=还款）。 */
    fun repaymentCreditHint(
        kind: String,
        product: String,
        status: String,
        payMethod: String,
        counterparty: String
    ): String? {
        creditProductHint(kind, product, status, payMethod, counterparty)?.let { return it }
        if (textOf(kind, product, status, payMethod, counterparty).contains("信用卡")) return "信用卡"
        return null
    }

    /**
     * 上游 skipReason 的「交易未成功」：状态或类型包含 失败/未支付/关闭且非成功。
     * 另补充 未付款/等待付款/待付款/已取消/已撤销 等明确的未完成态。
     */
    fun isUnsuccessful(kind: String, status: String): Boolean {
        val outcome = status + kind
        if (outcome.contains("失败") ||
            outcome.contains("未支付") ||
            outcome.contains("未付款") ||
            outcome.contains("等待付款") ||
            outcome.contains("待付款") ||
            outcome.contains("已取消") ||
            outcome.contains("已撤销")
        ) {
            return true
        }
        return outcome.contains("关闭") && !outcome.contains("成功")
    }

    /**
     * 信用/借款还款。
     * - 类型含 还款/借还/信用借还 → 还款（借呗借款/放款等收入不算还款）；
     * - 文本含「还款」且能识别信用产品，或类型本身是信用/贷款/借还 → 还款（信用卡还款走这里）；
     * - 转账/红包类带「还款」但无信用产品线索 → 不抢 TRANSFER（如给个人的转账备注还款）。
     */
    fun isRepayment(
        rawDirection: RawDirection,
        kind: String,
        product: String,
        status: String,
        payMethod: String,
        counterparty: String,
        creditHint: String?
    ): Boolean {
        val text = textOf(kind, product, status, payMethod, counterparty)
        val repayWord = text.contains("还款")
        val kindRepay = kind.contains("还款") || kind.contains("借还") || kind.contains("信用借还")
        val borrowingIncome = rawDirection == RawDirection.INCOME &&
            (product.contains("借款") || product.contains("放款") || product.contains("借出") ||
                kind.contains("借款"))
        if (kindRepay) {
            if (borrowingIncome) return false
            return true
        }
        if (!repayWord) return false
        val transferLike = kind.contains("转账") || kind.contains("红包")
        if (transferLike && creditHint == null) return false
        return creditHint != null ||
            kind.contains("信用") ||
            kind.contains("贷款") ||
            kind.contains("借") ||
            product.contains("还款") ||
            status.contains("还款")
    }

    /**
     * 真实退款行：收/支为收入或不计收支，且出现退款语义。
     * 「退回」主要用于「退回至花呗」等信用退款；支出行（如支付宝「退回至花呗」但收/支=支出）
     * 仍按上游视为信用消费，不算退款。
     */
    fun isRefundRow(
        rawDirection: RawDirection,
        kind: String,
        product: String,
        status: String,
        counterparty: String
    ): Boolean {
        if (rawDirection != RawDirection.INCOME && rawDirection != RawDirection.NONE) return false
        val text = textOf(kind, product, status, counterparty)
        return text.contains("退款") || text.contains("退回")
    }

    /**
     * 资金划转（上游 isFundMovement 的移植与 M3 扩展）：
     * - 交易对方含 提现；类型含 提现/零钱通/余额宝/理财通；类型为 充值/零钱充值…（商品名里的
     *   「充值600点券」是消费，不排除）；交易对方含 零钱通/余额宝/理财通（旧版支付宝理财收益）；
     * - M3 新增：类型含 转账/红包/群收款/AA收款、投资理财/理财/基金 → TRANSFER；
     * - 不计收支行的商品为 转入/转出/提现/充值 → TRANSFER。
     * 注意：支付方式里的「余额宝/零钱通」是消费（如用余额宝付款），不在排除范围；「扫二维码付款」
     * 即使状态为已转账也仍是消费（沿用上游测试语义）。
     */
    fun isTransfer(
        kind: String,
        product: String,
        counterparty: String,
        rawDirection: RawDirection
    ): Boolean {
        if (counterparty.contains("提现")) return true
        if (counterparty.contains("零钱通") || counterparty.contains("余额宝") || counterparty.contains("理财通")) {
            return true
        }
        if (kind.contains("提现") ||
            kind.contains("零钱通") ||
            kind.contains("余额宝") ||
            kind.contains("理财通") ||
            kind.contains("投资理财") ||
            kind.contains("理财") ||
            kind.contains("基金")
        ) {
            return true
        }
        if (kind == "充值" || kind.startsWith("零钱充值") || kind.startsWith("账户充值")) return true
        if (kind.contains("转账") || kind.contains("红包") || kind.contains("群收款") || kind.contains("AA收款")) {
            return true
        }
        if (rawDirection == RawDirection.NONE) {
            val p = product.trim()
            if (p == "转入" || p == "转出" || p.startsWith("转入") || p.startsWith("转出") ||
                p == "提现" || p == "充值"
            ) {
                return true
            }
        }
        return false
    }

    /**
     * 解析层方向，判定顺序：
     * 1) 交易未成功/关闭 → IGNORE（保留行；比上游先判信贷更贴近「未发生」语义）；
     * 2) 明确退款行 → REFUND（即使分类是信用借还，也优先退款语义）；
     * 3) 还款 → REPAYMENT_CREDIT（识别到产品）/ REPAYMENT；
     * 4) 资金划转 → TRANSFER（转账/红包/提现/充值/理财/零钱通/余额宝）；
     * 5) 其余按收/支：支出 → 信用线索则 CREDIT 否则 EXPENSE；收入 → INCOME；
     *    不计收支/无法识别 → IGNORE。
     */
    fun classifyDirection(
        rawDirection: RawDirection,
        kind: String,
        product: String,
        status: String,
        payMethod: String,
        counterparty: String,
        creditHint: String?
    ): StatementDirection {
        if (isUnsuccessful(kind, status)) return StatementDirection.IGNORE

        val repayHint = repaymentCreditHint(kind, product, status, payMethod, counterparty)
        if (isRepayment(rawDirection, kind, product, status, payMethod, counterparty, repayHint)) {
            return if (repayHint != null) StatementDirection.REPAYMENT_CREDIT else StatementDirection.REPAYMENT
        }

        if (isRefundRow(rawDirection, kind, product, status, counterparty)) {
            return StatementDirection.REFUND
        }

        if (isTransfer(kind, product, counterparty, rawDirection)) {
            return StatementDirection.TRANSFER
        }

        return when (rawDirection) {
            RawDirection.EXPENSE -> if (creditHint != null) StatementDirection.CREDIT else StatementDirection.EXPENSE
            RawDirection.INCOME -> StatementDirection.INCOME
            RawDirection.NONE, RawDirection.UNKNOWN -> StatementDirection.IGNORE
        }
    }

    /** 两个交易对方是否可视为同一商户/对方（互相包含，非空；沿用上游 coversRefund 规则）。 */
    fun counterpartiesMatch(left: String?, right: String?): Boolean {
        val a = left?.trim().orEmpty()
        val b = right?.trim().orEmpty()
        if (a.isEmpty() || b.isEmpty()) return false
        return a.contains(b) || b.contains(a)
    }

    /** 退款配对窗口：一周内（沿用上游 coversRefund）。 */
    fun withinRefundWindow(leftMillis: Long, rightMillis: Long): Boolean =
        TimeX.withinMillis(leftMillis, rightMillis, SEVEN_DAYS_MS)
}
