package com.monertia.core.notification

/**
 * 通知来源分类：把包名 / 采集来源映射为「渠道」，再映射为账本来源 role。
 * 解析器与决策层共用这套映射，避免两处规则漂移。
 */
object NotificationSourceClassifier {

    const val SMS_CHANNEL = "短信"

    private val CARRIER_PACKAGE_HINTS = listOf(
        "chinamobile" to "中国移动",
        "10086" to "中国移动",
        "chinaunicom" to "中国联通",
        "10010" to "中国联通",
        "chinatelecom" to "中国电信",
        "10000" to "中国电信"
    )

    private val SMS_PACKAGE_HINTS = setOf(
        "sms", "mms",
        "com.android.mms",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "com.miui.smsextra"
    )

    /** 渠道名；未知来源返回 null（不臆造渠道）。 */
    fun channelOf(captured: CapturedNotification): String? {
        val platform = NotificationPlatform.resolve(captured.packageName)
        if (platform != null && platform.group != PlatformGroup.CARRIER) return platform.channel
        if (isSms(captured)) return SMS_CHANNEL
        return null
    }

    /** 短信来源：显式 source=SMS、短信包名，或发送方号码（纯数字，如 95588 / 10086）。 */
    fun isSms(captured: CapturedNotification): Boolean {
        if (captured.source == CaptureSource.SMS) return true
        val pkg = captured.packageName.trim()
        if (pkg.lowercase() in SMS_PACKAGE_HINTS) return true
        return pkg.isNotEmpty() && pkg.all { it.isDigit() }
    }

    fun isBankAppPackage(packageName: String): Boolean =
        NotificationPlatform.resolve(packageName)?.group == PlatformGroup.BANK

    /**
     * 运营商识别：发送方（包名或短信标题里的号码）是运营商，或正文出现运营商全称。
     * 注意：不拿正文里的裸数字（如 10086）当发送号码，避免把金额/卡号误判成运营商；
     * 且只认「中国电信」等全称，避免把「电信诈骗」误判成运营商。
     */
    fun carrierOf(captured: CapturedNotification, normalizedTitle: String, normalizedText: String): String? {
        NotificationPlatform.resolve(captured.packageName)?.takeIf { it.group == PlatformGroup.CARRIER }?.let { return it.channel }
        val sender = (captured.packageName + " " + normalizedTitle).lowercase()
        CARRIER_PACKAGE_HINTS.firstOrNull { sender.contains(it.first) }?.let { return it.second }
        val haystack = normalizedTitle + " " + normalizedText
        return when {
            haystack.contains("中国移动") -> "中国移动"
            haystack.contains("中国联通") -> "中国联通"
            haystack.contains("中国电信") -> "中国电信"
            else -> null
        }
    }

    fun isWalletChannel(channel: String?): Boolean =
        channel != null && NotificationPlatform.entries.any { it.group == PlatformGroup.PAYMENT && it.channel == channel }

    fun isBankChannel(channel: String?): Boolean =
        channel != null && (channel == "银行" || NotificationPlatform.entries.any { it.group == PlatformGroup.BANK && it.channel == channel })

    fun isCarrierChannel(channel: String?): Boolean =
        channel == "中国移动" || channel == "中国联通" || channel == "中国电信"

    private val CARRIER_HARD_BILL_MARKERS = listOf(
        "本月账单", "月度账单", "月账单", "本期账单", "账户账单", "话费账单",
        "消费账单", "账单已出", "账单提醒", "缴费提醒", "应缴", "待缴",
        "账单金额", "账单合计", "当月消费汇总", "消费汇总", "出账"
    )

    private val CARRIER_DESCRIPTIVE_BILL_MARKERS = listOf(
        "账期", "套餐费", "月租", "通信费", "费用明细"
    )

    private val CARRIER_BILL_MARKERS = CARRIER_HARD_BILL_MARKERS + CARRIER_DESCRIPTIVE_BILL_MARKERS

    private val CARRIER_STRONG_COMPLETION_MARKERS = listOf(
        "话费充值成功", "充值成功", "充值到账", "交费成功",
        "交费金额已到账", "话费已到账", "充值卡充值"
    )

    private val CARRIER_TOPUP_AMOUNT_ARRIVED = Regex("""交费金额.{0,16}已到账|充值.{0,12}已到账""")

    private val CARRIER_CONDITIONAL_TOPUP = Regex(
        """(?:充值成功|交费成功|充值到账|到账)(?:可|即|后|享|抵|减|送|返)|(?:若|如|如果).{0,6}(?:已充值|已交费|已缴费)"""
    )

    fun carrierBillMarker(raw: String): String? =
        CARRIER_BILL_MARKERS.firstOrNull { raw.contains(it) }

    fun carrierHardBillMarker(raw: String): String? =
        CARRIER_HARD_BILL_MARKERS.firstOrNull { raw.contains(it) }

    /**
     * 运营商强完成态信号（如充值成功、交费成功、交费金额已到账）。
     * 排除条件/促销句式（如“充值成功可自动抵扣”“若已交费请忽略”）。
     */
    fun carrierStrongCompletionSignal(raw: String): String? {
        if (CARRIER_CONDITIONAL_TOPUP.containsMatchIn(raw)) return null
        CARRIER_STRONG_COMPLETION_MARKERS.firstOrNull { raw.contains(it) }?.let { return it }
        return CARRIER_TOPUP_AMOUNT_ARRIVED.find(raw)?.value
    }

    /**
     * 运营商月账单/应缴通知判定：仅限非钱包、非银行来源（避免把微信/支付宝支付“中国移动话费账单”的实际扣款误拦截）。
     * 若命中强完成态且无强账单出账/应缴措辞，优先视为充值确认而非账单忽略。
     */
    fun isCarrierBill(
        captured: CapturedNotification,
        normalizedTitle: String = "",
        normalizedText: String = ""
    ): Boolean {
        val channel = channelOf(captured)
        if (isWalletChannel(channel) || isBankChannel(channel) || isBankAppPackage(captured.packageName)) return false
        val title = normalizedTitle.ifEmpty { NotificationIdentity.normalize(NotificationPayload.effectiveTitle(captured)) }
        val text = normalizedText.ifEmpty { NotificationIdentity.normalize(NotificationPayload.effectiveText(captured)) }
        val carrier = carrierOf(captured, title, text) ?: return false
        if (!isCarrierChannel(carrier)) return false
        val raw = listOf(title, text).filter { it.isNotEmpty() }.joinToString(" ")
        if (carrierHardBillMarker(raw) != null) return true
        if (carrierStrongCompletionSignal(raw) != null) return false
        return carrierBillMarker(raw) != null
    }

    /** 通知来源对应的账本来源 role；无法判定时返回 null（不参与跨渠道自动匹配）。 */
    fun roleOf(captured: CapturedNotification, parsed: ParsedNotification): TxSourceRole? {
        val channel = parsed.channel
        if (parsed.evidenceType == EvidenceType.CARRIER_TOPUP_CONFIRMATION || isCarrierChannel(channel)) {
            return TxSourceRole.CARRIER_CONFIRMATION
        }
        if (channel == SMS_CHANNEL) return TxSourceRole.BANK_SMS
        if (isWalletChannel(channel)) return TxSourceRole.WALLET
        if (isBankChannel(channel)) return TxSourceRole.BANK_APP
        if (isSms(captured)) return TxSourceRole.BANK_SMS
        if (isBankAppPackage(captured.packageName)) return TxSourceRole.BANK_APP
        return null
    }
}

// ---------------------------------------------------------------- 规则常量

// 只扫描完整数字一次，同一处的字段名、人民币前缀和元后缀属于同一个金额。
private val MONEY_NUMBER = Regex(
    """(?<![\d.])(?<!\d,)(\d{1,3}(?:,\d{3})+|\d{1,9})(?:\.(\d{1,2}))?(?![\d.]|,\d|[:/-]\d)"""
)
private val MONEY_PREFIX = Regex("""(?:人民币|CNY|RMB|[¥￥])\s*[+＋-]?\s*$""", RegexOption.IGNORE_CASE)
private val FOREIGN_SUFFIX = Regex(
    """^\s*(?:[美欧澳加港日韩新台英]元|美金|日圆|港币|英镑|泰铢|[A-Za-z]{3}\b|%|折|万|亿|年|月|日|时|点|笔|张)""",
    RegexOption.IGNORE_CASE
)
private const val ACTUAL_LABEL = "(?:实付|实际支付|实际付款|实际扣款|实扣|实收|实际到账)(?:金额)?"
private val ACTUAL_VALUE = Regex("""$ACTUAL_LABEL\s*:?\s*(?:人民币|[¥￥])?\s*[+-]?\d""")
private val ACTUAL_FIELD = Regex("""$ACTUAL_LABEL$""")
private val REFUND_FIELD = Regex("""(?:退款|退回|退还)(?:金额|成功|到账)?$""")
private val TRANSACTION_FIELD = Regex(
    """(?:扣费|扣款|支付|付款|消费|交易|收款|收入|支出|到账|入账|还款|转账|充值|交费|订单|红包)金额$"""
)
private val COLON_FIELD = Regex("""(?:已付|已扣|扣费|扣款|支付|付款|消费|交易|退款|还款|转账|充值|收款)\s*:$""")
private val REFERENCE_FIELD = Regex(
    """(?:累计|合计|原支付|原交易|原订单|优惠|减免|立减|折扣|手续费|服务费|余额|可用额度|积分|标价|原价|汇率)(?:消费|收款|支付|交易|支出|收入)?(?:金额|共计|为)?$"""
)
private val UNFINISHED = Regex(
    """未支付|未付款|待支付|待付款|请付款|请支付|支付中(?![心国])|付款中(?!心)|支付失败|付款失败|交易失败|扣款失败|退款失败|退款处理中|退款申请已提交|退款审核中|(?:将|预计).{0,16}(?:原路退回|退至|退回至|退款到账)"""
)

/** 金额附近出现这些词，说明更像「交易金额」；用于与余额类关键词比较位置。 */
private val STRONG_AMOUNT_CONTEXT = listOf(
    "已支付", "支付成功", "实付", "付款", "消费", "支出", "扣款", "扣费",
    "退款", "退还", "还款", "收款", "入账", "收入", "到账", "转入", "转出",
    "转账金额", "交易金额", "支付金额", "付款金额", "消费金额", "退款金额",
    "交费金额", "充值金额", "红包金额", "订单金额", "金额"
)

/** 金额附近出现这些词，说明是余额/额度等参考数字，不能当作交易金额。 */
private val BALANCE_CONTEXT = listOf(
    "余额", "剩余", "可用", "额度", "账单", "应还", "待还", "积分", "优惠",
    "立减", "已省", "总计", "累计", "最低", "限额", "原价", "市场价", "参考价"
)

private val OTP_MARKERS = listOf(
    "验证码", "动态码", "校验码", "动态密码", "校验码", "安全码"
)

private val CARRIER_TOPUP_SIGNALS = listOf(
    "交费金额", "充值成功", "充值到账", "交费成功", "话费充值成功",
    "已到账", "到账金额", "充值卡充值", "话费已到账"
)

private val REPAYMENT_SUCCESS_MARKERS = listOf(
    "还款成功", "已还款", "还款完成", "自动还款成功", "已还清",
    "还款到账", "还款已到账", "已还本期"
)

private val REFUND_SUCCESS_MARKERS = listOf(
    "退款成功", "退款到账", "已退款", "已退回", "原路退回",
    "退回至", "退至", "退款已完成"
)

/**
 * 还款/账单提醒的显式措辞：只说明“本期要还/将来会扣”，不是已完成还款。
 * 命中后返回 [ParsedKind.REPAYMENT_REMINDER]（与还款成功 TRANSACTION、营销 IGNORED 区分）。
 */
private val REPAYMENT_REMINDER_MARKERS = listOf(
    "还款提醒", "账单提醒", "应还", "待还", "待还款", "请及时还款", "请按时还款",
    "最后还款日", "还款日", "最低还款", "本期账单", "本期应还", "账单已出", "还款通知"
)

/**
 * 强营销/推广措辞：出现且没有明确交易完成动作（支付成功/退款成功/还款成功/扣费凭证/内部划转）时，
 * 一律按营销忽略，不因“到账/立减/优惠”等字样被误记成收入或消费。
 */
private val PROMO_MARKERS = listOf(
    "优惠", "立减", "满减", "红包雨", "抽奖", "签到", "免息券", "省钱", "领券", "限时",
    "推荐", "猜你喜欢", "最高可", "秒杀", "折扣", "返现", "提额", "额度提升", "借款",
    "贷款", "理财", "基金", "保险", "广告", "活动", "领取", "免单", "会员", "低至",
    "免息", "分期免息", "大额", "福利", "抢购", "特惠"
)

private val SUCCESS_EXPENSE_MARKERS = listOf(
    "已支付", "支付成功", "付款成功", "已付款", "支付凭证", "付款凭证",
    "已扣款", "扣款成功", "扣费成功", "已扣费", "支出", "已消费", "消费成功"
)

private val EXPENSE_VERBS = listOf(
    "消费", "支出", "扣款", "扣费", "付款", "支付", "转出", "取现", "缴费"
)

private val INCOME_VERBS = listOf(
    "收入", "入账", "到账", "已收款", "工资", "转入", "汇入", "存入"
)

/** 转账结构标记：出现这些短语才说明是「转账通知」，而不是聊天里随口提到的“转账”。 */
private val TRANSFER_STRUCT_MARKERS = listOf(
    "[转账]", "[微信转账]", "微信转账", "请收款", "待收款", "收款提醒",
    "转账到账", "转账待确认", "发起转账", "转账凭证", "转账金额",
    "向你转账", "给你转账", "转账给你"
)

    private val RED_PACKET_MARKERS = listOf(
        "[微信红包]", "微信红包", "恭喜发财", "红包已到账", "红包已存入", "领取红包"
    )

    /** 只有这些“完成态”词才说明资金已领取；[转账] 请收款、恭喜发财等都只是提醒。 */
    private val CLAIMED_MARKERS = listOf(
        "已收款", "已领取", "已到账", "已存入", "收款成功", "领取成功", "已收下", "已收钱"
    )

// ---------------------------------------------------------------- 自动续费/扣费回执 & 内部划转

/**
 * 自动续费/扣费/免密支付回执的“已完成”词。
 * 这些词出现时说明扣费已经发生，即使同时出现“自动扣款/到期”等字样也应按回执处理；
 * 注意：单独的“自动续费/免密支付/扣费服务”只是语境（见 [RECEIPT_CONTEXT_MARKERS]），
 * 可能出现在开通通知或未来提醒里，必须结合 [ACTIVATION_MARKERS]/[FUTURE_RENEWAL_MARKERS] 判断。
 */
private val RECEIPT_COMPLETED_MARKERS = listOf(
    "扣费凭证", "已扣费", "扣费成功", "扣费服务已扣费", "已成功扣费", "成功扣费",
    "已扣费成功", "扣费已成功", "自动扣款成功", "自动扣费成功", "自动续费成功",
    "续费成功", "成功续费", "已续费", "免密支付成功", "免密扣款成功", "免密支付已扣款",
    "代扣成功", "已自动扣款", "已自动扣费", "已扣款", "扣款成功", "扣费完成"
)

/** 自动续费/免密/扣费语境：没有“成功/凭证”字样时按弱回执处理（需金额才自动入账）。 */
private val RECEIPT_CONTEXT_MARKERS = listOf(
    "自动续费", "自动扣款", "自动扣费", "免密支付", "免密扣款", "扣费服务", "扣费凭证",
    "扣费", "代扣", "会员续费", "服务续费"
)

/** 开通/管理/关闭类通知：不是本次已扣费回执。 */
private val ACTIVATION_MARKERS = listOf(
    "开通成功", "已开通", "开通了", "成功开通", "已关闭", "已取消", "关闭自动续费",
    "管理扣费服务", "已解约", "解约成功", "已停用", "已终止"
)

/** 自动续费未来时/提醒类：不是已完成扣费（避免“自动续费”被误当成未来扣款，也避免提醒被记成支出）。 */
private val FUTURE_RENEWAL_MARKERS = listOf(
    "将于", "即将", "预计", "待扣", "待续费", "请确保", "请保持", "余额不足",
    "扣款提醒", "续费提醒", "扣费提醒", "扣款日", "到期日", "自动扣款日", "下次扣费", "下次扣款"
)

/** 失败/取消/关闭类通知：不是已完成交易（修复“支付失败/扣费失败”被当成支出）。 */
private val FAILURE_MARKERS = listOf(
    "失败", "未成功", "已关闭", "已取消", "已解约", "解约成功", "已停用", "已终止",
    "扣款未成功", "扣费未成功"
)

/** 自动续费/扣费类通知可能使用的标题词（这些标题不是普通聊天联系人的名字）。 */
private val RECEIPT_TITLE_HINTS = listOf(
    "扣费凭证", "自动续费", "扣费服务", "扣费", "续费", "免密支付", "代扣"
)

/**
 * 标题不是服务通知时，正文命中这些强回执词仍按回执处理（避免“OPENCODE”这类商户标题被当成聊天）。
 * 单独的“自动续费”需配合金额/“微信自动续费/扣费/服务”等更明确语境，避免朋友聊天“我开了自动续费”误触发。
 */
private val RECEIPT_BODY_EXEMPT_TERMS = listOf(
    "扣费凭证", "扣费服务", "扣费金额", "扣费时间", "扣费成功", "已扣费", "已扣款",
    "扣款成功", "自动扣款成功", "自动扣费成功", "自动续费成功", "免密支付成功",
    "已成功扣费", "代扣成功", "微信自动续费"
)

/** 零钱/余额/银行卡内部划转的强短语（钱包提现、零钱充值、余额充值、转入零钱等）。 */
private val SELF_TRANSFER_WALLET_MARKERS = listOf(
    "零钱充值", "充值零钱", "充值到零钱", "充值到微信零钱", "微信零钱充值", "零钱已充值",
    "零钱充值成功", "余额充值", "充值到余额", "充值余额", "余额已充值",
    "零钱提现", "提现到银行卡", "提现到卡", "提现到零钱", "零钱提现成功", "提现到储蓄卡",
    "转入零钱", "转入余额", "转入微信零钱", "转入微信", "转入支付宝", "转入支付宝余额",
    "转账到零钱", "转账到余额", "转出到银行卡", "提现到借记卡"
)

/** 银行通知中明确指向钱包零钱/余额的充值/提现短语；单独“财付通快捷支付支出”不算（那是扣款腿）。 */
private val SELF_TRANSFER_BANK_MARKERS = listOf(
    "零钱充值", "充值零钱", "充值到零钱", "充值到微信", "微信零钱充值", "零钱已充值",
    "充值到余额", "余额充值", "零钱提现", "提现到银行卡", "提现到卡", "提现到零钱",
    "转入零钱", "转入余额", "向财付通充值", "财付通充值", "财付通快捷充值", "快捷支付充值",
    "向微信充值", "向零钱充值", "向支付宝充值", "转入微信零钱", "转账到零钱"
)

/** 内部划转完成态词：营销文案里出现“零钱充值立减”时不当作划转。 */
private val SELF_TRANSFER_COMPLETION = listOf(
    "成功", "已充值", "已到账", "到账", "已提现", "提现完成", "已存入", "已转入", "已转出", "已存入零钱"
)

/** 内部划转通知可能使用的标题词；联系人聊天标题（如“张三”）不会命中。 */
private val SELF_TRANSFER_TITLE_HINTS = listOf(
    "零钱", "充值", "提现", "余额", "微信支付", "支付宝", "服务通知", "支付", "账单", "财付通"
)

/** 银行快捷支付通知中指向钱包/支付通道的语义提示（附加证据不只看金额+时间）。 */
private val SELF_TRANSFER_RAIL_HINTS = listOf(
    "财付通", "微信", "零钱", "支付宝", "快捷支付", "网上支付", "第三方支付", "充值", "提现", "转入", "转出"
)

/** 未来时/提醒语义：这类文案不是已完成交易。 */
private val SCHEDULED_MARKERS = listOf(
    "将于", "预计", "即将", "待扣款", "待还款", "应还", "最低还款",
    "请及时", "还款提醒", "账单提醒", "到期", "自动扣款", "扣款日"
)

private val FRAUD_MARKERS = listOf(
    "诈骗", "反诈", "骗局", "被骗", "警惕", "防范", "案例", "刷单",
    "冒充", "虚假", "风险提示", "安全提示", "预警", "陷阱", "涉案"
)

private val NEWS_MARKERS = listOf("新闻", "快讯", "头条", "资讯", "报道", "记者", "热搜")

private val AD_MARKERS = listOf(
    "优惠", "立减", "满减", "红包雨", "积分", "抽奖", "签到", "会员",
    "额度提升", "提额", "免息券", "省钱", "领券", "限时", "推荐",
    "猜你喜欢", "最高可", "借款", "贷款", "理财", "基金", "保险",
    "账单已出", "最低还款", "开通", "广告", "活动", "领取", "免单",
    "秒杀", "折扣", "返现"
)

/** 钱包类 App 的服务通知标题；标题不在其中时，视为普通聊天消息。 */
private val SERVICE_TITLES = listOf(
    "微信支付", "微信转账", "微信红包", "微信", "支付宝", "云闪付",
    "京东", "美团", "抖音", "拼多多", "支付", "转账", "收款", "红包",
    "服务通知", "通知", "交易", "账单", "财付通", "银行"
)

/** 信用支付产品：这些渠道的「支出」是信用消费，不是现金支出。 */
private val CREDIT_PRODUCTS = listOf(
    "美团月付", "抖音月付", "微信分付", "花呗", "白条", "信用购",
    "分付", "分期乐", "先用后付", "京东金条"
)

private val MERCHANT_PATTERNS = listOf(
    Regex("""(?:收款方|商户名称|交易对手|交易对方)[:\s]+([^\s,;。；]{1,24})"""),
    Regex("""商户(?:名称)?:\s*([^\s,;。；]{1,24})"""),
    Regex("""向\s*([^\s,;。；]{1,20}?)\s*(?:付款|转账)"""),
    Regex("""在\s*([^\s,;。；]{1,20}?)\s*(?:消费|支付|付款)"""),
    Regex("""消费(?:支付宝|微信支付|财付通|网银在线|云闪付)?[-—]([^)）]{1,24})""")
)

/** 扣费回执/自动续费通知里的商户字段（字段名与值之间可能没有冒号，常见于多行详情被折叠成空格）。 */
private val RECEIPT_MERCHANT_PATTERNS = listOf(
    Regex("""扣费服务[:：\s]+(.{1,40}?)(?=\s*(?:扣费内容|扣费时间|扣费金额|扣费凭证|支付方式|服务名称|商户名称|商户|标价|汇率|备注|扣费服务)|[;；\n]|$)"""),
    Regex("""扣费内容[:：\s]+([^\s,;。；\n]{1,40})"""),
    Regex("""服务名称[:：\s]+(.{1,40}?)(?=\s*(?:商户|扣费|支付|备注|时间|标价|汇率)|[;；\n]|$)"""),
    Regex("""商户名称[:：\s]+(.{1,40}?)(?=\s*(?:服务名称|扣费|支付|备注|时间|标价|汇率)|[;；\n]|$)"""),
    Regex("""收款方[:：\s]+([^\s,;。；\n]{1,24})"""),
    Regex("""商户[:：\s]+([^\s,;。；\n]{1,24})""")
)

private val COUNTERPARTY_PATTERNS = listOf(
    Regex("""转账给\s*([^\s,;。；]{1,20})"""),
    Regex("""收款人:\s*([^\s,;。；]{1,20})"""),
    Regex("""对方(?:户名|姓名|账号名):\s*([^\s,;。；]{1,20})""")
)

/**
 * 本地规则解析器（无网络、无 AI、无 Android 依赖）。
 *
 * 设计目标：
 * 1) 微信/支付宝/银行 App/银行短信的支付、退款、还款、收入尽量解析出方向、渠道、金额、商户；
 * 2) 花呗/白条等信用产品标记为 CREDIT_EXPENSE；
 * 3) 运营商充值确认只作 NEUTRAL_EVIDENCE，绝不当作收入；
 * 4) 反诈/新闻/广告/聊天/物流等噪声一律 IGNORED；
 * 5) 有交易语义但缺金额/性质不明时返回 PENDING_NO_AMOUNT，绝不猜测金额；
 * 6) 输出 confidence 与 reasons，低置信度由决策层转待确认，不静默入账。
 */
class NotificationParser {

    // 联系人标题也可能来自微信交易卡片。仅放行结构明确的正文，不能凭聊天里的关键词推断。
    private val packetCard = Regex("""^(?:.{1,24}[:：]\s*)?(?:微信红包|收到一个红包|微信红包\s*[:：]?\s*恭喜发财[，, ]*大吉大利)[！!。]?$""")
    private val transferCard = Regex("""^(?:.{1,32}?)?(?:向你转账|向您转账|给你转账|给您转账|转账给你|转账给您)\s*[:：]?\s*[¥￥]?\d{1,8}(?:\.\d{1,2})?\s*元\s*[，,。 ]*请收款[！!。]?$""")

    fun parse(captured: CapturedNotification): ParsedNotification {
        // 合并 TITLE/TITLE_BIG/TEXT/BIG_TEXT/SUB_TEXT/SUMMARY_TEXT/TEXT_LINES/MESSAGES 全部文本字段，
        // 避免金额/商户只存在于 BIG_TEXT、TEXT_LINES 或 MessagingStyle 消息中时被漏掉。
        val title = NotificationIdentity.normalize(NotificationPayload.effectiveTitle(captured))
        val text = NotificationIdentity.normalize(NotificationPayload.effectiveText(captured))
        val raw = normalizeForParsing(
            listOf(title, text).filter { it.isNotEmpty() }.joinToString(" ")
        )
        val channel = NotificationSourceClassifier.channelOf(captured)
        val reasons = mutableListOf<String>()

        if (raw.isBlank()) {
            return ignored(channel, listOf("空通知，无可解析内容"))
        }

        // 0) 验证码等一次性信息绝不参与记账
        OTP_MARKERS.firstOrNull { raw.contains(it) }?.let { marker ->
            return ignored(channel, listOf("包含“$marker”，属于验证信息，不是交易"))
        }

        // 1) 先提取金额：运营商确认与噪声判定都要先知道有没有金额
        val extraction = extractAmounts(raw)
        val amount = extraction.cents

        // 2) 运营商来源分类（必须在通用支出/收入分支之前）：
        // 仅针对非钱包、非银行来源，避免把微信/支付宝/银行 App 实际支付“中国移动/话费账单”的扣款误拦。
        val isWalletOrBank = NotificationSourceClassifier.isWalletChannel(channel) ||
            NotificationSourceClassifier.isBankChannel(channel) ||
            NotificationSourceClassifier.isBankAppPackage(captured.packageName)
        val carrier = if (isWalletOrBank) null else NotificationSourceClassifier.carrierOf(captured, title, text)
        if (carrier != null) {
            val hardBillSignal = NotificationSourceClassifier.carrierHardBillMarker(raw)
            val strongCompletion = NotificationSourceClassifier.carrierStrongCompletionSignal(raw)
            // 2a) 强完成态优先：例如“通信费充值成功，费用明细如下”，避免被描述性词（通信费/费用明细）误吞。
            // 但若同时出现强出账/应缴措辞（本月账单/账单已出/应缴等）或条件句式，仍按账单忽略。
            if (strongCompletion != null && hardBillSignal == null) {
                return ParsedNotification(
                    kind = ParsedKind.NEUTRAL_EVIDENCE,
                    amountCents = amount,
                    directionHint = DirectionHint.UNKNOWN,
                    txKindHint = TxKindHint.NONE,
                    channel = carrier,
                    confidence = if (amount != null) 90 else 70,
                    reasons = listOf(
                        "运营商（$carrier）充值确认：命中“$strongCompletion”",
                        if (amount != null) "金额仅作佐证证据，不产生收入或支出" else "未解析到金额，仅作中性证据"
                    ),
                    evidenceType = EvidenceType.CARRIER_TOPUP_CONFIRMATION
                )
            }
            // 2b) 运营商月账单/账期/应缴金额：只代表参考金额或未来义务，一律忽略，不创建交易或待确认
            val billSignal = hardBillSignal ?: NotificationSourceClassifier.carrierBillMarker(raw)
            if (billSignal != null) {
                return ParsedNotification(
                    kind = ParsedKind.IGNORED,
                    amountCents = null,
                    directionHint = DirectionHint.UNKNOWN,
                    txKindHint = TxKindHint.NONE,
                    channel = carrier,
                    confidence = 0,
                    reasons = listOf(
                        "运营商（$carrier）账单/账期通知（含“$billSignal”），仅作参考或未来义务，不创建交易或待确认"
                    ),
                    evidenceType = EvidenceType.UNKNOWN
                )
            }
            // 2c) 其它弱运营商充值确认：即使有金额也只作中性证据，绝不产生收入/支出
            val signal = CARRIER_TOPUP_SIGNALS.firstOrNull { raw.contains(it) }
            if (signal != null) {
                return ParsedNotification(
                    kind = ParsedKind.NEUTRAL_EVIDENCE,
                    amountCents = amount,
                    directionHint = DirectionHint.UNKNOWN,
                    txKindHint = TxKindHint.NONE,
                    channel = carrier,
                    confidence = if (amount != null) 90 else 70,
                    reasons = listOf(
                        "运营商（$carrier）充值确认：命中“$signal”",
                        if (amount != null) "金额仅作佐证证据，不产生收入或支出" else "未解析到金额，仅作中性证据"
                    ),
                    evidenceType = EvidenceType.CARRIER_TOPUP_CONFIRMATION
                )
            }
        }

        // 3) 语义标记
        val isSms = NotificationSourceClassifier.isSms(captured)
        val isBankApp = NotificationSourceClassifier.isBankAppPackage(captured.packageName)
        val isBankSource = isSms || isBankApp
        val isWallet = NotificationSourceClassifier.isWalletChannel(channel)

        // 还款成功必须是“已完成”语义；提醒/将来时措辞（还款提醒、账单提醒、请及时/按时还款）绝不当作成功。
        val repaymentSuccess = REPAYMENT_SUCCESS_MARKERS.any { raw.contains(it) } &&
            !raw.contains("请及时还款") && !raw.contains("请按时还款") &&
            !raw.contains("还款提醒") && !raw.contains("账单提醒")
        if (UNFINISHED.containsMatchIn(raw)) {
            return ignored(channel, listOf("失败/取消或尚未完成的支付或退款，不作为已完成交易"))
        }
        val refundSuccess = REFUND_SUCCESS_MARKERS.any { raw.contains(it) }
        val expenseVerb = EXPENSE_VERBS.any { raw.contains(it) }
        val collection = listOf("收款成功", "收款金额", "收款到账", "收钱码到账", "收款码到账", "已收款")
            .any { raw.contains(it) }
        val incomeVerb = INCOME_VERBS.any { raw.contains(it) } || raw.replace("收款方", "").contains("收款")
        // “交易成功”也可能是银行收入或收钱码到账，仅在无收入线索时作为支出。
        val successExpense = SUCCESS_EXPENSE_MARKERS.any { raw.contains(it) } ||
            (raw.contains("交易成功") && !incomeVerb)
        val scheduled = SCHEDULED_MARKERS.firstOrNull { raw.contains(it) }
        val fraudNoise = FRAUD_MARKERS.filter { raw.contains(it) }
        val newsNoise = NEWS_MARKERS.filter { raw.contains(it) }
        val adNoise = AD_MARKERS.filter { raw.contains(it) }

        // 还款/账单提醒 vs 营销：两者都不是交易，但原因必须区分。
        val reminderExplicit = REPAYMENT_REMINDER_MARKERS.any { raw.contains(it) } ||
            (raw.contains("还款") && (raw.contains("将") || raw.contains("自动扣") || raw.contains("请")))
        val promoSignals = PROMO_MARKERS.filter { raw.contains(it) }

        // 自动续费/扣费回执与内部划转语义（必须在噪声/聊天/未来时判定之前识别）
        val receiptStrong = RECEIPT_COMPLETED_MARKERS.any { raw.contains(it) }
        val renewalContext = RECEIPT_CONTEXT_MARKERS.any { raw.contains(it) }
        val activationOnly = !receiptStrong && ACTIVATION_MARKERS.any { raw.contains(it) }
        val failure = FAILURE_MARKERS.firstOrNull { raw.contains(it) }
        val futureRenewal = FUTURE_RENEWAL_MARKERS.firstOrNull { raw.contains(it) }
        val receiptBodyExempt = RECEIPT_BODY_EXEMPT_TERMS.any { raw.contains(it) } ||
            (raw.contains("自动续费") && (raw.contains("扣费") || raw.contains("自动续费服务")))
        val selfTransferDetected = detectSelfTransfer(raw, isWallet = isWallet, isBankSource = isBankSource)
        // 营销/风险文案里的“零钱充值/提现”不算划转（除非同时有完成态词）
        val selfTransferCompletion = SELF_TRANSFER_COMPLETION.any { raw.contains(it) }
        val selfTransfer = selfTransferDetected && fraudNoise.isEmpty() && newsNoise.isEmpty() &&
            (adNoise.isEmpty() || selfTransferCompletion)
        val selfTransferTitleHint = SELF_TRANSFER_TITLE_HINTS.any { title.contains(it) }

        // 聊天消息：标题不是服务/回执通知，且正文没有明确的回执/划转结构时视为普通聊天。
        // 真实扣费通知的标题可能是“扣费凭证”“OpenCode Go/Go Plus 微信自动续费”“扣费服务”等，
        // 不能因为不在 SERVICE_TITLES 里就被当成聊天；反过来也不能让朋友聊天里的一句“自动续费”误触发。
        val receiptTitleHint = RECEIPT_TITLE_HINTS.any { title.contains(it) }
        val titleServiceLike = SERVICE_TITLES.any { title.contains(it) } || receiptTitleHint
        val wechat = captured.packageName.startsWith("com.tencent.mm")
        val packetNotice = wechat && packetCard.matches(text)
        val transferNotice = wechat && transferCard.matches(text)
        val chatLike = !packetNotice && !transferNotice && isWallet && !titleServiceLike &&
            !raw.contains("[") && !raw.contains("【") &&
            !receiptBodyExempt &&
            !(selfTransfer && selfTransferTitleHint)

        val structuralTransfer = TRANSFER_STRUCT_MARKERS.any { raw.contains(it) }
        // 聊天消息里的“转账”只是普通词；非聊天场景（钱包服务通知/银行/短信）出现“转账”即按转账语义处理
        val transferMarker = !chatLike && ((structuralTransfer && !collection) || raw.contains("转账"))
        val redPacketMarker = packetNotice || RED_PACKET_MARKERS.any { raw.contains(it) }
        val claimed = if (CLAIMED_MARKERS.any { raw.contains(it) }) true else null

        // 有明确成功动作 + 金额，才允许带噪声文本继续解析。
        // 注意：弱支出动词（支付/消费）、弱续费语境、收入/转账动词都不能作为「真实交易动作」，
        // 否则“免息券到账/立减/提额”等营销文案会被误判成收入或支出。
        val strongAction = successExpense || raw.contains("交易成功") || raw.contains("收款成功") || refundSuccess || repaymentSuccess || receiptStrong || selfTransfer
        // 扣费回执/内部划转常带“优惠/开通/活动”等营销词（例如“扣费成功，优惠0.00”），
        // 这两类语境下不把营销词当噪声；“开通成功通知/已开通”会在后面按 activationOnly 单独忽略。
        val survivedNoise = fraudNoise + newsNoise + (if (receiptStrong || selfTransfer) emptyList() else adNoise)
        // 还款提醒/营销（无风险/新闻噪声时）延后到 3.5 节单独区分，避免“账单已出/最低还款”等
        // 同时出现在 AD_MARKERS 与提醒措辞里时被泛化成普通营销。
        val deferReminderOrPromo = fraudNoise.isEmpty() && newsNoise.isEmpty() &&
            (promoSignals.isNotEmpty() || reminderExplicit)
        if (survivedNoise.isNotEmpty() && !strongAction && !deferReminderOrPromo) {
            return ignored(
                channel,
                listOf("营销/风险提示类文案（${survivedNoise.take(3).joinToString("/")}），且无明确交易动作")
            )
        }

        // 失败/取消/关闭类通知（扣费失败、已取消自动续费、支付失败等）不是已完成交易
        if (failure != null && !receiptStrong && !repaymentSuccess && !refundSuccess && !successExpense) {
            return ignored(channel, listOf("包含“$failure”，属于失败/取消/关闭类通知，不是已完成交易"))
        }

        // 联系人转述的支付成功文字本身不是回执。结构化卡片及扣费凭证已在上面豁免。
        if (chatLike) {
            return ignored(channel, listOf("疑似普通聊天消息（标题不是支付服务通知），不当作交易"))
        }

        // 3.5) 还款/账单提醒与营销严格区分：
        // - 营销（优惠/立减/免息券/提额/最高可借/到账返现等）且无明确交易完成动作 → IGNORED，原因标明“营销”；
        // - 还款提醒/账单提醒（应还/待还/还款提醒/请及时还款/最低还款/账单已出…）且无成功/退款/回执动作
        //   → REPAYMENT_REMINDER，绝不入账，也不被误当还款成功。
        val noiseFree = fraudNoise.isEmpty() && newsNoise.isEmpty()
        if (noiseFree && !strongAction && promoSignals.isNotEmpty() && !selfTransfer) {
            return ignored(
                channel,
                listOf("营销/推广类文案（${promoSignals.take(4).joinToString("/")}），无明确交易完成动作，不记收入或支出")
            )
        }
        if (noiseFree && !strongAction && reminderExplicit && !chatLike) {
            val product = CreditProductCatalog.detect(raw)
            return ParsedNotification(
                kind = ParsedKind.REPAYMENT_REMINDER,
                amountCents = null,
                directionHint = DirectionHint.UNKNOWN,
                txKindHint = TxKindHint.NONE,
                channel = channel,
                creditProduct = product,
                confidence = 0,
                reasons = listOf(
                    "还款/账单提醒语义：仅说明应还或将来扣款，不是已完成还款，不进入账本" +
                        (product?.let { "（产品线索：$it，仅作提示）" } ?: "")
                ),
                evidenceType = EvidenceType.REPAYMENT_REMINDER
            )
        }

        // 4) 内部划转（零钱充值/提现/余额充值/转入零钱等）：绝不自动计入收入/支出，一律进入待确认
        if (selfTransfer) {
            val withdrawal = raw.contains("提现") || raw.contains("转出到") || raw.contains("转出至")
            val flow = if (withdrawal) "钱包零钱/余额 → 银行卡（提现/转出）" else "银行卡 → 钱包零钱/余额（充值/转入）"
            val reasons = mutableListOf(
                "识别到内部划转语义（$flow），疑似本人账户间划转，不自动计入收入或支出",
                "进入待确认，等待用户确认转入/转出账户后记为内部转账"
            )
            if (amount == null) {
                reasons.add("通知未包含金额，等待补充金额或后续银行通知佐证（不猜测金额）")
            }
            val cp = when {
                channel == "微信" -> "微信零钱"
                channel == "支付宝" -> "支付宝余额"
                isBankSource -> "银行卡"
                else -> null
            }
            return pendingNoAmount(
                channel = channel,
                reasons = reasons,
                direction = DirectionHint.TRANSFER,
                pendingKind = PendingKind.SELF_TRANSFER,
                evidenceType = EvidenceType.SELF_TRANSFER_NOTICE,
                merchant = null,
                counterparty = cp,
                txKind = TxKindHint.TRANSFER,
                confidence = if (amount != null) 88 else 80,
                amountCents = amount
            )
        }

        // 5) 未来扣款/账单/续费提醒：不是已完成交易（有明确回执词时以回执为准）
        if (scheduled != null && !(repaymentSuccess || refundSuccess || successExpense || receiptStrong)) {
            return ignored(channel, listOf("未来扣款/账单提醒语义（含“$scheduled”），不是已完成交易"))
        }
        if (renewalContext && !receiptStrong && futureRenewal != null) {
            return ignored(channel, listOf("自动续费/扣费提醒语义（含“$futureRenewal”），不是已完成扣费"))
        }
        // 开通/管理/关闭类通知不是本次已扣费
        if (activationOnly) {
            return ignored(channel, listOf("自动续费/免密支付的开通、管理或关闭通知，不是已扣费回执"))
        }

        val merchant = if (receiptStrong || renewalContext) {
            extractReceiptMerchant(raw, title) ?: extractMerchant(raw)
        } else {
            extractMerchant(raw)
        }
        val counterparty = extractCounterparty(raw)
        // 产品线索：支持 京东白条/白条、花呗、美团月付、抖音月付、微信分付/分付、京东金条、
        // 信用购、分期乐、先用后付，以及品牌与“月付/白条/金条”分开写的文本；泛称“月付”不猜品牌。
        val creditProduct = CreditProductCatalog.detect(raw)

        // 6) 转账 / 红包：无论是否带金额，都先进入待确认；未领取时不得增加可支配资金
        if (transferMarker) {
            return pendingNoAmount(
                channel = channel,
                reasons = listOf(
                    if (amount == null) "识别到转账提示但正文没有金额，进入待确认（不猜测金额）"
                    else if (wechatTransfer(captured.packageName, title, raw) == WechatTransfer.SENT)
                        "识别到微信转出，等待核对用途，不自动入账"
                    else "识别到转账提示，需确认是否到账及资金性质，不自动入账"
                ),
                direction = DirectionHint.TRANSFER,
                pendingKind = PendingKind.WECHAT_TRANSFER_PENDING,
                evidenceType = EvidenceType.TRANSFER_PENDING,
                merchant = merchant,
                counterparty = counterparty,
                txKind = TxKindHint.TRANSFER,
                confidence = 45,
                amountCents = amount,
                claimed = claimed
            )
        }
        if (redPacketMarker) {
            return pendingNoAmount(
                channel = channel,
                reasons = listOf(
                    if (amount == null) "识别到微信红包提示但没有金额，进入待确认（不猜测金额）"
                    else "识别到微信红包提示，需确认是否领取及资金性质，不自动入账"
                ),
                direction = DirectionHint.UNKNOWN,
                pendingKind = PendingKind.WECHAT_RED_PACKET,
                evidenceType = EvidenceType.RED_PACKET,
                merchant = merchant,
                counterparty = counterparty,
                txKind = TxKindHint.NONE,
                confidence = 45,
                amountCents = amount,
                claimed = claimed
            )
        }

        // 7) 方向/类型判定
        val expenseEvidence = when {
            isSms -> EvidenceType.BANK_SMS
            isBankApp -> EvidenceType.BANK_DEBIT
            isWallet -> EvidenceType.WALLET_DEBIT
            else -> EvidenceType.PAYMENT_CONFIRMATION
        }
        val semantics: Semantics? = when {
            repaymentSuccess -> {
                reasons.add("识别到还款完成语义")
                Semantics(DirectionHint.REPAYMENT, TxKindHint.REPAYMENT, EvidenceType.REPAYMENT_CONFIRMATION)
            }
            refundSuccess -> {
                reasons.add("识别到退款成功语义")
                Semantics(DirectionHint.REFUND, TxKindHint.REFUND, EvidenceType.REFUND_CONFIRMATION)
            }
            transferMarker -> {
                reasons.add("识别到转账语义（可能为内部划转，需要分类）")
                Semantics(DirectionHint.TRANSFER, TxKindHint.TRANSFER, EvidenceType.TRANSFER_PENDING)
            }
            redPacketMarker -> {
                reasons.add("识别到微信红包语义")
                val sent = raw.contains("已发出") || raw.contains("发出红包") || raw.contains("已领取你的红包")
                if (sent) {
                    Semantics(DirectionHint.EXPENSE, TxKindHint.CASH_EXPENSE, EvidenceType.RED_PACKET)
                } else {
                    Semantics(DirectionHint.INCOME, TxKindHint.INCOME, EvidenceType.RED_PACKET)
                }
            }
            receiptStrong -> {
                reasons.add("识别到自动续费/扣费凭证/免密支付/扣费成功回执语义")
                Semantics(DirectionHint.EXPENSE, TxKindHint.CASH_EXPENSE, expenseEvidence)
            }
            renewalContext -> {
                // 已排除开通/关闭、失败、未来时提醒；此时“自动续费/免密支付/扣费服务”按扣费回执处理
                reasons.add("识别到自动续费/免密支付/扣费语境（且无开通、失败或未来提醒语义）")
                Semantics(DirectionHint.EXPENSE, TxKindHint.CASH_EXPENSE, expenseEvidence)
            }
            successExpense && !collection -> {
                reasons.add("识别到支付/扣款成功语义")
                Semantics(DirectionHint.EXPENSE, TxKindHint.CASH_EXPENSE, expenseEvidence)
            }
            incomeVerb -> {
                reasons.add("识别到收入/到账语义")
                val incomeEvidence = if (isBankSource) EvidenceType.BANK_SMS else EvidenceType.PAYMENT_CONFIRMATION
                Semantics(DirectionHint.INCOME, TxKindHint.INCOME, incomeEvidence)
            }
            expenseVerb && amount != null -> {
                reasons.add("识别到支出语义（弱）")
                Semantics(DirectionHint.EXPENSE, TxKindHint.CASH_EXPENSE, expenseEvidence)
            }
            else -> null
        }
        if (semantics == null) {
            return ignored(channel, listOf("未识别到支付/退款/还款/收入/转账动作"))
        }

        val txKind = if (semantics.direction == DirectionHint.EXPENSE && creditProduct != null) {
            TxKindHint.CREDIT_EXPENSE
        } else {
            semantics.txKind
        }

        // 8) 有交易语义但缺金额 -> 待确认，绝不猜测
        if (amount == null) {
            val pendingKind = if (semantics.direction == DirectionHint.INCOME) {
                PendingKind.AMOUNT_MISSING_INCOME
            } else {
                PendingKind.AMOUNT_MISSING_PAYMENT
            }
            val missingReason = if (extraction.conflicting) {
                "通知包含多个不同的交易金额，进入待确认，请核对每笔明细"
            } else if (receiptStrong || renewalContext) {
                "识别到自动续费/扣费回执但通知未包含金额，进入待确认（不猜测金额；可等待通知更新或手动补金额）"
            } else {
                "识别到${semantics.direction.name}语义但未解析到金额，进入待确认"
            }
            reasons.add(0, missingReason)
            return pendingNoAmount(
                channel = channel,
                reasons = reasons.toList(),
                direction = semantics.direction,
                pendingKind = pendingKind,
                evidenceType = semantics.evidenceType,
                merchant = merchant,
                counterparty = counterparty,
                txKind = txKind,
                confidence = 40,
                creditProduct = if (semantics.direction == DirectionHint.EXPENSE ||
                    semantics.direction == DirectionHint.REPAYMENT || semantics.direction == DirectionHint.REFUND
                ) creditProduct else null
            )
        }

        // 9) 置信度
        var confidence = 0
        if (channel != null) {
            confidence += 20
            reasons.add("来源渠道：$channel")
        } else {
            reasons.add("未知来源包名，渠道不明确")
        }
        confidence += when {
            semantics.direction == DirectionHint.REPAYMENT || semantics.direction == DirectionHint.REFUND -> 25
            semantics.direction == DirectionHint.TRANSFER -> 15
            receiptStrong -> 25
            renewalContext -> 15
            successExpense -> 25
            semantics.direction == DirectionHint.INCOME -> 20
            else -> 12
        }
        confidence += 30
        // extractAmounts 只在最高优先级有唯一正金额时返回金额。
        confidence += 10
        if (merchant != null) confidence += 10
        if (creditProduct != null) {
            confidence += 5
            reasons.add("信用产品：$creditProduct")
        }
        if (survivedNoise.isNotEmpty()) {
            confidence -= 15
            reasons.add("含营销/风险提示词，置信度下调")
        }
        // 来源未知时强制低置信度，决策层会转待确认而不是静默入账
        if (channel == null) confidence = confidence.coerceAtMost(60)
        confidence = confidence.coerceIn(0, 100)

        return ParsedNotification(
            kind = ParsedKind.TRANSACTION,
            amountCents = amount,
            currency = "CNY",
            directionHint = semantics.direction,
            txKindHint = txKind,
            channel = channel,
            merchant = merchant,
            counterparty = counterparty,
            // 产品线索不只用于信用消费：还款成功/退款也要保留（如“花呗还款成功”“白条退款成功”），
            // 供账户匹配与待确认选择目标产品；收入/转账不携带产品线索。
            creditProduct = if (semantics.direction == DirectionHint.EXPENSE ||
                semantics.direction == DirectionHint.REPAYMENT || semantics.direction == DirectionHint.REFUND
            ) creditProduct else null,
            confidence = confidence,
            reasons = reasons.toList(),
            evidenceType = semantics.evidenceType,
            externalId = if (txKind in setOf(TxKindHint.CASH_EXPENSE, TxKindHint.INCOME, TxKindHint.CREDIT_EXPENSE))
                NotificationIdentity.paymentReference(raw) else null
        )
    }

    // ------------------------------------------------------------ 内部辅助

    private data class Semantics(
        val direction: DirectionHint,
        val txKind: TxKindHint,
        val evidenceType: EvidenceType
    )

    private data class AmountExtraction(
        val cents: Long?,
        val conflicting: Boolean
    )

    private fun ignored(channel: String?, reasons: List<String>): ParsedNotification =
        ParsedNotification(
            kind = ParsedKind.IGNORED,
            channel = channel,
            confidence = 0,
            reasons = reasons
        )

    /**
     * 解析前的字符归一化：全角数字/标点转半角，便于正则提取金额与商户。
     * 只影响解析副本，不修改原始通知文本与内容哈希。
     */
    private fun normalizeForParsing(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            sb.append(
                when (ch) {
                    in '０'..'９' -> '0' + (ch - '０')
                    '．' -> '.'
                    '，' -> ','
                    '：' -> ':'
                    '（' -> '('
                    '）' -> ')'
                    '－', '—', '–' -> '-'
                    '\u3000' -> ' '
                    else -> ch
                }
            )
        }
        return sb.toString()
    }

    private fun pendingNoAmount(
        channel: String?,
        reasons: List<String>,
        direction: DirectionHint,
        pendingKind: PendingKind,
        evidenceType: EvidenceType,
        merchant: String?,
        counterparty: String?,
        txKind: TxKindHint,
        confidence: Int,
        amountCents: Long? = null,
        claimed: Boolean? = null,
        creditProduct: String? = null
    ): ParsedNotification = ParsedNotification(
        kind = ParsedKind.PENDING_NO_AMOUNT,
        amountCents = amountCents,
        currency = "CNY",
        directionHint = direction,
        txKindHint = txKind,
        channel = channel,
        merchant = merchant,
        counterparty = counterparty,
        creditProduct = creditProduct,
        confidence = confidence,
        reasons = reasons,
        evidenceType = evidenceType,
        pendingKind = pendingKind,
        claimed = claimed
    )

    private fun extractAmounts(raw: String): AmountExtraction {
        val best = mutableSetOf<Long>()
        var priority = -1
        for (match in MONEY_NUMBER.findAll(raw)) {
            val start = match.range.first
            val before = raw.substring(maxOf(0, start - 24), start).trimEnd()
            val end = match.range.last + 1
            val after = raw.substring(end, minOf(raw.length, end + 16)).trimStart()
            if (FOREIGN_SUFFIX.containsMatchIn(after)) continue
            val prefix = MONEY_PREFIX.find(before)
            val label = before.take(prefix?.range?.first ?: before.length).trimEnd(' ', '+', '＋', '-')
            val field = label.trimEnd(' ', ':')
            val actual = ACTUAL_FIELD.containsMatchIn(field)
            val refund = REFUND_FIELD.containsMatchIn(field)
            val named = TRANSACTION_FIELD.containsMatchIn(field) || COLON_FIELD.containsMatchIn(label)
            if (prefix == null && !after.startsWith("元") && !actual && !named && !field.endsWith("退款金额")) continue
            if (REFERENCE_FIELD.containsMatchIn(field)) continue
            if (!actual && !refund && !named && isBalanceContext(raw, start)) continue

            // 部分退款优先于原支付，实付优先于订单价。零实付也阻止回退到原价。
            val rank = when {
                refund -> 4
                actual -> 3
                field.endsWith("订单金额") -> 0
                named -> 2
                else -> 1
            }
            if (rank < priority) continue
            val cents = parseAmountCents(match.groupValues[1], match.groupValues[2]) ?: continue
            if (rank > priority) best.clear()
            priority = rank
            best.add(cents)
        }
        // 实付字段存在但精度或币种不支持时，不能改记订单原价。
        if (priority < 3 && ACTUAL_VALUE.containsMatchIn(raw)) return AmountExtraction(null, false)
        return AmountExtraction(best.singleOrNull()?.takeIf { it > 0 }, best.size > 1)
    }

    /** 用「最近的关键词」判断这个数字是交易金额还是余额类参考数字。 */
    private fun isBalanceContext(raw: String, start: Int): Boolean {
        val before = raw.substring(maxOf(0, start - 14), start)
        val balancePos = BALANCE_CONTEXT.mapNotNull { kw -> before.lastIndexOf(kw).takeIf { it >= 0 } }.maxOrNull()
        if (balancePos == null) return false
        val strongPos = STRONG_AMOUNT_CONTEXT.mapNotNull { kw -> before.lastIndexOf(kw).takeIf { it >= 0 } }.maxOrNull()
        return strongPos == null || balancePos > strongPos
    }

    private fun parseAmountCents(intPart: String?, fraction: String?): Long? {
        val yuan = intPart?.replace(",", "")?.toLongOrNull() ?: return null
        if (yuan > 1_000_000_000L) return null
        val frac = when {
            fraction.isNullOrEmpty() -> 0L
            fraction.length == 1 -> fraction.toLong() * 10
            else -> fraction.toLong()
        }
        return yuan * 100 + frac
    }

    private fun extractMerchant(raw: String): String? {
        for (pattern in MERCHANT_PATTERNS) {
            val match = pattern.find(raw) ?: continue
            val value = match.groupValues[1].trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    /**
     * 扣费回执/自动续费商户提取：
     * 1) 优先字段“扣费服务/扣费内容/服务名称/商户名称/收款方/商户”（详情页折叠成空格时也能取到）；
     * 2) 否则回退到标题（如标题为 OPENCODE 等非通用服务名时）。
     * 只取展示用名称，不臆造。
     */
    private fun extractReceiptMerchant(raw: String, title: String): String? {
        for (pattern in RECEIPT_MERCHANT_PATTERNS) {
            val match = pattern.find(raw) ?: continue
            val value = match.groupValues[1].trim().trim('：', ':', ' ', '\n')
            if (value.isNotEmpty()) return value
        }
        // 标题回退：去掉通用服务词后若仍有商户名（如“OPENCODE”“OpenCode Go”），用作商户
        val cleaned = title.replace(
            Regex("""(微信支付|支付宝|服务通知|扣费凭证|自动续费|扣费服务|扣费|通知|支付)"""),
            " "
        ).replace(Regex("""\s+"""), " ").trim()
        return cleaned.takeIf { it.isNotEmpty() && it.length <= 24 }
    }

    /**
     * 内部划转（本人账户间）检测。只认明确的钱包/银行/短信语义，避免把普通消费或聊天当划转：
     * - 钱包渠道：零钱充值/充值到零钱/余额充值/零钱提现/提现到银行卡，或“零钱/余额 + 充值/转入/提现/存入”；
     * - 银行 App / 银行短信：明确指向微信/支付宝/零钱/财付通/余额的充值/提现/转入，
     *   或“提现”（自有资金从平台/ATM 转出，不是收入）；单独的“财付通快捷支付转出/支出”不算（那是扣款腿）。
     * 真正的“是否划转”还由决策层结合已有待确认/证据判断；这里只负责不把充值/提现误判成收入或支出。
     */
    private fun detectSelfTransfer(raw: String, isWallet: Boolean, isBankSource: Boolean): Boolean {
        val walletContext = raw.contains("零钱") ||
            (raw.contains("微信") || raw.contains("支付宝") || raw.contains("财付通")) && raw.contains("余额")
        val cashIn = raw.contains("充值") || raw.contains("转入")
        val cashOut = raw.contains("提现") || raw.contains("转出到") || raw.contains("转出至")
        // 明确的“收款/入账/工资/收入”语义优先按收入处理（如“微信收款到账，已存入零钱”是收入，不是充值）；
        // 除非同时命中强划转短语（零钱充值/转入零钱/提现到银行卡等）。
        val explicitMarker = SELF_TRANSFER_WALLET_MARKERS.any { raw.contains(it) } ||
            SELF_TRANSFER_BANK_MARKERS.any { raw.contains(it) }
        val incomeish = raw.contains("收款") || raw.contains("入账") || raw.contains("工资") || raw.contains("收入")
        // “提现”需要有完成/申请/金额语境，避免“提现免手续费”这类营销文案被当成划转
        val withdrawAction = raw.contains("提现") &&
            (raw.contains("成功") || raw.contains("到账") || raw.contains("申请") || raw.contains("已") ||
                raw.contains("取现") || raw.contains("元") || raw.contains("¥") || raw.contains("￥"))

        if (isWallet) {
            if (explicitMarker) return true
            // 钱包侧“收款到账/入账/收入”是收入（如“微信收款到账，已存入零钱”），不是充值划转
            if (incomeish) return false
            if (withdrawAction) return true
            if (walletContext && (cashIn || cashOut)) return true
            // 钱包渠道“充值成功/充值到账”即使没写“零钱/余额”，也优先进入充值待确认，绝不自动记成收入
            // （如“微信支付：充值成功，已到账¥133.60”；话费/游戏等充值会以待确认呈现，不静默丢账）
            if (raw.contains("充值成功") || (raw.contains("充值") && raw.contains("到账"))) return true
        }
        if (isBankSource) {
            if (explicitMarker) return true
            // 银行侧“提现”通常是 ATM 取现或平台提现到卡：自有资金划转，不是新收入
            if (withdrawAction) return true
            // 银行侧“财付通 + 充值/转入”才是充值腿；单纯“财付通快捷支付转出/支出”仍是扣款腿
            if (raw.contains("财付通") && (raw.contains("充值") || raw.contains("转入"))) return true
            // 银行通知里来自财付通/零钱/支付宝的“收入/入账/转入”通常是零钱提现到卡（内部划转），不是新收入
            if ((raw.contains("财付通") || raw.contains("零钱") || raw.contains("支付宝") || raw.contains("微信提现")) &&
                (cashIn || cashOut || incomeish)
            ) return true
            if ((raw.contains("微信") || raw.contains("支付宝") || raw.contains("零钱")) && (cashIn || cashOut)) return true
        }
        // 短信/未知来源但出现“零钱充值/充值到零钱/提现到银行卡”等强短语且有钱包上下文
        if (explicitMarker && (raw.contains("零钱") || raw.contains("余额充值") || raw.contains("提现到银行卡"))) return true
        return false
    }

    private fun extractCounterparty(raw: String): String? {
        for (pattern in COUNTERPARTY_PATTERNS) {
            val match = pattern.find(raw) ?: continue
            val value = match.groupValues[1].trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }
}
