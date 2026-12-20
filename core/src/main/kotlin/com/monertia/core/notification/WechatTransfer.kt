package com.monertia.core.notification

/** 只影响待确认流程和通知分组，永远不据此自动入账。 */
enum class WechatTransfer { SENT, RECEIVED, UNKNOWN }

private val sent = Regex("""(?:已向|你向|您向)(?!你|您)[^，。；,\n]{1,36}?转账|(?:你|您)(?:已)?转账给|已转账给|转账给对方""")
private val received = Regex("""(?:向|给)(?:你|您)转账|转账给(?:你|您)|请收款|待收款|收到.{0,20}转账""")
private val uncertain = Regex("""退回|退款|未成功|失败|取消|拒收|撤销|未向|尚未|未完成""")

fun wechatTransfer(packageName: String, title: String, text: String): WechatTransfer {
    if (!packageName.startsWith("com.tencent.mm")) return WechatTransfer.UNKNOWN
    val body = (title + "\n" + text).replace(" ", "")
    if (uncertain.containsMatchIn(body)) return WechatTransfer.UNKNOWN
    val out = sent.containsMatchIn(body)
    val into = received.containsMatchIn(body)
    return when {
        out && !into -> WechatTransfer.SENT
        into && !out -> WechatTransfer.RECEIVED
        else -> WechatTransfer.UNKNOWN
    }
}

private fun CapturedNotification.transferSide() = wechatTransfer(
    packageName, NotificationPayload.effectiveTitle(this), NotificationPayload.effectiveText(this)
)

internal fun ParsedNotification.needsClaim(kind: PendingKind, captured: CapturedNotification): Boolean =
    claimed != true && when (kind) {
        PendingKind.WECHAT_RED_PACKET -> true
        PendingKind.WECHAT_TRANSFER_PENDING -> captured.transferSide() != WechatTransfer.SENT
        else -> false
    }

internal fun NotificationRecord.oppositeTransfer(next: CapturedNotification, parsed: ParsedNotification): Boolean {
    if (parse.pendingKind != PendingKind.WECHAT_TRANSFER_PENDING ||
        parsed.pendingKind != PendingKind.WECHAT_TRANSFER_PENDING || packageName != next.packageName) return false
    val first = wechatTransfer(packageName, title, text)
    val second = next.transferSide()
    return first != WechatTransfer.UNKNOWN && second != WechatTransfer.UNKNOWN && first != second
}

/** 微信能把普通消息、红包和转账复用在同一通知槽。旧消息不能吞掉新的待确认。 */
internal fun NotificationRecord.separateWechatEvent(next: CapturedNotification, parsed: ParsedNotification): Boolean {
    if (packageName != next.packageName || !packageName.startsWith("com.tencent.mm")) return false
    val kind = parsed.pendingKind
    if (kind != PendingKind.WECHAT_RED_PACKET && kind != PendingKind.WECHAT_TRANSFER_PENDING) return false
    if (parse.pendingKind != kind) return true
    return oppositeTransfer(next, parsed)
}
