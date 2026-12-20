package com.monertia.core.model

import com.monertia.core.model.SafeMoneyMath.sumExactOf
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 金额工具：账务只用 Long（分），Double 仅允许出现在导入/展示的边界。 */
object Money {
    private val HUNDRED = BigInteger.valueOf(100L)

    fun format(cents: Long): String {
        val sign = if (cents < 0) "-" else ""
        val abs = BigInteger.valueOf(cents).abs()
        val (yuan, fen) = abs.divideAndRemainder(HUNDRED)
        return "$sign¥$yuan.${fen.toString().padStart(2, '0')}"
    }

    fun formatPlain(cents: Long): String = format(cents).removePrefix("¥")

    fun parseYuan(value: String): Long? {
        val cleaned = value.trim().replace(",", "").replace("，", "")
        if (!Regex("\\d+(\\.\\d{0,2})?").matches(cleaned)) return null
        return runCatching {
            val cents = BigDecimal(cleaned).multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP).longValueExact()
            if (cents > SafeMoneyMath.MAX_SAFE_AMOUNT_CENTS) null else cents
        }.getOrNull()
    }
}

object TimeX {
    /** Returns whether two epoch values are within [limit] without subtracting first.
     * This remains correct for Long.MIN_VALUE/Long.MAX_VALUE, where a - b can wrap.
     */
    fun withinMillis(a: Long, b: Long, limit: Long): Boolean {
        require(limit >= 0L)
        val low = if (b < Long.MIN_VALUE + limit) Long.MIN_VALUE else b - limit
        val high = if (b > Long.MAX_VALUE - limit) Long.MAX_VALUE else b + limit
        return a in low..high
    }

    fun minusClamped(value: Long, amount: Long): Long {
        require(amount >= 0L)
        return if (value < Long.MIN_VALUE + amount) Long.MIN_VALUE else value - amount
    }

    fun plusClamped(value: Long, amount: Long): Long {
        require(amount >= 0L)
        return if (value > Long.MAX_VALUE - amount) Long.MAX_VALUE else value + amount
    }

    fun distanceSaturated(a: Long, b: Long): Long {
        val distance = BigInteger.valueOf(a).subtract(BigInteger.valueOf(b)).abs()
        return if (distance > BigInteger.valueOf(Long.MAX_VALUE)) Long.MAX_VALUE else distance.toLong()
    }

    fun startOfDay(epochMillis: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
            .atStartOfDay(zone).toInstant().toEpochMilli()

    fun epochDay(epochMillis: Long, zone: ZoneId): Long =
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate().toEpochDay()

    fun endOfDayExclusive(epochMillis: Long, zone: ZoneId): Long {
        val date = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
        return date.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
    }

    fun at(epochDay: Long, hour: Int, minute: Int, zone: ZoneId): Long =
        LocalDate.ofEpochDay(epochDay).atTime(hour, minute).atZone(zone).toInstant().toEpochMilli()

    fun localDate(epochMillis: Long, zone: ZoneId): LocalDate =
        Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
}

enum class AccountKind { CASH, CREDIT }

data class Account(
    val id: Long,
    val name: String,
    val kind: AccountKind,
    /** 展示/管理用的账户类型：CASH/BANK/WECHAT/ALIPAY/OTHER/CREDIT；账务语义仍由 kind 决定。 */
    val accountType: String = "CASH",
    val includeInAvailable: Boolean = true,
    val currency: String = "CNY",
    val archived: Boolean = false
)

enum class SnapshotReason { INITIAL, CALIBRATION, IMPORT_ANCHOR }

/**
 * 账户余额快照。
 * CASH：账户资产余额（通常 >=0）。
 * CREDIT：净头寸（负数=待还欠款，正数=溢缴/可用余额）。UI 必须分别展示 outstanding/prepaid。
 */
data class BalanceSnapshot(
    val id: Long = 0,
    val accountId: Long,
    val asOf: Long,
    val balanceCents: Long,
    val reason: SnapshotReason,
    val note: String = "",
    val createdAt: Long = System.currentTimeMillis()
)

enum class TxType {
    EXPENSE_CASH,
    EXPENSE_CREDIT,
    INCOME,
    REFUND_CASH,
    REFUND_CREDIT,
    REPAYMENT,
    TRANSFER
}

enum class Funding { DAILY, FIXED_RESERVE, EMERGENCY, CREDIT_DEFERRED, NONE }

enum class PostingRole { CASH_LEG, CREDIT_LEG, TRANSFER_OUT, TRANSFER_IN }

enum class TxStatus { POSTED, REVERSED }

enum class TxSource { AUTO, MANUAL, IMPORT, PENDING_CONFIRM }

data class Posting(
    val id: Long = 0,
    val txId: Long = 0,
    val accountId: Long,
    /** 对账户净头寸的有符号增量（分）。 */
    val amountCents: Long,
    val role: PostingRole
)

data class Allocation(
    val id: Long = 0,
    val txId: Long = 0,
    val funding: Funding,
    /** 正数；一笔交易的所有 allocation 之和必须等于交易金额。 */
    val amountCents: Long,
    val fixedCostId: Long? = null,
    val emergencyEventId: Long? = null,
    val note: String = ""
)

data class LedgerTransaction(
    val id: Long = 0,
    val type: TxType,
    val amountCents: Long,
    val currency: String = "CNY",
    /** 真实交易发生时间（通知内时间/账单时间），不是入库时间。 */
    val occurredAt: Long,
    val createdAt: Long = System.currentTimeMillis(),
    val merchant: String? = null,
    val channel: String? = null,
    val category: String? = null,
    val note: String = "",
    val status: TxStatus = TxStatus.POSTED,
    val reversedAt: Long? = null,
    val reversalOfTxId: Long? = null,
    val refundOfTxId: Long? = null,
    val replacesTxId: Long? = null,
    val source: TxSource = TxSource.MANUAL,
    /** M2：实际扣款/入账账户（现金或信用）；历史未知为 null。 */
    val fundingAccountId: Long? = null,
    val fundingStatus: FundingStatus = FundingStatus.UNKNOWN,
    /** M2：本笔信用消费消耗的溢缴（仅展示/净额计算，不生成非现金分录）。 */
    val prepaidAppliedCents: Long = 0,
    /** M3：账单导入的历史记录只入账本，不计入当前余额/预算/信用义务。 */
    val historicalOnly: Boolean = false,
    /** M3：最近一次修改时间与修订次数。 */
    val editedAt: Long? = null,
    val revisionCount: Int = 0,
    val postings: List<Posting> = emptyList(),
    val allocations: List<Allocation> = emptyList()
)

data class FixedCost(
    val id: Long = 0,
    val cycleId: Long,
    val name: String,
    val plannedCents: Long,
    val dueAt: Long? = null,
    val paidAt: Long? = null,
    val paidTxId: Long? = null,
    val actualPaidCents: Long? = null,
    /** M3：累计已支付、生命周期状态与结转关系；M2 历史行迁移后 paid=actualPaid。 */
    val paidCents: Long = actualPaidCents ?: 0L,
    val status: FixedCostStatus = if (paidAt != null) FixedCostStatus.PAID else FixedCostStatus.PLANNED,
    val carriedFromId: Long? = null,
    val carriedToId: Long? = null,
    val cancelledAt: Long? = null,
    val note: String = "",
    val updatedAt: Long = 0L
)

/**
 * CYCLE_CLOSED：周期被提前结束、尚未开始新周期时的未付固定支出。
 * 此时不占用预留；之后开始新周期时默认承接（carryFixed=true）或由用户显式取消。
 */
enum class FixedCostStatus { PLANNED, PARTIAL, PAID, CANCELLED, CARRIED, CYCLE_CLOSED }

enum class BudgetCycleStatus { ACTIVE, CLOSED }

data class BudgetCycle(
    val id: Long = 0,
    val startEpochDay: Long,
    val endEpochDay: Long,
    val status: BudgetCycleStatus = BudgetCycleStatus.ACTIVE,
    val createdAt: Long = System.currentTimeMillis(),
    /** M3：关闭时间/原因/来源周期与结算摘要（JSON，用于历史周期只读展示）。 */
    val closedAt: Long? = null,
    val closeReason: String = "",
    val rolloverFromCycleId: Long? = null,
    val summaryJson: String = ""
)

data class DayPlan(
    val id: Long = 0,
    val cycleId: Long,
    val epochDay: Long,
    val baselineAt: Long,
    val daysLeft: Int,
    val availableAtBaseline: Long,
    val emergencyAtBaseline: Long,
    val reserveAtBaseline: Long,
    val freeAtBaseline: Long,
    val planCents: Long,
    val wasReset: Boolean = false,
    val budgetPolicy: String = "M1_LEGACY",
    val qRawAtBaselineCents: Long = 0,
    val unallocatedAtBaselineCents: Long = 0,
    val qAtBaselineCents: Long = 0,
    val aPlanAtBaselineCents: Long = 0,
    val coverageDaysAtBaseline: Int = 30,
    val nextIncomeDateAtBaseline: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /** M3：日初额度、重算次数与最近原因。 */
    val startPlanCents: Long = planCents,
    val recalcCount: Int = 0,
    val lastRecalcAt: Long? = null,
    val lastRecalcReason: String = "",
    val baselineKind: String = "DAY_START"
)

enum class EmergencyEventType { TOPUP, DRAW, EXPENSE, REFUND, ADJUST }

data class EmergencyEvent(
    val id: Long = 0,
    val at: Long,
    val type: EmergencyEventType,
    /** 有符号：TOPUP/REFUND/正 ADJUST 为 +，DRAW/EXPENSE/负 ADJUST 为 -。 */
    val amountCents: Long,
    val txId: Long? = null,
    val note: String = ""
)

data class EmergencyState(
    val targetCents: Long,
    val initialBalanceCents: Long,
    val initialAt: Long,
    val events: List<EmergencyEvent> = emptyList()
) {
    fun balanceBigAt(at: Long): BigInteger {
        if (at < initialAt) return BigInteger.ZERO
        var balance = BigInteger.valueOf(initialBalanceCents)
        for (event in events) {
            if (event.at > at) continue
            balance = balance.add(BigInteger.valueOf(event.amountCents))
        }
        return balance
    }

    fun balanceAt(at: Long): Long = SafeMoneyMath.toLongExact(balanceBigAt(at), "应急金余额")
}

enum class BudgetStatus {
    NOT_STARTED,
    ACTIVE,
    /** 信用资料未确认/未填写：不生成正常预算，避免把未知负债当成 0。 */
    PENDING_CREDIT_INFO,
    /** 用户主动选择按已知欠款保守估算（旧数据/不完整资料）。 */
    ESTIMATED,
    CYCLE_ENDED
}

data class CreditAccountView(
    val accountId: Long,
    val name: String,
    val netCents: Long,
    val outstandingCents: Long,
    val prepaidCents: Long
)

data class BudgetSnapshot(
    val status: BudgetStatus,
    val cycleId: Long?,
    val epochDay: Long,
    val daysLeft: Int,
    val cashCents: Long,
    val creditNetCents: Long,
    val availableCents: Long,
    val emergencyCents: Long,
    val reserveCents: Long,
    val freeCents: Long,
    val planCents: Long,
    val spentCents: Long,
    val remainingCents: Long,
    val plan: DayPlan?,
    val planIsNew: Boolean,
    val recalcRequired: Boolean,
    val creditAccounts: List<CreditAccountView>,
    val message: String? = null,
    /** M2 方案 C 双指标与信用预算字段；旧 M1 路径保留默认 0。 */
    val consumptionTodayCents: Long = spentCents,
    val budgetUsedTodayCents: Long = spentCents,
    val qRawCents: Long = 0,
    val qEffCents: Long = 0,
    val qBudgetCents: Long = 0,
    val aPlanCents: Long = 0,
    val deltaCents: Long = 0,
    val creditCompleteness: CreditState = CreditState.UNKNOWN,
    val coverageDays: Int = 30,
    val nextIncomeDateEpochDay: Long? = null,
    val creditStateReason: String = "",
    /** M3：日初额度、最近一次额度变化原因。 */
    val startPlanCents: Long = planCents,
    val lastRecalcReason: String = "",
    /** M3：资金跑道（只看真实现金日常消耗与已预留义务）与独立消费趋势。 */
    val runwayDays: Int? = null,
    val runwayBurnDailyCents: Long = 0,
    val runwayToEpochDay: Long? = null,
    val trendDailySpendCents: Long = 0,
    val runwayNote: String = "",
    /**
     * M6 消费/资金/清偿分离口径（与 M3 旧字段并存，旧字段保持兼容）：
     * - m6TodaySpentCents：今日消费感知（现金日常 + 普通信用消费净额；还款本金不计）；
     * - m6ReferenceQuotaCents：参考日额度 = floor((m6AvailableCents + m6TodaySpentCents) / daysLeft)；
     * - m6TodayRemainingCents：参考日额度 − 今日消费感知（可为负显示缺口）；
     * - m6AvailableCents：当前可用资金扣除应急/固定/近期应还后，再按未出账与待分配净额调整；
     * - m6ReservedCents：应急 + 固定预留 + 近期应还预留（不把未到期长期欠款全部预留）；
     * - m6CoveragePartial：信用资料/覆盖范围不完整（仅标范围，不全局阻断）。
     */
    val m6TodaySpentCents: Long = consumptionTodayCents,
    val m6ReferenceQuotaCents: Long = planCents,
    val m6TodayRemainingCents: Long = remainingCents,
    val m6AvailableCents: Long = freeCents,
    val m6ReservedCents: Long = emergencyCents + reserveCents + qBudgetCents,
    val m6CoveragePartial: Boolean = false,
    val m6CoverageNote: String = "",
    /** 实际应还预留窗口天数（= hDays = max(剩余天数, 应还预留范围设置, 距下次收入日天数)）。 */
    val m6CoverageDays: Int = 30,
    /** 预留窗口截止日 epochDay（= 今天 + m6CoverageDays）；旧快照默认为 0。 */
    val m6WindowEndEpochDay: Long = 0L,
    /** 可展示的窗口标签：如“未来 30 天 · 至 1月15日”；手选全额预留为“全部已知欠款 · 已一次预留”；skip/结束为空。 */
    val m6CoverageRangeLabel: String = "",
    /** M6 明细：已预留金额拆分为应急 / 窗口内固定 / 窗口内已确认应还 / 未出账已覆盖净额 / 不重叠临时预留。 */
    val m6EmergencyReservedCents: Long = emergencyCents,
    val m6FixedReservedCents: Long = reserveCents,
    val m6CreditReservedCents: Long = qBudgetCents,
    val m6UnbilledReservedCents: Long = 0L,
    val m6TempReservedCents: Long = 0L,
    /** 临时预留中与已计入信用预留（窗口应还/未出账/全额欠款）重叠、因此不重复计入的部分。 */
    val m6TempOverlapCents: Long = 0L,
    /** 当前生效的临时预留（未过期）；释放/替换后由引擎重新给出。 */
    val m6TempReserves: List<TempReserve> = emptyList(),
    /** 手选全额预留：按全部已知欠款一次预留（credit.state == ESTIMATED）。 */
    val m6FullReserve: Boolean = false,
    /** 尚未设置资金周期（跳过预算、先记账）：今日消费照算，参考额度不生成。 */
    val m6SkipBudget: Boolean = false,
    /** 估算态：预算按已知支出/欠款估算（含未确认/不完整信用，或手选全额预留）；skip 时 false。 */
    val m6Estimate: Boolean = false,
    /** 当日起始参考额度（当日首次计算值，用于对照当前参考额度）。 */
    val m6StartQuotaCents: Long = m6ReferenceQuotaCents,
    /** 更晚到期（窗口外）的已知应还合计；全额预留态 / skip / 结束为 0（全额预留已含在全部已知欠款里）。 */
    val m6FutureDueCents: Long = 0L,
    val forward: com.monertia.core.budget.ForwardBudget.Result? = null,
    /** 现金日常净额，观察窗起日至今天。用同一快照绘制跑道日柱。 */
    val runwayDailyCents: List<Long> = emptyList(),
    /** 实际预算窗口内按产品净覆盖，供预留范围和临时预留共用。 */
    val creditCoveredByAccount: Map<Long, Long> = emptyMap()
) {
    /** 三档使用实际可用资金。尚未启用三档的历史周期沿用原跑道。 */
    val runwayFundsCents: Long get() = if (forward != null) m6AvailableCents else aPlanCents
    val creditOutstandingCents: Long get() = creditAccounts.sumExactOf { it.outstandingCents }
    val creditPrepaidCents: Long get() = creditAccounts.sumExactOf { it.prepaidCents }
    val deficitCents: Long get() = if (remainingCents < 0) -remainingCents else 0L
}

/**
 * M6 临时预留：在应急/固定/应还预留之外，用户为某信用账户或计划外支出另设的一笔预留。
 * - creditAccountId 非空时视为“为该信用账户预留”：该账户当前已计入的应还预留（窗口应还 + 未出账已覆盖净额，
 *   或全额预留态的全部已知欠款）先与它重叠，重叠部分不重复计入参考额度；超出部分才追加预留。
 * - autoSettle 仅对关联账户的预留有意义：true = 替该账户应还预留，随该账户还款按创建顺序自动核销（最多核销到还款额）；
 *   false = 长期缓冲，不随还款核销（还清后仍保留）。
 * - settledCents：已被匹配还款核销的金额；effectiveCents = amountCents − settledCents（剩余仍占用参考额度的部分）。
 *   已全部核销（effective=0）的记录保留在持久化里以支持“撤销还款”精确恢复，但不再计入预留、不在活动列表展示。
 * - 通用预留（creditAccountId=null）不参与还款核销。
 * - expiresAtEpochDay 非空时，过了该 epochDay 自动失效（不再占用参考额度，也不参与还款核销）。
 */
data class TempReserve(
    val id: Long = 0L,
    val amountCents: Long,
    val note: String = "",
    val creditAccountId: Long? = null,
    val createdAt: Long = 0L,
    val expiresAtEpochDay: Long? = null,
    /** 关联账户时 true=随还款自动核销（替应还预留）；false=长期缓冲，不随还款核销。默认 true 兼容旧数据。 */
    val autoSettle: Boolean = true,
    /** 已被匹配还款核销的金额；effectiveCents = amountCents − settledCents。 */
    val settledCents: Long = 0L
) {
    /** 仍占用参考额度、可被后续还款核销的剩余金额（已核销/已释放部分不再占用）。 */
    val effectiveCents: Long get() = (amountCents - settledCents).coerceAtLeast(0L)

    /** 展示用已核销金额（不超过原金额）。 */
    val appliedSettledCents: Long get() = settledCents.coerceIn(0L, amountCents)
}

/**
 * M6 参考额度变化轨迹：用于在跨日、补录、退款、还款、改目标日等事件后推断并展示“变化原因”。
 * 只保存数值与覆盖标记（不含用户文本），由 repository 通过 app_meta 持久化；不参与任何财务计算。
 */
data class BudgetTrace(
    val cycleId: Long = -1L,
    val epochDay: Long = -1L,
    val daysLeft: Int = 0,
    val quotaCents: Long = 0L,
    val remainingCents: Long = 0L,
    val availableCents: Long = 0L,
    val todaySpentCents: Long = 0L,
    val reservedCents: Long = 0L,
    val emergencyReservedCents: Long = 0L,
    val fixedReservedCents: Long = 0L,
    val creditReservedCents: Long = 0L,
    val unbilledReservedCents: Long = 0L,
    val tempReservedCents: Long = 0L,
    val coveragePartial: Boolean = false,
    /** 手选全额预留态（ESTIMATED）；用于在轨迹差异中识别“切换/取消全额预留”。 */
    val fullReserve: Boolean = false
) {
    fun encode(): String = listOf(
        cycleId, epochDay, daysLeft.toLong(), quotaCents, remainingCents, availableCents,
        todaySpentCents, reservedCents, emergencyReservedCents, fixedReservedCents,
        creditReservedCents, unbilledReservedCents, tempReservedCents,
        if (coveragePartial) 1L else 0L, if (fullReserve) 1L else 0L
    ).joinToString(",")

    companion object {
        fun fromSnapshot(b: BudgetSnapshot): BudgetTrace = BudgetTrace(
            cycleId = b.cycleId ?: -1L,
            epochDay = b.epochDay,
            daysLeft = b.daysLeft,
            quotaCents = b.m6ReferenceQuotaCents,
            remainingCents = b.m6TodayRemainingCents,
            availableCents = b.m6AvailableCents,
            todaySpentCents = b.m6TodaySpentCents,
            reservedCents = b.m6ReservedCents,
            emergencyReservedCents = b.m6EmergencyReservedCents,
            fixedReservedCents = b.m6FixedReservedCents,
            creditReservedCents = b.m6CreditReservedCents,
            unbilledReservedCents = b.m6UnbilledReservedCents,
            tempReservedCents = b.m6TempReservedCents,
            coveragePartial = b.m6CoveragePartial,
            fullReserve = b.m6FullReserve
        )

        fun decode(raw: String): BudgetTrace? {
            val parts = raw.split(",")
            if (parts.size != 14 && parts.size != 15) return null
            val n = parts.map { it.trim().toLongOrNull() ?: return null }
            return BudgetTrace(
                cycleId = n[0], epochDay = n[1], daysLeft = n[2].toInt(),
                quotaCents = n[3], remainingCents = n[4], availableCents = n[5],
                todaySpentCents = n[6], reservedCents = n[7], emergencyReservedCents = n[8],
                fixedReservedCents = n[9], creditReservedCents = n[10], unbilledReservedCents = n[11],
                tempReservedCents = n[12], coveragePartial = n[13] != 0L,
                fullReserve = if (n.size > 14) n[14] != 0L else false
            )
        }
    }
}

data class ExternalReference(
    val id: Long = 0,
    val txId: Long,
    val sourceSystem: String,
    val accountId: Long? = null,
    val externalId: String,
    val createdAt: Long = System.currentTimeMillis()
)

enum class AuditAction {
    CREATE, UPDATE, REVERSE, REFUND, REPAY, TRANSFER, CALIBRATE,
    PENDING_CREATE, PENDING_CLAIM, PENDING_CONFIRM, PENDING_DISMISS,
    IMPORT_BATCH, CONFIG_CHANGE
}

data class AuditEvent(
    val id: Long = 0,
    val at: Long,
    val action: AuditAction,
    val entityType: String,
    val entityId: Long? = null,
    val detail: String = "",
    val actor: String = "local_user"
)
