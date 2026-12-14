package com.bigfish.stockview.core

/**
 * 市场分类。东财 secid 中的市场号：沪市 = 1，深市/北交所 = 0，港股 = 116。
 *
 * 注意：北交所与深市共用市场号 0，这里用 [kind] 区分展示。
 */
enum class MarketKind(val emMarket: Int, val suffix: String, val label: String) {
    SH(1, "SH", "沪"),
    SZ(0, "SZ", "深"),
    BJ(0, "BJ", "北"),
    HK(116, "HK", "港"),

    /** 沪深指数：上证系列 `1.000001`，深证系列 `0.399001`。 */
    IDX(1, "IDX", "指数"),

    /** 港股指数：恒生 `100.HSI`、国企 `100.HSCEI`，**恒生科技是特例 `124.HSTECH`**。 */
    IDX_HK(100, "HKIDX", "港指"),

    /** 海外指数：纳斯达克 `100.NDX`、道琼斯 `100.DJIA`、韩国KOSPI `100.KS11`、日经225 `100.N225` 等。 */
    IDX_GL(100, "GLIDX", "海外"),

    /**
     * 场外定价（CoinGlass 币种页）：`MINIMAX.CG`。
     *
     * 标的是 MiniMax 港股 00100.HK 的 **7×24 衍生定价**（Binance / Bitget 永续），
     * 数据来自 `coinglass.com/{lang}/currencies/{SYMBOL}` 的服务端渲染快照，
     * **美元计价**，不走东财/腾讯通道。
     */
    CG(0, "CG", "场外");

    companion object {
        fun bySuffix(suffix: String): MarketKind? = values().firstOrNull { it.suffix.equals(suffix, true) }

        /** 港股指数的代码集合（东财用 100 市场号表示它们）。 */
        private val HK_INDEX_CODES = setOf("HSI", "HSCEI", "HSTECH", "HSCCI", "HSIGTR", "HSINTR")

        /**
         * 东财市场号 + 代码 -> 市场。
         *
         * 实测（2026-12-08）：100 既用于港股指数也用于海外指数，靠代码集合区分；
         * 恒生科技是唯一用 124 的。
         */
        fun byEmMarket(market: Int, code: String): MarketKind = when {
            market == 116 -> if (code.all { it.isDigit() }) HK else IDX_HK
            market == 124 -> IDX_HK
            market == 100 -> if (code.uppercase() in HK_INDEX_CODES) IDX_HK else IDX_GL
            // 沪市个股都是 6 开头；000xxx 出现在沪市（f13=1）只可能是上证系列指数
            market == 1 -> if (isIndexCode(code)) IDX else SH
            // 深市 399xxx 是指数
            else -> if (isBeijing(code)) BJ else if (code.startsWith("399")) IDX else SZ
        }
    }
}

/** 指数代码：上证系列以 000 开头（1.000001 = 上证指数），深证系列 399xxx。 */
fun isIndexCode(code: String): Boolean =
    code.length == 6 && (code.startsWith("000") || code.startsWith("399") || code.startsWith("880"))

/** 是否北交所代码段。 */
fun isBeijing(code: String): Boolean = when {
    code.length != 6 -> false
    code.startsWith("43") -> true
    code.startsWith("83") -> true
    code.startsWith("87") -> true
    code.startsWith("88") -> true
    code.startsWith("92") -> true
    else -> false
}

/** 规范化后的股票标识，canonical 形如 600519.SH / 00700.HK / 920002.BJ。 */
data class StockSymbol(val code: String, val market: MarketKind) {

    val suffix: String get() = market.suffix
    val canonical: String get() = "$code.${market.suffix}"

    /** 指数的 secid 要按代码段判断市场：000xxx 是 1.（上证系列），399xxx 是 0.（深证系列）。 */
    val emSecId: String
        get() = when (market) {
            MarketKind.IDX -> (if (code.startsWith("399")) 0 else 1).toString() + "." + code
            // 恒生科技是东财里唯一用 124 市场号的指数
            MarketKind.IDX_HK -> (if (code.uppercase() == "HSTECH") 124 else 100).toString() + "." + code
            MarketKind.IDX_GL -> "100.$code"
            // 场外定价不走东财
            MarketKind.CG -> ""
            else -> "${market.emMarket}.$code"
        }

    /** 腾讯财经的代码写法：sh600519 / sz000001 / bj920002 / hk00700 / sh000001(指数)。 */
    val tencentCode: String
        get() = when (market) {
            MarketKind.SH -> "sh$code"
            MarketKind.SZ -> "sz$code"
            MarketKind.BJ -> "bj$code"
            MarketKind.HK -> "hk$code"
            MarketKind.IDX -> if (code.startsWith("399")) "sz$code" else "sh$code"
            MarketKind.IDX_HK -> "hk$code"
            // 东财与腾讯的海外指数代码不同：东财 NDX/DJIA/SPX = 腾讯 IXIC/DJI/INX
            MarketKind.IDX_GL -> "us" + (TENCENT_INDEX_ALIAS[code.uppercase()] ?: code)
            // 场外定价不走腾讯
            MarketKind.CG -> ""
        }

    /** 成交量单位：指数没有"手"的概念，港股是股。 */
    val isIndex: Boolean
        get() = market == MarketKind.IDX || market == MarketKind.IDX_HK || market == MarketKind.IDX_GL

    val display: String get() = "${market.label}${code}"

    companion object {
        /**
         * 东财与腾讯对同一个海外指数用的代码不同，必须映射，否则会取错指数：
         * 东财 `100.NDX`（纳斯达克综合，23826）≠ 腾讯 `usNDX`（纳斯达克100，26454）。
         */
        val TENCENT_INDEX_ALIAS = mapOf(
            "NDX" to "IXIC",
            "DJIA" to "DJI",
            "SPX" to "INX",
        )

        /**
         * 常用指数预设（东财 secid，全部实测有行情）。
         * 快捷按钮和「代码直查」都用这张表，避免手输容易错。
         */
        val PRESET_INDICES: List<Pair<String, StockSymbol>> = listOf(
            "上证指数" to StockSymbol("000001", MarketKind.IDX),
            "深证成指" to StockSymbol("399001", MarketKind.IDX),
            "创业板指" to StockSymbol("399006", MarketKind.IDX),
            "科创50" to StockSymbol("000688", MarketKind.IDX),
            "沪深300" to StockSymbol("000300", MarketKind.IDX),
            "恒生指数" to StockSymbol("HSI", MarketKind.IDX_HK),
            "恒生科技" to StockSymbol("HSTECH", MarketKind.IDX_HK),
            "国企指数" to StockSymbol("HSCEI", MarketKind.IDX_HK),
            "纳斯达克" to StockSymbol("NDX", MarketKind.IDX_GL),
            "道琼斯" to StockSymbol("DJIA", MarketKind.IDX_GL),
            "标普500" to StockSymbol("SPX", MarketKind.IDX_GL),
            "韩国KOSPI" to StockSymbol("KS11", MarketKind.IDX_GL),
            "日经225" to StockSymbol("N225", MarketKind.IDX_GL),
            "德国DAX30" to StockSymbol("GDAXI", MarketKind.IDX_GL),
            "英国富时100" to StockSymbol("FTSE", MarketKind.IDX_GL),
        )

        /** 首次安装时的默认自选股（通用标的，不含任何个人信息）。 */
        val DEFAULT_WATCHLIST: List<StockSymbol> = listOf(
            StockSymbol("000001", MarketKind.IDX),   // 上证指数
            StockSymbol("399001", MarketKind.IDX),   // 深证成指
            StockSymbol("600519", MarketKind.SH),    // 贵州茅台
            StockSymbol("00700", MarketKind.HK),     // 腾讯控股
            StockSymbol("588080", MarketKind.SH),    // 科创50ETF
            StockSymbol("NDX", MarketKind.IDX_GL),   // 纳斯达克
        )

        /**
         * 解析用户输入。支持：
         *   600519 / sh600519 / 600519.SH / SH.600519 -> 沪
         *   000001 / sz000001                          -> 深
         *   920002 / 430047                            -> 北
         *   00700 / hk00700 / 0700                     -> 港（自动补 5 位）
         *   000001.IDX / sh000001                      -> 上证指数
         *   399001.IDX                                 -> 深证成指
         *   HSI / HSTECH / HSCEI（字母代码）           -> 港股指数
         *   NDX / DJIA / SPX / KS11 / N225（字母代码） -> 海外指数
         *
         * 裸 6 位 000xxx 会被当成深市股票（000001 = 平安银行），
         * 要取上证指数请用 000001.IDX 或 sh000001。
         */
        fun parse(input: String): StockSymbol? {
            val raw = input.trim().uppercase().replace(" ", "")
            if (raw.isEmpty()) return null

            // 带后缀或前缀的写法：600519.SH / SH.600519 / 000001.IDX / HSI.HKIDX
            val dot = raw.indexOf('.')
            if (dot > 0) {
                val head = raw.substring(0, dot)
                val tail = raw.substring(dot + 1)
                val headMarket = MarketKind.bySuffix(head)
                val tailMarket = MarketKind.bySuffix(tail)
                return when {
                    headMarket != null -> build(tail, headMarket)
                    tailMarket != null -> build(head, tailMarket)
                    else -> null
                }
            }

            val lower = raw.lowercase()

            // 先判「前缀 + 指数代码」：sh000001 / sz399001 是上证指数 / 深证成指，
            // 不能被后面的「沪/深股票」逻辑抢走（sh000001 不是沪市股票）
            if (lower.startsWith("sz") || lower.startsWith("sh")) {
                val tail = raw.substring(2).filter { it.isDigit() }
                if (tail.length == 6 && isIndexCode(tail)) {
                    return StockSymbol(tail, MarketKind.IDX)
                }
            }

            for (kind in listOf(MarketKind.SH, MarketKind.SZ, MarketKind.BJ, MarketKind.HK)) {
                val p = kind.suffix.lowercase()
                if (lower.startsWith(p)) {
                    val code = raw.substring(p.length).filter { it.isDigit() }
                    if (code.isNotEmpty()) return build(code, kind)
                }
            }

            // 纯 ASCII 字母代码 = 指数：HSI / HSTECH / NDX / KS11 / N225 …
            // 必须放在前缀判断之后，且只认 ASCII（Char.isLetter() 对中文也返回 true）
            if (raw.all { it in 'A'..'Z' }) {
                PRESET_INDICES.firstOrNull { it.second.code.equals(raw, true) }?.let { return it.second }
                return if (raw.startsWith("HS")) {
                    StockSymbol(raw, MarketKind.IDX_HK)
                } else {
                    StockSymbol(raw, MarketKind.IDX_GL)
                }
            }

            // 指数代码是「ASCII 字母 + 数字」混合：HSI / HSTECH / NDX / KS11 / N225 / SENSEX …
            // 放在前缀与纯数字判断之后，且必须排除中文（Char.isLetter() 对中文也返回 true）
            if (raw.isNotEmpty() && raw.all { it in 'A'..'Z' || it in '0'..'9' } && raw.any { it in 'A'..'Z' }) {
                PRESET_INDICES.firstOrNull { it.second.code.equals(raw, true) }?.let { return it.second }
                return if (raw.startsWith("HS")) {
                    StockSymbol(raw, MarketKind.IDX_HK)
                } else {
                    StockSymbol(raw, MarketKind.IDX_GL)
                }
            }

            val digits = raw.filter { it.isDigit() }
            if (digits.isEmpty()) return null
            return when {
                digits.length == 6 -> build(digits, guessCnMarket(digits))
                digits.length == 5 -> StockSymbol(digits, MarketKind.HK)
                digits.length == 4 -> StockSymbol(digits.padStart(5, '0'), MarketKind.HK)
                digits.length == 3 -> StockSymbol(digits.padStart(6, '0'), guessCnMarket(digits.padStart(6, '0')))
                else -> null
            }
        }

        private fun build(code: String, market: MarketKind): StockSymbol? {
            // 指数的代码可能是字母（HSI / NDX / KS11），不能过滤成数字
            if (market == MarketKind.IDX_HK || market == MarketKind.IDX_GL) {
                val clean = code.trim().uppercase()
                return if (clean.isEmpty()) null else StockSymbol(clean, market)
            }
            val digits = code.filter { it.isDigit() }
            if (digits.isEmpty()) return null
            val normalized = when (market) {
                MarketKind.HK -> digits.padStart(5, '0')
                else -> digits.padStart(6, '0')
            }
            return StockSymbol(normalized, market)
        }

        private fun guessCnMarket(code: String): MarketKind = when {
            isBeijing(code) -> MarketKind.BJ
            code.startsWith("6") -> MarketKind.SH
            else -> MarketKind.SZ
        }
    }
}
