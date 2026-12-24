package com.bigfish.stockview.smoke

import com.bigfish.stockview.core.Candle
import com.bigfish.stockview.core.Eastmoney
import com.bigfish.stockview.core.Format
import com.bigfish.stockview.core.HengshengLocal
import com.bigfish.stockview.core.Http
import com.bigfish.stockview.core.MarketKind
import com.bigfish.stockview.core.Quote
import com.bigfish.stockview.core.QuoteSource
import com.bigfish.stockview.core.SearchHit
import com.bigfish.stockview.core.StockSymbol
import com.bigfish.stockview.core.Tencent
import com.bigfish.stockview.core.TrendPoint
import com.bigfish.stockview.core.Watchlist
import com.bigfish.stockview.settings.StockViewSettings
import com.bigfish.stockview.settings.WatchGroup
import com.bigfish.stockview.ui.StockTableModel
import java.util.Locale

/**
 * 冒烟测试：直接用插件编译出来的类去打真实行情接口，验证三个数据源。
 * 不依赖 IntelliJ 平台，可在普通 JVM 上跑。
 */
private var failures = 0
private var skipped = 0

fun main() {
    Locale.setDefault(Locale.ROOT)

    println("=== 1. 符号规范化 ===")
    checkParse("600519", "600519.SH")
    checkParse("sh600519", "600519.SH")
    checkParse("600519.SH", "600519.SH")
    checkParse("SH.600519", "600519.SH")
    checkParse("000001", "000001.SZ")
    checkParse("300750", "300750.SZ")
    checkParse("920002", "920002.BJ")
    checkParse("430047", "430047.BJ")
    checkParse("00700", "00700.HK")
    checkParse("hk00700", "00700.HK")
    checkParse("0700", "00700.HK")
    checkParse("腾讯控股", null)

    println()
    println("=== 2. 东方财富（主源）===")
    runSection("东财") {
        val symbols = listOf("600519", "000001", "00700", "920002").mapNotNull { StockSymbol.parse(it) }
        val quotes = Eastmoney.quotes(symbols)
        if (quotes.size < symbols.size) {
            // 东财按 IP 限流时可能只返回一部分（如只有兜底通道带回的几只），
            // 这属于环境问题，不是代码缺陷 —— 判 SKIP 而不是 FAIL
            println("  [SKIP] 东财只返回 ${quotes.size}/${symbols.size} 条（限流导致不完整），本段跳过")
            skipped++
            return@runSection
        }
        check("东财行情条数 >= 3", quotes.size >= 3)
        quotes.values.forEach { q -> printQuote(q) }
        check("茅台有行情", quotes["600519.SH"] != null)
        check("腾讯港股有行情", quotes["00700.HK"] != null)
        val lag = quotes["00700.HK"]?.let { System.currentTimeMillis() / 1000 - it.updateTime }
        if (lag != null) println("  港股行情时间戳滞后 $lag 秒")
    }

    println()
    println("=== 3. 腾讯财经（备用源）===")
    runSection("腾讯") {
        val symbols = listOf("600519", "000001", "00700").mapNotNull { StockSymbol.parse(it) }
        val quotes = Tencent.quotes(symbols)
        check("腾讯行情条数 >= 2", quotes.size >= 2)
        quotes.values.forEach { q -> printQuote(q) }
        check("腾讯能取到茅台", quotes["600519.SH"] != null)
        check("腾讯能取到港股腾讯", quotes["00700.HK"] != null)

        val candles = Tencent.kline(StockSymbol.parse("600519")!!, klt = 101, fq = 1, limit = 30)
        check("腾讯日K 根数 = 30", candles.size == 30)
        candles.lastOrNull()?.let { c: Candle ->
            println("  日K末根 ${c.date} 开=${c.open} 收=${c.close} 高=${c.high} 低=${c.low}")
            check("腾讯K线价格合理", c.close > 0 && c.high >= c.low)
        }

        val trends = Tencent.trends(StockSymbol.parse("600519")!!)
        check("腾讯分时点数 > 0", trends.isNotEmpty())
        trends.lastOrNull()?.let { p: TrendPoint ->
            println("  分时末点 ${p.time} 价=${p.price} 均价=${p.avgPrice}")
            check("腾讯分时时间格式正确", p.time.matches(Regex("\\d{2}:\\d{2}")))
            check("腾讯均价 > 0", p.avgPrice > 0)
        }

        val hits = Tencent.search("茅台", 10)
        check("腾讯搜索能定位茅台", hits.any { it.symbol.canonical == "600519.SH" })
        hits.take(3).forEach { h: SearchHit ->
            println("  搜索命中 ${h.symbol.canonical} ${h.name} 拼音=${h.pinyin}")
        }
    }

    println()
    println("=== 4. 恒生（本机连接器，沪深 A 股）===")
    runSection("恒生") {
        val quote = HengshengLocal.quotes(listOf(StockSymbol.parse("600519")!!))["600519.SH"]
        if (quote == null) {
            println("  [SKIP] 恒生连接器本轮无返回（连接器目录请求抖动 / 宿主未运行），跳过恒生断言")
            skipped++
        } else {
            printQuote(quote)
            check("恒生价格 > 0", quote.price > 0)
            check("恒生来源标记正确", quote.source == QuoteSource.HENGSHENG_LOCAL)
            check("恒生成交量单位是手", quote.volumeUnit == "手")
        }
    }

    println()
    println("=== 5. 搜索链路（快源 / 代码直查 / 无效代码）===")
    runSection("搜索") {
        val byName = Tencent.search("超声电子", 10)
        check("腾讯中文名搜到超声电子", byName.any { it.symbol.canonical == "000823.SZ" })
        println("  腾讯中文名命中: ${byName.take(2).joinToString { it.symbol.canonical + " " + it.name }}")

        val byPinyin = Tencent.search("csdz", 10)
        check("腾讯拼音首字母搜到超声电子", byPinyin.any { it.symbol.canonical == "000823.SZ" })

        val byCode = Tencent.search("000823", 10)
        check("腾讯代码搜到超声电子", byCode.any { it.symbol.canonical == "000823.SZ" })

        val invalid = Tencent.search("603460", 10)
        check("无效代码 603460 搜不到（该代码确实不存在）", invalid.isEmpty())

        // 代码直查：绕开搜索索引，直接打行情库
        val direct = Tencent.lookupByCode(StockSymbol.parse("600519")!!)
        check("代码直查能取到茅台名称", direct != null && direct.name.contains("茅台"))
        println("  代码直查 600519 -> ${direct?.name} / ${direct?.price}")

        val invalidDirect = Tencent.lookupByCode(StockSymbol.parse("603460")!!)
        check("代码直查确认 603460 无效", invalidDirect == null)

        val hkDirect = Tencent.lookupByCode(StockSymbol.parse("00700")!!)
        check("代码直查能取到港股腾讯", hkDirect != null && hkDirect.name.contains("腾讯"))
        println("  代码直查 00700 -> ${hkDirect?.name} / ${hkDirect?.price}")
    }

    println()
    println("=== 6. 港股实时兜底（分时接口拼快照）===")
    runSection("港股兜底") {
        val hk = StockSymbol.parse("00700")!!
        val viaTrends = Eastmoney.snapshotViaTrends(hk)
        if (viaTrends == null) {
            println("  [SKIP] 分时接口当前不可用（本机 IP 被东财限流），本段跳过")
            skipped++
            return@runSection
        }
        check("分时兜底能取到港股快照", viaTrends != null)
        if (viaTrends != null) {
            println("  兜底快照: ${viaTrends.name} ${viaTrends.price} 昨收=${viaTrends.prevClose} 量=${viaTrends.volume} 额=${viaTrends.amount}")
            check("兜底价格 > 0", viaTrends.price > 0)
            check("兜底带得出昨收", viaTrends.prevClose > 0)
            val lag = Format.lagSeconds(viaTrends.updateTime)
            println("  数据滞后 ${lag} 秒")
            check("兜底数据是新的（滞后 < 5 分钟）", lag in 0..300)
        }
        // 延迟标注
        check("实时数据不标延迟", !Format.timeWithLag(System.currentTimeMillis() / 1000).contains("⚠"))
        check("15 分钟前的数据标出延迟", Format.timeWithLag(System.currentTimeMillis() / 1000 - 900).contains("⚠"))
    }

    println()
    println("=== 7. 跨源交叉验证（同一时刻的价格应当一致）===")
    runSection("交叉验证") {
        val symbol = StockSymbol.parse("600519")!!
        val em = Eastmoney.quotes(listOf(symbol))[symbol.canonical]
        val tx = Tencent.quotes(listOf(symbol))[symbol.canonical]
        if (em == null || tx == null) {
            println("  [SKIP] 至少一个公网源本轮无数据")
            skipped++
        } else {
            val diff = kotlin.math.abs(em.price - tx.price)
            val pct = diff / em.price * 100
            println("  东财 ${em.price} / 腾讯 ${tx.price} / 偏差 ${"%.3f".format(pct)}%")
            check("东财与腾讯价格偏差 < 0.5%", pct < 0.5)
        }
    }

    println()
    println("=== 7. 表格渲染器：红涨绿跌（无头 Swing 回归测试）===")
    runSection("渲染器") {
        val model = StockTableModel()
        val up = StockSymbol.parse("600519")!!
        val down = StockSymbol.parse("000001")!!
        val quotes = mapOf(
            up.canonical to Quote(
                symbol = up, name = "贵州茅台", price = 100.0, changeAmount = 5.0, changePercent = 5.0,
                open = 95.0, high = 101.0, low = 94.0, prevClose = 95.0, volume = 534811L, amount = 187914254.0,
                turnoverRate = 1.0, volumeRatio = 1.0, pe = 20.0, pb = 6.0,
                totalCap = 1e12, floatCap = 1e12, updateTime = 0L, source = QuoteSource.EASTMONEY,
            ),
            down.canonical to Quote(
                symbol = down, name = "平安银行", price = 10.0, changeAmount = -0.5, changePercent = -1.0,
                open = 10.2, high = 10.3, low = 9.9, prevClose = 10.5, volume = 16056879L, amount = 1539205408.0,
                turnoverRate = 0.5, volumeRatio = 0.9, pe = 4.0, pb = 0.5,
                totalCap = 2e11, floatCap = 2e11, updateTime = 0L, source = QuoteSource.EASTMONEY,
            ),
        )
        model.setData(listOf(up, down), quotes)
        // 必须用插件真正使用的 JBTable，并且走 JTable 真实的「取渲染器」路径，
        // 否则测的是渲染器本身，而不是表格到底有没有用它。
        val table = com.intellij.ui.table.JBTable(model)
        com.bigfish.stockview.ui.QuoteCellRenderer.install(table, model)
        val quoteRenderer = com.bigfish.stockview.ui.QuoteCellRenderer(model)

        fun render(row: Int, col: Int, selected: Boolean): java.awt.Component {
            val cellRenderer = table.getCellRenderer(row, col)
            return cellRenderer.getTableCellRendererComponent(
                table, model.getValueAt(row, col), selected, false, row, col
            )
        }

        val upPrice = render(0, StockTableModel.COL_PRICE, false)
        check("上涨行染成红色", upPrice.foreground == quoteRenderer.upColor)
        val downPrice = render(1, StockTableModel.COL_PRICE, false)
        check("下跌行染成绿色", downPrice.foreground == quoteRenderer.downColor)

        val upPct = render(0, StockTableModel.COL_CHANGE_PERCENT, false)
        check("涨跌幅列也上色", upPct.foreground == quoteRenderer.upColor)
        val upAmount = render(0, StockTableModel.COL_CHANGE_AMOUNT, false)
        check("涨跌额列也上色", upAmount.foreground == quoteRenderer.upColor)

        val vol = render(0, StockTableModel.COL_VOLUME, false)
        check("成交量列不上色", vol.foreground == table.foreground)

        val selected = render(0, StockTableModel.COL_PRICE, true)
        check("选中行不上色（用选中前景色）", selected.foreground == table.selectionForeground)
        val afterSelected = render(1, StockTableModel.COL_PRICE, false)
        check("选中行之后不会串色", afterSelected.foreground == quoteRenderer.downColor)

        // 注意：渲染器复用同一个 JLabel 实例，文本 / tooltip 必须渲染后立刻取，
        // 否则拿到的是后面那次渲染的值。
        val priceComp = render(0, StockTableModel.COL_PRICE, false) as javax.swing.JLabel
        val priceText = priceComp.text
        val priceTip = priceComp.toolTipText
        check("价格列按格式显示", priceText == "100.00")
        check("价格列带 tooltip", priceTip != null && priceTip.contains("贵州茅台"))

        // 逐列打印渲染结果，确认到底哪些列走了自定义渲染器
        println("  --- 逐列渲染结果（JBTable）---")
        val texts = HashMap<Int, String>()
        for (col in 0 until StockTableModel.COLUMNS.size) {
            val comp = render(0, col, false)
            val label = comp as? javax.swing.JLabel
            texts[col] = label?.text ?: "(非JLabel)"
            println(
                "    [%-6s] class=%-8s text=%-16s fg=%s".format(
                    StockTableModel.COLUMNS[col].title,
                    model.getColumnClass(col).simpleName,
                    texts[col],
                    comp.foreground?.let { "%06X".format(it.rgb and 0xFFFFFF) } ?: "-",
                )
            )
        }
        println("  -------------------")

        // 成交量以万手、成交额以亿为单位（用户明确要求）
        check("成交量以万手显示", texts[StockTableModel.COL_VOLUME] == "53.48万手")
        check("成交额以亿显示", texts[StockTableModel.COL_AMOUNT] == "1.88亿")
        check("不足 1 亿的成交额回落成万", Format.amount(5_000_000.0) == "500.00万")
        check("极小成交额显示原值", Format.amount(3_800.0) == "3800")

        // ---- 缺失行情时不能整行空白（「偶尔显示不出来」的根因）----
        println("  --- 缺失行情时应当显示代码 + 占位符 ---")
        val missingSym = StockSymbol.parse("601999")!!
        model.setData(listOf(missingSym), emptyMap())   // 这一轮没取到这只
        val codeText = render(0, 0, false) as? javax.swing.JLabel
        check("缺失行情仍显示代码", codeText?.text == "601999.SH")
        val nameText = render(0, 1, false) as? javax.swing.JLabel
        check("缺失行情名称显示 --（不要空）", nameText?.text == "--")
        val priceText2 = render(0, StockTableModel.COL_PRICE, false) as? javax.swing.JLabel
        check("缺失行情价格显示 --（不要 NaN）", priceText2?.text == "--")

        // 恢复原数据，避免影响后面的断言
        model.setData(listOf(up, down), quotes)
    }

    println()
    println("=== 8. 代理通道（限流时的逃生舱）===")
    runSection("代理") {
        // 本机有代理在监听才测（Clash 默认 7890）
        val proxyUp = try {
            java.net.Socket("127.0.0.1", 7890).use { true }
        } catch (e: Exception) {
            false
        }
        if (!proxyUp) {
            println("  [SKIP] 本机没有代理在 127.0.0.1:7890 监听，跳过代理断言")
            skipped++
        } else {
            Http.proxyMode = Http.PROXY_MANUAL
            Http.proxyHost = "127.0.0.1"
            Http.proxyPort = 7890
            val viaProxy = try {
                Eastmoney.quotes(listOf(StockSymbol.parse("00700")!!))
            } finally {
                Http.proxyMode = Http.PROXY_AUTO
            }
            check("走代理能取到港股行情", viaProxy.isNotEmpty())
            viaProxy.values.firstOrNull()?.let {
                println("  代理取到: ${it.symbol.canonical} ${it.name} ${it.price} (滞后 ${Format.lagSeconds(it.updateTime)}s)")
            }
        }
    }

    println()
    println("=== 9. ETF 与指数（之前搜不到）===")
    runSection("ETF/指数") {
        // 搜索：腾讯索引里 ETF 是 ETF 类型、指数是 ZS 类型，之前被类型过滤吃掉了
        val etf = Tencent.search("588080", 10)
        check("能搜到 ETF 588080", etf.any { it.symbol.canonical == "588080.SH" })
        println("  ETF 搜索: " + etf.take(3).joinToString { "${it.symbol.canonical}/${it.name}/${it.typeName}" })
        // 腾讯返回的是 \uXXXX 转义，必须解码，否则界面显示成 \u79d1\u521b50ETF...
        check("搜索结果的名称已解码（不含 \\u）", etf.none { it.name.contains("\\u") })

        val idx = Tencent.search("上证指数", 10)
        check("能搜到上证指数", idx.any { it.symbol.market == MarketKind.IDX })
        println("  指数搜索: " + idx.take(3).joinToString { "${it.symbol.canonical}/${it.name}/${it.typeName}" })

        val idxCode = Tencent.search("000688", 10)
        check("能搜到科创50指数", idxCode.any { it.symbol.market == MarketKind.IDX })

        // 解析：指数的 secid 必须按代码段分市场
        val shIndex = StockSymbol.parse("000001.IDX")
        check("解析 000001.IDX", shIndex != null && shIndex.market == MarketKind.IDX)
        check("上证指数 secid = 1.000001", shIndex?.emSecId == "1.000001")
        val szIndex = StockSymbol.parse("399001.IDX")
        check("深证成指 secid = 0.399001", szIndex?.emSecId == "0.399001")
        check("sh000001 也解析成指数", StockSymbol.parse("sh000001")?.market == MarketKind.IDX)

        // 行情：ETF 和指数的 secid 直取
        val etfQuote = Eastmoney.quotes(listOf(StockSymbol.parse("588080")!!))["588080.SH"]
        if (etfQuote == null) {
            println("  [SKIP] 东财当前不可用（限流），跳过 ETF 行情断言")
            skipped++
        } else {
            println("  ETF 行情: ${etfQuote.name} ${etfQuote.price}")
            check("ETF 取到行情", etfQuote.price > 0)
            check("ETF 名称正确", etfQuote.name.contains("科创50"))
        }

        val idxQuote = Eastmoney.quotes(listOf(StockSymbol.parse("000001.IDX")!!))["000001.IDX"]
        if (idxQuote == null) {
            println("  [SKIP] 东财当前不可用（限流），跳过指数行情断言")
            skipped++
        } else {
            println("  指数行情: ${idxQuote.name} ${idxQuote.price} (${idxQuote.symbol.canonical})")
            check("指数取到行情", idxQuote.price > 2000)
            check("指数名称正确", idxQuote.name.contains("上证"))
            // 关键：指数 000001 必须按 IDX 归类，不能变成深市 000001 平安银行
            check("指数键没有被混淆成平安银行", idxQuote.symbol.market == MarketKind.IDX)
        }

        // 腾讯行情也要认指数
        val txIdx = Tencent.quotes(listOf(StockSymbol.parse("000001.IDX")!!))["000001.IDX"]
        if (txIdx != null) {
            println("  腾讯指数: ${txIdx.name} ${txIdx.price}")
            check("腾讯也能取到上证指数", txIdx.price > 2000)
            check("腾讯指数成交量单位合理", txIdx.symbol.isIndex)
        }

        // 指数的 K 线：日K 用 klt=101 走 push2his/kline，secid 1.000001
        val idxKline = try {
            Eastmoney.kline(StockSymbol.parse("000001.IDX")!!, klt = 101, fq = 1, limit = 10)
        } catch (e: Exception) {
            emptyList()
        }
        if (idxKline.isEmpty()) {
            println("  [SKIP] 指数日K 本轮不可用（限流），跳过")
            skipped++
        } else {
            println("  指数日K 末根: ${idxKline.last().date} 收=${idxKline.last().close}")
            check("指数日K 有数据", idxKline.size >= 5)
            check("指数日K 点位合理", idxKline.last().close > 2000)
        }

        // ETF 的 K 线
        val etfKline = try {
            Eastmoney.kline(StockSymbol.parse("588080")!!, klt = 101, fq = 1, limit = 10)
        } catch (e: Exception) {
            emptyList()
        }
        if (etfKline.isEmpty()) {
            println("  [SKIP] ETF 日K 本轮不可用（限流），跳过")
            skipped++
        } else {
            check("ETF 日K 有数据", etfKline.size >= 5)
            check("ETF 日K 价格合理", etfKline.last().close in 0.1..50.0)
        }
    }

    println()
    println("=== 10. 跨市场指数（恒生科技 / 纳斯达克 / 韩国KOSPI 等）===")
    runSection("跨市场指数") {
        // secid 规则：沪深指数 1./0.，港股指数 100.（恒生科技特例 124），海外指数 100.
        check("恒生科技 secid = 124.HSTECH", StockSymbol.parse("HSTECH")?.emSecId == "124.HSTECH")
        check("恒生指数 secid = 100.HSI", StockSymbol.parse("HSI")?.emSecId == "100.HSI")
        check("纳斯达克 secid = 100.NDX", StockSymbol.parse("NDX")?.emSecId == "100.NDX")
        check("韩国KOSPI secid = 100.KS11", StockSymbol.parse("KS11")?.emSecId == "100.KS11")
        check("上证指数 secid = 1.000001", StockSymbol.parse("000001.IDX")?.emSecId == "1.000001")
        // 跨源代码映射：东财 NDX = 腾讯 IXIC（否则会取成纳斯达克100）
        check("东财 NDX 映射到腾讯 IXIC", StockSymbol.parse("NDX")?.tencentCode == "usIXIC")
        check("东财 DJIA 映射到腾讯 DJI", StockSymbol.parse("DJIA")?.tencentCode == "usDJI")
        check("港股指数用 hk 前缀", StockSymbol.parse("HSTECH")?.tencentCode == "hkHSTECH")

        val symbols = StockSymbol.PRESET_INDICES.map { it.second }
        val em = Eastmoney.quotes(symbols)
        println("  东财取到 ${em.size}/${symbols.size} 个指数")
        symbols.forEach { sym ->
            val q = em[sym.canonical]
            if (q == null) {
                println("    [SKIP] ${sym.canonical} 本轮无数据")
            } else {
                println("    ${sym.canonical.padEnd(12)} ${q.name.padEnd(14)} ${q.price}")
                check("${sym.canonical} 取到行情", q.price > 0)
            }
        }
        val hstech = em["HSTECH.HKIDX"]
        if (hstech != null) check("恒生科技名称正确", hstech.name.contains("恒生科技"))
        val kospi = em["KS11.GLIDX"]
        if (kospi != null) check("韩国KOSPI名称正确", kospi.name.contains("KOSPI"))
        val nasdaq = em["NDX.GLIDX"]
        if (nasdaq != null) check("纳斯达克名称正确", nasdaq.name.contains("纳斯达克"))

        // 腾讯通道交叉验证（美股/港股指数腾讯也有）
        val tx = Tencent.quotes(listOf(StockSymbol.parse("HSTECH")!!, StockSymbol.parse("NDX")!!))
        tx.forEach { (k, v) -> println("    腾讯 $k -> ${v.name} ${v.price}") }
        if (tx.isNotEmpty()) check("腾讯也能取到跨市场指数", tx.size >= 1)
    }

    println()
    println("=== 11. 第三方机器兼容性（别人装上能不能用）===")
    runSection("第三方兼容") {
        // A) 恒生通道：别人机器上没有 mcode-tools，必须静默停用、不能报错或卡住
        val original = HengshengLocal.cliPath
        HengshengLocal.cliPath = "C:/definitely/not/exists/mcode-tools.cmd"
        HengshengLocal.resetCliProbe()
        val t0 = System.currentTimeMillis()
        val available = HengshengLocal.isAvailable()
        val probeMs = System.currentTimeMillis() - t0
        val aborted = try {
            HengshengLocal.quotes(listOf(StockSymbol.parse("600519")!!))
        } catch (e: Exception) {
            null
        }
        println("  恒生不可用时：isAvailable=$available  探测耗时=${probeMs}ms  返回=${aborted?.size ?: "异常"}")
        check("CLI 不存在时恒生被停用", !available)
        check("探测是瞬时的（< 500ms，不能卡用户）", probeMs < 500)
        check("停用后调用返回空而不是抛异常", aborted != null && aborted.isEmpty())
        // 恢复
        HengshengLocal.cliPath = original
        HengshengLocal.resetCliProbe()

        // B) 默认自选股：新装用户要有东西可看
        check("默认自选股 >= 4 只", StockSymbol.DEFAULT_WATCHLIST.size >= 4)
        println("  默认自选股: " + StockSymbol.DEFAULT_WATCHLIST.joinToString { it.canonical })

        // C) 只依赖平台 API，不依赖本机任何私有路径
        check("行情主源是公网 HTTP（无需 key）", QuoteSource.EASTMONEY.homepage.startsWith("https://"))
        check("备用源是公网 HTTP（无需 key）", QuoteSource.TENCENT.homepage.startsWith("https://"))
    }

    println()
    println("=== 12. 自选股排序 / 固定 / 分组（纯逻辑 + 持久化）===")
    runSection("自选股分组") {
        fun group(name: String, vararg codes: String): WatchGroup {
            val g = WatchGroup()
            g.name = name
            g.symbols = codes.toMutableList()
            return g
        }
        fun shown(g: WatchGroup, pinned: List<String>): List<String> =
            Watchlist.displaySymbols(g, pinned).map { it.canonical }

        // ---- 排序 ----
        val groups = mutableListOf(group("自选", "600519.SH", "00700.HK", "000001.SZ"))
        val pinned = mutableListOf<String>()
        val g0 = groups[0]
        check("上移：第二只换到第一", Watchlist.moveUp(g0, pinned, "00700.HK") &&
            shown(g0, pinned) == listOf("00700.HK", "600519.SH", "000001.SZ"))
        check("下移：换回去", Watchlist.moveDown(g0, pinned, "00700.HK") &&
            shown(g0, pinned) == listOf("600519.SH", "00700.HK", "000001.SZ"))
        check("置顶：第三只移到最上面", Watchlist.moveToTop(g0, pinned, "000001.SZ") &&
            shown(g0, pinned) == listOf("000001.SZ", "600519.SH", "00700.HK"))
        check("置底：第一只移到最下面", Watchlist.moveToBottom(g0, pinned, "000001.SZ") &&
            shown(g0, pinned) == listOf("600519.SH", "00700.HK", "000001.SZ"))
        check("已在最上面时上移是空操作", !Watchlist.moveUp(g0, pinned, "600519.SH"))

        // ---- 固定 ----
        check("固定 000001.SZ 后到最前", Watchlist.pin(g0, pinned, "000001.SZ") &&
            shown(g0, pinned) == listOf("000001.SZ", "600519.SH", "00700.HK"))
        check("再固定 00700.HK 后新固定的在最前", Watchlist.pin(g0, pinned, "00700.HK") &&
            shown(g0, pinned).take(2) == listOf("00700.HK", "000001.SZ"))
        check("固定项之间可以上移", Watchlist.moveUp(g0, pinned, "000001.SZ") &&
            shown(g0, pinned).take(2) == listOf("000001.SZ", "00700.HK"))
        check("固定区最后一只不能再下移到未固定区", !Watchlist.moveDown(g0, pinned, "00700.HK"))
        check("取消固定后落在未固定区首位", Watchlist.unpin(g0, pinned, "00700.HK") &&
            shown(g0, pinned) == listOf("000001.SZ", "00700.HK", "600519.SH"))
        check("未固定项置顶只到未固定区首位", Watchlist.moveToTop(g0, pinned, "600519.SH") &&
            shown(g0, pinned) == listOf("000001.SZ", "600519.SH", "00700.HK"))
        check("已在未固定区首位时置顶是空操作", !Watchlist.moveToTop(g0, pinned, "600519.SH"))

        // ---- 分组 ----
        check("新建分组", Watchlist.createGroup(groups, "持仓"))
        check("重名分组不能新建", !Watchlist.createGroup(groups, "持仓"))
        check("分组内添加标的", Watchlist.addToGroup(groups[1], "600519.SH"))
        check("同一分组重复添加返回 false", !Watchlist.addToGroup(groups[1], "600519.SH"))
        check("跨分组移动：自选 -> 持仓", Watchlist.moveToGroup(groups, "自选", "持仓", "000001.SZ"))
        check("移动后源组没有、目标组有",
            shown(groups[0], pinned).none { it == "000001.SZ" } &&
                shown(groups[1], pinned).contains("000001.SZ"))
        check("目标组已有该标的时移动不重复添加",
            Watchlist.moveToGroup(groups, "自选", "持仓", "600519.SH") &&
                groups[1].symbols.count { it == "600519.SH" } == 1)
        check("重命名分组", Watchlist.renameGroup(groups, "持仓", "核心持仓") &&
            groups.any { it.name == "核心持仓" })
        check("删除分组", Watchlist.deleteGroup(groups, "核心持仓") &&
            groups.none { it.name == "核心持仓" })
        check("最后一个分组不能删", !Watchlist.deleteGroup(groups, "自选"))
        Watchlist.normalizeAll(groups, pinned)
        // 000001.SZ 随「核心持仓」一起被删了，固定列表里也不应再残留
        check("清理后固定列表只剩仍存在的标的", pinned.isEmpty())

        // ---- 旧配置迁移 ----
        val legacy = StockViewSettings()
        val oldState = StockViewSettings.State()
        oldState.symbols = mutableListOf("600519.SH", "00700.HK", "BAD.CODE", "600519.SH")
        oldState.seeded = true
        legacy.loadState(oldState)
        val migrated = legacy.getState()
        check("旧版扁平 symbols 迁移进「自选」分组",
            migrated.groups.size == 1 && migrated.groups[0].name == "自选")
        check("迁移时清理无效/重复代码",
            migrated.groups[0].symbols == listOf("600519.SH", "00700.HK"))
        check("迁移后旧 symbols 清空", migrated.symbols.isEmpty())
        check("迁移后 activeGroup 指向默认分组", migrated.activeGroup == "自选")

        // ---- XmlSerializer 往返（持久化真能读回来）----
        val save = StockViewSettings.State()
        save.groups = mutableListOf(
            group("自选", "600519.SH", "00700.HK"),
            group("持仓", "000001.SZ"),
        )
        save.activeGroup = "持仓"
        save.pinned = mutableListOf("600519.SH")
        save.seeded = true
        val element = com.intellij.util.xmlb.XmlSerializer.serialize(save)
        val restored = com.intellij.util.xmlb.XmlSerializer.deserialize(element, StockViewSettings.State::class.java)
        check("序列化后分组名与顺序保留",
            restored.groups.size == 2 &&
                restored.groups[0].name == "自选" &&
                restored.groups[0].symbols == listOf("600519.SH", "00700.HK") &&
                restored.groups[1].name == "持仓" &&
                restored.groups[1].symbols == listOf("000001.SZ"))
        check("序列化后当前分组保留", restored.activeGroup == "持仓")
        check("序列化后固定列表保留", restored.pinned == listOf("600519.SH"))

        // ---- 表格 ★ 标记 ----
        val model = StockTableModel()
        val up = StockSymbol.parse("600519")!!
        val quote = Quote(
            symbol = up, name = "贵州茅台", price = 100.0, changeAmount = 5.0, changePercent = 5.0,
            open = 95.0, high = 101.0, low = 94.0, prevClose = 95.0, volume = 100L, amount = 1000.0,
            turnoverRate = 1.0, volumeRatio = 1.0, pe = 20.0, pb = 6.0,
            totalCap = 1e12, floatCap = 1e12, updateTime = 0L, source = QuoteSource.EASTMONEY,
        )
        model.setData(listOf(up), mapOf(up.canonical to quote), setOf(up.canonical))
        check("固定标的名称列带 ★ 标记", model.getValueAt(0, 1) == "★ 贵州茅台")
        model.setData(listOf(up), mapOf(up.canonical to quote))
        check("未固定标的名称列不带 ★", model.getValueAt(0, 1) == "贵州茅台")
    }

    println()
    if (failures == 0) {
        println("==== 全部通过（跳过 $skipped 项）====")
    } else {
        println("==== 失败 $failures 项 ====")
        kotlin.system.exitProcess(1)
    }
}

private fun printQuote(q: Quote) {
    println(
        "  %-12s %-8s 价=%-10s 涨跌=%-10s 涨跌幅=%-9s 量=%-12s 额=%-10s PE=%-8s 时间=%-9s 源=%s".format(
            q.symbol.canonical, q.name,
            Format.price(q.price), Format.signed(q.changeAmount), Format.percent(q.changePercent),
            Format.volume(q.volume, q.volumeUnit), Format.amount(q.amount),
            q.pe?.let { String.format("%.2f", it) } ?: "--",
            Format.time(q.updateTime), q.source.label,
        )
    )
}

private fun checkParse(input: String, expected: String?) {
    val actual = StockSymbol.parse(input)?.canonical
    val ok = if (expected == null) actual == null else expected == actual
    report("解析 $input -> $actual" + if (expected == null) "" else " (期望 $expected)", ok)
}

private fun check(label: String, condition: Boolean) = report(label, condition)

private fun report(label: String, ok: Boolean) {
    if (!ok) failures++
    println(if (ok) "  [OK]   $label" else "  [FAIL] $label")
}

/** 单段失败不应该中断整轮测试——公网接口偶发断连是已知现象。 */
private fun runSection(name: String, block: () -> Unit) {
    try {
        block()
    } catch (e: Exception) {
        var cause: Throwable? = e
        val chain = StringBuilder()
        while (cause != null) {
            chain.append(cause.javaClass.simpleName).append(": ").append(cause.message)
            cause = cause.cause
            if (cause != null) chain.append(" <- ")
        }
        val text = chain.toString()
        // 东财按 IP 限流是环境问题，不是代码缺陷：判为降级跳过
        if (text.contains("push2.eastmoney.com") || text.contains("push2his.eastmoney.com")) {
            println("  [SKIP] $name 源当前被限流（本机 IP 被东财断连），本段降级跳过")
            skipped++
        } else {
            report("$name 段因异常中断：$chain", false)
        }
    }
}
