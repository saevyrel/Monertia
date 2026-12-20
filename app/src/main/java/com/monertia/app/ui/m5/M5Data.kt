package com.monertia.app.ui.m5

import com.monertia.app.data.DashboardState
import com.monertia.app.data.TxListItem
import com.monertia.app.data.PendingView
import com.monertia.app.ui.m5.M5Format.monthDayText
import com.monertia.core.model.TxSource
import com.monertia.core.model.TxType
import com.monertia.core.model.BudgetSnapshot
import com.monertia.core.model.BudgetCycle

/** Display-only projections of repository state. Never recomputes financial values. */
data class M5Due(
    val productId: Long,
    val productName: String,
    val dueEpochDay: Long,
    val amountCents: Long,
    val kind: String,
    val overdue: Boolean,
    val title: String,
    /** Stable target for a precise product drill-down. Exactly one is set for credit dues. */
    val billId: Long? = null,
    val periodId: Long? = null
)

fun m5Dues(state: DashboardState): List<M5Due> {
    val credit = state.credit ?: return emptyList()
    val names = credit.products.associate { it.accountId to it.name }
    val out = mutableListOf<M5Due>()
    for (b in credit.bills) {
        if (b.outstandingCents <= 0L) continue
        if (!(b.inWindow || b.overdue)) continue
        out += M5Due(
            productId = b.bill.creditAccountId,
            productName = names[b.bill.creditAccountId] ?: "信用",
            dueEpochDay = b.bill.dueDate,
            amountCents = b.outstandingCents,
            kind = "已出账",
            overdue = b.overdue,
            title = "账单",
            billId = b.bill.id
        )
    }
    for (p in credit.periods) {
        if (p.includedInBill || p.outstandingCents <= 0L) continue
        if (!(p.inWindow || p.overdue)) continue
        out += M5Due(
            productId = p.period.creditAccountId,
            productName = names[p.period.creditAccountId] ?: "信用",
            dueEpochDay = p.period.dueDate,
            amountCents = p.outstandingCents,
            kind = "分期",
            overdue = p.overdue,
            title = p.planTitle,
            periodId = p.period.id
        )
    }
    return out.sortedWith(compareBy({ it.dueEpochDay }, { it.productName }))
}

fun m5SourceLabel(source: String?): String = when (source) {
    TxSource.AUTO.name -> "自动记账"
    TxSource.IMPORT.name -> "导入"
    TxSource.PENDING_CONFIRM.name -> "待确认入账"
    else -> "手动记账"
}

fun m5SourceLabel(item: TxListItem): String = m5SourceLabel(item.source)

fun m5TypeSub(item: TxListItem, todayEpochDay: Long): String =
    "${m5SourceLabel(item)} · ${M5Format.relativeTime(item.occurredAt, todayEpochDay)}"

fun m5AccountNames(state: DashboardState): Map<Long, String> = state.accountViews.associate { it.id to it.name }

fun m5PendingKindLabel(p: PendingView): String = when {
    p.title.contains("退款") -> "退款待确认"
    p.kind.name == "REFUND" -> "退款待确认"
    else -> "支付待确认"
}

fun m5Date(epochDay: Long): String = monthDayText(epochDay)

/** Real observation window, derived from the engine's runway note and cycle bounds (never hard-coded "近7天"). */
fun m5ObservedDays(budget: BudgetSnapshot?, cycle: BudgetCycle?, todayEpochDay: Long): Int {
    val note = budget?.runwayNote.orEmpty()
    Regex("最近\\s*(\\d+)\\s*天").find(note)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it.coerceIn(1, 7) }
    val start = cycle?.startEpochDay ?: (todayEpochDay - 6)
    return (todayEpochDay - maxOf(todayEpochDay - 6, start) + 1).toInt().coerceIn(1, 7)
}

fun m5RunwayShortNote(budget: BudgetSnapshot?, cycle: BudgetCycle?, todayEpochDay: Long): String =
    if (budget?.runwayDays == null) "观察数据不足" else "按近 ${m5ObservedDays(budget, cycle, todayEpochDay)} 天现金消费估算"
