package com.monertia.core.notification

import java.security.MessageDigest

/**
 * 通知身份计算。三个哈希各司其职，绝不混用：
 *
 * - [contentHash]：包名 + 归一化有效标题 + 归一化有效正文（合并 TITLE/BIG_TEXT/TEXT_LINES/
 *   MESSAGES 等所有文本字段，见 [NotificationPayload]）。只用于「相似内容检索」，
 *   不参与投递去重判断（不同通知可以有相同内容，例如两笔同金额真实消费）。
 * - [deliveryKey]：包名 + notificationKey + postTime + contentHash。
 *   同一条通知的重复回调（系统重发/监听重复触发）会得到相同 deliveryKey。
 * - [fingerprint]：包名 + notificationKey + postTime + receivedAt + contentHash + seq。
 *   每条原始通知记录唯一，用于持久化层防重（seq 由采集端单调递增分配）。
 *
 * 身份语义约定（所有上层代码据此判断）：
 * - 同一 notificationKey 可能被多笔交易复用，由 startsSeparateEvent 区分内容更新和独立事件；
 * - 同一 notificationKey、contentHash 与 postTime 均相同 = 重复回调；
 * - 不同 notificationKey、相同内容 = 两条独立通知（可能只是两笔真实交易）。
 */
object NotificationIdentity {

    /** 字段分隔符：避免 ("ab","c") 与 ("a","bc") 拼接后碰撞。 */
    private const val FIELD_SEPARATOR = "\u001F"

    /** 空白折叠：任意空白（含全角空格、不换行空格）折叠为单个普通空格，再去首尾。 */
    private val WHITESPACE = Regex("[\\s\\u3000\\u00A0]+")

    // 只接受有字段名、未遮挡且唯一的支付编号。避免将尾号、金额、验证码当作订单。
    private val orderPattern = Regex(
        """(交易单号|交易流水号|支付单号|商户订单号|订单编号|订单号|流水号)\s*[:：]?\s*([A-Za-z0-9][A-Za-z0-9_-]{5,63})(?=$|[\s,，。;；、)）])"""
    )

    internal fun paymentReference(raw: String): String? {
        val match = orderPattern.findAll(raw).map { it.groupValues[1] to it.groupValues[2] }
            .distinct().singleOrNull() ?: return null
        if (match.second.none { it.isDigit() }) return null
        return sha256(match.first, match.second)
    }

    fun contentHash(captured: CapturedNotification): String = sha256(
        captured.packageName,
        normalize(NotificationPayload.effectiveTitle(captured)),
        normalize(NotificationPayload.effectiveText(captured))
    )

    fun deliveryKey(captured: CapturedNotification): String = sha256(
        captured.packageName,
        captured.notificationKey.orEmpty(),
        captured.postTime.toString(),
        contentHash(captured)
    )

    fun fingerprint(captured: CapturedNotification, seq: Long): String = sha256(
        captured.packageName,
        captured.notificationKey.orEmpty(),
        captured.postTime.toString(),
        captured.receivedAt.toString(),
        contentHash(captured),
        seq.toString()
    )

    /**
     * 文本归一化：只做空白折叠与去首尾空格，不改写数字/金额/标点。
     * 金额规范化属于解析器职责，这里保持原始语义，避免相似检索串味。
     */
    fun normalize(input: String): String = input.replace(WHITESPACE, " ").trim()

    private fun sha256(vararg parts: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (part in parts) {
            digest.update(part.toByteArray(Charsets.UTF_8))
            digest.update(FIELD_SEPARATOR.toByteArray(Charsets.UTF_8))
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }
}
