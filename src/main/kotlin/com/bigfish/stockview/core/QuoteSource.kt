package com.bigfish.stockview.core

/**
 * 行情数据源。
 *
 * - [EASTMONEY] 东方财富：A股/港股/北交所齐全，港股实时，字段最全，**主源**；
 * - [TENCENT] 腾讯财经：A股/港股，港股延迟约 15~25 分钟，但东财按 IP 限流时它是唯一的活路。
 *
 * 实测（2026-11-26）：东财对同一 IP 连续高频请求会直接断开连接（push2/ulist、push2his 全系），
 * 所以必须留一个独立域名的备用源，否则插件会整体黑屏。
 */
enum class QuoteSource(val label: String, val homepage: String) {
    EASTMONEY("东方财富", "https://quote.eastmoney.com/"),
    TENCENT("腾讯财经", "https://gu.qq.com/"),
    HENGSHENG_LOCAL("恒生(本机)", "https://quote.eastmoney.com/"),
    /** CoinGlass 场外定价（7×24 衍生合约，美元计价）。 */
    COINGLASS("CoinGlass 场外", "https://www.coinglass.com/"),

    /** Hyperliquid 永续（公开 API，tick 级实时）。 */
    HYPERLIQUID("Hyperliquid 实时", "https://app.hyperliquid.xyz/"),
}

/**
 * 统一的行情提供方接口。主备源都实现它，由 [QuoteService] 负责切换。
 */
interface MarketDataProvider {
    val source: QuoteSource

    /** 批量实时行情，返回 canonical -> Quote。 */
    fun quotes(symbols: List<StockSymbol>): Map<String, Quote>

    /** K 线。klt: 5/15/30/60 分钟，101 日，102 周。fq: 0 不复权 / 1 前复权 / 2 后复权。 */
    fun kline(symbol: StockSymbol, klt: Int = 101, fq: Int = 1, limit: Int = 120): List<Candle>

    /** 当日分时。 */
    fun trends(symbol: StockSymbol): List<TrendPoint>

    /** 代码 / 名称 / 拼音搜索。 */
    fun search(query: String, limit: Int = 20): List<SearchHit>
}
