package com.bigfish.stockview.core

import java.net.URLEncoder
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 腾讯财经通道（备用源）。
 *
 * 定位：**东财被限流时的活路**。2026-11-26 实测东财对同一 IP 连续高频请求会直接断连，
 * 腾讯在同一个网络环境下始终可用。
 *
 * 与东财的差异：
 *  - 港股延迟约 15~25 分钟（东财是实时），所以它只做兜底，不做首选；
 *  - 不覆盖北交所；
 *  - 行情返回是 GBK 编码，需要按 GBK 解码。
 */
object Tencent : MarketDataProvider {

    override val source: QuoteSource = QuoteSource.TENCENT

    private const val QUOTE_URL = "https://qt.gtimg.cn/q="
    private const val KLINE_URL = "https://web.ifzq.gtimg.cn/appstock/app/fqkline/get?param="
    private const val MKLINE_URL = "https://ifzq.gtimg.cn/appstock/app/kline/mkline?param="
    private const val MINUTE_URL = "https://ifzq.gtimg.cn/appstock/app/minute/query?code="
    private const val SEARCH_URL = "https://smartbox.gtimg.cn/s3/?t=all&q="

    private const val REFERER = "https://gu.qq.com/"

    private val ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    // ------------------------------------------------------------------ 行情

    override fun quotes(symbols: List<StockSymbol>): Map<String, Quote> {
        // 腾讯不支持北交所
        val supported = symbols.filter { it.market != MarketKind.BJ }
        if (supported.isEmpty()) return emptyMap()

        val result = HashMap<String, Quote>()
        val keyByCode = supported.associateBy { it.tencentCode }
        supported.distinctBy { it.tencentCode }.chunked(50).forEach { chunk ->
            val codes = chunk.joinToString(",") { it.tencentCode }
            val text = Http.get(QUOTE_URL + codes, Http.GBK, referer = REFERER)
            parseQuotes(text, keyByCode).forEach { quote ->
                result[quote.symbol.canonical] = quote
            }
        }
        return result
    }

    /**
     * 按代码精确反查（行情库直查，绕开搜索索引）。
     *
     * 腾讯的 smartbox 索引对新股/新代码会有滞后，而行情库是实时的：
     * 代码有效返回 Quote，代码不存在时腾讯返回 `v_pv_none_match`。
     */
    fun lookupByCode(symbol: StockSymbol): Quote? {
        val text = try {
            Http.get(QUOTE_URL + symbol.tencentCode, Http.GBK, referer = REFERER)
        } catch (e: Exception) {
            return null
        }
        if (text.contains("none_match")) return null
        return parseQuotes(text, mapOf(symbol.tencentCode to symbol))
            .firstOrNull { it.symbol.canonical == symbol.canonical }
    }

    private fun parseQuotes(text: String, keyByCode: Map<String, StockSymbol>): List<Quote> {
        val out = ArrayList<Quote>()
        val regex = Regex("""v_([a-z]{2}\d{5,6}|[a-z]{2}[A-Z]+)="([^"]*)"""")
        regex.findAll(text).forEach { match ->
            val code = match.groupValues[1]
            val fields = match.groupValues[2].split("~")
            if (fields.size < 46) return@forEach

            fun num(index: Int): Double? = fields.getOrNull(index)?.trim()?.toDoubleOrNull()

            // 优先用请求时的 symbol，保证「请求的键」和「返回的键」一致
            val symbol = keyByCode[code] ?: run {
                val market = when {
                    code.startsWith("hk") -> MarketKind.HK
                    code.startsWith("sh") -> MarketKind.SH
                    code.startsWith("bj") -> MarketKind.BJ
                    code.startsWith("sz") -> MarketKind.SZ
                    else -> return@forEach
                }
                StockSymbol(fields.getOrNull(2)?.trim().orEmpty().ifEmpty { code.drop(2) }, market)
            }

            val price = num(3) ?: return@forEach
            val prevClose = num(4) ?: 0.0
            val change = num(31) ?: 0.0
            val changePercent = num(32) ?: 0.0
            val isHk = symbol.market == MarketKind.HK

            // 成交额：A 股是万元，港股是元
            val amount = num(37)?.let { if (isHk) it else it * 10_000.0 } ?: 0.0
            // 市值：亿（指数没有市值，这里会是 0）
            val floatCap = num(44)?.times(100_000_000.0)
            val totalCap = num(45)?.times(100_000_000.0)

            out.add(
                Quote(
                    symbol = symbol,
                    name = unescapeUnicode(fields.getOrNull(1)?.trim().orEmpty()).ifEmpty { symbol.code },
                    price = price,
                    changeAmount = change,
                    changePercent = changePercent,
                    open = num(5) ?: 0.0,
                    high = num(33) ?: 0.0,
                    low = num(34) ?: 0.0,
                    prevClose = prevClose,
                    volume = num(6)?.toLong() ?: 0L,
                    amount = amount,
                    turnoverRate = num(38),
                    volumeRatio = null,
                    pe = num(39),
                    pb = num(46),
                    totalCap = totalCap,
                    floatCap = floatCap,
                    updateTime = parseTime(fields.getOrNull(30)),
                    source = QuoteSource.TENCENT,
                )
            )
        }
        return out
    }

    /** A 股时间是 yyyyMMddHHmmss，港股是 yyyy/MM/dd HH:mm:ss。 */
    private fun parseTime(raw: String?): Long {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return 0L
        val parsed = try {
            when {
                text.length == 14 && text.all { it.isDigit() } -> {
                    LocalDateTime.of(
                        text.substring(0, 4).toInt(),
                        text.substring(4, 6).toInt(),
                        text.substring(6, 8).toInt(),
                        text.substring(8, 10).toInt(),
                        text.substring(10, 12).toInt(),
                        text.substring(12, 14).toInt(),
                    )
                }
                text.contains('/') -> {
                    val datePart = text.substringBefore(' ').replace('/', '-')
                    val timePart = text.substringAfter(' ').take(8)
                    LocalDateTime.of(
                        datePart.substring(0, 4).toInt(),
                        datePart.substring(5, 7).toInt(),
                        datePart.substring(8, 10).toInt(),
                        timePart.substring(0, 2).toInt(),
                        timePart.substring(3, 5).toInt(),
                        timePart.substring(6, 8).toInt(),
                    )
                }
                else -> null
            }
        } catch (e: Exception) {
            null
        } ?: return 0L
        return parsed.atZone(ZONE).toEpochSecond()
    }

    // -------------------------------------------------------------------- K线

    override fun kline(symbol: StockSymbol, klt: Int, fq: Int, limit: Int): List<Candle> {
        if (symbol.market == MarketKind.BJ) return emptyList()
        return if (klt == 101 || klt == 102) {
            val fqParam = when (fq) {
                1 -> "qfq"
                2 -> "hfq"
                else -> ""
            }
            val url = "$KLINE_URL${symbol.tencentCode},${if (klt == 101) "day" else "week"},,,$limit,$fqParam"
            val json = JsonValue.parse(Http.get(url, referer = REFERER))
            val node = json["data"]?.get(symbol.tencentCode)
            // 不复权 -> day，前复权 -> qfqday，后复权 -> hfqday（不同标的返回的 key 不一致，都兜一遍）
            val rows = node?.get("qfqday")?.asArr()
                ?: node?.get("day")?.asArr()
                ?: node?.get("hfqday")?.asArr()
                ?: emptyList()
            rows.mapNotNull { row ->
                val parts = (row as? JsonValue.Arr)?.items?.map { it.asString() ?: "" } ?: return@mapNotNull null
                if (parts.size < 6) return@mapNotNull null
                Candle(
                    date = parts[0],
                    open = parts[1].toDoubleOrNull() ?: 0.0,
                    close = parts[2].toDoubleOrNull() ?: 0.0,
                    high = parts[3].toDoubleOrNull() ?: 0.0,
                    low = parts[4].toDoubleOrNull() ?: 0.0,
                    volume = parts[5].toDoubleOrNull() ?: 0.0,
                    amount = 0.0,
                    amplitude = 0.0,
                    changePercent = 0.0,
                    changeAmount = 0.0,
                    turnoverRate = null,
                )
            }.takeLast(limit)
        } else {
            val period = when (klt) {
                5 -> "m5"
                15 -> "m15"
                30 -> "m30"
                60 -> "m60"
                else -> "m5"
            }
            val url = "$MKLINE_URL${symbol.tencentCode},$period,,$limit"
            val json = JsonValue.parse(Http.get(url, referer = REFERER))
            val rows = json["data"]?.get(symbol.tencentCode)?.get(period)?.asArr() ?: emptyList()
            rows.mapNotNull { row ->
                val parts = (row as? JsonValue.Arr)?.items?.map { it.asString() ?: "" } ?: return@mapNotNull null
                if (parts.size < 6) return@mapNotNull null
                Candle(
                    date = parts[0],
                    open = parts[1].toDoubleOrNull() ?: 0.0,
                    close = parts[2].toDoubleOrNull() ?: 0.0,
                    high = parts[3].toDoubleOrNull() ?: 0.0,
                    low = parts[4].toDoubleOrNull() ?: 0.0,
                    volume = parts[5].toDoubleOrNull() ?: 0.0,
                    amount = 0.0,
                    amplitude = 0.0,
                    changePercent = 0.0,
                    changeAmount = 0.0,
                    turnoverRate = null,
                )
            }.takeLast(limit)
        }
    }

    // -------------------------------------------------------------------- 分时

    override fun trends(symbol: StockSymbol): List<TrendPoint> {
        if (symbol.market == MarketKind.BJ) return emptyList()
        val url = "$MINUTE_URL${symbol.tencentCode}"
        val json = JsonValue.parse(Http.get(url, referer = REFERER))
        val rows = json["data"]?.get(symbol.tencentCode)?.get("data")?.get("data")?.asArr() ?: return emptyList()

        val parsed = rows.mapNotNull { row ->
            val text = row.asString() ?: return@mapNotNull null
            val parts = text.trim().split(Regex("\\s+"))
            if (parts.size < 4) return@mapNotNull null
            val hhmm = parts[0]
            val price = parts[1].toDoubleOrNull() ?: return@mapNotNull null
            val cumVolume = parts[2].toDoubleOrNull() ?: 0.0
            val cumAmount = parts[3].toDoubleOrNull() ?: 0.0
            val time = if (hhmm.length == 4) "${hhmm.substring(0, 2)}:${hhmm.substring(2, 4)}" else hhmm
            Triple(time, price, cumVolume to cumAmount)
        }

        val shareFactor = if (symbol.market == MarketKind.HK) 1.0 else 100.0
        val out = ArrayList<TrendPoint>(parsed.size)
        var prevVolume = 0.0
        var prevAmount = 0.0
        parsed.forEach { (time, price, cum) ->
            val volume = (cum.first - prevVolume).coerceAtLeast(0.0)
            val amount = (cum.second - prevAmount).coerceAtLeast(0.0)
            prevVolume = cum.first
            prevAmount = cum.second
            val cumShares = cum.first * shareFactor
            val avg = if (cumShares > 0) cum.second / cumShares else price
            out.add(TrendPoint(time = time, price = price, avgPrice = avg, volume = volume, amount = amount))
        }
        return out
    }

    // -------------------------------------------------------------------- 搜索

    override fun search(query: String, limit: Int): List<SearchHit> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val text = Http.get(SEARCH_URL + encoded, referer = REFERER)
        val body = text.substringAfter("v_hint=\"").substringBefore('"')
        if (body.isEmpty()) return emptyList()
        return body.split("^").mapNotNull { record ->
            val parts = record.split("~")
            if (parts.size < 5) return@mapNotNull null
            val marketToken = parts[0].lowercase()
            val type = parts[4]
            val code = parts[1].trim()
            if (code.isEmpty()) return@mapNotNull null

            // 腾讯的类型：GP-A/GP = 股票，ETF = 场内基金，ZS = 指数，LOF/QDII/LOF/QDII-LOF = 场外/场内基金，
            // KJ = 开放式基金（没有实时行情，排除）。
            val isIndex = type.startsWith("ZS")
            val isEtfOrFund = type.startsWith("ETF") || type.contains("LOF") || type.contains("QDII") ||
                type.startsWith("JJ") || type.startsWith("KJ")
            val isStock = type.startsWith("GP")
            if (!isIndex && !isEtfOrFund && !isStock) return@mapNotNull null
            // 开放式基金（KJ）在腾讯没有实时行情，加进去也只能显示空白
            if (type.startsWith("KJ") || marketToken == "jj") return@mapNotNull null

            val market = when {
                // 指数优先判市场：us + ZS = 海外指数，hk + ZS = 港股指数，
                // sh/sz + ZS = 沪深指数（统一成 IDX，避免 000001.SH 与预设的 000001.IDX 撞键）
                isIndex && marketToken == "us" -> MarketKind.IDX_GL
                isIndex && marketToken == "hk" -> MarketKind.IDX_HK
                isIndex && (marketToken == "sh" || marketToken == "sz") -> MarketKind.IDX
                marketToken == "sh" -> MarketKind.SH
                marketToken == "sz" -> MarketKind.SZ
                marketToken == "bj" -> MarketKind.BJ
                marketToken == "hk" -> MarketKind.HK
                else -> return@mapNotNull null
            }
            // 港股指数 / 海外指数的代码是字母（HSI / IXIC / DJI），不做补零
            val normalized = when {
                market == MarketKind.HK -> code.padStart(5, '0')
                market == MarketKind.IDX_HK || market == MarketKind.IDX_GL -> code.uppercase().removePrefix(".")
                else -> code.padStart(6, '0')
            }
            SearchHit(
                symbol = StockSymbol(normalized, market),
                name = unescapeUnicode(parts[2].trim()),
                pinyin = parts[3].trim(),
                typeName = when {
                    isIndex -> "指数"
                    isEtfOrFund -> "基金"
                    else -> "股票"
                },
                marketLabel = if (isIndex) "指数" else market.label,
            )
        }.distinctBy { it.symbol.canonical + it.name }.take(limit)
    }
}
