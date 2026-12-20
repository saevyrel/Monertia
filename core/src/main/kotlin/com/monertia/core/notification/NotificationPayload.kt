package com.monertia.core.notification

/**
 * 通知多字段文本合并（纯函数，无 Android 依赖）。
 *
 * 真实设备上，支付/扣费通知的关键信息（金额、商户、扣费服务、卡号尾号）经常不在
 * EXTRA_TITLE / EXTRA_TEXT 里，而在 EXTRA_BIG_TEXT、EXTRA_TITLE_BIG、EXTRA_TEXT_LINES
 * 或 MessagingStyle 的 EXTRA_MESSAGES 中。旧采集只取 EXTRA_TEXT 或 EXTRA_BIG_TEXT/SUB_TEXT
 * 三者中第一个非空，导致「TEXT 有值但只是『扣费凭证』、金额在 BIG_TEXT/TEXT_LINES/MESSAGES」
 * 时金额丢失。这里统一把各字段合并为解析/身份使用的有效标题与有效正文：
 *
 * - 按「标题」「正文」分别合并，避免把正文塞进标题；
 * - 空白折叠与去重：若新字段已被已有字段包含则跳过；若新字段包含已有字段则替换为更完整的版本，
 *   这样 TEXT="扣费凭证" + BIG_TEXT="扣费凭证 扣费金额 67.49 ..." 只保留更完整的 BIG_TEXT；
 * - 不修改原始字段；持久化/身份哈希/解析都基于合并结果，因此同一 notificationKey 下
 *   bigText/textLines 变化也会被识别为 CONTENT_UPDATE。
 */
object NotificationPayload {

    /** 有效标题：TITLE + TITLE_BIG 合并去重。 */
    fun effectiveTitle(captured: CapturedNotification): String =
        mergeDistinct(
            listOf(
                captured.title,
                captured.titleBig.orEmpty()
            )
        )

    /** 有效正文：TEXT + BIG_TEXT + SUB_TEXT + SUMMARY_TEXT + TEXT_LINES + MESSAGES 合并去重。 */
    fun effectiveText(captured: CapturedNotification): String {
        val parts = ArrayList<String>(4 + captured.textLines.size + captured.messages.size)
        parts.add(captured.text)
        captured.bigText?.let { parts.add(it) }
        parts.add(captured.subText.orEmpty())
        captured.summaryText?.let { parts.add(it) }
        parts.addAll(captured.textLines)
        captured.messages.forEach { parts.add(it.displayText()) }
        return mergeDistinct(parts)
    }

    /** 解析用原始串（标题 + 有效正文），已做空白折叠。 */
    fun parsingRaw(captured: CapturedNotification): String =
        listOf(effectiveTitle(captured), effectiveText(captured))
            .map { NotificationIdentity.normalize(it) }
            .filter { it.isNotEmpty() }
            .joinToString(" ")

    /**
     * 合并去重：保持首次出现顺序；用更完整的字段替换其被包含的旧字段。
     * 仅做精确包含判断，不做模糊匹配（避免 "¥10.00" 与 "¥10.00" 之外的误合并）。
     */
    private fun mergeDistinct(parts: List<String>): String {
        val kept = ArrayList<String>(parts.size)
        for (raw in parts) {
            val normalized = NotificationIdentity.normalize(raw)
            if (normalized.isEmpty()) continue
            if (kept.any { it.contains(normalized) }) continue
            kept.removeAll { normalized.contains(it) }
            kept.add(normalized)
        }
        return kept.joinToString(" ")
    }
}
