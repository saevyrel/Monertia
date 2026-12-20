package com.monertia.app.data

import com.monertia.core.model.TxType
import com.monertia.core.notification.DirectionHint
import com.monertia.app.data.db.MonertiaDatabase
import com.monertia.app.data.db.NotificationRecordEntity
import com.monertia.app.data.db.PendingEventEntity

/** 只读核对。调用方在同一 Room 事务中读取通知和实际归属。 */
internal data class CaptureCheck(
    val label: String,
    val warning: Boolean = false,
    val amountMismatch: Boolean = false,
    val verifiedPosted: Boolean = false,
    val disposition: CaptureDisposition? = null
)

internal suspend fun MonertiaDatabase.checkCapture(
    n: NotificationRecordEntity, pending: PendingEventEntity?, now: Long
): CaptureCheck {
    fun warning(label: String) = CaptureCheck(label, warning = true)
    val txId = n.linkedTxId
    val wantsPending = n.status == "PENDING" || n.status == "AMBIGUOUS"
    if (txId != null) {
        val tx = transactionDao().getById(txId) ?: return warning("找不到关联交易 #$txId，请核对账本")
        if (tx.status == "REVERSED" || tx.reversedAt != null) return CaptureCheck("交易 #$txId 已撤销，原关联已失效", disposition = CaptureDisposition.REVERSED)
        if (tx.status != "POSTED") return warning("交易 #$txId 状态异常，请核对账本")
        if (n.parseAmountCents != null && n.parseAmountCents != tx.amountCents)
            return CaptureCheck("关联金额不符，请核对交易 #$txId，如有漏记请单独补录", true, true)
        if (n.parseCurrency != tx.currency) return warning("关联币种不符，请核对交易 #$txId")
        // 用户可把原收支重分类为本人划转。中性充值凭证也不代表独立收支。
        if (n.parseKind == "TRANSACTION" && tx.type != "TRANSFER" &&
            n.directionHint in setOf("EXPENSE", "INCOME", "REFUND", "REPAYMENT") &&
            n.directionHint != directionOfType(tx.type).name)
            return warning("关联方向不符，请核对交易 #$txId 的分类")
        val owners = txSourceDao().getForNotification(n.id).map { it.txId }.toSet()
        if (owners != setOf(txId)) return warning("来源凭证不一致，请核对交易 #$txId")
        if (!wantsPending) return when (n.status) {
            "LINKED" -> CaptureCheck("已入账/关联交易 #$txId", verifiedPosted = true)
            "EVIDENCE_ONLY" -> CaptureCheck("证据已关联交易 #$txId（未重复入账）", disposition = CaptureDisposition.EVIDENCE)
            else -> warning("通知状态与交易 #$txId 不一致，请核对")
        }
    } else if (n.status == "LINKED") return warning("缺少关联交易编号，请核对账本")

    if (wantsPending || (n.status == "EVIDENCE_ONLY" && pending != null)) {
        val p = pending ?: return warning("找不到待确认记录，请核对收件箱与账本")
        val reference = txId?.let { "交易 #$it · " }.orEmpty()
        val id = p.id
        return when {
            p.status == "DISMISSED" -> CaptureCheck("${reference}已忽略待确认 #$id", disposition = CaptureDisposition.DISMISSED)
            p.status == "CONFIRMED" || p.resolvedTxId != null ->
                warning("待确认 #$id 已处理，通知关联未同步，请核对")
            p.status == "EXPIRED" || (p.expiresAt != null && p.expiresAt <= now) ->
                CaptureCheck("${reference}待确认 #$id 已过期", disposition = CaptureDisposition.EXPIRED)
            n.parseAmountCents != null && p.knownAmountCents != null && n.parseAmountCents != p.knownAmountCents ->
                CaptureCheck("待确认金额不符，请核对收件箱 #$id", true, true)
            n.directionHint in setOf("INCOME", "EXPENSE") && p.directionHint in setOf("INCOME", "EXPENSE") &&
                p.directionHint != n.directionHint -> warning("待确认方向不符，请核对收件箱 #$id")
            txId != null -> CaptureCheck("已关联交易 #$txId，扣款账户待确认 #$id")
            n.status == "EVIDENCE_ONLY" -> CaptureCheck("佐证已附加待确认 #$id（未入账，需用户确认）")
            n.status == "AMBIGUOUS" -> CaptureCheck("待确认（多候选）#$id（未入账，需用户确认）")
            else -> CaptureCheck("待确认 #$id（未入账，需用户确认）")
        }
    }
    return when (n.status) {
        "EVIDENCE_ONLY" -> if (n.parseKind == "NEUTRAL_EVIDENCE") CaptureCheck("仅作证据（未入账）")
            else warning("凭证缺少对应流水或待确认，请核对")
        "IGNORED" -> CaptureCheck("已忽略（非交易或未识别）")
        "DUPLICATE" -> CaptureCheck("重复回调（未重复入账）")
        else -> warning("通知尚未完成处理，请核对")
    }
}

/** 写入事务返回前核对结果。发现异常时保留证据，禁止发送成功回执。 */
internal suspend fun MonertiaDatabase.verifyCapture(saved: CaptureOutcome, now: Long): CaptureOutcome {
    val id = saved.notificationId ?: return saved
    if (saved.kind == "ignored") return saved
    val n = notificationDao().getById(id)
        ?: return saved.copy(auditWarning = "未找到采集记录，请核对")
    val pending = if (n.status == "PENDING" || n.status == "AMBIGUOUS" ||
        (n.status == "EVIDENCE_ONLY" && n.linkedTxId == null && n.parseKind != "NEUTRAL_EVIDENCE"))
        pendingDao().captureOwner(id, "notification:$id") else null
    val result = checkCapture(n, pending, now)
    val issue = when {
        result.warning -> result.label
        saved.kind == "created" && (!result.verifiedPosted || saved.txId == null) -> "自动入账结果无法核实，请检查账本"
        saved.txId != null && saved.txId != n.linkedTxId -> "写入的流水与通知关联不一致"
        saved.pendingId != null && saved.pendingId != pending?.id -> "写入的待确认与通知关联不一致"
        else -> null
    }
    return saved.copy(auditWarning = issue)
}

internal fun directionOfType(type: String): DirectionHint = when (type) {
    TxType.EXPENSE_CASH.name, TxType.EXPENSE_CREDIT.name -> DirectionHint.EXPENSE
    TxType.INCOME.name -> DirectionHint.INCOME
    TxType.REFUND_CASH.name, TxType.REFUND_CREDIT.name -> DirectionHint.REFUND
    TxType.REPAYMENT.name -> DirectionHint.REPAYMENT
    TxType.TRANSFER.name -> DirectionHint.TRANSFER
    else -> DirectionHint.UNKNOWN
}
