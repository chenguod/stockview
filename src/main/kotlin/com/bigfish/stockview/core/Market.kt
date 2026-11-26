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
    HK(116, "HK", "港");

    companion object {
        fun bySuffix(suffix: String): MarketKind? = values().firstOrNull { it.suffix.equals(suffix, true) }

        fun byEmMarket(market: Int, code: String): MarketKind = when (market) {
            116 -> HK
            1 -> SH
            else -> if (isBeijing(code)) BJ else SZ
        }
    }
}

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
    val emSecId: String get() = "${market.emMarket}.$code"

    /** 腾讯财经的代码写法：sh600519 / sz000001 / bj920002 / hk00700。 */
    val tencentCode: String
        get() = when (market) {
            MarketKind.SH -> "sh$code"
            MarketKind.SZ -> "sz$code"
            MarketKind.BJ -> "bj$code"
            MarketKind.HK -> "hk$code"
        }

    val display: String get() = "${market.label}${code}"

    companion object {
        /**
         * 解析用户输入。支持：
         *   600519 / sh600519 / 600519.SH / SH.600519 -> 沪
         *   000001 / sz000001                          -> 深
         *   920002 / 430047                            -> 北
         *   00700 / hk00700 / 0700                     -> 港（自动补 5 位）
         */
        fun parse(input: String): StockSymbol? {
            val raw = input.trim().uppercase().replace(" ", "")
            if (raw.isEmpty()) return null

            // 带后缀或前缀的写法：600519.SH / SH.600519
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
