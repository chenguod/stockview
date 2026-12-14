package com.bigfish.stockview.core

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.Alarm
import com.bigfish.stockview.settings.StockViewSettings
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 行情轮询服务（应用级单例）。
 *
 * - 后台线程按设定间隔批量拉取自选股行情，UI 只读缓存，不会卡住 EDT；
 * - **双源容错**：主源东财，备用源腾讯；东财按 IP 限流时自动切换，不至于整屏黑掉；
 * - 盘中秒级刷新，休市自动降频；连续失败会指数退避，避免把被限流的源继续打死；
 * - 任何一次拉取失败都保留上一轮数据，只更新错误标记。
 */
class QuoteService : Disposable {

    private val log = logger<QuoteService>()
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val listeners = CopyOnWriteArrayList<QuoteListener>()
    private val started = AtomicBoolean(false)

    @Volatile
    private var quotes: Map<String, Quote> = emptyMap()

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    var lastUpdatedAt: Long = 0L
        private set

    /** 行情是否可能陈旧（长时间没成功刷新）。 */
    @Volatile
    var stale: Boolean = false
        private set

    /** 当前实际在用的数据源。 */
    @Volatile
    var activeSource: QuoteSource = QuoteSource.EASTMONEY
        private set

    /** 连续失败次数（用于退避）。 */
    @Volatile
    var consecutiveFailures: Int = 0
        private set

    /** 东财被限流后的冷却截止时间戳。 */
    @Volatile
    private var eastmoneyCooldownUntil: Long = 0L

    /** 场外实时源（Hyperliquid）上次刷新时间。 */
    @Volatile
    private var lastFastOffExchangeAt: Long = 0L

    /** 场外慢源（CoinGlass，补高低/市值）上次刷新时间。 */
    @Volatile
    private var lastSlowOffExchangeAt: Long = 0L

    /** 实时源是否可用（可用时界面上标"实时"）。 */
    @Volatile
    var offExchangeLive: Boolean = false
        private set

    fun interface QuoteListener {
        fun onQuotesUpdated(service: QuoteService)
    }

    private companion object {
        /** 搜索的整体时间预算（毫秒），超时就用已经回来的结果。 */
        const val SEARCH_BUDGET_MS = 3_500L

        /** 场外实时源（Hyperliquid，69KB/1.2s）：15 秒一次。 */
        const val OFF_EXCHANGE_FAST_MS = 15_000L

        /** 场外慢源（CoinGlass 页面，219KB/3s，源头 5~6 分钟粒度）：180 秒一次，只补高低/市值。 */
        const val OFF_EXCHANGE_SLOW_MS = 180_000L
    }

    fun addListener(listener: QuoteListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: QuoteListener) {
        listeners.remove(listener)
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        applyRuntimeSettings()
        ensureSeeded()
        schedule(0L)
    }

    /**
     * 首次安装（或自选股为空）时预置一批通用标的，避免新用户打开只看到一行。
     * 老用户升级不会被打扰：symbols 非空就只标记 seeded。
     */
    private fun ensureSeeded() {
        val state = StockViewSettings.getInstance().state
        if (state.seeded) return
        state.seeded = true
        if (state.symbols.isEmpty()) {
            state.symbols = StockSymbol.DEFAULT_WATCHLIST.map { it.canonical }.toMutableList()
        }
    }

    /** 把设置里的 cookie / 代理 / CLI 路径应用到运行时。 */
    fun applyRuntimeSettings() {
        val state = StockViewSettings.getInstance().state
        Http.customCookie = state.customCookie.ifBlank { null }
        Http.proxyMode = state.proxyMode
        Http.proxyHost = state.proxyHost
        Http.proxyPort = state.proxyPort
        if (state.hengshengCliPath.isNotBlank()) {
            HengshengLocal.cliPath = state.hengshengCliPath
            HengshengLocal.resetCliProbe()
        }
    }

    fun stop() {
        started.set(false)
        alarm.cancelAllRequests()
    }

    /** 立刻刷新一次（忽略间隔）。 */
    fun refreshNow() {
        if (!started.get()) {
            start()
            return
        }
        alarm.cancelAllRequests()
        schedule(0L)
    }

    fun symbols(): List<StockSymbol> {
        val raw = StockViewSettings.getInstance().state.symbols
        val list = raw.mapNotNull { StockSymbol.parse(it) }.toMutableList()
        // 固定标的：MiniMax 场外定价（CoinGlass）。港股收盘后仍有 7×24 定价参考，删不掉。
        if (list.none { it.market == MarketKind.CG }) {
            list.add(Coinglass.MINIMAX)
        }
        return list
    }

    fun quote(symbol: StockSymbol): Quote? = quotes[symbol.canonical]

    fun allQuotes(): Map<String, Quote> = quotes

    /**
     * 用一次更权威的快照覆盖缓存中的某只标的（恒生校准用）。
     * 保留公网源提供的名称与估值等展示字段，只让恒生的价格/量额生效。
     */
    fun overrideQuote(quote: Quote) {
        val existing = quotes[quote.symbol.canonical]
        val merged = if (existing == null) {
            quote
        } else {
            quote.copy(
                name = existing.name,
                turnoverRate = quote.turnoverRate ?: existing.turnoverRate,
                volumeRatio = existing.volumeRatio,
                pe = quote.pe ?: existing.pe,
                pb = quote.pb ?: existing.pb,
                totalCap = existing.totalCap,
                floatCap = existing.floatCap,
            )
        }
        quotes = quotes + (merged.symbol.canonical to merged)
        notifyListeners()
    }

    /** 覆盖自选股并持久化。 */
    fun setSymbols(symbols: List<StockSymbol>) {
        val settings = StockViewSettings.getInstance()
        settings.state.symbols = symbols.map { it.canonical }.toMutableList()
        // 同时清掉已移出自选股的缓存，避免内存里残留一堆没用的行情
        val keep = symbols.map { it.canonical }.toSet()
        quotes = quotes.filterKeys { it in keep }
        refreshNow()
        notifyListeners()
    }

    fun addSymbol(symbol: StockSymbol): Boolean {
        val current = symbols()
        if (current.any { it.canonical == symbol.canonical }) return false
        setSymbols(current + symbol)
        return true
    }

    fun removeSymbol(symbol: StockSymbol) {
        // 固定标的不可删
        if (symbol.market == MarketKind.CG) return
        setSymbols(symbols().filterNot { it.canonical == symbol.canonical })
    }

    // ------------------------------------------------------------- 数据源调度

    /**
     * 轮询用的公网源：秒级刷新必须走 HTTP，恒生一次调用约 3 秒，跑不起轮询。
     */
    fun providers(): List<MarketDataProvider> =
        when (StockViewSettings.getInstance().state.sourceMode) {
            "EASTMONEY" -> listOf(Eastmoney)
            "TENCENT" -> listOf(Tencent)
            else -> listOf(Eastmoney, Tencent)
        }

    /**
     * 详情用的源：恒生（本机连接器）优先，字段最权威且带 asOf / isFinal 标注；
     * 失败自动回退公网源。
     */
    fun detailProviders(): List<MarketDataProvider> {
        val base = providers().toMutableList()
        if (StockViewSettings.getInstance().state.useHengsheng) {
            base.add(0, HengshengLocal)
        }
        return base
    }

    /** 快路径：只用公网源（秒级返回），图表先用它画出来。 */
    fun loadKlineFast(symbol: StockSymbol, klt: Int = 101, fq: Int = 1, limit: Int = 120): List<Candle> {
        var lastError: Exception? = null
        for (provider in providers()) {
            try {
                val candles = provider.kline(symbol, klt, fq, limit)
                if (candles.isNotEmpty()) return candles
            } catch (e: Exception) {
                lastError = e
                log.debug("K线加载失败：${provider.source.label}", e)
            }
        }
        if (lastError != null) throw lastError
        return emptyList()
    }

    /** 快路径分时。 */
    fun loadTrendsFast(symbol: StockSymbol): List<TrendPoint> {
        var lastError: Exception? = null
        for (provider in providers()) {
            try {
                val trends = provider.trends(symbol)
                if (trends.isNotEmpty()) return trends
            } catch (e: Exception) {
                lastError = e
                log.debug("分时加载失败：${provider.source.label}", e)
            }
        }
        if (lastError != null) throw lastError
        return emptyList()
    }

    /** 慢路径：恒生权威数据（单次约 3 秒），到了就替换快路径的结果。 */
    fun loadKlineFromHengsheng(symbol: StockSymbol, klt: Int = 101, fq: Int = 1, limit: Int = 120): List<Candle> {
        if (!StockViewSettings.getInstance().state.useHengsheng) return emptyList()
        return HengshengLocal.kline(symbol, klt, fq, limit)
    }

    fun loadTrendsFromHengsheng(symbol: StockSymbol): List<TrendPoint> {
        if (!StockViewSettings.getInstance().state.useHengsheng) return emptyList()
        return HengshengLocal.trends(symbol)
    }

    /** 用恒生精确校准一只标的（点击详情时调用）。失败返回 null，不影响公网数据。 */
    fun refineWithHengsheng(symbol: StockSymbol): Quote? {
        if (!StockViewSettings.getInstance().state.useHengsheng) return null
        if (symbol.market != MarketKind.SH && symbol.market != MarketKind.SZ) return null
        return try {
            HengshengLocal.quotes(listOf(symbol))[symbol.canonical]
        } catch (e: Exception) {
            log.debug("恒生校准失败", e)
            null
        }
    }

    /** K 线：先试详情源（含恒生），失败自动降级。调用方需保证不在 EDT 上执行。 */
    fun loadKline(symbol: StockSymbol, klt: Int = 101, fq: Int = 1, limit: Int = 120): List<Candle> {
        var lastError: Exception? = null
        for (provider in detailProviders()) {
            try {
                val candles = provider.kline(symbol, klt, fq, limit)
                if (candles.isNotEmpty()) {
                    activeSource = provider.source
                    return candles
                }
            } catch (e: Exception) {
                lastError = e
                log.debug("K线加载失败：${provider.source.label}", e)
            }
        }
        if (lastError != null) throw lastError
        return emptyList()
    }

    /** 分时：同 [loadKline]。 */
    fun loadTrends(symbol: StockSymbol): List<TrendPoint> {
        var lastError: Exception? = null
        for (provider in detailProviders()) {
            try {
                val trends = provider.trends(symbol)
                if (trends.isNotEmpty()) {
                    activeSource = provider.source
                    return trends
                }
            } catch (e: Exception) {
                lastError = e
                log.debug("分时加载失败：${provider.source.label}", e)
            }
        }
        if (lastError != null) throw lastError
        return emptyList()
    }

    /**
     * 关键词搜索：**快源并行**，每个源都有时间预算，谁先回来先用谁的。
     *
     * 之前是串行「恒生 → 东财 → 腾讯」，恒生一次 3 秒、东财被限流时会超时 20 秒，
     * 结果就是搜索框里看着像"卡死"。现在：东财/腾讯并行跑（东财在冷却期直接跳过），
     * 整体预算 3.5 秒；恒生不参与搜索（慢且只覆盖沪深A股），只作为后台兜底。
     */
    fun searchFast(query: String, limit: Int = 20): List<SearchHit> {
        val providers = mutableListOf<MarketDataProvider>()
        if (System.currentTimeMillis() >= eastmoneyCooldownUntil) providers.add(Eastmoney)
        providers.add(Tencent)
        if (providers.isEmpty()) return emptyList()

        val pool = Executors.newFixedThreadPool(providers.size) { r ->
            Thread(r, "stockview-search").apply { isDaemon = true }
        }
        val futures = providers.map { provider ->
            pool.submit<List<SearchHit>> {
                try {
                    provider.search(query, limit)
                } catch (e: Exception) {
                    log.debug("搜索失败：${provider.source.label}", e)
                    emptyList()
                }
            }
        }
        val merged = LinkedHashMap<String, SearchHit>()
        try {
            for (future in futures) {
                val hits = try {
                    future.get(SEARCH_BUDGET_MS, TimeUnit.MILLISECONDS)
                } catch (e: Exception) {
                    emptyList()
                }
                hits.forEach { merged.putIfAbsent(it.symbol.canonical, it) }
            }
        } finally {
            pool.shutdownNow()
        }
        return merged.values.take(limit)
    }

    /**
     * 精确代码反查：搜索索引没有、但代码确实有效时走这条路
     * （腾讯/东财的 smartbox 对新代码会有滞后，行情库不会）。
     */
    fun lookupCode(query: String): SearchHit? {
        val symbol = StockSymbol.parse(query) ?: return null
        val quote = try {
            Tencent.lookupByCode(symbol)
        } catch (e: Exception) {
            null
        } ?: try {
            if (System.currentTimeMillis() >= eastmoneyCooldownUntil) Eastmoney.lookupByCode(symbol) else null
        } catch (e: Exception) {
            null
        } ?: return null
        return SearchHit(
            symbol = quote.symbol,
            name = quote.name,
            pinyin = "",
            typeName = quote.source.label,
            marketLabel = quote.symbol.market.label,
        )
    }

    /** 恒生兜底搜索（慢，放后台跑）。 */
    fun searchHengsheng(query: String, limit: Int = 20): List<SearchHit> {
        if (!StockViewSettings.getInstance().state.useHengsheng) return emptyList()
        return HengshengLocal.search(query, limit)
    }

    /** 搜索：同 [loadKline]。 */
    fun search(query: String, limit: Int = 20): List<SearchHit> {
        val fast = searchFast(query, limit)
        if (fast.isNotEmpty()) return fast
        var lastError: Exception? = null
        for (provider in detailProviders()) {
            try {
                val hits = provider.search(query, limit)
                if (hits.isNotEmpty()) {
                    activeSource = provider.source
                    return hits
                }
            } catch (e: Exception) {
                lastError = e
                log.debug("搜索失败：${provider.source.label}", e)
            }
        }
        if (lastError != null) throw lastError
        return emptyList()
    }

    // ------------------------------------------------------------------ 轮询

    private fun schedule(delayMillis: Long) {
        if (!started.get()) return
        alarm.addRequest({
            if (!started.get()) return@addRequest
            poll()
        }, delayMillis)
    }

    private fun poll() {
        val all = symbols()
        // 场外定价是慢通道（页面 219KB / 约 4 秒），单独按 45 秒节奏刷，不占用主轮询
        refreshOffExchangeIfDue(all)

        val symbols = all.filter { it.market != MarketKind.CG }
        if (symbols.isEmpty()) {
            lastUpdatedAt = System.currentTimeMillis() / 1000
            consecutiveFailures = 0
            schedule(nextDelayMs())
            return
        }

        var error: String? = null
        var fetched: Map<String, Quote> = emptyMap()
        var usedSource: QuoteSource? = null

        for (provider in providers()) {
            if (provider.source == QuoteSource.EASTMONEY && System.currentTimeMillis() < eastmoneyCooldownUntil) {
                error = "${provider.source.label} 处于限流冷却中"
                continue
            }
            try {
                val result = provider.quotes(symbols)
                if (result.isNotEmpty()) {
                    fetched = result
                    usedSource = provider.source
                    error = null
                    break
                }
                error = "${provider.source.label} 返回空数据"
            } catch (e: Exception) {
                // 实测：东财的拦截是**按 IP 的速率限制**，表现为连接被直接断开
                val raw = e.message ?: ""
                error = if (raw.contains("closed") || raw.contains("reset") ||
                    raw.contains("Unexpected end") || raw.contains("Connection reset")
                ) {
                    "${provider.source.label} 疑似被限流（IP 速率限制）"
                } else {
                    "${provider.source.label}：$raw"
                }
                log.debug("行情刷新失败：${provider.source.label}", e)
                if (provider.source == QuoteSource.EASTMONEY) {
                    // 东财被限流（IP 级速率限制），冷却 5 分钟，期间直接走备用源
                    eastmoneyCooldownUntil = System.currentTimeMillis() + 5 * 60 * 1000L
                }
            }
        }

        if (usedSource != null) {
            // 合并而不是整体替换：某只标的这一轮没取到（限流/单只解析失败）时，
            // 保留它上一次的数据，不要让它变成空白行（数据时间戳会标出滞后）。
            val prev = quotes
            val merged = HashMap<String, Quote>(fetched.size + prev.size)
            fetched.forEach { (k, v) -> merged[k] = v }
            prev.forEach { (k, v) -> if (!merged.containsKey(k)) merged[k] = v }
            quotes = merged
            activeSource = usedSource
            lastError = null
            stale = false
            consecutiveFailures = 0
            lastUpdatedAt = System.currentTimeMillis() / 1000
        } else {
            lastError = error ?: "所有数据源均不可用"
            stale = true
            consecutiveFailures++
        }
        notifyListeners()
        schedule(nextDelayMs())
    }

    /**
     * 场外定价通道：**实时源 + 慢源补字段**。
     *
     * - [Hyperliquid] 每 15 秒：价格、昨收、涨跌幅、24h 合约额、资金费率（tick 级，与网页一致）；
     * - [Coinglass] 每 180 秒：补 24h 高低、市值（它的服务端快照约 5~6 分钟粒度）。
     *
     * 实测：CoinGlass 页面显示的实时价其实就是 Hyperliquid 的 `xyz:MINIMAX`，
     * 但页面靠加密的客户端接口刷新，而 Hyperliquid 的 /info 是公开的 —— 所以主用后者。
     */
    private fun refreshOffExchangeIfDue(all: List<StockSymbol>) {
        val cgSymbols = all.filter { it.market == MarketKind.CG }
        if (cgSymbols.isEmpty()) return
        val now = System.currentTimeMillis()

        // 1) 实时源：15 秒
        if (now - lastFastOffExchangeAt >= OFF_EXCHANGE_FAST_MS) {
            lastFastOffExchangeAt = now
            try {
                val fast = Hyperliquid.quotes(cgSymbols)
                if (fast.isNotEmpty()) {
                    val prev = quotes
                    val merged = HashMap(prev)
                    fast.forEach { (k, v) ->
                        // 用慢源已有的高低/市值补全实时快照（Hyperliquid 不含这两个字段）
                        val old = prev[k]
                        merged[k] = if (old != null) {
                            v.copy(
                                high = if (v.high > 0) v.high else old.high,
                                low = if (v.low > 0) v.low else old.low,
                                totalCap = old.totalCap,
                                name = if (old.totalCap != null || old.high > 0) old.name else v.name,
                            )
                        } else {
                            v
                        }
                    }
                    quotes = merged
                    offExchangeLive = true
                }
            } catch (e: Exception) {
                log.debug("Hyperliquid 实时价刷新失败", e)
            }
        }

        // 2) 慢源：180 秒，补高低/市值（也作为实时源挂掉时的兜底）
        if (now - lastSlowOffExchangeAt >= OFF_EXCHANGE_SLOW_MS) {
            lastSlowOffExchangeAt = now
            try {
                val slow = Coinglass.quotes(cgSymbols)
                if (slow.isNotEmpty()) {
                    val prev = quotes
                    val merged = HashMap(prev)
                    slow.forEach { (k, v) ->
                        val live = prev[k]
                        merged[k] = if (live != null && live.source == QuoteSource.HYPERLIQUID) {
                            // 保留实时价，只拿慢源的高/低/市值/名称
                            live.copy(
                                high = if (v.high > 0) v.high else live.high,
                                low = if (v.low > 0) v.low else live.low,
                                totalCap = v.totalCap ?: live.totalCap,
                                name = v.name.ifBlank { live.name },
                            )
                        } else {
                            v
                        }
                    }
                    quotes = merged
                }
            } catch (e: Exception) {
                log.debug("CoinGlass 慢通道刷新失败", e)
            }
        }
    }

    private fun nextDelayMs(): Long {
        val settings = StockViewSettings.getInstance().state
        val base = if (TradingSession.isTradingNow()) {
            settings.refreshIntervalSeconds.coerceIn(1, 600)
        } else {
            settings.idleRefreshIntervalSeconds.coerceIn(5, 3600)
        }
        // 连续失败指数退避，避免把已经被限流的源继续打死
        val factor = when {
            consecutiveFailures <= 0 -> 1L
            consecutiveFailures == 1 -> 4L
            else -> Math.min(32L, 1L shl minOf(consecutiveFailures, 5))
        }
        return (base * factor).coerceAtMost(5 * 60) * 1000L
    }

    private fun notifyListeners() {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            listeners.forEach { it.onQuotesUpdated(this) }
        } else {
            app.invokeLater {
                if (!app.isDisposed) {
                    listeners.forEach { it.onQuotesUpdated(this) }
                }
            }
        }
    }

    override fun dispose() {
        stop()
        listeners.clear()
    }
}
