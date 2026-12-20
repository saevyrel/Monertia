/*
 * Ported and adapted from SmartLedger's BillImport.kt / BillImportTest.kt
 * (MIT License, Copyright (c) 2026 SmartLedger).
 * The full MIT permission notice is kept in StatementParser.kt.
 */
package com.monertia.core.importing

/** 渠道：只识别微信、支付宝官方账单；UNKNOWN 用于解析失败及上游自导出 CSV 兼容。 */
enum class StatementChannel { WECHAT, ALIPAY, UNKNOWN }

/**
 * 行方向（解析层语义，最终记账类型由应用层按 M3 规则决定）：
 * - EXPENSE：余额/储蓄卡等现金类支出（payMethod 保留真实扣款方式）；
 * - INCOME：现金类收入；
 * - REFUND：退款收入（含由「成功退款」列生成的 synthetic 行）；
 * - TRANSFER：转账/红包/提现/充值/零钱通/余额宝/理财等资金划转；
 * - CREDIT：信用消费（花呗/白条/月付/分付/信用卡等，productHint 给出产品线索）；
 * - REPAYMENT：无法归到具体信用产品的还款/信用借还；
 * - REPAYMENT_CREDIT：可识别信用产品的还款（花呗/信用卡/白条等）；
 * - IGNORE：交易未成功/关闭、不计收支且非资金划转、收/支或时间金额无法解析等；
 *   行本身仍会保留，供应用层展示原因或跳过。
 *
 * 注意：支付平台（微信/支付宝）不等于实际扣款账户，资金账户只能由 [StatementRow.payMethod] /
 * [StatementRow.productHint] 推断，绝不能用 channel 直接当作资金账户。
 */
enum class StatementDirection {
    EXPENSE,
    INCOME,
    REFUND,
    TRANSFER,
    CREDIT,
    REPAYMENT,
    REPAYMENT_CREDIT,
    IGNORE
}

/**
 * 一条账单明细（不可变、无 Android 依赖，可稳定序列化）。
 *
 * 字段映射约定：
 * - [merchant]：商品/商品名称/商品说明（缺失时回退交易对方）；账单里没有单独的「商户名」列时，
 *   展示用的商户名请优先取 [counterparty]（交易对方原文）。自导出 CSV 的 [merchant] 即商户列。
 * - [counterparty]：交易对方原文。
 * - [payMethod]：支付方式 / 收付款方式原文（零钱、储蓄卡、信用卡、花呗、余额宝……）。
 * - [productHint]：识别出的信用产品规范词（花呗/借呗/白条/信用购/分付/抖音月付/美团月付/月付/
 *   先用后付/有钱花/分期乐/任性付/京东金条/信用卡）；非信用行也可能带支付方式线索，应用层不要
 *   只凭 productHint 非空就当作信用消费，应结合 direction。
 * - [refundOfOrderId]：退款行对应的原交易单号（能匹配时）；非退款行为 null。
 * - [dedupeKey]：建议的 external_refs.externalId 键。同一订单的消费行与退款行可能共享交易单号
 *   （微信退款、支付宝原单退款），退款行会附加 `#refund`；无交易单号时 [orderId] 已是稳定指纹。
 *   该字段作为构造参数保存（默认按 direction + orderId 计算），便于稳定序列化；若 copy 时改了
 *   direction/orderId，请同步传入新的 dedupeKey（或使用 [dedupeKeyFor]）。
 */
data class StatementRow(
    val channel: StatementChannel = StatementChannel.UNKNOWN,
    /** 来源系统："wechat" / "alipay"；自导出兼容为 "own"；未知为 "unknown"。 */
    val sourceSystem: String = "unknown",
    /** 交易单号/交易号/交易订单号；没有时使用 `fp:` 开头的稳定指纹。 */
    val orderId: String = "",
    /** 交易发生时间（epoch millis，按东八区解析；无法解析时为 0 且 direction=IGNORE）。 */
    val occurredAt: Long = 0L,
    /** 金额绝对值（分）；无法解析时为 0 且 direction=IGNORE。 */
    val amountCents: Long = 0L,
    val direction: StatementDirection = StatementDirection.IGNORE,
    /** 原始交易类型/分类原文（如 商户消费、即时到账、退款、信用卡还款）。 */
    val rawType: String = "",
    /** 商户/商品名（商品/商品名称/商品说明；缺失回退交易对方）。 */
    val merchant: String? = null,
    /** 交易对方原文。 */
    val counterparty: String? = null,
    /** 收/付款方式原文（实际扣款线索，如 零钱、招商银行储蓄卡(1234)、花呗）。 */
    val payMethod: String? = null,
    /** 信用产品线索（花呗/白条/月付/分付/信用卡等）；无则为 null。 */
    val productHint: String? = null,
    /** 退款对应的原交易单号（能匹配时）；非退款行为 null。 */
    val refundOfOrderId: String? = null,
    /** 交易状态原文（如 支付成功、已全额退款、交易关闭）。 */
    val status: String? = null,
    /** 原始行摘要，用于追溯；字段以 ` | ` 连接，synthetic 退款行会追加说明。 */
    val rawText: String = "",
    /** external_refs 建议键：退款行附加 `#refund`，避免与原消费共享交易单号时冲突。 */
    val dedupeKey: String = dedupeKeyFor(direction, orderId)
) {
    companion object {
        /** 计算建议的 externalId：普通行 = orderId；退款行 = 原 orderId + `#refund`（已带则不变）。 */
        fun dedupeKeyFor(direction: StatementDirection, orderId: String): String =
            if (direction == StatementDirection.REFUND && !orderId.endsWith("#refund")) {
                "$orderId#refund"
            } else {
                orderId
            }
    }
}

/**
 * 一次解析结果。
 * - [error] 非空表示整份文件无法识别/无法读取（此时 [rows] 为空）；表头识别成功但无数据行不算 error，
 *   会给出 warning。
 * - [warnings] 为可展示的诊断信息（保留为 IGNORE 的行、缺失单号改用指纹、多文件/多表选择等）。
 */
data class ParsedStatement(
    val channel: StatementChannel = StatementChannel.UNKNOWN,
    val rows: List<StatementRow> = emptyList(),
    /** 整份无法识别/解析失败原因；成功为 null。 */
    val error: String? = null,
    val warnings: List<String> = emptyList()
)
