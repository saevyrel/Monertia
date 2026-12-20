package com.monertia.app.ui.m5

import com.monertia.core.model.TxType
import com.monertia.core.model.Money
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Monertia M5 display formatting. Pure formatting only; no financial calculations. */
object M5Format {
    private val weekdays = listOf("星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")

    fun yuan(cents: Long): String {
        val abs = kotlin.math.abs(cents)
        val whole = abs / 100
        val frac = (abs % 100).toString().padStart(2, '0')
        val grouped = whole.toString().reversed().chunked(3).joinToString(",").reversed()
        return "¥$grouped.$frac"
    }

    /** Signed currency, e.g. −¥40.50 / +¥12,000.00. Negative uses U+2212. */
    fun signedMoney(cents: Long): String = if (cents < 0) "−${yuan(-cents)}" else yuan(cents)

    fun yuanNoDecimals(cents: Long): String {
        val abs = kotlin.math.abs(cents)
        val whole = abs / 100
        val grouped = whole.toString().reversed().chunked(3).joinToString(",").reversed()
        return "¥$grouped"
    }

    fun txSigned(tx: TxType, amountCents: Long): String = when (tx) {
        TxType.INCOME, TxType.REFUND_CASH, TxType.REFUND_CREDIT -> "+${yuan(amountCents)}"
        TxType.TRANSFER -> yuan(amountCents)
        else -> "−${yuan(amountCents)}"
    }

    fun parseYuan(text: String): Long? {
        val raw = text.trim().replace('，', ',')
        if (raw.length > 32 || !Regex("""(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:[.][0-9]{0,2})?""").matches(raw)) return null
        return Money.parseYuan(raw)
    }

    fun epochDay(now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): Long =
        Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toEpochDay()

    fun longDate(epochDay: Long): String {
        val d = LocalDate.ofEpochDay(epochDay)
        return "${d.monthValue}月${d.dayOfMonth}日 ${weekdays[d.dayOfWeek.value - 1]}"
    }

    fun shortDate(epochDay: Long): String {
        val d = LocalDate.ofEpochDay(epochDay)
        return "${d.monthValue}月${d.dayOfMonth}日"
    }

    fun monthDay(epochDay: Long): String {
        val d = LocalDate.ofEpochDay(epochDay)
        return "%02d.%02d".format(d.monthValue, d.dayOfMonth)
    }

    fun monthDayText(epochDay: Long): String {
        val d = LocalDate.ofEpochDay(epochDay)
        return "${d.monthValue}月${d.dayOfMonth}日"
    }

    /** Runway end date: last usable day = today + days - 1 (matches M4 engine convention). */
    fun runEndDate(days: Int, todayEpochDay: Long): String {
        if (days <= 0) return "今天"
        return shortDate(todayEpochDay + days - 1L)
    }

    fun time(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return "%02d:%02d".format(t.hour, t.minute)
    }

    fun dateTimeShort(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return "%d月%d日 %02d:%02d".format(t.monthValue, t.dayOfMonth, t.hour, t.minute)
    }

    fun dateTimeFull(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return "%d年%d月%d日 %02d:%02d".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
    }

    fun isoDateTime(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return "%04d-%02d-%02d %02d:%02d".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute)
    }

    /** Today's record time: "今天 HH:mm" / "昨天 HH:mm" / "M月d日 HH:mm". */
    fun relativeTime(ms: Long, todayEpochDay: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        val day = t.toLocalDate().toEpochDay()
        val hm = "%02d:%02d".format(t.hour, t.minute)
        return when (day) {
            todayEpochDay -> "今天 $hm"
            todayEpochDay - 1 -> "昨天 $hm"
            else -> "${t.monthValue}月${t.dayOfMonth}日 $hm"
        }
    }

    fun dayLabel(epochDay: Long, todayEpochDay: Long): String = when (epochDay) {
        todayEpochDay -> "今天"
        todayEpochDay - 1 -> "昨天"
        else -> {
            val d = LocalDate.ofEpochDay(epochDay)
            "${d.monthValue}月${d.dayOfMonth}日 ${weekdays[d.dayOfWeek.value - 1]}"
        }
    }

    fun weekday(epochDay: Long): String = weekdays[LocalDate.ofEpochDay(epochDay).dayOfWeek.value - 1].removePrefix("星期")
}
