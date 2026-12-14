package com.bigfish.stockview.core

/**
 * Hyperliquid 永续实时行情（公开 API，无需 key）。
 *
 * 为什么加这个：MiniMax 的 7×24 场外定价来自 Hyperliquid 的 HIP-3 市场 `xyz:MINIMAX`
 * （由 xyz 部署者上架，USDC 结算）。CoinGlass 页面显示的就是这个价，但
 * **它的服务端渲染快照要 5~6 分钟才更新**（页面靠客户端接口再刷新，那个接口是加密的）。
 * 而 Hyperliquid 的 `/info` 接口是公开的、tick 级 —— 直接取它就没有延迟问题。
 *
 * 实测（2026-12-14）：
 *  - `metaAndAssetCtxs`(dex=xyz) 一次 69KB / 约 1.2s，返回 156 个合约的完整快照；
 *  - `l2Book` 单合约只有 1.4KB / 约 1s，只有盘口。
 *  这里用前者（字段全），15 秒一次。
 */
object Hyperliquid : MarketDataProvider {

    override val source: QuoteSource = QuoteSource.HYPERLIQUID

    private const val INFO_URL = "https://api.hyperliquid.xyz/info"

    /** HIP-3 的 dex 名（MINIMAX 挂在 xyz 这个 dex 下）。 */
    private const val DEX = "xyz"

    /** 合约在 Hyperliquid 上的名字。 */
    private const val COIN = "xyz:MINIMAX"

    /** 一次拉全部合约，取需要的那个。 */
    fun fetchCtx(): JsonValue? {
        val raw = try {
            Http.postJson(INFO_URL, """{"type":"metaAndAssetCtxs","dex":"$DEX"}""", retries = 2)
        } catch (e: Exception) {
            return null
        }
        val root = try {
            JsonValue.parse(raw)
        } catch (e: Exception) {
            return null
        }
        // 返回是 [ {universe:[...]}, [ {ctx}, ... ] ] 两元素数组
        val arr = root.asArr()
        if (arr.size < 2) return null
        val universe = arr[0]["universe"]?.asArr() ?: return null
        val ctxs = arr[1].asArr()
        var index = -1
        universe.forEachIndexed { i, u ->
            if (u["name"]?.asString() == COIN) index = i
        }
        if (index < 0 || index >= ctxs.size) return null
        return ctxs[index]
    }

    override fun quotes(symbols: List<StockSymbol>): Map<String, Quote> {
        val cgSymbols = symbols.filter { it.market == MarketKind.CG }
        if (cgSymbols.isEmpty()) return emptyMap()
        val ctx = fetchCtx() ?: return emptyMap()
        val quote = toQuote(cgSymbols.first(), ctx) ?: return emptyMap()
        return mapOf(quote.symbol.canonical to quote)
    }

    private fun toQuote(symbol: StockSymbol, ctx: JsonValue): Quote? {
        val price = ctx["markPx"]?.asDouble() ?: ctx["midPx"]?.asDouble() ?: return null
        if (price <= 0) return null
        val prevClose = ctx["prevDayPx"]?.asDouble() ?: 0.0
        return Quote(
            symbol = symbol,
            name = "MiniMax 永续",
            price = price,
            changeAmount = if (prevClose > 0) price - prevClose else 0.0,
            changePercent = if (prevClose > 0) (price - prevClose) / prevClose * 100.0 else 0.0,
            open = prevClose,
            // Hyperliquid 的 assetCtx 不含 24h 高低，交给 CoinGlass 慢通道补
            high = 0.0,
            low = 0.0,
            prevClose = prevClose,
            volume = 0L,
            // 24h 名义成交额（USD）
            amount = ctx["dayNtlVlm"]?.asDouble() ?: 0.0,
            turnoverRate = null,
            // 复用该字段承载资金费率（%），界面会标成资金费率
            volumeRatio = ctx["funding"]?.asDouble()?.times(100.0),
            pe = null,
            pb = null,
            totalCap = null,
            floatCap = null,
            updateTime = System.currentTimeMillis() / 1000,
            source = QuoteSource.HYPERLIQUID,
        )
    }

    /** 持仓量（USD 名义），供详情区展示。 */
    fun openInterestUsd(ctx: JsonValue): Double {
        val oi = ctx["openInterest"]?.asDouble() ?: return 0.0
        val px = ctx["markPx"]?.asDouble() ?: return 0.0
        return oi * px
    }

    override fun kline(symbol: StockSymbol, klt: Int, fq: Int, limit: Int): List<Candle> = emptyList()

    override fun trends(symbol: StockSymbol): List<TrendPoint> = emptyList()

    override fun search(query: String, limit: Int): List<SearchHit> = emptyList()
}
