package com.bigfish.stockview.core

/**
 * 极简 JSON 解析器。刻意不依赖任何第三方库（平台内置 Gson 在不同版本间不稳定），
 * 只实现行情接口需要的子集。
 */
sealed class JsonValue {

    data class Obj(val fields: Map<String, JsonValue>) : JsonValue()
    data class Arr(val items: List<JsonValue>) : JsonValue()
    data class Str(val value: String) : JsonValue()
    data class Num(val value: Double) : JsonValue()
    data class Bool(val value: Boolean) : JsonValue()
    object Null : JsonValue()

    operator fun get(key: String): JsonValue? = (this as? Obj)?.fields?.get(key)

    fun asObj(): Obj? = this as? Obj
    fun asArr(): List<JsonValue> = (this as? Arr)?.items ?: emptyList()
    fun asString(): String? = when (this) {
        is Str -> value
        is Num -> formatNumber(value)
        is Bool -> value.toString()
        else -> null
    }

    fun asDouble(): Double? = when (this) {
        is Num -> value
        is Str -> value.trim().toDoubleOrNull()
        else -> null
    }

    fun asLong(): Long? = asDouble()?.toLong()

    fun asInt(): Int? = asDouble()?.toInt()

    companion object {
        private fun formatNumber(v: Double): String =
            if (v == Math.floor(v) && !v.isInfinite()) v.toLong().toString() else v.toString()

        fun parse(text: String): JsonValue {
            val parser = Parser(text)
            val value = parser.parseValue()
            parser.skipWhitespace()
            return value
        }
    }

    private class Parser(private val src: String) {
        private var pos = 0

        fun skipWhitespace() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        fun parseValue(): JsonValue {
            skipWhitespace()
            if (pos >= src.length) return Null
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> Str(parseString())
                't' -> parseLiteral("true", Bool(true))
                'f' -> parseLiteral("false", Bool(false))
                'n' -> parseLiteral("null", Null)
                else -> parseNumber()
            }
        }

        private fun parseLiteral(text: String, value: JsonValue): JsonValue {
            if (src.startsWith(text, pos)) {
                pos += text.length
                return value
            }
            pos++
            return Null
        }

        private fun parseObject(): JsonValue {
            pos++ // {
            val fields = LinkedHashMap<String, JsonValue>()
            skipWhitespace()
            if (pos < src.length && src[pos] == '}') {
                pos++
                return Obj(fields)
            }
            while (pos < src.length) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                if (pos < src.length && src[pos] == ':') pos++
                val value = parseValue()
                fields[key] = value
                skipWhitespace()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < src.length && src[pos] == '}') {
                    pos++
                    break
                }
                break
            }
            return Obj(fields)
        }

        private fun parseArray(): JsonValue {
            pos++ // [
            val items = ArrayList<JsonValue>()
            skipWhitespace()
            if (pos < src.length && src[pos] == ']') {
                pos++
                return Arr(items)
            }
            while (pos < src.length) {
                items.add(parseValue())
                skipWhitespace()
                if (pos < src.length && src[pos] == ',') {
                    pos++
                    continue
                }
                if (pos < src.length && src[pos] == ']') {
                    pos++
                    break
                }
                break
            }
            return Arr(items)
        }

        private fun parseString(): String {
            if (pos >= src.length || src[pos] != '"') return ""
            pos++
            val sb = StringBuilder()
            while (pos < src.length) {
                val c = src[pos]
                if (c == '"') {
                    pos++
                    break
                }
                if (c == '\\') {
                    pos++
                    if (pos >= src.length) break
                    when (val esc = src[pos]) {
                        '"' -> sb.append('"')
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (pos + 4 < src.length) {
                                val hex = src.substring(pos + 1, pos + 5)
                                sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                                pos += 4
                            }
                        }
                        else -> sb.append(esc)
                    }
                    pos++
                    continue
                }
                sb.append(c)
                pos++
            }
            return sb.toString()
        }

        private fun parseNumber(): JsonValue {
            val start = pos
            if (pos < src.length && (src[pos] == '-' || src[pos] == '+')) pos++
            while (pos < src.length && (src[pos].isDigit() || src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E' ||
                    src[pos] == '-' || src[pos] == '+')
            ) {
                pos++
            }
            val text = src.substring(start, pos)
            return text.toDoubleOrNull()?.let { Num(it) } ?: Null
        }
    }
}

/** 东财用 "-" 表示缺失值，统一转成 null。 */
fun JsonValue.numOrNull(): Double? {
    if (this is JsonValue.Str && value.trim() == "-") return null
    return asDouble()
}

/**
 * 解码 `\uXXXX` 形式的 Unicode 转义。
 *
 * 腾讯 smartbox 的搜索结果是这个形式：
 * `v_hint="sh~588080~\u79d1\u521b50ETF\u6613\u65b9\u8fbe~..."`，
 * 不解码的话界面上会直接显示成 `\u79d1\u521b50ETF...`。
 */
fun unescapeUnicode(text: String): String {
    if (!text.contains("\\u")) return text
    val sb = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        if (i + 5 < text.length && text[i] == '\\' && text[i + 1] == 'u') {
            val hex = text.substring(i + 2, i + 6)
            val cp = hex.toIntOrNull(16)
            if (cp != null) {
                sb.append(cp.toChar())
                i += 6
                continue
            }
        }
        sb.append(text[i])
        i++
    }
    return sb.toString()
}
