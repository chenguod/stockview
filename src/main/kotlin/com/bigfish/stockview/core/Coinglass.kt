package com.bigfish.stockview.core

import java.time.Instant
import java.time.ZoneId

/**
 * CoinGlass 场外定价（美元计价）。
 *
 * 解决什么问题：MiniMax 港股 00100.HK 收盘后（16:00 之后、周末、假期）就没有报价了，
 * 但它的 7×24 衍生合约（Binance / Bitget 永续）一直在交易 —— 那才是"场外定价"。
 *
 * 数据来源：`https://www.coinglass.com/zh/currencies/{SYMBOL}` 是 Next.js **服务端渲染**页面，
 * `<script id="__NEXT_DATA__">` 里直接带 `props.pageProps.snap` 结构化快照。
 * 无需登录、无需 API key、无加密（legend.coinglass.com 那套的接口是加密的，这里不走那边）。
 *
 * 代价：一次请求是 219KB 的 HTML、约 4 秒，所以**只能做慢速刷新**（见 QuoteService 的 45 秒节奏），
 * 绝不能塞进 3 秒轮询。
 */
object Coinglass : MarketDataProvider {

    override val source: QuoteSource = QuoteSource.COINGLASS

    private const val PAGE = "https://www.coinglass.com/zh/currencies/"

    private val NEXT_DATA = Regex("""<script id="__NEXT_DATA__"[^>]*>(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)

    private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    /** 固定标的：MiniMax 场外定价。 */
    val MINIMAX: StockSymbol = StockSymbol("MINIMAX", MarketKind.CG)

    override fun quotes(symbols: List<StockSymbol>): Map<String, Quote> {
        val result = HashMap<String, Quote>()
        symbols.filter { it.market == MarketKind.CG }.forEach { symbol ->
            val snap = fetchSnap(symbol.code) ?: return@forEach
            toQuote(symbol, snap)?.let { result[symbol.canonical] = it }
        }
        return result
    }

    /** 抓一次快照（内部只有一次 HTTP，失败返回 null，不抛）。 */
    fun fetchSnap(symbol: String): JsonValue? {
        val html = try {
            Http.get(PAGE + symbol, referer = "https://www.coinglass.com/", retries = 2)
        } catch (e: Exception) {
            return null
        }
        val match = NEXT_DATA.find(html) ?: return null
        val json = try {
            JsonValue.parse(match.groupValues[1])
        } catch (e: Exception) {
            return null
        }
        return json["props"]?.get("pageProps")?.get("snap")
    }

    private fun toQuote(symbol: StockSymbol, snap: JsonValue): Quote? {
        val price = snap["price"]?.asDouble() ?: return null
        if (price <= 0) return null
        val pct = snap["priceChangePercent24h"]?.asDouble() ?: 0.0
        // 场外没有"昨收"字段，用 24h 涨跌幅反推
        val prevClose = if (pct > -100.0) price / (1 + pct / 100.0) else 0.0
        return Quote(
            symbol = symbol,
            name = snap["name"]?.asString()?.ifBlank { null } ?: symbol.code,
            price = price,
            changeAmount = price - prevClose,
            changePercent = pct,
            open = prevClose,
            high = snap["high24h"]?.asDouble() ?: 0.0,
            low = snap["low24h"]?.asDouble() ?: 0.0,
            prevClose = prevClose,
            // 永续合约没有"手"的概念，成交量留 0（界面显示 --）
            volume = 0L,
            // 24h 合约成交额（美元）
            amount = snap["futuresVolUsd"]?.asDouble() ?: 0.0,
            turnoverRate = null,
            volumeRatio = snap["fundingRate"]?.asDouble(),
            pe = null,
            pb = null,
            totalCap = snap["marketCap"]?.asDouble(),
            floatCap = null,
            updateTime = (snap["updateTime"]?.asLong() ?: 0L) / 1000,
            source = QuoteSource.COINGLASS,
        )
    }

    /** 该标的的计价货币（用于界面标注，避免把美元当港元看）。 */
    fun currencyOf(symbol: StockSymbol): String? =
        if (symbol.market == MarketKind.CG) "USD" else null

    /** 把 24h 合约额格式化成可读文本（美元）。 */
    fun formatVolumeUsd(v: Double): String = when {
        v >= 1_0000_0000 -> String.format(java.util.Locale.ROOT, "%.2f亿", v / 1_0000_0000.0)
        v >= 1_0000 -> String.format(java.util.Locale.ROOT, "%.2f万", v / 1_0000.0)
        else -> String.format(java.util.Locale.ROOT, "%.0f", v)
    }

    /** 数据时间（北京时间可读文本）。 */
    fun updatedAt(snap: JsonValue): String? {
        val ms = snap["updateTime"]?.asLong() ?: return null
        if (ms <= 0) return null
        return Instant.ofEpochMilli(ms).atZone(ZONE)
            .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"))
    }

    // 场外定价没有 K 线 / 分时 / 搜索（CoinGlass 的图表接口是加密的，这里不做）
    override fun kline(symbol: StockSymbol, klt: Int, fq: Int, limit: Int): List<Candle> = emptyList()

    override fun trends(symbol: StockSymbol): List<TrendPoint> = emptyList()

    override fun search(query: String, limit: Int): List<SearchHit> = emptyList()
}
