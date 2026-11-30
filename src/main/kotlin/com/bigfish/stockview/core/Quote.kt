package com.bigfish.stockview.core

import java.util.Locale

/** 一条实时行情快照。 */
data class Quote(
    val symbol: StockSymbol,
    val name: String,
    val price: Double,
    val changeAmount: Double,
    val changePercent: Double,
    val open: Double,
    val high: Double,
    val low: Double,
    val prevClose: Double,
    val volume: Long,
    val amount: Double,
    val turnoverRate: Double?,
    val volumeRatio: Double?,
    val pe: Double?,
    val pb: Double?,
    val totalCap: Double?,
    val floatCap: Double?,
    /** 行情时间戳（服务端，epoch 秒）。 */
    val updateTime: Long,
    /** 这条数据来自哪个源。 */
    val source: QuoteSource = QuoteSource.EASTMONEY,
) {
    val isUp: Boolean get() = changeAmount > 0
    val isDown: Boolean get() = changeAmount < 0

    /** 成交量单位：A 股是手，港股是股，指数没有"手"的概念。 */
    val volumeUnit: String
        get() = when (symbol.market) {
            MarketKind.HK -> "股"
            MarketKind.IDX -> "手"
            else -> "手"
        }

    /** 距今超过该秒数视为陈旧数据（例如停牌或接口回源变慢）。 */
    fun isStale(nowSeconds: Long, threshold: Long = 300): Boolean =
        updateTime > 0 && nowSeconds - updateTime > threshold
}

/** 一根 K 线。 */
data class Candle(
    val date: String,
    val open: Double,
    val close: Double,
    val high: Double,
    val low: Double,
    val volume: Double,
    val amount: Double,
    val amplitude: Double,
    val changePercent: Double,
    val changeAmount: Double,
    val turnoverRate: Double?,
)

/** 分时的一个点。 */
data class TrendPoint(
    val time: String,
    val price: Double,
    val avgPrice: Double,
    val volume: Double,
    val amount: Double,
)

/** 搜索命中项。 */
data class SearchHit(
    val symbol: StockSymbol,
    val name: String,
    val pinyin: String,
    val typeName: String,
    val marketLabel: String,
)

object Format {

    fun price(value: Double?, digits: Int = 2): String =
        if (value == null) "--" else String.format(Locale.ROOT, "%.${digits}f", value)

    fun signed(value: Double?, digits: Int = 2): String =
        if (value == null) "--" else String.format(Locale.ROOT, "%+.${digits}f", value)

    fun percent(value: Double?, digits: Int = 2): String =
        if (value == null) "--" else String.format(Locale.ROOT, "%+.${digits}f%%", value)

    /**
     * 成交量：**万**为单位（A 股是万手，港股是万股），跟通达信/同花顺一致。
     */
    fun volume(value: Long, unit: String = "手"): String {
        if (value <= 0) return "--"
        if (value < 10_000) return "$value $unit"
        return String.format(Locale.ROOT, "%.2f万%s", value / 10_000.0, unit)
    }

    /** 成交额：优先以**亿**为单位，不足 1 亿再用万。 */
    fun amount(value: Double?): String {
        if (value == null || value <= 0) return "--"
        return when {
            value >= 100_000_000 -> String.format(Locale.ROOT, "%.2f亿", value / 100_000_000.0)
            value >= 10_000 -> String.format(Locale.ROOT, "%.2f万", value / 10_000.0)
            else -> String.format(Locale.ROOT, "%.0f", value)
        }
    }

    fun marketCap(value: Double?): String {
        if (value == null || value <= 0) return "--"
        return when {
            value >= 1_0000_0000_0000 -> String.format(Locale.ROOT, "%.2f万亿", value / 1_0000_0000_0000.0)
            value >= 1_0000_0000 -> String.format(Locale.ROOT, "%.2f亿", value / 1_0000_0000.0)
            else -> String.format(Locale.ROOT, "%.0f万", value / 1_0000.0)
        }
    }

    fun time(ts: Long): String {
        if (ts <= 0) return "--"
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = ts * 1000
        return String.format(
            Locale.ROOT,
            "%02d:%02d:%02d",
            cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
            cal.get(java.util.Calendar.SECOND),
        )
    }

    /**
     * 带时效的时间戳：数据超过 3 分钟就算延迟，直接标出来。
     *
     * 腾讯 / 新浪的港股行情延迟 15~25 分钟，不标出来会让人以为看到的是实时价——
     * 2026-11-27 就出现过「插件显示 97.85、实际 101.4」这种误解。
     */
    fun timeWithLag(ts: Long): String {
        val base = time(ts)
        if (ts <= 0) return base
        val lag = System.currentTimeMillis() / 1000 - ts
        return if (lag > 180) "$base ⚠${lag / 60}分前" else base
    }

    /** 数据滞后秒数（0 表示未知或实时）。 */
    fun lagSeconds(ts: Long): Long {
        if (ts <= 0) return 0
        val lag = System.currentTimeMillis() / 1000 - ts
        return if (lag < 0) 0 else lag
    }
}
