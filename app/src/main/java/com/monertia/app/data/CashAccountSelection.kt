package com.monertia.app.data

import com.monertia.core.model.Account
import com.monertia.core.model.AccountKind
import com.monertia.core.notification.CapturedNotification
import com.monertia.core.notification.NotificationPayload

private val suffix = Regex("""(?:尾号|尾数|卡号后四位|储蓄卡|借记卡|银行卡)\s*[:：为(（*]*\s*(\d{4})(?!\d)""")
private val cardInMethod = Regex("""(?:支付方式|付款方式|扣款方式)[^，,。；;\n]{0,18}?[（(](\d{4})[)）]""")
private val accountTail = Regex("""(?<!\d)(\d{4})(?!\d)""")
private val method = Regex("""(?:支付方式|付款方式|扣款方式)\s*[:：]?\s*([^，,。；;\n]{1,32})""")

/** 仅匹配唯一可用现金账户。支付平台可能只是通道，不能盖过明确的扣款信息。 */
internal fun selectCashAccount(
    accounts: List<Account>, channel: String?, captured: CapturedNotification? = null,
    forReclassSuggestion: Boolean = false
): Account? {
    val active = accounts.filter { it.kind == AccountKind.CASH && !it.archived && it.currency == "CNY" }
    val text = captured?.let(NotificationPayload::effectiveText).orEmpty()
    val methods = method.findAll(text).map { it.groupValues[1] }.toList()
    if (methods.any { it.contains("信用卡") || it.contains("零钱通") || it.contains("余额宝") }) return null
    val tails = (suffix.findAll(text) + cardInMethod.findAll(text)).map { it.groupValues[1] }.toSet()
    val bank = tails.isNotEmpty() || methods.any { it.contains("银行") || it.contains("储蓄卡") || it.contains("借记卡") }
    val wechat = methods.any { it.startsWith("零钱") || it.startsWith("微信零钱") }
    val alipay = methods.any { it.startsWith("支付宝余额") || (channel == "支付宝" && it.startsWith("余额")) }
    if (listOf(bank, wechat, alipay).count { it } > 1 || tails.size > 1) return null
    if (methods.isNotEmpty() && !bank && !wechat && !alipay) return null
    val type = when {
        bank -> "BANK"
        wechat -> "WECHAT"
        alipay -> "ALIPAY"
        channel == null -> return null
        channel.contains("微信") || channel.contains("tencent") -> "WECHAT"
        channel.contains("支付宝") || channel.contains("Alipay") -> "ALIPAY"
        channel.contains("银行") || channel.contains("sms") || channel.contains("短信") -> "BANK"
        else -> return null
    }
    val candidates = active.filter { account ->
        account.accountType == type || (account.accountType == "CASH" && when (type) {
            "WECHAT" -> account.name == MonertiaRepository.CASH_WECHAT
            "ALIPAY" -> account.name == MonertiaRepository.CASH_ALIPAY
            else -> account.name == MonertiaRepository.CASH_BANK
        })
    }
    val tail = tails.singleOrNull()
    if (tail != null) {
        val matches = candidates.filter { account -> accountTail.findAll(account.name).any { it.value == tail } }
        if (matches.isNotEmpty()) return matches.singleOrNull()
        // 旧版初始化只有一个汇总银行卡账户时继续允许记在该账户。
        return candidates.singleOrNull()?.takeIf {
            it.name == MonertiaRepository.CASH_BANK ||
                (forReclassSuggestion && !accountTail.containsMatchIn(it.name))
        }
    }
    // 快速开始/先记账流程只会建立一笔“我的现金”通用账户。
    // 当没有明确付款方式或卡尾号，且当前只有这一笔有效现金账户时，归属没有歧义，
    // 应允许普通支付、收入和扣费直接自动入账。多账户仍保持待核对，避免猜错扣款账户。
    return candidates.singleOrNull() ?: active.singleOrNull()
}

internal const val MERCHANT_PREFERENCE = "use_confirmed_merchant_account"

suspend fun MonertiaRepository.setMerchantPreference(enabled: Boolean) {
    setMeta(MERCHANT_PREFERENCE, enabled.toString())
    refresh()
}

/** 只读取已有确认记录，不另存商户清单。关闭后立即停止使用。 */
internal suspend fun MonertiaRepository.preferredExpenseAccount(
    accounts: List<Account>, captured: CapturedNotification, merchant: String?, channel: String?, at: Long
): Account? {
    if (merchant.isNullOrBlank() || channel == null || merchant.length !in 2..23 ||
        captured.source != com.monertia.core.notification.CaptureSource.NOTIFICATION ||
        merchant in setOf("微信支付", "支付宝", "财付通", "商户", "未知商户") ||
        merchant.contains('*') || merchant.contains('…')) return null
    val text = NotificationPayload.effectiveText(captured)
    if (!text.contains(merchant) || method.containsMatchIn(text) || suffix.containsMatchIn(text) ||
        listOf("银行卡", "储蓄卡", "借记卡", "信用卡", "零钱", "余额宝", "尾号").any { text.contains(it) }) return null
    if (db.appMetaDao().get(MERCHANT_PREFERENCE) != "true") return null
    val history = db.notificationDao().recentMerchantChoices(captured.packageName, merchant, channel,
        at - 90L * 86_400_000L, at)
    if (history.size != 2 || history.first() != history.last()) return null
    return accounts.singleOrNull { it.id == history.first() && it.kind == AccountKind.CASH &&
        !it.archived && it.currency == "CNY" }
}
