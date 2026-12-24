package com.bigfish.stockview.settings

/**
 * 自选股分组（持久化到 stockview.xml）。
 *
 * 刻意用「无参构造 + @JvmField」的写法，让 IntelliJ 的 XmlSerializer 能直接读写。
 * [symbols] 存 canonical 代码（600519.SH / 00700.HK），列表顺序即显示顺序。
 */
class WatchGroup {
    @JvmField
    var name: String = ""

    @JvmField
    var symbols: MutableList<String> = ArrayList()
}
