package com.bigfish.stockview.core

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.Alarm
import com.bigfish.stockview.settings.StockViewSettings
import com.bigfish.stockview.settings.WatchGroup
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

    fun interface QuoteListener {
        fun onQuotesUpdated(service: QuoteService)
    }

    private companion object {
        /** 搜索的整体时间预算（毫秒），超时就用已经回来的结果。 */
        const val SEARCH_BUDGET_MS = 3_500L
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
     * 老用户升级不会被打扰：分组里已有标的就只标记 seeded。
     */
    private fun ensureSeeded() {
        val state = StockViewSettings.getInstance().state
        ensureWatchlist()
        if (state.seeded) return
        state.seeded = true
        val group = state.groups.firstOrNull { it.name == state.activeGroup } ?: return
        if (state.groups.size == 1 && group.symbols.isEmpty()) {
            group.symbols = StockSymbol.DEFAULT_WATCHLIST.map { it.canonical }.toMutableList()
        }
    }

    /**
     * 保证自选股分组状态可用（幂等）：
     *  - 旧版只有扁平 symbols 时迁移进默认分组「自选」；
     *  - 分组/固定列表去掉无效代码、去重、统一「固定在前」；
     *  - 当前分组名指向一个存在的分组。
     */
    private fun ensureWatchlist() {
        val state = StockViewSettings.getInstance().state
        Watchlist.migrateLegacy(state.groups, state.symbols)
        Watchlist.normalizeAll(state.groups, state.pinned)
        if (state.groups.none { it.name == state.activeGroup }) {
            state.activeGroup = state.groups.first().name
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

    // ------------------------------------------------------------ 自选股/分组

    /** 当前分组（按显示顺序：固定的在前）。 */
    fun symbols(): List<StockSymbol> {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        return Watchlist.displaySymbols(activeGroupOf(state), state.pinned)
    }

    /** 所有分组的标的并集（轮询用；切分组后不用重新等行情）。 */
    fun allWatchSymbols(): List<StockSymbol> {
        ensureWatchlist()
        return Watchlist.allSymbols(StockViewSettings.getInstance().state.groups)
    }

    fun groups(): List<WatchGroup> {
        ensureWatchlist()
        return StockViewSettings.getInstance().state.groups.toList()
    }

    fun activeGroupName(): String {
        ensureWatchlist()
        return StockViewSettings.getInstance().state.activeGroup
    }

    /** 已固定的 canonical 代码集合（界面打 ★ 用）。 */
    fun pinnedSymbols(): Set<String> {
        ensureWatchlist()
        return StockViewSettings.getInstance().state.pinned.toSet()
    }

    fun isPinned(symbol: StockSymbol): Boolean = symbol.canonical in pinnedSymbols()

    private fun activeGroupOf(state: StockViewSettings.State): WatchGroup =
        state.groups.firstOrNull { it.name == state.activeGroup } ?: state.groups.first()

    private fun activeGroup(): WatchGroup = activeGroupOf(StockViewSettings.getInstance().state)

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

    /**
     * 自选股/分组发生变更后的统一收尾。
     *
     * [watchSetChanged] = true 表示轮询集合变了（增删/删组）：清掉不再关注的缓存并立刻拉一次；
     * false 表示只是排序/固定/切换分组/改名：通知界面重画即可，不用打接口。
     */
    private fun commit(watchSetChanged: Boolean) {
        if (watchSetChanged) {
            val alive = allWatchSymbols().map { it.canonical }.toSet()
            quotes = quotes.filterKeys { it in alive }
            refreshNow()
        }
        notifyListeners()
    }

    /** 添加自选股到当前分组。已在该分组里返回 false。 */
    fun addSymbol(symbol: StockSymbol): Boolean {
        ensureWatchlist()
        if (!Watchlist.addToGroup(activeGroup(), symbol.canonical)) return false
        commit(watchSetChanged = true)
        return true
    }

    /** 从当前分组移除一只标的（其它分组里的副本不受影响）。 */
    fun removeSymbol(symbol: StockSymbol) {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        if (!Watchlist.removeFromGroup(activeGroup(), symbol.canonical)) return
        Watchlist.normalizeAll(state.groups, state.pinned)
        commit(watchSetChanged = true)
    }

    /** 切换到指定分组（不触发网络请求）。 */
    fun setActiveGroup(name: String) {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        if (state.activeGroup == name || state.groups.none { it.name == name }) return
        state.activeGroup = name
        notifyListeners()
    }

    /** 固定到组内最顶部。 */
    fun pinSymbol(symbol: StockSymbol): Boolean {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        val changed = Watchlist.pin(activeGroup(), state.pinned, symbol.canonical)
        if (changed) commit(watchSetChanged = false)
        return changed
    }

    /** 取消固定（落在未固定区的最顶部）。 */
    fun unpinSymbol(symbol: StockSymbol): Boolean {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        val changed = Watchlist.unpin(activeGroup(), state.pinned, symbol.canonical)
        if (changed) commit(watchSetChanged = false)
        return changed
    }

    /** 切换固定状态，返回切换后是否处于固定状态。 */
    fun togglePin(symbol: StockSymbol): Boolean =
        if (isPinned(symbol)) {
            unpinSymbol(symbol)
            false
        } else {
            pinSymbol(symbol)
            true
        }

    fun moveUp(symbol: StockSymbol): Boolean = reorder { Watchlist.moveUp(it, pinned(), symbol.canonical) }

    fun moveDown(symbol: StockSymbol): Boolean = reorder { Watchlist.moveDown(it, pinned(), symbol.canonical) }

    fun moveToTop(symbol: StockSymbol): Boolean = reorder { Watchlist.moveToTop(it, pinned(), symbol.canonical) }

    fun moveToBottom(symbol: StockSymbol): Boolean = reorder { Watchlist.moveToBottom(it, pinned(), symbol.canonical) }

    private fun pinned(): List<String> = StockViewSettings.getInstance().state.pinned

    private fun reorder(block: (WatchGroup) -> Boolean): Boolean {
        ensureWatchlist()
        val changed = block(activeGroup())
        if (changed) commit(watchSetChanged = false)
        return changed
    }

    /** 把一只标的移到指定分组（从当前分组移除，加入目标分组）。 */
    fun moveToGroup(symbol: StockSymbol, targetGroup: String): Boolean {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        if (!Watchlist.moveToGroup(state.groups, state.activeGroup, targetGroup, symbol.canonical)) return false
        Watchlist.normalizeAll(state.groups, state.pinned)
        commit(watchSetChanged = false)
        return true
    }

    /** 新建分组并切过去。返回是否成功（空名/重名失败）。 */
    fun createGroup(name: String): Boolean {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        if (!Watchlist.createGroup(state.groups, name)) return false
        state.activeGroup = name.trim()
        notifyListeners()
        return true
    }

    /** 重命名分组。分组名在状态里是唯一键。 */
    fun renameGroup(oldName: String, newName: String): Boolean {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        if (!Watchlist.renameGroup(state.groups, oldName, newName)) return false
        if (state.activeGroup == oldName) state.activeGroup = newName.trim()
        notifyListeners()
        return true
    }

    /** 删除分组（连同组内标的）。至少保留一个分组。 */
    fun deleteGroup(name: String): Boolean {
        ensureWatchlist()
        val state = StockViewSettings.getInstance().state
        if (!Watchlist.deleteGroup(state.groups, name)) return false
        if (state.activeGroup == name) state.activeGroup = state.groups.first().name
        Watchlist.normalizeAll(state.groups, state.pinned)
        commit(watchSetChanged = true)
        return true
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
        // 轮询所有分组的并集：切分组时行情是现成的，不用重新等一轮
        val symbols = allWatchSymbols()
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
