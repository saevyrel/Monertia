package com.monertia.core.budget

import com.monertia.core.credit.CreditEngine
import com.monertia.core.ledger.LedgerEngine
import com.monertia.core.model.*
import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.time.LocalDate
import java.time.ZoneId

/**
 * M3/M6 计划/跑道与方案 C 预算。
 *
 * ## 旧契约（M3，字段继续保留以兼容 M5 组件、跑道与旧测试）
 * - 应急资金 E 是现金 C 中的虚拟预留；固定预留 R 是未结清固定支出的 planned-paid；
 *   近期应还 Q 是逾期 + 近期还款范围 H 内的信用义务（Q_eff）；用于日常 = C - E - R - Q。
 * - 今日额度 = floor((C - E - R - Q + 今日已花) / 剩余天数)；今天还能花 = 今日额度 - 今日已花。
 * - 今日已花只含现金日常（DAILY）净支出；固定/应急/还款/转账/信用消费都不计入旧今日额度。
 * - 资金跑道只看真实现金日常消耗与已预留义务（E/R/Q），不把全额信用消费当日均现金消耗；
 *   消费趋势另算，只用于展示。
 *
 * ## M6 口径（消费、资金、清偿分离；映射到 m6* 字段）
 * - 今日消费感知 m6TodaySpent = 现金日常（DAILY）净支出 + 普通信用消费净额（退款冲减）；
 *   固定支出（含固定支出的信用支付）/应急支出中被应急金覆盖部分/还款本金/转账/收入/历史导入/
 *   长期分期购买与分期手续费都不计入。应急/固定超付部分有 DAILY 归属，照常计入当日消费。
 * - 参考池与“剩余可用资金”：m6Reserved = E + 窗口内未付固定 + 窗口内已确认应还（qEff）
 *   + 未出账已覆盖净额 + 不重叠临时预留；m6Available = C − m6Reserved。
 *   · 信用账户：A（未匹配义务的已还本金）不当作可用现金；它先冲减窗口内应还（qEff = max(0, qRaw − A)），
 *     超出部分再冲减未出账（efU = max(0, U − max(0, A − qRaw))）；P（溢缴）不计为可用现金。
 *   · 手选全额预留（credit.state == ESTIMATED）：信用预留 = 全部已知欠款 D（不再另扣 U），
 *     保留“按已知欠款保守估算”的旧语义；其余模式只预留窗口内已确认应还，不把长期欠款一次预留。
 *   · 临时预留：可为某信用账户预留（该账户已计入的信用预留先与它重叠，重叠部分不重复计入），
 *     也可不关联账户独立预留；过期自动失效。
 * - 参考额度 m6ReferenceQuota = floor((m6Available + m6TodaySpent) / 含今天剩余天数)；
 *   今日剩余 m6TodayRemaining = 参考额度 − 今日消费（负值即缺口）。
 *   `m6Available + m6TodaySpent` 即“当日起始参考池”：消费/退款/还款（已扣过的同笔消费或预留）只在其中
 *   一边变化，因此参考额度不会被重算后再扣一次；只有收入、改目标日、新增/释放预留、未覆盖的还款等
 *   才改变参考池，并按剩余天数摊分。
 * - 普通信用消费当天立即计入今日消费：未出账 U 增加、当日消费增加，参考额度不变而今日剩余立即下降；
 *   出账（U→Q）与还款（现金↓、Q 或 A 等额抵消）都不再重复扣减。
 * - 资料不全不再 PENDING 阻断：未确认/不完整/旧资料在 ACTIVE 下按已知支出估算（m6Estimate=true、
 *   m6CoveragePartial=true、m6CoverageNote 说明未覆盖账户与窗口外应还）；未知不显示为 0。
 * - 变化原因：inputs.previousTrace（repository 持久化的上一次轨迹）与 recalcReason 共同推断
 *   “跨日/还款/退款/消费/目标日/临时预留”等原因，写入 lastRecalcReason。
 */
object CashflowBudgetEngine {

    data class Inputs(
        val accounts: List<Account>,
        val snapshots: List<BalanceSnapshot>,
        val transactions: List<LedgerTransaction>,
        val emergency: EmergencyState,
        val fixedCosts: List<FixedCost>,
        val cycle: BudgetCycle?,
        val existingPlan: DayPlan? = null,
        /** M2 兼容参数；M3 的活公式不再依赖强制重置点。 */
        val forcedResetAt: Long? = null,
        val credit: CreditInputs,
        val now: Long,
        val zone: ZoneId,
        /** 写路径传入的最近一次变化原因；仅用于展示解释，不参与计算。 */
        val recalcReason: String = "",
        /** M6：当前生效的临时预留（持久化）；引擎只做不重叠计算，不改写。 */
        val tempReserves: List<TempReserve> = emptyList(),
        /** M6：上一次刷新持久化的参考额度轨迹，仅用于推断变化原因，不参与计算。 */
        val previousTrace: BudgetTrace? = null,
        val forward: ForwardBudget.Context? = null
    )

    fun evaluate(inputs: Inputs): BudgetSnapshot {
        val epochDay = TimeX.epochDay(inputs.now, inputs.zone)
        val active = inputs.cycle?.takeIf { it.status == BudgetCycleStatus.ACTIVE &&
            epochDay in it.startEpochDay..it.endEpochDay && inputs.forward != null }
        val credit = CreditEngine.evaluate(if (active == null) inputs.credit else inputs.credit.copy(
            daysLeft = Math.toIntExact(active.endEpochDay - epochDay), coverageDays = 0, nextIncomeDateEpochDay = null
        ))
        val cash = LedgerEngine.cashCents(inputs.accounts, inputs.snapshots, inputs.transactions, inputs.now)
        val prepaid = credit.totals.prepaidCents
        val debt = credit.totals.debtCents
        val netWorth = SafeMoneyMath.netExact(cash, prepaid, debt, "可用净值")
        val consumptionToday = consumptionToday(inputs.transactions, inputs.now, inputs.zone)
        val cycle = inputs.cycle
        val emergencyNow = inputs.emergency.balanceAt(inputs.now)
        val reserveNow = LedgerEngine.reserveCents(inputs.fixedCosts, inputs.now)
        val creditViews = LedgerEngine.creditViews(inputs.accounts, inputs.snapshots, inputs.transactions, inputs.now)

        // ---------------- M6：与是否已设置预算无关的公共量 ----------------
        val fullReserve = credit.state == CreditState.ESTIMATED
        val coveragePartial = credit.state !in setOf(CreditState.CONFIRMED_NONE, CreditState.COMPLETE)
        val daily = dailySlice(inputs)
        val todaySpent = inputs.transactions.filter {
            it.status == TxStatus.POSTED && !it.historicalOnly && it.occurredAt in TimeX.at(epochDay,0,0,inputs.zone)..inputs.now
        }.sumExactOf { daily(it) }
        val creditRes = creditReserve(credit, fullReserve)
        val coverageDays = credit.hDays
        val windowEndEpochDay = epochDay + coverageDays.toLong()
        val coverageRangeLabel = if (active != null && !fullReserve) "本期至 ${monthDayText(windowEndEpochDay)}" else coverageRangeLabelFor(coverageDays, windowEndEpochDay, fullReserve)
        // 全额预留已含全部已知欠款、skip/结束未计算预留：对外“更晚到期未计入”一律为 0。
        val futureDueActive = if (fullReserve) 0L else creditRes.futureDueCents
        val coverageNote = coverageNoteFor(
            credit, fullReserve, if (active == null) futureDueActive else 0L, coverageDays, windowEndEpochDay, reserving = true
        )
        val inactiveCoverageNote = coverageNoteFor(
            credit, fullReserve, 0L, coverageDays, windowEndEpochDay, reserving = false
        )

        fun inactiveM6(skipBudget: Boolean): M6Calc = M6Calc(
            todaySpent = todaySpent,
            reserved = 0L,
            available = 0L,
            quota = 0L,
            remaining = 0L,
            emergency = 0L,
            fixed = 0L,
            credit = 0L,
            unbilled = 0L,
            temp = 0L,
            tempOverlap = 0L,
            tempReserves = emptyList(),
            fullReserve = fullReserve,
            futureDue = 0L,
            coveragePartial = coveragePartial,
            coverageNote = inactiveCoverageNote,
            estimate = false,
            skip = skipBudget,
            coverageDays = coverageDays,
            windowEndEpochDay = windowEndEpochDay,
            coverageRangeLabel = ""
        )

        fun baseSnapshot(
            status: BudgetStatus,
            message: String?,
            m6: M6Calc,
            planFields: PlanFields = PlanFields(),
            startQuota: Long = 0L
        ): BudgetSnapshot = BudgetSnapshot(
            status = status,
            cycleId = cycle?.id,
            epochDay = epochDay,
            daysLeft = planFields.daysLeft,
            cashCents = cash,
            creditNetCents = SafeMoneyMath.subExact(prepaid, debt),
            availableCents = netWorth,
            emergencyCents = emergencyNow,
            reserveCents = reserveNow,
            freeCents = SafeMoneyMath.sub2Exact(cash, emergencyNow, reserveNow, "自由资金"),
            planCents = planFields.planCents,
            spentCents = planFields.budgetUsed,
            remainingCents = planFields.remaining,
            plan = planFields.plan,
            planIsNew = planFields.planIsNew,
            recalcRequired = false,
            creditAccounts = creditViews,
            message = message,
            consumptionTodayCents = consumptionToday,
            budgetUsedTodayCents = planFields.budgetUsed,
            qRawCents = credit.totals.qRawCents,
            qEffCents = credit.totals.qEffCents,
            qBudgetCents = planFields.qBudget,
            aPlanCents = planFields.aPlan,
            deltaCents = credit.totals.deltaCents,
            creditCompleteness = credit.state,
            coverageDays = credit.coverageDays,
            nextIncomeDateEpochDay = credit.nextIncomeDateEpochDay,
            creditStateReason = if (status == BudgetStatus.ESTIMATED) "按现有欠款保守估算" else "",
            startPlanCents = planFields.startPlanCents,
            lastRecalcReason = planFields.lastRecalcReason,
            m6TodaySpentCents = m6.todaySpent,
            m6ReferenceQuotaCents = m6.quota,
            m6TodayRemainingCents = m6.remaining,
            m6AvailableCents = m6.available,
            m6ReservedCents = m6.reserved,
            m6CoveragePartial = m6.coveragePartial,
            m6CoverageNote = m6.coverageNote,
            m6EmergencyReservedCents = m6.emergency,
            m6FixedReservedCents = m6.fixed,
            m6CreditReservedCents = m6.credit,
            m6UnbilledReservedCents = m6.unbilled,
            m6TempReservedCents = m6.temp,
            m6TempOverlapCents = m6.tempOverlap,
            m6TempReserves = m6.tempReserves,
            m6FullReserve = m6.fullReserve,
            m6SkipBudget = m6.skip,
            m6Estimate = m6.estimate,
            m6StartQuotaCents = startQuota,
            m6FutureDueCents = m6.futureDue,
            m6CoverageDays = m6.coverageDays,
            m6WindowEndEpochDay = m6.windowEndEpochDay,
            m6CoverageRangeLabel = m6.coverageRangeLabel
        )

        // ---------------- 非预算区间：不阻断记账，仍给出 M6 今日消费 ----------------
        if (cycle == null) {
            return baseSnapshot(
                BudgetStatus.NOT_STARTED, "尚未设置资金周期", inactiveM6(skipBudget = true)
            )
        }
        if (cycle.status != BudgetCycleStatus.ACTIVE) {
            return baseSnapshot(
                BudgetStatus.CYCLE_ENDED, "本周期已结束，请开始新周期", inactiveM6(skipBudget = false)
            )
        }
        if (epochDay < cycle.startEpochDay) {
            return baseSnapshot(BudgetStatus.NOT_STARTED, "周期尚未开始", inactiveM6(skipBudget = false))
        }
        if (epochDay > cycle.endEpochDay) {
            return baseSnapshot(
                BudgetStatus.CYCLE_ENDED, "本周期已结束，请开始新周期", inactiveM6(skipBudget = false)
            )
        }

        // ---------------- 预算区间内的 M6 参考池 ----------------
        val daysLeft = (cycle.endEpochDay - epochDay + 1).toInt()
        val fixedWindow = fixedWindowReserve(
            inputs.fixedCosts, cycle.id, inputs.now, windowEndEpochDay, inputs.zone
        )
        val temp = tempReserveCalc(inputs.tempReserves, creditRes.perAccountCovered, epochDay)
        val creditReserved = if (fullReserve) creditRes.debtCents else creditRes.windowCents
        val unbilledReserved = if (fullReserve) 0L else creditRes.unbilledCents
        val mandatory = SafeMoneyMath.addExact(
            SafeMoneyMath.addExact(SafeMoneyMath.addExact(emergencyNow, fixedWindow), creditReserved),
            SafeMoneyMath.addExact(unbilledReserved, temp.counted)
        )
        val net = SafeMoneyMath.subExact(cash,mandatory)
        val forward = inputs.forward?.let { ctx ->
            val length = Math.toIntExact(cycle.endEpochDay - cycle.startEpochDay + 1)
            if (length !in 1..36600) throw ArithmeticException("周期长度异常")
            val s = ctx.settings
            val cap = s.cycleLimit?.takeIf { s.limitCycle == cycle.id }?.let { limit ->
                val used = inputs.transactions.filter { it.status == TxStatus.POSTED && !it.historicalOnly &&
                    it.occurredAt <= inputs.now && TimeX.epochDay(it.occurredAt,inputs.zone) >= cycle.startEpochDay
                }.sumExactOf {
                    when (it.type) {
                        TxType.EXPENSE_CASH -> it.amountCents
                        TxType.REPAYMENT -> if (it.reversalOfTxId == null) it.amountCents else -it.amountCents
                        TxType.REFUND_CASH -> -it.amountCents
                        else -> 0L
                    }
                }.coerceAtLeast(0)
                val due = Math.addExact(fixedWindow, Math.addExact(creditReserved,unbilledReserved))
                ((limit - used).coerceAtLeast(0) - due).coerceAtLeast(0)
            }
            val end = cycle.endEpochDay
            val horizon = maxOf(end+length,LocalDate.ofEpochDay(end).plusYears(1).toEpochDay())
            // The legacy fixed-cost editor permits dates after the end of this cycle.
            val futureFixed = inputs.fixedCosts.mapNotNull { cost ->
                val date = cost.dueAt?.let { TimeX.epochDay(it,inputs.zone) } ?: return@mapNotNull null
                if (date <= end || cost.cycleId != cycle.id ||
                    cost.status !in setOf(FixedCostStatus.PLANNED,FixedCostStatus.PARTIAL) ||
                    cost.paidAt?.let { it <= inputs.now } == true) return@mapNotNull null
                date to -Math.subtractExact(cost.plannedCents,cost.paidCents).coerceAtLeast(0)
            }
            val events = ForwardBudget.events(ctx,credit,creditRes.perAccountCovered,temp.reserves,end,horizon) + futureFixed
            val charge = ForwardBudget.charge(inputs,ctx,todaySpent,epochDay,daily)
            ForwardBudget.plan(s,end,length,daysLeft,net,cap,charge,events)
        }
        val reserved = SafeMoneyMath.addExact(mandatory,forward?.reserve ?: 0L)
        val available = forward?.available ?: net
        val quota = forward?.quota ?: Math.floorDiv(SafeMoneyMath.addExact(available, todaySpent), daysLeft.toLong())
        val remaining = forward?.remaining ?: SafeMoneyMath.subExact(quota, todaySpent)

        // M6：未确认/资料不全不再 PENDING 阻断；用户手选“按已知欠款估算”时才是 ESTIMATED（全额预留）。
        val budgetStatus = when (credit.state) {
            CreditState.CONFIRMED_NONE, CreditState.COMPLETE -> BudgetStatus.ACTIVE
            CreditState.ESTIMATED -> BudgetStatus.ESTIMATED
            else -> BudgetStatus.ACTIVE
        }
        val qBudget = when (budgetStatus) {
            BudgetStatus.ESTIMATED -> debt
            else -> credit.totals.qEffCents
        }

        // ---------------- 旧 M3 活公式（保留给现有 UI/测试；M6 展示改用 m6* 字段） ----------------
        val baselineInfo = baselineFor(epochDay, inputs)
        val baseline = baselineInfo.first
        val cashAtBaseline = LedgerEngine.cashCents(inputs.accounts, inputs.snapshots, inputs.transactions, baseline)
        val emergencyAtBaseline = inputs.emergency.balanceAt(baseline)
        val reserveAtBaseline = LedgerEngine.reserveCents(inputs.fixedCosts, baseline)
        val aPlanNow = SafeMoneyMath.sub3Exact(cash, emergencyNow, reserveNow, qBudget, "日常预算池")
        val spent = cashDailyUsed(inputs.transactions, baseline, inputs.now)
        val allowance = Math.floorDiv(SafeMoneyMath.addExact(aPlanNow, spent), daysLeft.toLong())
        val existing = inputs.existingPlan
        val allowanceChanged = existing != null && existing.planCents != allowance
        val baselineChanged = existing != null && existing.baselineAt != baseline

        // ---------------- M6 变化检测与原因推断 ----------------
        val curTrace = BudgetTrace(
            cycleId = cycle.id,
            epochDay = epochDay,
            daysLeft = daysLeft,
            quotaCents = quota,
            remainingCents = remaining,
            availableCents = available,
            todaySpentCents = todaySpent,
            reservedCents = reserved,
            emergencyReservedCents = emergencyNow,
            fixedReservedCents = fixedWindow,
            creditReservedCents = creditReserved,
            unbilledReservedCents = unbilledReserved,
            tempReservedCents = temp.counted,
            coveragePartial = coveragePartial,
            fullReserve = fullReserve
        )
        val prev = inputs.previousTrace
        val sameTraceDay = prev != null && prev.cycleId == cycle.id && prev.epochDay == epochDay
        val m6Changed = existing == null || prev == null || !sameTraceDay || prev != curTrace
        val numericChanged = existing == null || allowanceChanged || baselineChanged || m6Changed
        val startQuota = existing?.startPlanCents ?: quota
        val recalcCount = (existing?.recalcCount ?: 0) + if (numericChanged) 1 else 0
        val reason = when {
            inputs.recalcReason.isNotBlank() -> inputs.recalcReason
            !numericChanged -> existing?.lastRecalcReason.orEmpty()
            else -> inferReason(prev, curTrace, cycle.id, existing)
        }
        val plan = DayPlan(
            id = existing?.id ?: 0L,
            cycleId = cycle.id,
            epochDay = epochDay,
            baselineAt = baseline,
            daysLeft = daysLeft,
            availableAtBaseline = SafeMoneyMath.netExact(cashAtBaseline, prepaid, debt, "基线净值"),
            emergencyAtBaseline = emergencyAtBaseline,
            reserveAtBaseline = reserveAtBaseline,
            freeAtBaseline = SafeMoneyMath.sub2Exact(cashAtBaseline, emergencyAtBaseline, reserveAtBaseline, "基线自由资金"),
            planCents = allowance,
            wasReset = numericChanged && existing != null,
            budgetPolicy = "C",
            qRawAtBaselineCents = credit.totals.qRawCents,
            unallocatedAtBaselineCents = credit.totals.unallocatedCents,
            qAtBaselineCents = qBudget,
            aPlanAtBaselineCents = aPlanNow,
            coverageDaysAtBaseline = credit.coverageDays,
            nextIncomeDateAtBaseline = credit.nextIncomeDateEpochDay,
            createdAt = existing?.createdAt ?: inputs.now,
            startPlanCents = startQuota,
            recalcCount = recalcCount,
            lastRecalcAt = if (numericChanged) inputs.now else existing?.lastRecalcAt,
            lastRecalcReason = reason,
            baselineKind = baselineInfo.second
        )
        val m6 = M6Calc(
            todaySpent = todaySpent,
            reserved = reserved,
            available = available,
            quota = quota,
            remaining = remaining,
            emergency = emergencyNow,
            fixed = fixedWindow,
            credit = creditReserved,
            unbilled = unbilledReserved,
            temp = temp.counted,
            tempOverlap = temp.overlap,
            tempReserves = temp.reserves,
            fullReserve = fullReserve,
            futureDue = futureDueActive,
            coveragePartial = coveragePartial,
            coverageNote = coverageNote,
            estimate = fullReserve || coveragePartial,
            skip = false,
            coverageDays = coverageDays,
            windowEndEpochDay = windowEndEpochDay,
            coverageRangeLabel = coverageRangeLabel
        )
        // 三档已扣除未出账、临时预留的净追加额和跨期保护。只取一次净池，不能在还款日再次扣除。
        val runwayInfo = runway(inputs, if (forward == null) aPlanNow else available, epochDay)
        val message = when {
            budgetStatus == BudgetStatus.ESTIMATED -> "按现有欠款保守估算；实际应还以账单为准"
            coveragePartial -> coverageNote
            else -> null
        }
        return baseSnapshot(
            status = budgetStatus,
            message = message,
            m6 = m6,
            planFields = PlanFields(
                daysLeft = daysLeft,
                planCents = allowance,
                budgetUsed = spent,
                remaining = SafeMoneyMath.subExact(allowance, spent),
                plan = plan,
                planIsNew = existing == null,
                recalcRequired = false,
                qBudget = qBudget,
                aPlan = aPlanNow,
                startPlanCents = startQuota,
                lastRecalcReason = reason
            ),
            startQuota = startQuota
        ).copy(
            runwayDailyCents = runwayInfo.daily,
            creditCoveredByAccount = creditRes.perAccountCovered,
            runwayDays = runwayInfo.days,
            runwayBurnDailyCents = runwayInfo.burnDaily,
            runwayToEpochDay = runwayInfo.toEpochDay,
            trendDailySpendCents = runwayInfo.trendDaily,
            runwayNote = runwayInfo.note,
            m6StartQuotaCents = startQuota,
            forward = forward
        )
    }

    // ------------------------------------------------------------------ M6 helpers

    private data class M6Calc(
        val todaySpent: Long,
        val reserved: Long,
        val available: Long,
        val quota: Long,
        val remaining: Long,
        val emergency: Long,
        val fixed: Long,
        val credit: Long,
        val unbilled: Long,
        val temp: Long,
        val tempOverlap: Long,
        val tempReserves: List<TempReserve>,
        val fullReserve: Boolean,
        val futureDue: Long,
        val coveragePartial: Boolean,
        val coverageNote: String,
        val estimate: Boolean,
        val skip: Boolean,
        val coverageDays: Int,
        val windowEndEpochDay: Long,
        val coverageRangeLabel: String
    )

    private data class CreditReserve(
        /** 窗口内已确认应还扣减 A 后的有效预留（= Σ qEff_p）。 */
        val windowCents: Long,
        /** 未出账中尚未被 A 覆盖的有效预留（= Σ efU_p）。 */
        val unbilledCents: Long,
        val debtCents: Long,
        /** 窗口外已知应还（不纳入当前参考额度；全额预留态下已含在欠款中）。 */
        val futureDueCents: Long,
        /** 每个信用账户当前已计入的信用预留；用于临时预留“不重叠”计算。 */
        val perAccountCovered: Map<Long, Long>
    )

    private fun creditReserve(credit: CreditEngineResult, fullReserve: Boolean): CreditReserve {
        var window = 0L
        var unbilled = 0L
        var future = 0L
        val covered = mutableMapOf<Long, Long>()
        for (p in credit.products) {
            val a = p.unallocatedCents.coerceAtLeast(0L)
            val qRaw = p.qRawCents.coerceAtLeast(0L)
            val qEff = p.qEffCents.coerceAtLeast(0L) // max(0, qRaw - a)
            val u = p.unbilledCents.coerceAtLeast(0L)
            // A 先覆盖窗口内应还，剩余部分再覆盖未出账；未出账为 0（如期初欠款待核）时 efU 必为 0。
            val effU = SafeMoneyMath.subExact(u, SafeMoneyMath.subExact(a, qRaw).coerceAtLeast(0L)).coerceAtLeast(0L)
            window = SafeMoneyMath.addExact(window, qEff)
            unbilled = SafeMoneyMath.addExact(unbilled, effU)
            covered[p.accountId] = if (fullReserve) p.debtCents.coerceAtLeast(0L) else SafeMoneyMath.addExact(qEff, effU)
            future = SafeMoneyMath.addExact(
                future,
                p.bills
                    .filter { it.bill.status != CreditBillStatus.VOIDED && !it.inWindow && !it.overdue }
                    .sumExactOf { it.outstandingCents.coerceAtLeast(0L) }
            )
            future = SafeMoneyMath.addExact(
                future,
                p.periods
                    .filter {
                        it.period.status != InstallmentPeriodStatus.VOIDED && !it.inWindow && !it.overdue && !it.includedInBill
                    }
                    .sumExactOf { it.outstandingCents.coerceAtLeast(0L) }
            )
        }
        return CreditReserve(
            windowCents = window,
            unbilledCents = unbilled,
            debtCents = credit.totals.debtCents.coerceAtLeast(0L),
            futureDueCents = future,
            perAccountCovered = covered
        )
    }

    /** 窗口内未付固定支出：仅当前周期、未结清、未取消，且未设到期日或到期日在 H 窗口内。 */
    private fun fixedWindowReserve(
        fixedCosts: List<FixedCost>,
        cycleId: Long,
        now: Long,
        windowEndEpochDay: Long,
        zone: ZoneId
    ): Long = fixedCosts.filter { c ->
        c.cycleId == cycleId &&
            (c.status == FixedCostStatus.PLANNED || c.status == FixedCostStatus.PARTIAL) &&
            (c.paidAt == null || c.paidAt > now) &&
            (c.dueAt == null || TimeX.epochDay(c.dueAt, zone) <= windowEndEpochDay)
    }.sumExactOf { c -> SafeMoneyMath.subExact(c.plannedCents, c.paidCents).coerceAtLeast(0L) }

    data class TempCalc(val counted: Long, val overlap: Long, val reserves: List<TempReserve>)

    /**
     * 临时预留（按 effective=amount−settled 计）：
     * - 过期的不再生效；已全部核销（effective=0）的记录保留在持久化里供撤销恢复，但不计入预留、不进活动列表；
     * - 关联到信用账户的预留与该账户当前已计入的应还预留（窗口应还 + 未出账已覆盖净额，或全额欠款）重叠部分不重复计入；
     *   多个关联同一账户的预留按 effective 合并后再算重叠；不关联账户的通用预留全额计入（不受还款核销影响）。
     * - 长期缓冲（autoSettle=false）不随还款核销，其 effective 仍按同样重叠规则参与计算。
     */
    fun tempReserveCalc(
        tempReserves: List<TempReserve>,
        coveredByAccount: Map<Long, Long>,
        epochDay: Long
    ): TempCalc {
        val active = tempReserves.filter {
            it.effectiveCents > 0L && (it.expiresAtEpochDay == null || epochDay <= it.expiresAtEpochDay)
        }
        var counted = 0L
        var overlap = 0L
        for ((accountId, list) in active.filter { it.creditAccountId != null }.groupBy { it.creditAccountId!! }) {
            val total = list.sumExactOf { it.effectiveCents }
            val covered = (coveredByAccount[accountId] ?: 0L).coerceAtLeast(0L)
            val c = SafeMoneyMath.subExact(total, covered).coerceAtLeast(0L)
            counted = SafeMoneyMath.addExact(counted, c)
            overlap = SafeMoneyMath.addExact(overlap, SafeMoneyMath.subExact(total, c))
        }
        counted = SafeMoneyMath.addExact(counted, active.filter { it.creditAccountId == null }.sumExactOf { it.effectiveCents })
        return TempCalc(counted, overlap, active)
    }

    /**
     * M6 今日消费感知：现金日常（DAILY）净支出 + 普通信用消费净额（退款冲减）。
     * 不计：固定支出（含信用支付）/应急金覆盖部分/还款本金/转账/收入/历史导入/长期分期购买/分期手续费。
     * 应急/固定超付的 DAILY 归属照常计入；信用退款若原消费属于固定支出或分期购买，同样不计。
     */
    private fun dailySlice(inputs: Inputs): (LedgerTransaction) -> Long {
        val fixedPaidIds = buildSet {
            addAll(inputs.fixedCosts.mapNotNull { it.paidTxId })
            for (tx in inputs.transactions) {
                if (tx.type == TxType.EXPENSE_CREDIT && tx.allocations.any { it.fixedCostId != null }) add(tx.id)
            }
        }
        val activePlanIds = inputs.credit.plans.filter { it.status != InstallmentPlanStatus.VOIDED }.map { it.id }.toSet()
        val planLinkedIds: Set<Long> = buildSet {
            addAll(inputs.credit.plans.filter { it.status != InstallmentPlanStatus.VOIDED }.mapNotNull { it.purchaseTxId })
            addAll(inputs.credit.feeLinks.filter {
                it.status == CreditRecordStatus.ACTIVE && it.planId in activePlanIds
            }.map { it.txId })
        }
        return { tx ->
            when (tx.type) {
                TxType.EXPENSE_CASH, TxType.REFUND_CASH -> {
                    val part = tx.allocations.filter { it.funding == Funding.DAILY }.sumExactOf { it.amountCents }
                    if (tx.type == TxType.REFUND_CASH) Math.negateExact(part) else part
                }
                TxType.EXPENSE_CREDIT -> if (tx.id in fixedPaidIds || tx.id in planLinkedIds) 0L else tx.amountCents
                TxType.REFUND_CREDIT -> if (tx.refundOfTxId in fixedPaidIds || tx.refundOfTxId in planLinkedIds) 0L
                    else Math.negateExact(tx.amountCents)
                else -> 0L
            }
        }
    }

    private fun coverageNoteFor(
        credit: CreditEngineResult,
        fullReserve: Boolean,
        futureDueCents: Long,
        coverageDays: Int,
        windowEndEpochDay: Long,
        reserving: Boolean = true
    ): String {
        if (credit.state == CreditState.CONFIRMED_NONE || credit.state == CreditState.COMPLETE) return ""
        // 未确认且没有任何信用账户：一句话说清（未知不当 0、尚无账户），避免“尚未确认…；未覆盖：尚未确认…”重复。
        if (credit.state == CreditState.UNKNOWN && !credit.hasCreditAccounts) {
            return "尚未确认信用情况：仅按已知现金与消费估算，未知欠款未计为 0（还没有信用账户）"
        }
        val range = "未来 $coverageDays 天（至 ${monthDayText(windowEndEpochDay)}）"
        val uncovered = credit.products.filter { !it.dataComplete }.joinToString("、") { p ->
            val detail = when {
                p.deltaCents != 0L -> "待核差额 ${Money.format(p.deltaCents)}"
                p.profile == null -> "缺少账户资料"
                else -> "资料待补"
            }
            "${p.name}（$detail）"
        }
        val uncoveredText = when {
            uncovered.isNotEmpty() -> "待核账户：$uncovered"
            credit.state == CreditState.UNKNOWN -> "待补：还没有信用账户，未知欠款未计为 0"
            else -> "待补：信用资料尚未确认"
        }
        val futureText = if (!fullReserve && futureDueCents > 0L) {
            "另有 ${Money.format(futureDueCents)} 更晚到期，未计入本次参考额度"
        } else ""
        val head = if (!reserving) {
            "尚未设置参考额度，暂未为应还预留"
        } else when (credit.state) {
            CreditState.ESTIMATED ->
                "按已知欠款全额预留：已预留全部已知欠款 ${Money.format(credit.totals.debtCents)}，不限于${range}"
            CreditState.LEGACY ->
                "按已知支出估算（旧信用资料待完善）：已为${range}内到期的应还及已发生未出账的信用消费预留"
            CreditState.INCOMPLETE ->
                "按已知支出估算：已为${range}内到期的应还及已发生未出账的信用消费预留"
            else -> "按已知支出估算：已为${range}内到期的应还预留"
        }
        return listOf(head, uncoveredText, futureText).filter { it.isNotBlank() }.joinToString("；")
    }

    /** 可展示的应还预留范围标签；手选全额预留覆盖全部已知欠款，不再按窗口表述。 */
    private fun coverageRangeLabelFor(days: Int, windowEndEpochDay: Long, fullReserve: Boolean): String =
        if (fullReserve) "全部已知欠款 · 已一次预留"
        else "未来 $days 天 · 至 ${monthDayText(windowEndEpochDay)}"

    private fun monthDayText(epochDay: Long): String {
        val d = LocalDate.ofEpochDay(epochDay)
        return "${d.monthValue}月${d.dayOfMonth}日"
    }

    /**
     * 变化原因推断：优先使用写路径传入的 recalcReason；否则按上一次持久化轨迹与新轨迹的差异推断。
     * 覆盖：跨日、新周期、目标日/天数变化、今日消费增减（退款/撤销）、还款或信用预留变化、临时预留、
     * 固定支出、应急金、可用资金、覆盖范围。只用于展示，不参与计算。
     */
    private fun inferReason(prev: BudgetTrace?, cur: BudgetTrace, cycleId: Long, existing: DayPlan?): String {
        if (existing == null) {
            return when {
                prev != null && prev.cycleId == cycleId && prev.epochDay != cur.epochDay ->
                    "跨日：新的一天开始，今日已花与剩余天数已重置"
                prev != null && prev.cycleId != cycleId && prev.cycleId >= 0L ->
                    "新周期开始：按当前现金、预留与信用义务重算参考额度"
                else -> "开始今日预算：按剩余天数生成参考额度"
            }
        }
        if (prev == null || prev.cycleId != cycleId || prev.epochDay != cur.epochDay) {
            return "参考额度按最新资金与预留重算"
        }
        val notes = mutableListOf<String>()
        if (cur.daysLeft != prev.daysLeft) notes += "目标日/剩余天数变化"
        if (cur.todaySpentCents != prev.todaySpentCents) {
            notes += if (cur.todaySpentCents > prev.todaySpentCents) "今日消费增加" else "今日消费减少（退款/撤销）"
        }
        if (cur.creditReservedCents != prev.creditReservedCents || cur.unbilledReservedCents != prev.unbilledReservedCents) {
            val unbilledDown = prev.unbilledReservedCents - cur.unbilledReservedCents
            val creditUp = cur.creditReservedCents - prev.creditReservedCents
            notes += when {
                cur.fullReserve != prev.fullReserve ->
                    if (cur.fullReserve) "切换为手选全额预留（按全部已知欠款预留）"
                    else "取消手选全额预留，改按已知支出估算"
                unbilledDown > 0L && creditUp == unbilledDown ->
                    "账单出账：未出账转为应还预留（同一笔只计一次）"
                unbilledDown > 0L && creditUp == 0L && cur.availableCents == prev.availableCents ->
                    "还款：实际扣现与对应未出账预留抵消"
                cur.creditReservedCents < prev.creditReservedCents -> "还款或信用预留变化"
                cur.creditReservedCents > prev.creditReservedCents ->
                    if (cur.availableCents == prev.availableCents) "撤销还款或账单出账变化"
                    else "信用预留增加（新出账/新消费）"
                else -> "信用预留变化"
            }
        }
        if (cur.tempReservedCents != prev.tempReservedCents) notes += "临时预留变化"
        if (cur.fixedReservedCents != prev.fixedReservedCents) notes += "固定支出预留变化"
        if (cur.emergencyReservedCents != prev.emergencyReservedCents) notes += "应急金变化"
        if (notes.isEmpty() && cur.availableCents != prev.availableCents) notes += "可用资金变化（收入/调整/还款）"
        if (notes.isEmpty() && cur.reservedCents != prev.reservedCents) notes += "预留变化"
        if (notes.isEmpty() && cur.quotaCents != prev.quotaCents) notes += "参考额度重算"
        if (notes.isEmpty() && cur.coveragePartial != prev.coveragePartial) notes += "应还预留范围变化"
        if (notes.isEmpty()) return existing.lastRecalcReason.ifBlank { "参考额度重算" }
        val detail = "参考额度 ${Money.format(prev.quotaCents)} → ${Money.format(cur.quotaCents)}，" +
            "今日剩余 ${Money.format(prev.remainingCents)} → ${Money.format(cur.remainingCents)}"
        return notes.joinToString("；") + "（$detail）"
    }

    private data class PlanFields(
        val daysLeft: Int = 0,
        val planCents: Long = 0,
        val budgetUsed: Long = 0,
        val remaining: Long = 0,
        val plan: DayPlan? = null,
        val planIsNew: Boolean = false,
        val recalcRequired: Boolean = false,
        val qBudget: Long = 0,
        val aPlan: Long = 0,
        val startPlanCents: Long = 0,
        val lastRecalcReason: String = ""
    )

    /** Input must reflect linked payments, just like Inputs.transactions. Includes net refunds and zero days. */
    fun cashSeries(transactions: List<LedgerTransaction>, days: Int, now: Long, zone: ZoneId): List<Long> {
        require(days in 1..14)
        val today = TimeX.epochDay(now, zone)
        val first = today - days + 1
        val result = LongArray(days)
        for (tx in transactions) {
            if (tx.status != TxStatus.POSTED || tx.historicalOnly || tx.occurredAt > now) continue
            if (tx.type != TxType.EXPENSE_CASH && tx.type != TxType.REFUND_CASH) continue
            val date = TimeX.epochDay(tx.occurredAt, zone)
            if (date !in first..today) continue
            val daily = tx.allocations.filter { it.funding == Funding.DAILY }.sumExactOf { it.amountCents }
            val index = (date - first).toInt()
            result[index] = if (tx.type == TxType.REFUND_CASH) SafeMoneyMath.subExact(result[index], daily)
                else SafeMoneyMath.addExact(result[index], daily)
        }
        return result.toList()
    }

    private data class RunwayInfo(
        val daily: List<Long>,
        val days: Int? = null,
        val burnDaily: Long = 0,
        val toEpochDay: Long? = null,
        val trendDaily: Long = 0,
        val note: String = ""
    )

    /**
     * 资金跑道：
     * - 三档使用当前模式的净可用资金，历史周期保留 C-E-R-Q。已预留义务不再扣一次；
     * - 日均消耗只看近 7 天内、且从本周期开始之后实际记录到的现金 DAILY 净支出
     *   （固定/应急/还款/转账/信用均不计）；安装前/未记录期间不能自动当作"零消费日"；
     * - 至少要有 3 天观察、其中 3 天出现现金日常消费，才给出天数预测；否则返回 null，
     *   由 UI 显示“先按本周期目标日安排 / 数据积累中”，避免一笔消费就外推出数百天；
     * - 信用消费不进入现金跑道，只在消费趋势里单独展示，避免分期消费被重复考虑；
     * - 不足 7 天数据、零现金消耗、负净支出、U<=0 均有明确边界。
     */
    private fun runway(inputs: Inputs, pool: Long, epochDay: Long): RunwayInfo {
        val cycleStartDay = inputs.cycle?.startEpochDay ?: (epochDay - 6)
        val observedStartDay = maxOf(epochDay - 6, cycleStartDay)
        val observedDays = (epochDay - observedStartDay + 1).toInt().coerceIn(1, 7)
        val windowStart = TimeX.at(observedStartDay, 0, 0, inputs.zone)
        val window = inputs.transactions.filter {
            it.status == TxStatus.POSTED && !it.historicalOnly && it.occurredAt >= windowStart && it.occurredAt <= inputs.now
        }
        val daily = cashSeries(window, observedDays, inputs.now, inputs.zone)
        val cashDailyNet = daily.sumExactOf { it }
        val spendDays = daily.count { it > 0L }
        val consumptionNet = window.sumExactOf { tx ->
            when (tx.type) {
                TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT -> tx.amountCents
                TxType.REFUND_CASH, TxType.REFUND_CREDIT -> -tx.amountCents
                else -> 0L
            }
        }
        // 趋势与跑道独立：含信用消费净额 / 实际观察天数，不含安装前未记录期间。
        val trendDaily = Math.floorDiv(consumptionNet, observedDays.toLong())
        if (pool <= 0L) {
            return RunwayInfo(
                daily = daily,
                days = 0, burnDaily = 0, toEpochDay = epochDay, trendDaily = trendDaily,
                note = "用于日常的资金不足（已预留应急/固定/近期应还），暂不能估算跑道"
            )
        }
        if (cashDailyNet <= 0L) {
            return RunwayInfo(
                daily = daily,
                days = null, burnDaily = 0, toEpochDay = null, trendDaily = trendDaily,
                note = if (cashDailyNet < 0L) "近 $observedDays 天现金净支出为负（退款多于消费），暂不估算跑道"
                else "近 $observedDays 天没有现金日常消费，暂不估算跑道"
            )
        }
        if (observedDays < 3 || spendDays < 3) {
            val readyHint = if (spendDays < 3) "已有 $spendDays 天现金日常消费，至少 3 天后才估算跑道"
            else "开始记录仅 $observedDays 天，至少 3 天后才估算跑道"
            return RunwayInfo(
                daily = daily,
                days = null, burnDaily = 0, toEpochDay = null, trendDaily = trendDaily,
                note = "近 $observedDays 天中 $spendDays 天有现金日常消费；$readyHint。先按本周期目标日安排"
            )
        }
        val burnDaily = Math.floorDiv(cashDailyNet, observedDays.toLong()).coerceAtLeast(1L)
        val days = (pool / burnDaily).coerceIn(0L, 36500L).toInt()
        val toDay = if (days <= 0) epochDay else epochDay + days - 1
        val note = if (days == 0) "按最近 $observedDays 天现金日常消耗（$spendDays 天有消费），用于日常的资金不足 1 天"
        else "按最近 $observedDays 天现金日常消耗（$spendDays 天有消费；不含信用/固定/应急/还款），可用约 $days 天"
        return RunwayInfo(daily = daily, days = days, burnDaily = burnDaily, toEpochDay = toDay, trendDaily = trendDaily, note = note)
    }

    /** 今日真实消费（旧口径：现金/信用支出全额，退款冲减；含固定/应急；不含转账/还款/校准/历史导入）。 */
    fun consumptionToday(transactions: List<LedgerTransaction>, now: Long, zone: ZoneId): Long {
        val dayStart = TimeX.at(TimeX.epochDay(now, zone), 0, 0, zone)
        return transactions
            .filter { it.status == TxStatus.POSTED && !it.historicalOnly && it.occurredAt in dayStart..now }
            .sumExactOf { tx ->
                when (tx.type) {
                    TxType.EXPENSE_CASH, TxType.EXPENSE_CREDIT -> tx.amountCents
                    TxType.REFUND_CASH, TxType.REFUND_CREDIT -> -tx.amountCents
                    else -> 0L
                }
            }
    }

    /** 今日额度已用（旧口径）：基线后的现金 DAILY 消费净额；信用/固定/应急/还款/转账不计。 */
    fun cashDailyUsed(transactions: List<LedgerTransaction>, baselineAt: Long, now: Long): Long =
        transactions
            .filter { it.status == TxStatus.POSTED && !it.historicalOnly && it.occurredAt > baselineAt && it.occurredAt <= now }
            .sumExactOf { tx ->
                val daily = tx.allocations.filter { it.funding == Funding.DAILY }.sumExactOf { it.amountCents }
                when (tx.type) {
                    TxType.EXPENSE_CASH -> daily
                    TxType.REFUND_CASH -> -daily
                    else -> 0L
                }
            }

    /**
     * 今天基线 = max(当日 00:00, 当日周期开始时刻)。
     *
     * M3 修正（区分余额锚点、今日实际消费与预算占用）：
     * 导入/对账/校准写入的余额快照只是余额锚点，不能把今日基线推到快照时刻；否则快照之前
     * 今天已经发生的消费会在“今日已花”里消失，造成今日消费与额度口径错位。
     * 初始化和日中开启新周期用 cycle.createdAt 作为基线，已能排除周期开始前的历史消费；
     * 因此今日已花 = 基线之后现金 DAILY 净支出，导入的当天现金行也会被正确计入一次。
     */
    private fun baselineFor(epochDay: Long, inputs: Inputs): Pair<Long, String> {
        val dayStart = TimeX.at(epochDay, 0, 0, inputs.zone)
        var baseline = dayStart
        var kind = "DAY_START"
        val cycle = inputs.cycle
        if (cycle != null && cycle.startEpochDay == epochDay && cycle.createdAt > baseline) {
            baseline = cycle.createdAt
            kind = "CYCLE_START"
        }
        return baseline to kind
    }

    /** M2 兼容入口：保留供旧调用/测试使用。 */
    fun baselineAt(epochDay: Long, inputs: Inputs, forcedResetAt: Long? = null): Long =
        baselineFor(epochDay, inputs).first
}
