package com.monertia.app.data.scan

import com.monertia.app.data.MonertiaRepository
import com.monertia.app.data.ScanDiffAction
import com.monertia.app.data.ScheduleImportPreview
import com.monertia.app.data.ScheduleImportRow
import com.monertia.app.data.ScheduleUndoResult
import com.monertia.app.data.createScheduledProduct
import com.monertia.app.data.importCreditSchedule
import com.monertia.app.data.previewCreditScheduleImport
import com.monertia.app.data.undoImportedSchedule
import com.monertia.core.model.CreditProductType
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.time.YearMonth

/**
 * 截图/手填草稿 → 数据层（M6.1）。只调用 credit-data 的公开 API：
 *  - `previewCreditScheduleImport`：真实导入逻辑在事务内试跑后回滚，不写库，用于权威预览
 *    （已有义务一致/差异/校正、重复/冲突、替换、冲减期初、欠款前后）；
 *  - `importCreditSchedule`：确认导入（只解释已有欠款：不新增消费、不改现金；全部一致/仅保留 → 零写入；
 *    仅 NEW 建聚合行、CORRECT 原地改；冲突/阻断 → 不写库）；
 *  - `undoImportedSchedule`：撤销本次导入（按 planId 或 productId/undoToken；恢复被改行/期初应还，保留审计）。
 * 本文件不直接读写 DB，不做任何金额重算之外的账务。
 */
object ScanImportOps {

    fun toScheduleRows(rows: List<ScanRow>): List<ScheduleImportRow> {
        require(rows.isNotEmpty()) { "没有可导入的月份金额" }
        return rows
            .map { row ->
                val key = row.periodKey.trim()
                require(runCatching { YearMonth.parse(key) }.isSuccess) { "月份格式应为 YYYY-MM，例如 2027-01" }
                require(row.amountCents > 0L) { "月份金额必须大于 0" }
                ScheduleImportRow(key, row.amountCents)
            }
            .sortedBy { it.periodKey }
    }

    /**
     * 数据层权威预检（事务内试跑后回滚，不写库）。
     * `diffActions` 仅对 DIFF 月生效（KEEP/CORRECT）；必须与确认时传给 [apply] 的 map 一致。
     */
    suspend fun previewImport(
        repo: MonertiaRepository,
        productId: Long,
        totalCents: Long,
        rows: List<ScanRow>,
        title: String,
        dueDay: Int,
        diffActions: Map<String, ScanDiffAction> = emptyMap(),
        now: Long = System.currentTimeMillis()
    ): ScheduleImportPreview? {
        val schedule = runCatching { toScheduleRows(rows) }.getOrNull() ?: return null
        return runCatching {
            repo.previewCreditScheduleImport(
                productId = productId,
                totalCents = totalCents,
                rows = schedule,
                title = title.ifBlank { "账单月度排期" },
                dueDay = dueDay,
                diffActions = diffActions,
                now = now
            )
        }.getOrNull()
    }

    /**
     * 确认导入。调用前 UI 必须已通过 [ScanVerification] 的 canConfirm 校验（硬冲突不进入这里），
     * 并在确有写入（`!preview.noWrite`）时调用。
     *
     * - 匹配已有产品：只调用 importCreditSchedule（数据层单事务：全部一致/仅保留 → 零写入；仅 NEW 建聚合行；
     *   CORRECT 原地改；重复零新增；冲突/阻断零写入；旧聚合替换）；不新增欠款（newDebtCents=0）。
     * - 未匹配产品：校验通过后先 `addCreditProduct(debtCents = baseTotal)` 新建，再导入排期；新建欠款 = baseTotal。
     *   由于已校验 月份合计 ≤ baseTotal 且新账户无其他义务，导入不会叠加冲突；若数据层仍返回 conflict/blocked，UI 展示原因。
     *
     * 失败（参数错误/异常）由调用方捕获并提示；不吞异常、不做半截写入。
     */
    suspend fun apply(
        repo: MonertiaRepository,
        verification: ScanVerification,
        selectedProduct: ScanProductRef?,
        newProductName: String,
        newProductTypeKey: String,
        productHint: ScanProductHint?,
        dueDay: Int,
        title: String,
        diffActions: Map<String, ScanDiffAction> = emptyMap(),
        now: Long = System.currentTimeMillis(),
        expected: ScheduleImportPreview? = null
    ): ScanApplyOutcome {
        require(verification.canConfirm) { "当前验算未通过：请先解决月份/总额冲突，或改用手填修正" }
        require(dueDay in 1..31) { "到期日需为 1–31 日" }
        val rows = verification.rows
        require(rows.isNotEmpty()) { "没有可导入的月份金额；请补充截图或手填" }
        val total = verification.baseTotalCents
            ?: error("缺少应解释总额；请先补充「全部待还」或选择已有产品")
        require(total >= 0L) { "应解释总额不能为负" }
        val scheduleSum = rows.sumExactOf { it.amountCents }
        // 在新建账户之前复核，避免残缺草稿产生孤立欠款。
        require(scheduleSum == (verification.chosenTotalCents ?: total) && verification.incompleteReason == null) {
            "月份合计与待还金额不一致，请补齐排期后重试"
        }
        require(scheduleSum <= total) {
            "月份合计 ${scanYuan(scheduleSum)} 超过应解释总额 ${scanYuan(total)}，请先修正月份或手填"
        }
        val scheduleRows = toScheduleRows(rows)
        val planTitle = title.trim().ifBlank { "账单月度排期" }

        val (targetProductId, result) = if (selectedProduct == null) {
            require(expected == null) { "原信用账户已失效，请重新选择" }
            val typeKey = newProductTypeKey.trim().ifBlank { productHint?.productTypeKey ?: "CUSTOM" }
            val type = CreditProductType.entries.firstOrNull { it.name == typeKey } ?: CreditProductType.CUSTOM
            val name = newProductName.trim().ifBlank { scanDefaultName(typeKey) }
            require(name.isNotBlank()) { "请填写信用产品名称" }
            val existingNames = repo.dashboard.value.accounts.map { it.name }
            require(existingNames.none { it == name }) { "已有同名账户「$name」；请选择已有产品，或换一个名称" }
            repo.createScheduledProduct(name, type, total, dueDay, scheduleRows, planTitle, diffActions, now)
        } else {
            val id = selectedProduct.accountId
            id to repo.importCreditSchedule(id, total, scheduleRows, planTitle, dueDay, diffActions, now, expected)
        }
        val created = targetProductId.takeIf { selectedProduct == null }
        val wrote = !result.conflict && !result.duplicate && !result.noWrite
        return ScanApplyOutcome(
            planId = result.planId,
            createdProductId = created,
            productId = targetProductId,
            importedMonths = result.importedMonths,
            scheduleCents = result.scheduleCents,
            unsplitCents = result.unsplitCents,
            duplicate = result.duplicate,
            conflict = result.conflict,
            blocked = false,
            conflictReason = result.conflictReason,
            replacedPriorPlanId = result.replacedPlanId,
            absorbedOpeningCents = result.absorbedOpeningCents,
            newDebtCents = if (created != null && wrote) total else 0L,
            matchedMonths = result.matchedMonths,
            keptMonths = result.keptMonths,
            correctedMonths = result.correctedMonths,
            newMonths = result.newMonths,
            diffMonths = result.diffMonths,
            noWrite = result.noWrite,
            undoable = result.undoable,
            undoToken = result.undoToken,
            message = result.message
        )
    }

    /**
     * 撤销本次导入。映射：planId 非空（或 undoToken 为 `plan:<id>`）→ 按 planId 撤销（聚合行 + 同批校正）；
     * 否则按 productId（或 `product:<id>`）撤销该产品最近一次导入批次（仅校正场景）。
     * 调用方捕获异常并展示（例如已有还款/已并入账单/无批次等）。
     */
    suspend fun undo(
        repo: MonertiaRepository,
        planId: Long?,
        undoToken: String? = null,
        productId: Long? = null,
        now: Long = System.currentTimeMillis()
    ): ScheduleUndoResult {
        val token = undoToken?.trim().orEmpty()
        val tokenPlanId = if (token.startsWith("plan:")) token.removePrefix("plan:").toLongOrNull() else null
        val resolvedPlanId = planId ?: tokenPlanId
        if (resolvedPlanId != null) return repo.undoImportedSchedule(planId = resolvedPlanId, now = now)
        val tokenProductId = if (token.startsWith("product:")) token.removePrefix("product:").toLongOrNull() else null
        val resolvedProductId = productId ?: tokenProductId
        if (resolvedProductId != null) {
            return repo.undoImportedSchedule(productId = resolvedProductId, now = now)
        }
        error("没有可撤销的本次导入")
    }
}

/** 下拉菜单、预览和创建账户共享同一个类型键。手填名称始终优先。 */
internal fun scanDefaultName(key: String): String =
    ScanProductHint.fromProductTypeKey(key)?.displayName ?: "信用产品"
