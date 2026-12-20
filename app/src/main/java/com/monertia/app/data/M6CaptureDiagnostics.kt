package com.monertia.app.data

import androidx.room.withTransaction

/** A single outcome for the badge, filter and drill-down. An open item is distinct from a broken link. */
enum class CaptureDisposition(val label: String) {
    REVIEW("关联异常"), PENDING("待核对"), POSTED("已入账"), EVIDENCE("凭证"), SKIPPED("已跳过"),
    DUPLICATE("重复"), REVERSED("已撤销"), DISMISSED("已忽略"), EXPIRED("已过期"), OTHER("处理中")
}

internal fun CaptureCheck.dispositionFor(status: String, owner: Long?) = disposition ?: when {
    warning -> CaptureDisposition.REVIEW
    verifiedPosted -> CaptureDisposition.POSTED
    status == "IGNORED" -> CaptureDisposition.SKIPPED
    status == "DUPLICATE" -> CaptureDisposition.DUPLICATE
    owner != null && status in setOf("PENDING", "AMBIGUOUS", "EVIDENCE_ONLY") -> CaptureDisposition.PENDING
    status == "EVIDENCE_ONLY" -> CaptureDisposition.EVIDENCE
    else -> CaptureDisposition.OTHER
}

/**
 * M6 采集诊断：最近捕获的通知 + 解析结论 + 入库结果（只读，脱敏）。
 *
 * 用途：真机“明明有通知却没记账”时，用户/支持人员可在 App 内看到最近收到的通知是否被采集、
 * 解析成了什么、是自动入账、进入待确认、被忽略还是重复回调，以及对应 pending/tx id。
 *
 * 脱敏策略（默认即可安全截图/导出）：
 * - 数字（金额、卡号尾号、日期时间、订单号）全部替换为 *；
 * - 商户/服务名称、收款方、扣费服务等字段值只保留首字符 + ***（如“瑞***”“O***”）；
 * - 较长的英文/字母数字 token（商户英文名、订单号）只保留首字符 + ***；
 * - 解析语义关键词（扣费凭证、自动续费、零钱充值、待确认、内部划转等中文词）保留，便于判断根因；
 * - 结构化解析字段（parseKind/direction/amountCents/confidence/reasons/pendingId/txId）保留，
 *   其中 amountCents 为解析结果（用于判断金额是否被正确提取），amountMasked 为脱敏展示。
 *
 * 只读核对既有通知、待确认、凭证、流水及来源关系，不新增数据库表或列。
 */
data class CaptureDiagnosticItem(
    val notificationId: Long,
    val receivedAt: Long,
    val postTime: Long,
    val packageName: String,
    val channel: String?,
    val titleMasked: String,
    val textMasked: String,
    val parseKind: String,
    val directionHint: String,
    val txKindHint: String,
    /** 证据类型：WALLET_DEBIT / BANK_SMS / BANK_DEBIT / SELF_TRANSFER_NOTICE 等。 */
    val evidenceType: String,
    val pendingKind: String?,
    val amountCents: Long?,
    val amountMasked: String,
    val confidence: Int,
    val reasons: String,
    /** 原始入库状态：LINKED / PENDING / AMBIGUOUS / EVIDENCE_ONLY / IGNORED / DUPLICATE / UNPROCESSED。 */
    val status: String,
    /** 面向用户/支持人员可读的结果说明（如“待确认 #3（未入账，需用户确认）”）。 */
    val outcome: String,
    val pendingId: Long?,
    val txId: Long?,
    val deliveryCount: Int,
    val amountMismatch: Boolean = false,
    val needsReview: Boolean = false,
    val verifiedPosted: Boolean = false,
    val updateVersion: Int,
    val disposition: CaptureDisposition
) {
    val revisionSummary: String
        get() = "重复回调 ${(deliveryCount - 1).coerceAtLeast(0)} 次 · 内容更新 ${(updateVersion - 1).coerceAtLeast(0)} 次"

    // 分享只允许结构化字段。解析原因也可能带有原文、金额、商户等信息。
    fun shareSummary(): String = buildString {
        appendLine("$revisionSummary · ${if (needsReview) "需核对" else "已检查"}")
        appendLine("解析：$parseKind/$directionHint/$txKindHint；金额：$amountMasked；置信 $confidence；结果：$outcome")
        append("证据类型：$evidenceType")
    }

    /** 是否已采集到足以判断解析结果的信息（原文被隐私清理后仍保留结构化字段）。 */
    val hasRawText: Boolean get() = titleMasked.isNotBlank() || textMasked.isNotBlank()
}

/**
 * 最近 [limit] 条通知的采集诊断（按 receivedAt 倒序）；masked 字段默认脱敏，不返回原始正文。
 * 只读：不写库、不改变任何待确认/交易/通知状态。
 */
suspend fun MonertiaRepository.captureDiagnostics(limit: Int = 20): List<CaptureDiagnosticItem> {
    if (limit <= 0) return emptyList()
    return db.withTransaction {
        val now = System.currentTimeMillis()
        db.notificationDao().recent(limit).map { n ->
            val pending = db.pendingDao().captureOwner(n.id, "notification:${n.id}")
            val check = db.checkCapture(n, pending, now)
            CaptureDiagnosticItem(
                disposition = check.dispositionFor(n.status, pending?.id),
                amountMismatch = check.amountMismatch,
                needsReview = check.warning,
                verifiedPosted = check.verifiedPosted,
                notificationId = n.id,
                receivedAt = n.receivedAt,
                postTime = n.postTime,
                packageName = n.packageName,
                channel = n.parseChannel,
                titleMasked = maskCaptureText(n.title),
                textMasked = maskCaptureText(n.text),
                parseKind = n.parseKind,
                directionHint = n.directionHint,
                txKindHint = n.txKindHint,
                evidenceType = n.evidenceType,
                pendingKind = n.pendingKind ?: pending?.kind,
                amountCents = n.parseAmountCents,
                amountMasked = maskCaptureAmount(n.parseAmountCents),
                confidence = n.confidence,
                reasons = n.parseReasons,
                status = n.status,
                outcome = check.label,
                pendingId = pending?.id,
                txId = n.linkedTxId,
                deliveryCount = n.deliveryCount,
                updateVersion = n.updateVersion
            )
        }
    }
}

/** 金额脱敏展示：保留货币符号与小数点位置，数字全部替换为 *（如 ¥**.**）。 */
internal fun maskCaptureAmount(amountCents: Long?): String {
    if (amountCents == null) return "—"
    val negative = amountCents < 0L
    val absYuan = java.math.BigInteger.valueOf(amountCents).abs().divide(java.math.BigInteger.valueOf(100L))
    val yuanDigits = absYuan.toString().length.coerceAtLeast(1)
    val sign = if (negative) "-" else ""
    return "¥$sign${"*".repeat(yuanDigits)}.**"
}

/**
 * 原始通知文本脱敏：隐藏金额/卡号/时间等数字、商户/服务/收款方字段值、较长英文 token，
 * 保留中文语义关键词用于诊断。仅用于诊断展示/导出，不修改数据库内容。
 */
internal fun maskCaptureText(raw: String): String {
    if (raw.isBlank()) return raw
    var s = raw
    // 1) 商户/服务/收款方等字段值：保留首字符 + ***（字段名保留，便于判断是商户字段）。
    //    字段名与值之间必须有冒号或空白，避免把“你的扣费服务已扣费成功”里的“已扣费成功”误当商户值隐藏；
    //    值遇到中英文逗号/分号/句号/顿号/换行即结束，避免吞掉后面的“扣费金额 67.49”。
    s = Regex("""(商户名称|商户|收款方|交易对方|扣费服务|扣费内容|服务名称|收款人|对方户名)\s*(?:[:：]\s*|\s+)([^\s,，;；。、\n]{1,32})""")
        .replace(s) { m ->
            val value = m.groupValues[2]
            m.groupValues[1] + " " + maskMerchantToken(value)
        }
    // 2) 数字（金额/卡号尾号/时间/日期/订单号数字）→ *
    s = Regex("""\d""").replace(s, "*")
    // 3) 较长英文/字母数字 token（商户英文名、订单号、STRIPE 等）→ 首字符 + ***
    s = Regex("""[A-Za-z][A-Za-z0-9_\-]{3,}""").replace(s) { m -> m.value.first() + "***" }
    return s
}

private fun maskMerchantToken(value: String): String = when {
    value.isEmpty() -> ""
    value.length == 1 -> "*"
    else -> value.first() + "***"
}
