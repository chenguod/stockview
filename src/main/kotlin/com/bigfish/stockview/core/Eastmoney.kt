package com.bigfish.stockview.core

import java.net.URLEncoder

/**
 * 东方财富行情接口封装。
 *
 * 选它的原因（2026-11-26 本机实测）：
 *  - A股 / 港股 / 北交所一次批量返回，港股是**实时**（分时数据点与本机时钟一致）；
 *  - 免 key、免登录，纯公网 GET；
 *  - 自带日K / 分时 / 搜索。
 *
 * 已知坑：
 *  - 必须带 `ut` 常量参数，否则服务端直接断开连接；
 *  - 该域名偶发「连接被意外关闭」，调用层必须重试；
 *  - 缺失数值用字符串 "-" 表示，不能当 0。
 */
object Eastmoney : MarketDataProvider {

    override val source: QuoteSource = QuoteSource.EASTMONEY

    const val UT = "fa5fd1943c7b386f172d6893dbfba10b"
    private const val SEARCH_TOKEN = "D43BF722C8E33BDC906FB84D85E326E8"

    private const val PUSH2 = "https://push2.eastmoney.com/api/qt/ulist.np/get"
    private const val PUSH2_HIS = "https://push2his.eastmoney.com/api/qt/stock/kline/get"
    private const val TRENDS2 = "https://push2his.eastmoney.com/api/qt/stock/trends2/get"
    private const val SUGGEST = "https://searchapi.eastmoney.com/api/suggest/get"

    private const val QUOTE_FIELDS =
        "f1,f2,f3,f4,f5,f6,f8,f9,f10,f12,f13,f14,f15,f16,f17,f18,f20,f21,f23,f114,f115,f124"

    private const val KLINE_FIELDS1 = "f1,f2,f3,f4,f5,f6"
    private const val KLINE_FIELDS2 = "f51,f52,f53,f54,f55,f56,f57,f58,f59,f60,f61"

    private const val REFERER = "https://quote.eastmoney.com/"

    /** 批量行情，一次最多 60 个 secid。 */
    override fun quotes(symbols: List<StockSymbol>): Map<String, Quote> {
        if (symbols.isEmpty()) return emptyMap()
        val result = HashMap<String, Quote>()
        val failed = ArrayList<StockSymbol>()
        // secid -> 请求方用的 canonical，保证返回结果按「请求的键」对齐
        // （例：000001 指数是 1.000001、平安银行是 0.000001，光看返回的 f12/f13 会判错市场）
        val keyBySecId = symbols.associateBy { it.emSecId }
        symbols.distinctBy { it.emSecId }.chunked(60).forEach { chunk ->
            val secids = chunk.joinToString(",") { it.emSecId }
            val url = "$PUSH2?ut=$UT&fltt=2&invt=2&fields=$QUOTE_FIELDS&secids=$secids"
            try {
                val json = JsonValue.parse(Http.get(url, referer = REFERER))
                val diff = json["data"]?.get("diff")
                val list = when (diff) {
                    is JsonValue.Arr -> diff.items
                    is JsonValue.Obj -> listOf(diff)
                    else -> emptyList()
                }
                list.forEach itemLoop@{ item ->
                    val quote = parseQuote(item, keyBySecId) ?: return@itemLoop
                    result[quote.symbol.canonical] = quote
                }
                chunk.forEach { s -> if (!result.containsKey(s.canonical)) failed.add(s) }
            } catch (e: Exception) {
                // 快照接口被限流 → 整批转兜底
                failed.addAll(chunk)
            }
        }
        // 兜底：快照接口(push2)被限流时，用同厂商的**分时接口**(push2his)取实时价。
        // 两个是不同域名，但实测限流是 IP 级的，两者可能一起挂 —— 兜底只覆盖短窗口。
        failed.forEach { symbol ->
            val quote = snapshotViaTrends(symbol) ?: return@forEach
            result[quote.symbol.canonical] = quote
        }
        return result
    }

    /**
     * 用分时序列末根 bar 拼出一份实时快照。
     *
     * 适用场景：push2 快照接口对同一 IP 高频请求会断连，而 push2his 分时接口不受影响。
     * 分时最后一根 bar 就是当前成交价（1 分钟内），preClose 给出昨收。
     */
    fun snapshotViaTrends(symbol: StockSymbol): Quote? {
        val url = "$TRENDS2?secid=${symbol.emSecId}&ut=$UT&fields1=f1,f2,f3,f4,f5,f6,f7,f8" +
            "&fields2=f51,f52,f53,f54,f55,f56,f57,f58&iscr=0&ndays=1"
        val payload = try {
            JsonValue.parse(Http.get(url, referer = REFERER))
        } catch (e: Exception) {
            return null
        }
        val data = payload["data"] ?: return null
        val trends = data["trends"]?.asArr() ?: return null
        if (trends.isEmpty()) return null

        val bars = trends.mapNotNull { it.asString()?.split(",") }.filter { it.size >= 8 }
        if (bars.isEmpty()) return null
        val last = bars.last()
        val price = last[1].toDoubleOrNull() ?: return null
        val prevClose = data["preClose"]?.asDouble() ?: return null
        val open = bars.first().getOrNull(1)?.toDoubleOrNull() ?: price
        var high = price
        var low = price
        bars.forEach { b ->
            val c = b.getOrNull(1)?.toDoubleOrNull() ?: return@forEach
            if (c > high) high = c
            if (c < low) low = c
        }
        // 成交量口径：A 股是手、港股是股，与 Quote.volumeUnit 一致
        val volume = last.getOrNull(5)?.toDoubleOrNull() ?: 0.0
        val amount = last.getOrNull(6)?.toDoubleOrNull() ?: 0.0
        val updateTime = parseBarTime(last.getOrNull(0))
        return Quote(
            symbol = symbol,
            name = data["name"]?.asString() ?: symbol.code,
            price = price,
            changeAmount = price - prevClose,
            changePercent = if (prevClose > 0) (price - prevClose) / prevClose * 100.0 else 0.0,
            open = open,
            high = high,
            low = low,
            prevClose = prevClose,
            volume = volume.toLong(),
            amount = amount,
            turnoverRate = null,
            volumeRatio = null,
            pe = null,
            pb = null,
            totalCap = null,
            floatCap = null,
            updateTime = updateTime,
            source = QuoteSource.EASTMONEY,
        )
    }

    /** 分时 bar 的时间字段是 "yyyy-MM-dd HH:mm"（北京时间）。 */
    private fun parseBarTime(raw: String?): Long {
        val text = raw?.trim().orEmpty()
        if (text.length < 16) return 0L
        return try {
            java.time.LocalDateTime
                .parse(text.substring(0, 16).replace(' ', 'T'))
                .atZone(java.time.ZoneId.of("Asia/Shanghai"))
                .toEpochSecond()
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * 按代码精确反查（行情库直查，绕开搜索索引）。
     * 东财的批量行情接口会带上名称 f14，新代码也能查到。
     */
    fun lookupByCode(symbol: StockSymbol): Quote? = quotes(listOf(symbol))[symbol.canonical]

    private fun parseQuote(item: JsonValue, keyBySecId: Map<String, StockSymbol>): Quote? {
        val code = item["f12"]?.asString() ?: return null
        val emMarket = item["f13"]?.asInt() ?: return null
        // 优先按「请求时的 secid」对齐；没有就用返回值推断
        // （000001 在 f13=1 时是上证指数，在 f13=0 时是平安银行，只看返回值容易判错）
        val symbol = keyBySecId["$emMarket.$code"] ?: StockSymbol(code, MarketKind.byEmMarket(emMarket, code))
        val price = item["f2"]?.numOrNull() ?: return null
        return Quote(
            symbol = symbol,
            name = item["f14"]?.asString() ?: code,
            price = price,
            changeAmount = item["f4"]?.numOrNull() ?: 0.0,
            changePercent = item["f3"]?.numOrNull() ?: 0.0,
            open = item["f17"]?.numOrNull() ?: 0.0,
            high = item["f15"]?.numOrNull() ?: 0.0,
            low = item["f16"]?.numOrNull() ?: 0.0,
            prevClose = item["f18"]?.numOrNull() ?: 0.0,
            volume = item["f5"]?.asLong() ?: 0L,
            amount = item["f6"]?.numOrNull() ?: 0.0,
            turnoverRate = item["f8"]?.numOrNull(),
            volumeRatio = item["f10"]?.numOrNull(),
            pe = item["f9"]?.numOrNull(),
            pb = item["f23"]?.numOrNull(),
            totalCap = item["f20"]?.numOrNull(),
            floatCap = item["f21"]?.numOrNull(),
            updateTime = item["f124"]?.asLong() ?: 0L,
            source = QuoteSource.EASTMONEY,
        )
    }

    /**
     * K 线。
     *
     * @param klt 5/15/30/60 分钟，101 日，102 周，103 月
     * @param fqt 0 不复权，1 前复权，2 后复权
     */
    override fun kline(symbol: StockSymbol, klt: Int, fq: Int, limit: Int): List<Candle> {
        val url = "$PUSH2_HIS?secid=${symbol.emSecId}&ut=$UT&klt=$klt&fqt=$fq&lmt=$limit" +
            "&end=20500101&fields1=$KLINE_FIELDS1&fields2=$KLINE_FIELDS2"
        val json = JsonValue.parse(Http.get(url, referer = REFERER))
        val klines = json["data"]?.get("klines")?.asArr() ?: return emptyList()
        return klines.mapNotNull { line ->
            val parts = line.asString()?.split(",") ?: return@mapNotNull null
            if (parts.size < 11) return@mapNotNull null
            Candle(
                date = parts[0],
                open = parts[1].toDoubleOrNull() ?: 0.0,
                close = parts[2].toDoubleOrNull() ?: 0.0,
                high = parts[3].toDoubleOrNull() ?: 0.0,
                low = parts[4].toDoubleOrNull() ?: 0.0,
                volume = parts[5].toDoubleOrNull() ?: 0.0,
                amount = parts[6].toDoubleOrNull() ?: 0.0,
                amplitude = parts[7].toDoubleOrNull() ?: 0.0,
                changePercent = parts[8].toDoubleOrNull() ?: 0.0,
                changeAmount = parts[9].toDoubleOrNull() ?: 0.0,
                turnoverRate = parts[10].toDoubleOrNull(),
            )
        }
    }

    /** 当日分时。 */
    override fun trends(symbol: StockSymbol): List<TrendPoint> {
        val url = "$TRENDS2?secid=${symbol.emSecId}&ut=$UT&fields1=f1,f2,f3,f4,f5,f6,f7,f8" +
            "&fields2=f51,f52,f53,f54,f55,f56,f57,f58&iscr=0&ndays=1"
        val json = JsonValue.parse(Http.get(url, referer = REFERER))
        val trends = json["data"]?.get("trends")?.asArr() ?: return emptyList()
        return trends.mapNotNull { line ->
            val parts = line.asString()?.split(",") ?: return@mapNotNull null
            if (parts.size < 8) return@mapNotNull null
            TrendPoint(
                time = parts[0].substringAfter(' '),
                price = parts[1].toDoubleOrNull() ?: 0.0,
                avgPrice = parts[7].toDoubleOrNull() ?: 0.0,
                volume = parts[5].toDoubleOrNull() ?: 0.0,
                amount = parts[6].toDoubleOrNull() ?: 0.0,
            )
        }
    }

    /** 关键词搜索（代码 / 名称 / 拼音首字母）。 */
    override fun search(query: String, limit: Int): List<SearchHit> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$SUGGEST?input=$q&type=14&token=$SEARCH_TOKEN&count=$limit"
        val json = JsonValue.parse(Http.get(url, referer = REFERER))
        val data = json["QuotationCodeTable"]?.get("Data")?.asArr() ?: return emptyList()
        return data.mapNotNull { item ->
            val code = item["Code"]?.asString() ?: return@mapNotNull null
            val mktNum = item["MktNum"]?.asInt() ?: return@mapNotNull null
            val classify = item["Classify"]?.asString() ?: ""
            // 只排除美股个股（105/106/107/185 等市场号本来也映射不了）；
            // 指数与场内基金要保留，之前把 Index/Fund 一起过滤掉正是搜不到 ETF 的原因之一
            if (classify.contains("US")) {
                return@mapNotNull null
            }
            val market = when (mktNum) {
                116 -> MarketKind.HK
                124 -> MarketKind.IDX_HK
                // 100 既可能是港股指数（HSI/HSCEI）也可能是海外指数（NDX/KS11），靠代码区分
                100 -> if (code.uppercase() in setOf("HSI", "HSCEI", "HSTECH", "HSCCI", "HSIGTR", "HSINTR")) {
                    MarketKind.IDX_HK
                } else {
                    MarketKind.IDX_GL
                }
                1 -> if (isIndexCode(code)) MarketKind.IDX else MarketKind.SH
                else -> when {
                    mktNum != 0 -> return@mapNotNull null   // 105/106/107/177/185 等美股/韩股市场跳过
                    isBeijing(code) -> MarketKind.BJ
                    code.startsWith("399") -> MarketKind.IDX
                    else -> MarketKind.SZ
                }
            }
            val normalized = when (market) {
                MarketKind.HK -> code.padStart(5, '0')
                MarketKind.IDX_HK, MarketKind.IDX_GL -> code.uppercase()
                else -> code.padStart(6, '0')
            }
            SearchHit(
                symbol = StockSymbol(normalized, market),
                name = item["Name"]?.asString() ?: code,
                pinyin = item["PinYin"]?.asString() ?: "",
                typeName = item["SecurityTypeName"]?.asString() ?: "",
                marketLabel = market.label,
            )
        }
    }
}
