package com.monertia.app.data.scan

import androidx.room.withTransaction
import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.db.ExternalRefEntity
import com.monertia.app.data.db.TxSourceEntity
import com.monertia.core.ledger.Transactions
import com.monertia.core.model.*
import com.monertia.core.notification.TxSourceRole
import java.time.Instant
import java.time.LocalDateTime

internal data class ReceiptRequest(val draft: ReceiptDraft, val accountId: Long)
internal data class ReceiptCandidate(val id: Long, val pending: Boolean, val at: String, val description: String)

internal data class ReceiptPreview(
    val request: ReceiptRequest, val accountName: String, val occurredAt: Long,
    val historical: Boolean, val existingId: Long?, val candidates: List<ReceiptCandidate>
)

private const val SCREENSHOT = "RECEIPT_SCAN"

private fun ReceiptDraft.references() = listOfNotNull("image:$imageHash", orderHash?.let { "order:$it" })

private suspend fun MonertiaRepository.inspectReceipt(request: ReceiptRequest): ReceiptPreview {
    val (draft, accountId) = request
    require(draft.cents in 1..99_999_999_999L && draft.imageHash.isNotBlank()) { "请核对凭证及金额" }
    val input = draft.time.trim().let { if (it.length == 16) "$it:00" else it }
    val time = runCatching { LocalDateTime.parse(input, receiptClock) }.getOrNull()
        ?: error("请按示例填写有效日期和时间")
    val at = time.atZone(zone).toInstant().toEpochMilli()
    require(time.year >= 2000 && at <= System.currentTimeMillis()) { "交易时间不能在未来或早于 2000 年" }
    val account = db.accountDao().getById(accountId)
    require(account != null && !account.archived && account.kind == AccountKind.CASH.name &&
        account.currency == "CNY") { "请选择可用的人民币现金账户" }
    val snapshot = db.snapshotDao().getAll().filter { it.accountId == accountId }.maxOfOrNull { it.asOf }
    val refs = db.externalRefDao().getAll().filter { it.sourceSystem == SCREENSHOT && it.externalId in draft.references() }
    val transactions = db.transactionDao().getAll().filter { it.status == TxStatus.POSTED.name }
    val existing = transactions.firstOrNull { tx -> refs.any { it.txId == tx.id } }
    fun nearby(value: Long) = Instant.ofEpochMilli(value).atZone(zone).toLocalDate() == time.toLocalDate() ||
        TimeX.withinMillis(value, at, 300_000L)
    fun stamp(value: Long) = Instant.ofEpochMilli(value).atZone(zone).format(receiptClock)
    val accountNames = db.accountDao().getAll().associate { it.id to it.name }
    val candidates = buildList {
        for (tx in transactions) {
            if (tx.amountCents != draft.cents || !nearby(tx.occurredAt)) continue
            if (draft.income && tx.type != TxType.INCOME.name) continue
            if (!draft.income && tx.type !in setOf(TxType.EXPENSE_CASH.name, TxType.EXPENSE_CREDIT.name)) continue
            val title = tx.merchant?.take(24)?.takeIf { it.isNotBlank() } ?: if (draft.income) "收入" else "支出"
            add(ReceiptCandidate(tx.id, false, stamp(tx.occurredAt),
                listOfNotNull(title, accountNames[tx.fundingAccountId]).joinToString(" · ")))
        }
        for (p in db.pendingDao().getAll()) {
            if (p.status !in setOf("CONFIRMED","DISMISSED","EXPIRED") &&
                p.knownAmountCents == draft.cents && nearby(p.occurredAt))
                add(ReceiptCandidate(p.id, true, stamp(p.occurredAt), "待确认"))
        }
    }
    return ReceiptPreview(request, account.name, at, snapshot != null && at <= snapshot, existing?.id, candidates)
}

internal suspend fun MonertiaRepository.previewReceipt(request: ReceiptRequest) =
    db.withTransaction { inspectReceipt(request) }

internal suspend fun MonertiaRepository.confirmReceipt(preview: ReceiptPreview, distinct: Boolean = false): Long {
    val id = db.withTransaction {
        val current = inspectReceipt(preview.request)
        require(current.existingId == null) { "该凭证已经导入，请到原流水核对" }
        require(current == preview) { "账本或账户已变化，请重新预览" }
        require(distinct || current.candidates.isEmpty()) { "请先核对同额记录" }
        val (draft, accountId) = current.request
        val merchant = draft.merchant.trim().take(40).ifBlank { null }
        val tx = if (draft.income) Transactions.income(draft.cents, accountId, current.occurredAt,
            merchant, "截图导入", TxSource.IMPORT)
        else Transactions.expenseCash(draft.cents, accountId, listOf(Transactions.dailyAllocation(draft.cents)),
            current.occurredAt, merchant, note = "截图导入", source = TxSource.IMPORT)
        val txId = persistTransaction(tx.copy(historicalOnly = current.historical))
        val refs = db.externalRefDao().getAll()
        for (key in draft.references()) {
            val ref = ExternalRefEntity(txId = txId, sourceSystem = SCREENSHOT, accountId = accountId, externalId = key)
            // 撤销后重导只复用该账户原有的唯一键，不删除历史流水。
            val old = refs.singleOrNull { it.sourceSystem == SCREENSHOT && it.accountId == accountId && it.externalId == key }
            if (old != null) db.externalRefDao().updateReference(ref.copy(id = old.id))
            else check(db.externalRefDao().insert(ref) > 0)
        }
        db.txSourceDao().insert(TxSourceEntity(txId = txId, role = TxSourceRole.IMPORT_ROW.name,
            importRowId = "receipt:${draft.imageHash}"))
        auditCreate(txId, "confirmed receipt import", System.currentTimeMillis())
        txId
    }
    refresh()
    return id
}
