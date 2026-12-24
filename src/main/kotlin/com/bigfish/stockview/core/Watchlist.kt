package com.bigfish.stockview.core

import com.bigfish.stockview.settings.WatchGroup

/**
 * 自选股列表的纯逻辑：分组、排序、固定。
 *
 * 约定（全部由这里保证，UI / QuoteService 只负责调用）：
 *  - [WatchGroup.symbols] 存 canonical 代码，顺序即显示顺序；
 *  - 已固定的代码（在 pinned 列表里）始终排在组内最前面；
 *  - 不在 pinned 里的未固定标的，保持组内原有相对顺序。
 *
 * 单独抽成 object 是为了能在无头冒烟测试里直接验证（不依赖 IntelliJ 平台）。
 */
object Watchlist {

    /** 默认分组名。 */
    const val DEFAULT_GROUP = "自选"

    /**
     * 规范化单个分组：丢掉解析不了的代码、去重，并把固定标的稳定地排到前面。
     * 原地修改 [group]。
     */
    fun normalize(group: WatchGroup, pinned: Collection<String>) {
        val seen = LinkedHashSet<String>()
        val clean = ArrayList<String>(group.symbols.size)
        for (raw in group.symbols) {
            val canonical = StockSymbol.parse(raw)?.canonical ?: continue
            if (seen.add(canonical)) clean.add(canonical)
        }
        val pinSet = pinned.toHashSet()
        val ordered = clean.filter { it in pinSet } + clean.filter { it !in pinSet }
        if (ordered != group.symbols) group.symbols = ordered.toMutableList()
    }

    /**
     * 清理全部分组与固定列表（幂等）：
     *  - 空名分组丢弃，重名分组把标的合并进第一个；
     *  - 固定列表去重、只保留仍然存在于任一分组里的代码；
     *  - 每个分组规范化后应用「固定在前」。
     */
    fun normalizeAll(groups: MutableList<WatchGroup>, pinned: MutableList<String>) {
        val merged = LinkedHashMap<String, WatchGroup>()
        for (g in groups) {
            val name = g.name.trim()
            if (name.isEmpty()) continue
            g.name = name
            val first = merged[name]
            if (first == null) {
                merged[name] = g
            } else {
                first.symbols.addAll(g.symbols)
            }
        }
        if (merged.values.toList() != groups) {
            groups.clear()
            groups.addAll(merged.values)
        }

        val present = HashSet<String>()
        for (g in groups) {
            for (raw in g.symbols) StockSymbol.parse(raw)?.let { present.add(it.canonical) }
        }
        val cleanPinned = LinkedHashSet<String>()
        for (raw in pinned) {
            val c = StockSymbol.parse(raw)?.canonical ?: continue
            if (c in present) cleanPinned.add(c)
        }
        if (cleanPinned.toList() != pinned) {
            pinned.clear()
            pinned.addAll(cleanPinned)
        }
        for (g in groups) normalize(g, pinned)
    }

    /**
     * 旧版只有扁平的 symbols 列表：没有分组时把它迁进默认分组「自选」；
     * 迁移完清空旧列表。保证分组列表至少有一个分组。
     */
    fun migrateLegacy(groups: MutableList<WatchGroup>, legacy: MutableList<String>) {
        if (groups.isEmpty()) {
            val g = WatchGroup()
            g.name = DEFAULT_GROUP
            val seen = LinkedHashSet<String>()
            for (raw in legacy) StockSymbol.parse(raw)?.let { seen.add(it.canonical) }
            g.symbols = seen.toMutableList()
            groups.add(g)
        }
        if (legacy.isNotEmpty()) legacy.clear()
    }

    fun find(groups: List<WatchGroup>, name: String): WatchGroup? = groups.firstOrNull { it.name == name }

    /** 分组内的显示顺序：规范化后转成 StockSymbol 列表（固定标的在前）。 */
    fun displaySymbols(group: WatchGroup, pinned: Collection<String>): List<StockSymbol> {
        normalize(group, pinned)
        return group.symbols.mapNotNull { StockSymbol.parse(it) }
    }

    /** 所有分组的并集（轮询用），按首次出现顺序去重。 */
    fun allSymbols(groups: List<WatchGroup>): List<StockSymbol> {
        val seen = LinkedHashSet<String>()
        val out = ArrayList<StockSymbol>()
        for (g in groups) {
            for (raw in g.symbols) {
                val sym = StockSymbol.parse(raw) ?: continue
                if (seen.add(sym.canonical)) out.add(sym)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 增删

    /** 往单个分组里加一只标的（已在该分组里则返回 false）。 */
    fun addToGroup(group: WatchGroup, canonical: String): Boolean {
        val sym = StockSymbol.parse(canonical) ?: return false
        if (group.symbols.any { StockSymbol.parse(it)?.canonical == sym.canonical }) return false
        group.symbols.add(sym.canonical)
        return true
    }

    /** 从单个分组里移除一只标的。 */
    fun removeFromGroup(group: WatchGroup, canonical: String): Boolean {
        val sym = StockSymbol.parse(canonical) ?: return false
        return group.symbols.removeAll { StockSymbol.parse(it)?.canonical == sym.canonical }
    }

    // ------------------------------------------------------------------ 排序

    private fun swap(list: MutableList<String>, i: Int, j: Int) {
        val tmp = list[i]
        list[i] = list[j]
        list[j] = tmp
    }

    /** 上移一位（只在同一固定状态内移动；已在最前面或跨出固定区边界则不动）。 */
    fun moveUp(group: WatchGroup, pinned: Collection<String>, canonical: String): Boolean {
        normalize(group, pinned)
        val i = group.symbols.indexOf(canonical)
        if (i <= 0) return false
        val prev = group.symbols[i - 1]
        if ((prev in pinned) != (canonical in pinned)) return false
        swap(group.symbols, i, i - 1)
        return true
    }

    /** 下移一位（只在同一固定状态内移动；已在最后面或跨出固定区边界则不动）。 */
    fun moveDown(group: WatchGroup, pinned: Collection<String>, canonical: String): Boolean {
        normalize(group, pinned)
        val i = group.symbols.indexOf(canonical)
        if (i < 0 || i >= group.symbols.size - 1) return false
        val next = group.symbols[i + 1]
        if ((next in pinned) != (canonical in pinned)) return false
        swap(group.symbols, i, i + 1)
        return true
    }

    /** 移到最上面（固定标的移到固定区顶部，未固定标的移到未固定区顶部）。 */
    fun moveToTop(group: WatchGroup, pinned: Collection<String>, canonical: String): Boolean {
        normalize(group, pinned)
        val i = group.symbols.indexOf(canonical)
        if (i < 0) return false
        val target = if (canonical in pinned) 0 else group.symbols.count { it in pinned }
        if (i == target) return false
        group.symbols.removeAt(i)
        group.symbols.add(target, canonical)
        return true
    }

    /** 移到最下面（固定标的移到固定区底部，未固定标的移到未固定区底部）。 */
    fun moveToBottom(group: WatchGroup, pinned: Collection<String>, canonical: String): Boolean {
        normalize(group, pinned)
        val i = group.symbols.indexOf(canonical)
        if (i < 0) return false
        val target = if (canonical in pinned) {
            group.symbols.count { it in pinned } - 1
        } else {
            group.symbols.size - 1
        }
        if (i == target) return false
        group.symbols.removeAt(i)
        group.symbols.add(target, canonical)
        return true
    }

    // ------------------------------------------------------------------ 固定

    /** 固定到组内最顶部。返回是否有变化。 */
    fun pin(group: WatchGroup, pinned: MutableList<String>, canonical: String): Boolean {
        normalize(group, pinned)
        val i = group.symbols.indexOf(canonical)
        if (i < 0) return false
        var changed = false
        if (canonical !in pinned) {
            pinned.add(canonical)
            changed = true
        }
        if (i != 0) {
            group.symbols.removeAt(i)
            group.symbols.add(0, canonical)
            changed = true
        }
        return changed
    }

    /** 取消固定：落在未固定区的最顶部。返回是否有变化。 */
    fun unpin(group: WatchGroup, pinned: MutableList<String>, canonical: String): Boolean {
        val wasPinned = pinned.remove(canonical)
        normalize(group, pinned)
        val i = group.symbols.indexOf(canonical)
        if (i < 0) return wasPinned
        val target = group.symbols.count { it in pinned }
        if (i != target) {
            group.symbols.removeAt(i)
            group.symbols.add(target, canonical)
            return true
        }
        return wasPinned
    }

    // ------------------------------------------------------------------ 分组

    /** 从 fromName 组移动到 toName 组（目标组已有该标的时不重复添加）。 */
    fun moveToGroup(
        groups: MutableList<WatchGroup>,
        fromName: String,
        toName: String,
        canonical: String,
    ): Boolean {
        if (fromName == toName) return false
        val from = find(groups, fromName) ?: return false
        val to = find(groups, toName) ?: return false
        val sym = StockSymbol.parse(canonical) ?: return false
        if (!removeFromGroup(from, sym.canonical)) return false
        if (to.symbols.none { StockSymbol.parse(it)?.canonical == sym.canonical }) {
            to.symbols.add(sym.canonical)
        }
        return true
    }

    fun createGroup(groups: MutableList<WatchGroup>, name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty() || groups.any { it.name == n }) return false
        val g = WatchGroup()
        g.name = n
        groups.add(g)
        return true
    }

    fun renameGroup(groups: MutableList<WatchGroup>, oldName: String, newName: String): Boolean {
        val n = newName.trim()
        if (n.isEmpty() || n == oldName) return false
        if (groups.any { it.name == n }) return false
        val g = groups.firstOrNull { it.name == oldName } ?: return false
        g.name = n
        return true
    }

    /** 删除分组（至少保留一个分组）。分组内的标的随之删除，调用方随后应清理 pinned。 */
    fun deleteGroup(groups: MutableList<WatchGroup>, name: String): Boolean {
        if (groups.size <= 1) return false
        return groups.removeAll { it.name == name }
    }
}
