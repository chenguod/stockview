package com.bigfish.stockview.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 恒生行情（本机连接器）通道。
 *
 * 链路：IDEA 插件 → `mcode-tools connector call connector__hengsheng_market__*`（子进程）
 *      → 本机 MiniMax Code 桌面端（named pipe 鉴权代理）→ 恒生。
 *
 * 实测特征（2026-11-26）：
 *  - 单次调用约 3 秒（CLI 启动 + 连接器目录请求 + 调用），且目录请求经常 ECONNRESET，需要重试；
 *  - **只覆盖沪深 A 股**（SH/SZ），港股与北交所没有对应接口；
 *  - 字段与东财逐位一致（茅台 1469 / 量 3,240,000 股 / 额 47.48 亿），
 *    但额外带 asOf / isFinal / quality 标注，适合做「权威快照」；
 *  - 量是**股**、额是**元**，与东财的「手 / 元」口径不同，这里统一成股。
 *
 * 因此定位：**详情层权威源**（点开某只票时拉一次精确快照 + K 线 + 分时），
 * 而不是秒级轮询源——3 秒一轮跑不起轮询。
 */
object HengshengLocal : MarketDataProvider {

    override val source: QuoteSource = QuoteSource.HENGSHENG_LOCAL

    private const val TOOL_QUOTE = "connector__hengsheng_market__get_latest_quote"
    private const val TOOL_DAILY = "connector__hengsheng_market__get_daily_bars"
    private const val TOOL_INTRADAY = "connector__hengsheng_market__get_intraday_series"
    private const val TOOL_SEARCH = "connector__hengsheng_market__search_instruments"

    private const val CALL_TIMEOUT_SEC = 15L
    private const val MAX_PARALLEL = 6

    /** 宿主不可用（MiniMax Code 没开）时的冷却，避免每轮都白等一次超时。 */
    @Volatile
    private var hostUnavailableUntil: Long = 0L

    private val pool = Executors.newFixedThreadPool(MAX_PARALLEL) { r ->
        Thread(r, "stockview-hengsheng").apply { isDaemon = true }
    }

    /** CLI 路径：默认自动探测，允许用户覆盖。 */
    @Volatile
    var cliPath: String = locateCli()

    /** 探测过一次 CLI 是否存在；不存在就永久停用，避免每次选股都白试一次子进程。 */
    @Volatile
    private var cliProbed: Boolean = false

    @Volatile
    private var cliPresent: Boolean = false

    @Volatile
    private var disabled: Boolean = false

    fun isAvailable(): Boolean {
        if (disabled) return false
        if (System.currentTimeMillis() < hostUnavailableUntil) return false
        if (!cliProbed) {
            val candidate = java.io.File(cliPath)
            cliPresent = candidate.isFile || (cliPath.contains(java.io.File.separator) && candidate.exists())
            cliProbed = true
            if (!cliPresent) {
                // 别人的机器上没有 mcode-tools，直接永久停用（静默降级到公网源）
                disabled = true
                return false
            }
        }
        return cliPresent
    }

    /** 设置里改了 CLI 路径后重新探测。 */
    fun resetCliProbe() {
        cliProbed = false
        cliPresent = false
        disabled = false
    }

    private fun locateCli(): String {
        val candidates = listOf(
            System.getenv("USERPROFILE")?.let { "$it\\.minimax\\bin\\mcode-tools.cmd" },
            System.getenv("MINIMAX_HOME")?.let { "$it\\bin\\mcode-tools.cmd" },
        ).filterNotNull()
        candidates.firstOrNull { File(it).isFile }?.let { return it }
        // 退而求其次：扫 PATH
        val path = System.getenv("PATH")?.split(File.pathSeparator) ?: return "mcode-tools.cmd"
        path.forEach { dir ->
            val f = File(dir, "mcode-tools.cmd")
            if (f.isFile) return f.absolutePath
        }
        return "mcode-tools.cmd"
    }

    // ------------------------------------------------------------------ 行情

    override fun quotes(symbols: List<StockSymbol>): Map<String, Quote> {
        val targets = symbols.filter { it.market == MarketKind.SH || it.market == MarketKind.SZ }
        if (targets.isEmpty() || !isAvailable()) return emptyMap()

        val futures = targets.map { symbol ->
            pool.submit<Map.Entry<String, Quote>?> {
                try {
                    val payload = callTool(TOOL_QUOTE, """{"symbol":"${symbol.canonical}"}""")
                    parseQuote(symbol, payload)?.let { q ->
                        java.util.AbstractMap.SimpleEntry(q.symbol.canonical, q)
                    }
                } catch (e: Exception) {
                    if (isHostMissing(e)) markHostUnavailable()
                    null
                }
            }
        }
        val out = HashMap<String, Quote>()
        futures.forEach { f ->
            try {
                f.get(60, TimeUnit.SECONDS)?.let { out[it.key] = it.value }
            } catch (e: Exception) {
                // 单只失败不影响其它标的
            }
        }
        return out
    }

    private fun parseQuote(symbol: StockSymbol, payload: JsonValue): Quote? {
        val quote = payload["quote"] ?: return null
        val price = quote["price"]?.asDouble() ?: return null
        val volume = quote["volume"]?.asDouble() ?: 0.0
        val amount = quote["amount"]?.asDouble() ?: 0.0
        val asOf = payload["asOf"]?.asString()
        return Quote(
            symbol = symbol,
            name = symbol.code,
            price = price,
            changeAmount = quote["change"]?.asDouble() ?: 0.0,
            changePercent = quote["changePercent"]?.asDouble() ?: 0.0,
            open = quote["open"]?.asDouble() ?: 0.0,
            high = quote["high"]?.asDouble() ?: 0.0,
            low = quote["low"]?.asDouble() ?: 0.0,
            prevClose = quote["previousClose"]?.asDouble() ?: 0.0,
            volume = (volume / 100.0).toLong(), // 股 → 手，与 A 股口径一致
            amount = amount,
            turnoverRate = null,
            volumeRatio = null,
            pe = null,
            pb = null,
            totalCap = null,
            floatCap = null,
            updateTime = parseAsOf(asOf),
            source = QuoteSource.HENGSHENG_LOCAL,
        )
    }

    private fun parseAsOf(asOf: String?): Long {
        if (asOf.isNullOrBlank()) return 0L
        return try {
            java.time.OffsetDateTime.parse(asOf).toEpochSecond()
        } catch (e: Exception) {
            0L
        }
    }

    // -------------------------------------------------------------------- K线

    override fun kline(symbol: StockSymbol, klt: Int, fq: Int, limit: Int): List<Candle> {
        if (!isAOnly(symbol) || !isAvailable()) return emptyList()
        val end = LocalDate.now()
        val start = end.minusDays(if (klt == 101) 400 else 1200)
        val adjustment = when (fq) {
            1 -> "forward"
            2 -> "backward"
            else -> "none"
        }
        val args = """{"symbol":"${symbol.canonical}","startDate":"$start","endDate":"$end","adjustment":"$adjustment"}"""
        val payload = callTool(TOOL_DAILY, args)
        val bars = payload["bars"] ?: payload["items"] ?: payload["series"] ?: return emptyList()
        val rows = bars.asArr()
        if (rows.isEmpty()) return emptyList()
        return rows.mapNotNull { row ->
            val o = row.asObj() ?: return@mapNotNull null
            val date = o["date"]?.asString() ?: o["tradingDate"]?.asString() ?: return@mapNotNull null
            Candle(
                date = date,
                open = o["open"]?.asDouble() ?: 0.0,
                close = o["close"]?.asDouble() ?: 0.0,
                high = o["high"]?.asDouble() ?: 0.0,
                low = o["low"]?.asDouble() ?: 0.0,
                volume = (o["volume"]?.asDouble() ?: 0.0) / 100.0,
                amount = o["amount"]?.asDouble() ?: 0.0,
                amplitude = 0.0,
                changePercent = 0.0,
                changeAmount = 0.0,
                turnoverRate = null,
            )
        }.takeLast(limit)
    }

    // -------------------------------------------------------------------- 分时

    override fun trends(symbol: StockSymbol): List<TrendPoint> {
        if (!isAOnly(symbol) || !isAvailable()) return emptyList()
        val today = LocalDate.now().toString()
        val args = """{"symbol":"${symbol.canonical}","tradingDate":"$today","intervalMinutes":1}"""
        val payload = callTool(TOOL_INTRADAY, args)
        val rows = payload["points"]?.asArr() ?: payload["items"]?.asArr() ?: payload["series"]?.asArr() ?: return emptyList()
        return rows.mapNotNull { row ->
            val o = row.asObj() ?: return@mapNotNull null
            val time = o["time"]?.asString() ?: o["timestamp"]?.asString() ?: return@mapNotNull null
            TrendPoint(
                time = time.substringAfter(' ').take(5),
                price = o["price"]?.asDouble() ?: o["close"]?.asDouble() ?: 0.0,
                avgPrice = o["avgPrice"]?.asDouble() ?: o["vwap"]?.asDouble() ?: 0.0,
                volume = o["volume"]?.asDouble() ?: 0.0,
                amount = o["amount"]?.asDouble() ?: 0.0,
            )
        }
    }

    // -------------------------------------------------------------------- 搜索

    override fun search(query: String, limit: Int): List<SearchHit> {
        if (!isAvailable()) return emptyList()
        val args = """{"query":"${query.replace("\"", "\\\"")}","limit":${limit.coerceAtMost(20)}}"""
        val payload = callTool(TOOL_SEARCH, args)
        val items = payload["items"]?.asArr() ?: return emptyList()
        return items.mapNotNull { item ->
            val o = item.asObj() ?: return@mapNotNull null
            val sym = o["symbol"]?.asString() ?: return@mapNotNull null
            val market = if (sym.endsWith(".SH")) MarketKind.SH else MarketKind.SZ
            val code = sym.substringBefore('.').padStart(6, '0')
            SearchHit(
                symbol = StockSymbol(code, market),
                name = o["shortName"]?.asString() ?: code,
                pinyin = "",
                typeName = "A股",
                marketLabel = market.label,
            )
        }
    }

    // ------------------------------------------------------------------ 底层调用

    /**
     * 调用一次连接器工具并返回解析后的 JSON 主体。
     *
     * CLI 输出形如 `[{"type":"text","text":"{...}"}]`，真正的 JSON 被包在 text 里，需要二次解析。
     */
    private fun callTool(tool: String, argsJson: String): JsonValue {
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                return callToolOnce(tool, argsJson)
            } catch (e: IOException) {
                lastError = e
                val text = e.message.orEmpty()
                // 连接器目录请求经常被 ECONNRESET，重试即可；超时太贵，不重试。
                val retryable = text.contains("ECONNRESET") ||
                    text.contains("Network request failed") ||
                    text.contains("fetch failed")
                if (!retryable || attempt == 2) throw e
                Thread.sleep(1200L * (attempt + 1))
            }
        }
        throw lastError ?: IOException("恒生连接器调用失败")
    }

    private fun callToolOnce(tool: String, argsJson: String): JsonValue {
        val dir = Files.createTempDirectory("stockview-hs")
        try {
            val argsFile = dir.resolve("args.json")
            // 必须无 BOM，否则 CLI 报 "Connector arguments must be valid JSON"
            Files.write(argsFile, argsJson.toByteArray(StandardCharsets.UTF_8))
            val argsPath = argsFile.toString().replace('\\', '/')

            val command = "\"$cliPath\" connector call $tool --args-file \"$argsPath\""
            val proc = ProcessBuilder("cmd.exe", "/c", command)
                .redirectErrorStream(false)
                .start()

            val buffer = ByteArrayOutputStream()
            val reader = Thread {
                try {
                    proc.inputStream.copyTo(buffer)
                } catch (e: Exception) {
                    // 进程被杀时忽略
                }
            }
            reader.isDaemon = true
            reader.start()

            if (!proc.waitFor(CALL_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                proc.destroyForcibly()
                throw IOException("恒生连接器调用超时（${CALL_TIMEOUT_SEC}s）")
            }
            reader.join(1500)

            val stdout = String(buffer.toByteArray(), StandardCharsets.UTF_8)
            if (stdout.isBlank()) {
                val stderr = try {
                    String(proc.errorStream.readBytes(), StandardCharsets.UTF_8)
                } catch (e: Exception) {
                    ""
                }
                throw IOException(stderr.ifBlank { "恒生连接器无输出" })
            }
            return unwrap(stdout)
        } finally {
            try {
                dir.toFile().deleteRecursively()
            } catch (e: Exception) {
                // 临时目录清理失败无所谓
            }
        }
    }

    /** 拆掉 MCP 的 content 包装，取出真正的 JSON 主体。 */
    private fun unwrap(stdout: String): JsonValue {
        val trimmed = stdout.trim()
        val root = try {
            JsonValue.parse(trimmed)
        } catch (e: Exception) {
            throw IOException("恒生连接器返回不是合法 JSON：${trimmed.take(160)}")
        }
        val arr = root.asArr()
        if (arr.isNotEmpty()) {
            val first = arr.first().asObj()
            val text = first?.get("text")?.asString()
            if (!text.isNullOrBlank()) {
                return try {
                    JsonValue.parse(text)
                } catch (e: Exception) {
                    throw IOException("恒生连接器返回体解析失败：${text.take(160)}")
                }
            }
        }
        return root
    }

    private fun isHostMissing(e: Exception): Boolean {
        val text = (e.message ?: "") + (e.cause?.message ?: "")
        return text.contains("cli_not_found", true) ||
            text.contains("host", true) && text.contains("ready", true) ||
            text.contains("未启动", true) ||
            text.contains("not ready", true)
    }

    private fun markHostUnavailable() {
        hostUnavailableUntil = System.currentTimeMillis() + 2 * 60 * 1000L
    }

    private fun isAOnly(symbol: StockSymbol): Boolean =
        symbol.market == MarketKind.SH || symbol.market == MarketKind.SZ
}
