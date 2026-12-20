/*
 * WeChat / Alipay official statement parser for Monertia.
 *
 * Ported and adapted from SmartLedger's BillImport.kt (MIT License):
 *   https://github.com/ (SmartLedger project, app/src/main/java/com/smartledger/service/BillImport.kt)
 *
 * Copyright (c) 2026 SmartLedger
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.monertia.core.importing

import com.monertia.core.model.TimeX

/**
 * 微信/支付宝官方账单解析器（纯 JDK + 现有 core 模型，无 Android 依赖、不写文件、不联网）。
 *
 * 支持输入：
 * - 微信/支付宝导出的 xlsx（zip 容器，sharedStrings / inlineStr / Excel 序列时间）；
 * - 微信/支付宝导出的 zip（内含 xlsx 和/或 csv；CSV 支持 UTF-8 / GB18030 / UTF-16 BOM）；
 * - 微信/支付宝导出的 csv / 纯文本（UTF-8 / GB18030）；
 * - 兼容上游自导出 CSV（日期/时间/类型/金额/分类/商户/支付方式）→ channel=UNKNOWN、sourceSystem=own。
 *
 * 渠道由官方表头识别：微信需「交易单号 + 交易时间」，支付宝需「交易号/交易订单号 + 含“金额”列」；
 * 表头不符整份拒绝（error 非空、rows 为空），不会把未知表格猜成账单。解析规则、金额/时间、
 * 退款配对、信用产品识别、支付方式与资金划转线索均移植自 SmartLedger BillImport.kt，并适配为
 * Monertia 的不可变 StatementRow；最终记账类型（现金/历史/跳过）由应用层按 M3 规则决定。
 *
 * 与上游的关键差异（均为适配 M3 契约，不改变金额/时间/退款等核心解析）：
 * 1) 不再做台账去重/IMPORT-ALREADY-SKIP 决策，也不在解析层丢弃文件内重复行；行全部保留，
 *    由应用层按 dedupeKey / orderId / 状态处理。交易失败/关闭/未支付/取消的行保留为 IGNORE + status；
 *    缺少单号/时间/金额无法解析的行也保留为 IGNORE（或指纹 + IGNORE）并给 warning。
 * 2) 上游跳过的信贷消费改为 CREDIT + productHint；信用还款改为 REPAYMENT_CREDIT/REPAYMENT；
 *    转账/红包/理财/提现/充值等改为 TRANSFER，便于应用层统一跳过或按历史记录导入。
 * 3) 信用卡消费也标 CREDIT（productHint=信用卡）；余额/储蓄卡/零钱等仍为 EXPENSE，payMethod 原样保留。
 * 4) 「成功退款」列生成 synthetic REFUND 行时不再排除信用消费（M3 支持历史信用退款），
 *    真实退款行保留原交易单号，优先与同单号/同对方同金额一周内的原消费配对并写 refundOfOrderId。
 * 5) 支持 zip 内嵌 xlsx/csv 与多 sheet/多文件；表头识别成功的同渠道表格合并，不同渠道忽略并 warning。
 * 6) dedupeKey：同一订单的消费与退款可能共享交易单号，退款行附加 `#refund`；external_refs 请用它。
 */
object StatementParser {

    /** 与上游 BillImport.UNRECOGNIZED 原文一致；表头不符/内容无法识别时返回。 */
    const val UNRECOGNIZED = "无法识别这份账单。请使用微信、支付宝或本应用导出的文件。"

    const val EMPTY_FILE = "无法识别这份账单。文件为空。"

    const val TOO_LARGE =
        "无法识别这份账单。文件过大，无法在内存中解析（上限：单个文件 32MB、解压后总计 128MB）。"

    fun corruptArchive(fileName: String): String =
        "无法识别这份账单。文件 ${displayName(fileName)} 的压缩包/xlsx 已损坏，或不是受支持的 xlsx/zip 格式。"

    fun noSheet(fileName: String): String =
        "无法识别这份账单。文件 ${displayName(fileName)} 中没有找到可读取的工作表数据。"

    private fun displayName(fileName: String): String =
        fileName.trim().ifBlank { "（未命名）" }

    /**
     * 解析账单字节。
     *
     * @param bytes 文件原始字节（SAF 读取后直接传入；不落盘）。
     * @param fileName 文件名，仅用于诊断/提示，格式识别始终以字节内容为准。
     * @return 成功时 error=null，rows 按原始行顺序排列（synthetic 退款行追加在末尾）；
     *         整份无法识别/读取时 error 非空、rows 为空。
     */
    fun parse(bytes: ByteArray, fileName: String): ParsedStatement {
        val read = StatementFileReader.read(bytes, fileName)
        if (read.candidates.isEmpty()) {
            return ParsedStatement(
                channel = StatementChannel.UNKNOWN,
                rows = emptyList(),
                error = read.error ?: UNRECOGNIZED,
                warnings = read.warnings
            )
        }

        val warnings = mutableListOf<String>()
        warnings += read.warnings

        val drafts = mutableListOf<DraftRow>()
        var channel: StatementChannel? = null
        var isOwnExport = false

        for (candidate in read.candidates) {
            val parsedTable = parseTableCandidate(candidate) ?: continue
            if (channel == null) {
                channel = parsedTable.channel
                isOwnExport = parsedTable.isOwnExport
                warnings += parsedTable.warnings
                drafts += parsedTable.drafts
            } else if (parsedTable.channel == channel) {
                warnings += parsedTable.warnings
                drafts += parsedTable.drafts
            } else {
                warnings += "忽略了不同渠道的表格：${candidate.name}（已识别为 ${channel}）"
            }
        }

        val chosen = channel
            ?: return ParsedStatement(
                channel = StatementChannel.UNKNOWN,
                rows = emptyList(),
                error = read.error ?: UNRECOGNIZED,
                warnings = warnings.distinct()
            )

        if (isOwnExport) {
            warnings += "识别为自导出账单（非微信/支付宝官方账单）；应用层应要求用户确认或跳过。"
        }
        val sourceSystem = when (chosen) {
            StatementChannel.WECHAT -> "wechat"
            StatementChannel.ALIPAY -> "alipay"
            StatementChannel.UNKNOWN -> if (isOwnExport) "own" else "unknown"
        }
        if (drafts.isEmpty()) {
            warnings += "账单表头已识别，但没有数据行。"
        }

        val rows = finalizeRows(chosen, sourceSystem, drafts, warnings)
        return ParsedStatement(
            channel = chosen,
            rows = rows,
            error = null,
            warnings = warnings.distinct()
        )
    }

    // ------------------------------------------------------------------ 表头/行解析

    private class Columns(private val names: List<String>) {
        private val exact: Map<String, Int> = names.withIndex().associate { it.value to it.index }

        /** 上游 cell(name)：先精确匹配，再取第一个包含 name 的列。 */
        fun value(cells: List<String>, name: String): String {
            val index = exact[name] ?: exact.entries.firstOrNull { it.key.contains(name) }?.value
            return index?.let { cells.getOrNull(it) }.orEmpty().trim()
        }
    }

    private fun isHeader(cells: List<String>): Boolean {
        val names = cells.map { StatementText.normalizeHeader(it) }
        val hasDirection = names.any { it == "收/支" || it == "收支" }
        val hasAmount = names.any { it.contains("金额") }
        val hasId = names.any { it == "交易单号" || it == "交易号" || it == "交易订单号" }
        if (hasDirection && hasAmount && hasId) return true
        return names.any { it == "日期" } &&
            names.any { it == "时间" } &&
            names.any { it == "类型" } &&
            names.any { it == "商户" } &&
            hasAmount
    }

    private data class ParsedTable(
        val channel: StatementChannel,
        val isOwnExport: Boolean,
        val drafts: List<DraftRow>,
        val warnings: List<String>
    )

    private fun parseTableCandidate(candidate: StatementFileReader.Candidate): ParsedTable? {
        val rows = candidate.rows
        val headerIndex = rows.indexOfFirst { isHeader(it) }
        if (headerIndex < 0) return null
        val header = rows[headerIndex].map { StatementText.normalizeHeader(it) }
        val columns = Columns(header)

        val isWechat = header.any { it == "交易单号" } && header.any { it == "交易时间" }
        val isAlipay = (header.any { it == "交易号" } || header.any { it == "交易订单号" }) &&
            header.any { it.contains("金额") }
        val isOwn = header.any { it == "日期" } && header.any { it == "时间" } &&
            header.any { it == "类型" } && header.any { it == "商户" } &&
            header.any { it.contains("金额") }

        val channel = when {
            isWechat -> StatementChannel.WECHAT
            isAlipay -> StatementChannel.ALIPAY
            isOwn -> StatementChannel.UNKNOWN
            else -> return null
        }

        val warnings = mutableListOf<String>()
        val drafts = mutableListOf<DraftRow>()
        for (rowIndex in (headerIndex + 1) until rows.size) {
            val cells = rows[rowIndex]
            if (cells.all { it.isBlank() }) continue
            if (cells.firstOrNull()?.trim()?.startsWith("-") == true) continue
            if (isHeader(cells)) continue
            val draft = if (isOwn) {
                draftOwn(candidate.name, rowIndex, cells, columns, warnings)
            } else {
                draftOfficial(candidate.name, rowIndex, cells, columns, warnings)
            }
            if (draft != null) drafts += draft
        }
        return ParsedTable(channel, isOwn, drafts, warnings)
    }

    private fun draftOfficial(
        sourceName: String,
        rowIndex: Int,
        cells: List<String>,
        cols: Columns,
        warnings: MutableList<String>
    ): DraftRow? {
        val directionText = cols.value(cells, "收/支").ifBlank { cols.value(cells, "收支") }
        val orderIdRaw = cols.value(cells, "交易单号")
            .ifBlank { cols.value(cells, "交易号") }
            .ifBlank { cols.value(cells, "交易订单号") }
        val timeText = cols.value(cells, "交易时间")
            .ifBlank { cols.value(cells, "付款时间") }
            .ifBlank { cols.value(cells, "交易创建时间") }
        val amountText = cols.value(cells, "金额")
        val kind = cols.value(cells, "交易类型")
            .ifBlank { cols.value(cells, "交易分类") }
            .ifBlank { cols.value(cells, "类型") }
        val product = cols.value(cells, "商品")
            .ifBlank { cols.value(cells, "商品名称") }
            .ifBlank { cols.value(cells, "商品说明") }
        val status = cols.value(cells, "当前状态").ifBlank { cols.value(cells, "交易状态") }
        val payMethod = cols.value(cells, "支付方式").ifBlank { cols.value(cells, "收/付款方式") }
        val counterparty = cols.value(cells, "交易对方")
        val refundText = cols.value(cells, "成功退款").ifBlank { cols.value(cells, "退款金额") }

        // 跳过表尾汇总/说明行（如「共 5 笔记录」「------」）：至少要有收/支、金额之一，
        // 或时间/单号配合任一交易字段；仅第一列有字（表尾汇总落在时间列）不算交易行。
        val hasTradeField = kind.isNotBlank() || product.isNotBlank() || counterparty.isNotBlank() ||
            payMethod.isNotBlank() || status.isNotBlank() || refundText.isNotBlank()
        val billLike = directionText.isNotBlank() ||
            amountText.isNotBlank() ||
            (timeText.isNotBlank() && (orderIdRaw.isNotBlank() || hasTradeField)) ||
            (orderIdRaw.isNotBlank() && hasTradeField)
        if (!billLike) return null

        val rawDirection = rawDirectionOf(directionText)
        val merchant = product.ifBlank { counterparty }.ifBlank { null }
        return assembleDraft(
            sourceName = sourceName,
            rowIndex = rowIndex,
            cells = cells,
            timeText = timeText,
            amountText = amountText,
            refundText = refundText,
            orderIdRaw = orderIdRaw,
            rawDirection = rawDirection,
            rawDirectionText = directionText,
            rawType = kind,
            kind = kind,
            product = product,
            status = status,
            payMethod = payMethod,
            counterparty = counterparty,
            merchant = merchant,
            warnings = warnings
        )
    }

    private fun draftOwn(
        sourceName: String,
        rowIndex: Int,
        cells: List<String>,
        cols: Columns,
        warnings: MutableList<String>
    ): DraftRow? {
        val dateText = cols.value(cells, "日期")
        val timeOnly = cols.value(cells, "时间")
        val timeText = listOf(dateText, timeOnly).filter { it.isNotBlank() }.joinToString(" ")
        val typeText = cols.value(cells, "类型")
        val amountText = cols.value(cells, "金额")
        val category = cols.value(cells, "分类")
        val merchantColumn = cols.value(cells, "商户")
        val payMethod = cols.value(cells, "支付方式").ifBlank { cols.value(cells, "账户") }
        val note = cols.value(cells, "备注")
        // 跳过表尾/说明行：日期或时间单列有字不算交易，必须还有类型/金额/商户/分类/支付方式/备注之一。
        val hasTradeField = listOf(typeText, amountText, category, merchantColumn, payMethod, note)
            .any { it.isNotBlank() }
        if (!hasTradeField) return null

        val rawDirection = rawDirectionOf(typeText)
        val mappedType = when {
            typeText.contains("收入") -> "income"
            typeText.contains("支出") -> "expense"
            else -> ""
        }
        val time = StatementText.parseTimeMillis(timeText)
        val cents = StatementText.parseAmountCents(amountText)
        val merchant = merchantColumn.ifBlank { category }.ifBlank { null }
        // 与上游 draftLedger 一致的稳定复合单号；时间/金额非法时留空，由 finalize 用指纹兜底。
        val orderIdRaw = if (time != null && cents != null) {
            "$timeText|$mappedType|$cents|${merchant.orEmpty()}"
        } else {
            ""
        }
        val kind = listOf(typeText, category).filter { it.isNotBlank() }.joinToString(" ")
        return assembleDraft(
            sourceName = sourceName,
            rowIndex = rowIndex,
            cells = cells,
            timeText = timeText,
            amountText = amountText,
            refundText = "",
            orderIdRaw = orderIdRaw,
            rawDirection = rawDirection,
            rawDirectionText = typeText,
            rawType = typeText.ifBlank { category },
            kind = kind,
            product = note,
            status = "",
            payMethod = payMethod,
            counterparty = merchantColumn,
            merchant = merchant,
            warnings = warnings
        )
    }

    private fun rawDirectionOf(text: String): RawDirection = when {
        text.contains("不计") -> RawDirection.NONE
        text.contains("支出") -> RawDirection.EXPENSE
        text.contains("收入") -> RawDirection.INCOME
        else -> RawDirection.UNKNOWN
    }

    private fun assembleDraft(
        sourceName: String,
        rowIndex: Int,
        cells: List<String>,
        timeText: String,
        amountText: String,
        refundText: String,
        orderIdRaw: String,
        rawDirection: RawDirection,
        rawDirectionText: String,
        rawType: String,
        kind: String,
        product: String,
        status: String,
        payMethod: String,
        counterparty: String,
        merchant: String?,
        warnings: MutableList<String>
    ): DraftRow {
        val time = StatementText.parseTimeMillis(timeText)
        val amountCents = StatementText.parseAmountCents(amountText)
        val refundAmountCents = StatementText.parseAmountCents(refundText) ?: 0L
        val rawText = StatementText.rawRowText(cells)
        val creditHint = StatementClassifier.creditProductHint(kind, product, status, payMethod, counterparty)
        val invalidTime = time == null
        val invalidAmount = amountCents == null
        val direction = if (invalidTime || invalidAmount) {
            StatementDirection.IGNORE
        } else {
            StatementClassifier.classifyDirection(
                rawDirection, kind, product, status, payMethod, counterparty, creditHint
            )
        }

        val rowLabel = "$sourceName 第 ${rowIndex + 1} 行"
        if (invalidTime) {
            warnings += "$rowLabel：交易时间无法解析（\"$timeText\"），已保留为 IGNORE。"
        }
        if (invalidAmount) {
            warnings += "$rowLabel：金额无法解析（\"$amountText\"），已保留为 IGNORE。"
        }
        if (!invalidTime && !invalidAmount && rawDirection == RawDirection.UNKNOWN) {
            warnings += "$rowLabel：收/支无法识别（\"$rawDirectionText\"），已保留为 IGNORE。"
        }
        if (refundText.isNotBlank() && refundAmountCents == 0L && !StatementText.isZeroAmountText(refundText)) {
            warnings += "$rowLabel：成功退款金额无法解析（\"$refundText\"），按无退款处理。"
        }

        return DraftRow(
            sourceName = sourceName,
            rowIndex = rowIndex,
            rawText = rawText,
            orderId = orderIdRaw.trim(),
            timeText = timeText,
            occurredAt = time ?: 0L,
            amountText = amountText,
            amountCents = amountCents ?: 0L,
            rawDirection = rawDirection,
            rawDirectionText = rawDirectionText,
            rawType = rawType,
            kind = kind,
            product = product,
            status = status.ifBlank { null },
            payMethod = payMethod.ifBlank { null },
            counterparty = counterparty.ifBlank { null },
            merchant = merchant?.ifBlank { null },
            refundAmountCents = refundAmountCents,
            creditHint = creditHint,
            direction = direction
        )
    }

    // ------------------------------------------------------------------ 去重/退款配对/finalize

    private data class DraftRow(
        val sourceName: String,
        val rowIndex: Int,
        val rawText: String,
        val orderId: String,
        val timeText: String,
        val occurredAt: Long,
        val amountText: String,
        val amountCents: Long,
        val rawDirection: RawDirection,
        val rawDirectionText: String,
        val rawType: String,
        val kind: String,
        val product: String,
        val status: String?,
        val payMethod: String?,
        val counterparty: String?,
        val merchant: String?,
        val refundAmountCents: Long,
        val creditHint: String?,
        val direction: StatementDirection,
        val isSynthetic: Boolean = false,
        val refundOfOrderId: String? = null
    )

    private fun finalizeRows(
        channel: StatementChannel,
        sourceSystem: String,
        rawDrafts: List<DraftRow>,
        warnings: MutableList<String>
    ): List<StatementRow> {
        // 1) 无交易单号（或占位符）→ 稳定指纹。同内容重复行追加出现序号，既稳定又避免与同文件重复行撞键。
        val occurrence = HashMap<String, Int>()
        val resolved = rawDrafts.map { draft ->
            val rawId = draft.orderId.trim()
            if (rawId.isEmpty() || rawId == "-" || rawId == "/") {
                val base = StatementText.fingerprintBase(
                    sourceSystem = sourceSystem,
                    rawText = draft.rawText,
                    timeText = draft.timeText,
                    amountText = draft.amountText,
                    directionText = draft.rawDirectionText,
                    kind = draft.kind,
                    product = draft.product,
                    payMethod = draft.payMethod.orEmpty(),
                    counterparty = draft.counterparty.orEmpty(),
                    status = draft.status.orEmpty()
                )
                val n = (occurrence[base] ?: 0) + 1
                occurrence[base] = n
                val id = "fp:" + base.take(24) + if (n > 1) "-$n" else ""
                warnings += "${draft.sourceName} 第 ${draft.rowIndex + 1} 行缺少交易单号，已使用稳定指纹 $id。"
                draft.copy(orderId = id)
            } else {
                draft.copy(orderId = rawId)
            }
        }

        // 2) 参与退款配对的原始消费：收/支=支出且不是失败/还款/退款行（EXPENSE / CREDIT / TRANSFER 均可）。
        val expenseIndices = resolved.indices.filter { idx ->
            val d = resolved[idx]
            d.rawDirection == RawDirection.EXPENSE &&
                d.direction != StatementDirection.IGNORE &&
                d.direction != StatementDirection.REFUND &&
                d.direction != StatementDirection.REPAYMENT &&
                d.direction != StatementDirection.REPAYMENT_CREDIT
        }
        val expenses = expenseIndices.map { resolved[it] }
        val realRefundIndices = resolved.indices.filter { idx ->
            val d = resolved[idx]
            d.direction == StatementDirection.REFUND && !d.isSynthetic &&
                (d.rawDirection == RawDirection.INCOME || d.rawDirection == RawDirection.NONE)
        }

        val usedRefund = HashSet<Int>()
        val refundOf = HashMap<Int, String>()
        val hintOverride = HashMap<Int, String>()
        val synthetics = mutableListOf<DraftRow>()

        fun covers(expense: DraftRow, refund: DraftRow): Boolean {
            if (refund.orderId == expense.orderId) return true
            if (!StatementClassifier.counterpartiesMatch(expense.counterparty, refund.counterparty)) return false
            return StatementClassifier.withinRefundWindow(expense.occurredAt, refund.occurredAt)
        }

        // 3) 成功退款列：有匹配真实退款行则配对（不重复生成）；否则生成 synthetic REFUND 行。
        //    信用消费同样配对/生成（上游在此排除信贷；M3 需要历史信用退款记录，交应用层决定历史/跳过）。
        for (expenseIdx in expenseIndices) {
            val expense = resolved[expenseIdx]
            if (expense.refundAmountCents <= 0L) continue

            val coverCandidates = realRefundIndices.filter { idx ->
                idx !in usedRefund &&
                    resolved[idx].amountCents == expense.refundAmountCents &&
                    covers(expense, resolved[idx])
            }
            val coverIdx = coverCandidates.minWithOrNull(
                compareBy<Int>(
                    { if (resolved[it].orderId == expense.orderId) 0 else 1 },
                    { TimeX.distanceSaturated(resolved[it].occurredAt, expense.occurredAt) }
                )
            )
            if (coverIdx != null) {
                usedRefund += coverIdx
                refundOf[coverIdx] = expense.orderId
                val refund = resolved[coverIdx]
                if (refund.creditHint == null && expense.creditHint != null) {
                    hintOverride[coverIdx] = expense.creditHint
                }
                continue
            }

            // 文件内重复的同一订单行只生成一次 synthetic；已有真实退款（同单号/同金额）也不再补。
            val alreadySynthetic = synthetics.any {
                it.refundOfOrderId == expense.orderId && it.amountCents == expense.refundAmountCents
            }
            val alreadyReal = realRefundIndices.any { idx ->
                val r = resolved[idx]
                r.amountCents == expense.refundAmountCents &&
                    (refundOf[idx] == expense.orderId || r.orderId == expense.orderId)
            }
            if (alreadySynthetic || alreadyReal) continue
            synthetics += syntheticRefund(expense)
        }

        // 4) 真实退款行补齐 refundOfOrderId：同单号优先；否则按 对方+金额+一周内 匹配原消费。
        for (idx in realRefundIndices) {
            val refund = resolved[idx]
            if (refundOf.containsKey(idx)) continue
            val sameOrder = expenses.filter { it.orderId == refund.orderId }
            var match = sameOrder.minByOrNull { TimeX.distanceSaturated(it.occurredAt, refund.occurredAt) }
            if (match == null) {
                val byCounterparty = expenses.filter { expense ->
                    StatementClassifier.counterpartiesMatch(expense.counterparty, refund.counterparty) &&
                        (expense.amountCents == refund.amountCents ||
                            expense.refundAmountCents == refund.amountCents) &&
                        StatementClassifier.withinRefundWindow(expense.occurredAt, refund.occurredAt)
                }
                match = byCounterparty.minByOrNull { TimeX.distanceSaturated(it.occurredAt, refund.occurredAt) }
            }
            if (match != null) {
                refundOf[idx] = match.orderId
                if (refund.creditHint == null && match.creditHint != null) {
                    hintOverride[idx] = match.creditHint
                }
            }
        }

        // 5) 输出：原始行顺序 + synthetic 退款行（与上游一致追加在末尾）。
        val rows = ArrayList<StatementRow>(resolved.size + synthetics.size)
        for ((idx, draft) in resolved.withIndex()) {
            rows += draft.toStatementRow(
                channel = channel,
                sourceSystem = sourceSystem,
                refundOfOrderId = refundOf[idx],
                productHint = hintOverride[idx] ?: draft.creditHint
            )
        }
        for (synthetic in synthetics) {
            rows += synthetic.toStatementRow(
                channel = channel,
                sourceSystem = sourceSystem,
                refundOfOrderId = synthetic.refundOfOrderId,
                productHint = synthetic.creditHint
            )
        }
        return rows
    }

    private fun syntheticRefund(expense: DraftRow): DraftRow = expense.copy(
        rawText = expense.rawText + " | 退款（由成功退款列生成）",
        orderId = expense.orderId + "#refund",
        timeText = expense.timeText,
        occurredAt = expense.occurredAt,
        amountText = StatementText.formatYuan(expense.refundAmountCents),
        amountCents = expense.refundAmountCents,
        rawDirection = RawDirection.INCOME,
        rawDirectionText = "收入",
        rawType = "退款",
        kind = "退款",
        product = expense.product,
        status = "成功退款",
        payMethod = expense.payMethod,
        counterparty = expense.counterparty,
        merchant = expense.merchant,
        refundAmountCents = 0L,
        creditHint = expense.creditHint,
        direction = StatementDirection.REFUND,
        isSynthetic = true,
        refundOfOrderId = expense.orderId
    )

private fun DraftRow.toStatementRow(
    channel: StatementChannel,
    sourceSystem: String,
    refundOfOrderId: String?,
    productHint: String?
): StatementRow = StatementRow(
        channel = channel,
        sourceSystem = sourceSystem,
        orderId = orderId,
        occurredAt = occurredAt,
        amountCents = amountCents,
        direction = direction,
        rawType = rawType,
        merchant = merchant,
        counterparty = counterparty,
        payMethod = payMethod,
        productHint = productHint,
        refundOfOrderId = if (direction == StatementDirection.REFUND) refundOfOrderId else null,
        status = status,
        rawText = rawText,
    dedupeKey = StatementRow.dedupeKeyFor(direction, orderId)
)
}
