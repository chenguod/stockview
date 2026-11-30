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
    /** 指数：上证系列用 1.，深证系列用 0.，港股指数用 116.。 */
    IDX(1, "IDX", "指数");

    companion object {
        fun bySuffix(suffix: String): MarketKind? = values().firstOrNull { it.suffix.equals(suffix, true) }

        fun byEmMarket(market: Int, code: String): MarketKind = when {
            market == 116 -> if (code.all { it.isDigit() }) HK else IDX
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
        }

    /** 成交量单位：指数没有"手"的概念，港股是股。 */
    val isIndex: Boolean get() = market == MarketKind.IDX

    val display: String get() = "${market.label}${code}"

    companion object {
        /**
         * 解析用户输入。支持：
         *   600519 / sh600519 / 600519.SH / SH.600519 -> 沪
         *   000001 / sz000001                          -> 深
         *   920002 / 430047                            -> 北
         *   00700 / hk00700 / 0700                     -> 港（自动补 5 位）
         *   000001.IDX / sh000001                      -> 上证指数
         *   399001.IDX                                 -> 深证成指
         *
         * 裸 6 位 000xxx 会被当成深市股票（000001 = 平安银行），
         * 要取上证指数请用 000001.IDX 或 sh000001。
         */
        fun parse(input: String): StockSymbol? {
            val raw = input.trim().uppercase().replace(" ", "")
            if (raw.isEmpty()) return null

            // 带后缀或前缀的写法：600519.SH / SH.600519 / 000001.IDX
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
