package com.monertia.core.model

import java.math.BigInteger

/**
 * 全链路资金精确安全运算（M8.14 / M8.15 溢出与 API 26 兼容性治理）：
 * - 定义单笔/快照安全上限 [MAX_SAFE_AMOUNT_CENTS] = 10^15 分（10 万亿元），距离 Long.MAX_VALUE 保留 >9,200 倍安全余量；
 * - 全部多笔/多账户与跨项累加使用 BigInteger 精确计算，彻底消除 64 位有符号整数静默回绕；
 * - 落回 Long 时使用兼容 minSdk=26 的显式区间判断 [toLongExact]（不调用 API 31 才提供的 BigInteger.longValueExact()）。
 */
object SafeMoneyMath {
    const val MAX_SAFE_AMOUNT_CENTS: Long = 1_000_000_000_000_000L
    private val LONG_MIN_BIG: BigInteger = BigInteger.valueOf(Long.MIN_VALUE)
    private val LONG_MAX_BIG: BigInteger = BigInteger.valueOf(Long.MAX_VALUE)

    fun isWithinLongRange(value: BigInteger): Boolean =
        value >= LONG_MIN_BIG && value <= LONG_MAX_BIG

    /** API 26 兼容的 BigInteger -> Long 精确转换，超出 64 位范围时抛出 ArithmeticException。 */
    fun toLongExact(value: BigInteger, label: String = "金额汇总"): Long {
        if (!isWithinLongRange(value)) {
            throw ArithmeticException("$label 超出 64 位整数安全范围")
        }
        return value.toLong()
    }

    /** API 26 兼容的饱和转换：仅用于异常历史库兜底展示，避免启动或刷新崩溃。 */
    fun toLongSaturated(value: BigInteger): Long = when {
        value < LONG_MIN_BIG -> Long.MIN_VALUE
        value > LONG_MAX_BIG -> Long.MAX_VALUE
        else -> value.toLong()
    }

    fun addExact(a: Long, b: Long): Long = Math.addExact(a, b)

    fun subExact(a: Long, b: Long): Long = Math.subtractExact(a, b)

    /** 精确计算 a + plus - minus（BigInteger 中间态避免先加后减发生中间溢出）。 */
    fun netExact(a: Long, plus: Long, minus: Long, label: String = "净额计算"): Long =
        toLongExact(
            BigInteger.valueOf(a).add(BigInteger.valueOf(plus)).subtract(BigInteger.valueOf(minus)),
            label
        )

    /** 精确计算 a - b - c（BigInteger 中间态避免中间溢出）。 */
    fun sub2Exact(a: Long, b: Long, c: Long, label: String = "净额计算"): Long =
        toLongExact(
            BigInteger.valueOf(a).subtract(BigInteger.valueOf(b)).subtract(BigInteger.valueOf(c)),
            label
        )

    /** 精确计算 a - b - c - d（BigInteger 中间态避免中间溢出）。 */
    fun sub3Exact(a: Long, b: Long, c: Long, d: Long, label: String = "净额计算"): Long =
        toLongExact(
            BigInteger.valueOf(a)
                .subtract(BigInteger.valueOf(b))
                .subtract(BigInteger.valueOf(c))
                .subtract(BigInteger.valueOf(d)),
            label
        )

    fun isWithinCeiling(amountCents: Long): Boolean =
        amountCents in -MAX_SAFE_AMOUNT_CENTS..MAX_SAFE_AMOUNT_CENTS

    fun requireWithinCeiling(amountCents: Long, label: String = "金额") {
        require(isWithinCeiling(amountCents)) {
            "$label 超出安全上限（最大 ${Money.format(MAX_SAFE_AMOUNT_CENTS)}）"
        }
    }

    inline fun <T> Iterable<T>.sumExactBigOf(selector: (T) -> Long): BigInteger {
        var acc = BigInteger.ZERO
        for (item in this) {
            acc = acc.add(BigInteger.valueOf(selector(item)))
        }
        return acc
    }

    inline fun <T> Iterable<T>.sumExactOf(selector: (T) -> Long): Long =
        toLongExact(sumExactBigOf(selector))
}
