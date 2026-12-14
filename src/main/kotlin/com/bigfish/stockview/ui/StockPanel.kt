package com.bigfish.stockview.ui

import com.bigfish.stockview.core.Coinglass
import com.bigfish.stockview.core.Format
import com.bigfish.stockview.core.MarketKind
import com.bigfish.stockview.core.Quote
import com.bigfish.stockview.core.QuoteSource
import com.bigfish.stockview.core.QuoteService
import com.bigfish.stockview.core.StockSymbol
import com.bigfish.stockview.core.TradingSession
import com.bigfish.stockview.settings.StockViewSettings
import com.bigfish.stockview.ui.chart.ChartPanel
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.FlowLayout
import java.awt.GridLayout
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.TableRowSorter

/**
 * 行情工具窗口：自选股列表 + 详情图。
 */
class StockToolWindowFactory : ToolWindowFactory {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = StockPanel(project)
        val content = com.intellij.ui.content.ContentFactory.getInstance().createContent(panel, "", false)
        content.setDisposer(panel)
        toolWindow.contentManager.addContent(content)
    }
}

class StockPanel(private val project: Project) : JPanel(BorderLayout()), com.intellij.openapi.Disposable {

    private val service: QuoteService =
        ApplicationManager.getApplication().getService(QuoteService::class.java)

    private val model = StockTableModel()
    private val table = JBTable(model)
    private val chart = ChartPanel()

    private val statusLabel = JBLabel()
    private val detailLabel = JBLabel()
    private val viewCombo = JComboBox(arrayOf("日K", "分时"))
    private val fqCombo = JComboBox(arrayOf("不复权", "前复权", "后复权"))
    private val maCheckBox = JCheckBox("MA", true)

    private var currentSymbol: StockSymbol? = null

    /**
     * 三条异步取数路径各自的令牌。
     *
     * 踩过的坑：三条路径共用一个 `requestId` 时，恒生慢路径会先把计数器加一，
     * 于是公网快路径回来时发现"令牌不匹配"就把结果丢掉——表现就是
     * **点了别的股票，下面的分时图不切换**（只有恒生成功时才会切）。
     */
    private var chartFastToken = 0
    private var chartSlowToken = 0
    private var refineToken = 0

    /** A 股习惯：红涨绿跌。 */
    private val upColor = JBColor(Color(0xE1, 0x4C, 0x4C), Color(0xE1, 0x4C, 0x4C))
    private val downColor = JBColor(Color(0x18, 0xA0, 0x5E), Color(0x18, 0xA0, 0x5E))

    private val listener = QuoteService.QuoteListener { onQuotesUpdated() }

    init {
        border = JBUI.Borders.empty()
        add(buildToolbar(), BorderLayout.NORTH)
        add(buildCenter(), BorderLayout.CENTER)
        add(buildDetail(), BorderLayout.SOUTH)

        table.rowSorter = TableRowSorter(model)
        table.setShowGrid(false)
        table.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        table.selectionModel.addListSelectionListener {
            if (!it.valueIsAdjusting) onSelectionChanged()
        }
        QuoteCellRenderer.install(table, model)
        table.rowHeight = 22
        // 固定列宽：否则工具窗口一窄，代码列就被截成 "60082.."，看不出完整代码
        table.autoResizeMode = JTable.AUTO_RESIZE_OFF
        StockTableModel.COLUMNS.forEachIndexed { index, column ->
            table.columnModel.getColumn(index).preferredWidth = column.width
        }

        viewCombo.addActionListener { loadChart() }
        fqCombo.addActionListener { loadChart() }
        maCheckBox.addActionListener { chart.showMA = maCheckBox.isSelected; chart.repaint() }

        service.addListener(listener)
        service.start()
        refreshTable()
        activePanel = this
    }

    override fun dispose() {
        service.removeListener(listener)
        if (activePanel === this) activePanel = null
    }

    // ------------------------------------------------------------- 布局

    private fun buildToolbar(): JPanel {
        val panel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2))
        panel.border = JBUI.Borders.empty(2, 4)

        panel.add(JButton("搜索添加").apply {
            addActionListener { openSearchDialog() }
        })
        panel.add(JButton("删除").apply {
            addActionListener { removeSelected() }
        })
        panel.add(JButton("刷新").apply {
            addActionListener { service.refreshNow() }
        })

        panel.add(JBLabel("间隔"))
        val intervalCombo = JComboBox(arrayOf("1秒", "2秒", "3秒", "5秒", "10秒", "30秒"))
        intervalCombo.selectedItem = "${StockViewSettings.getInstance().state.refreshIntervalSeconds}秒"
        intervalCombo.addActionListener {
            val text = intervalCombo.selectedItem?.toString() ?: return@addActionListener
            text.removeSuffix("秒").toIntOrNull()?.let {
                StockViewSettings.getInstance().state.refreshIntervalSeconds = it
                service.refreshNow()
            }
        }
        panel.add(intervalCombo)
        // 实测：突发请求会触发东财按 IP 的速率限制，1 秒一刷很容易被打断
        panel.add(JBLabel("<html><font color='#8A8F99'>⚠ 1秒易触发东财限流</font></html>"))

        panel.add(statusLabel)
        return panel
    }

    private fun buildCenter(): JPanel {
        val scroll = JBScrollPane(table)
        scroll.border = JBUI.Borders.empty()
        val holder = JPanel(BorderLayout())
        holder.add(scroll, BorderLayout.CENTER)
        return holder
    }

    private fun buildDetail(): JPanel {
        val panel = JPanel(BorderLayout())
        panel.border = JBUI.Borders.compound(
            JBUI.Borders.customLineTop(JBColor.border()),
        )

        detailLabel.border = JBUI.Borders.empty(4, 6)
        detailLabel.text = "<html>选择一只标的查看详情</html>"

        val controls = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2))
        controls.add(JBLabel("视图"))
        controls.add(viewCombo)
        controls.add(JBLabel("复权"))
        controls.add(fqCombo)
        controls.add(maCheckBox)

        val header = JPanel(BorderLayout())
        header.add(detailLabel, BorderLayout.CENTER)
        header.add(controls, BorderLayout.EAST)

        val chartHolder = JPanel(BorderLayout())
        chartHolder.add(chart, BorderLayout.CENTER)
        chartHolder.border = JBUI.Borders.empty(0, 4)

        val body = JPanel(BorderLayout())
        body.add(header, BorderLayout.NORTH)
        body.add(chartHolder, BorderLayout.CENTER)

        panel.add(body, BorderLayout.CENTER)
        return panel
    }

    // ------------------------------------------------------------- 行为

    private fun openSearchDialog() {
        val dialog = SymbolSearchDialog(project)
        if (dialog.showAndGet() && dialog.selectedSymbol != null) {
            val symbol = dialog.selectedSymbol!!
            if (service.addSymbol(symbol)) {
                selectSymbol(symbol)
            }
        }
    }

    private fun removeSelected() {
        val row = table.selectedRow
        if (row < 0) {
            com.intellij.openapi.ui.Messages.showInfoMessage(
                project,
                "请先在表格中选中要删除的标的。",
                "删除自选股",
            )
            return
        }
        val symbol = model.symbolAt(table.convertRowIndexToModel(row)) ?: return
        service.removeSymbol(symbol)
        if (currentSymbol?.canonical == symbol.canonical) {
            currentSymbol = null
            detailLabel.text = "<html>选择一只标的查看详情</html>"
            chart.candles = emptyList()
            chart.trends = emptyList()
            chart.repaint()
        }
    }

    /** 供「工具 → 删除自选股」菜单动作调用。 */
    fun removeSelectedSymbol() = removeSelected()

    private fun onSelectionChanged() {
        val row = table.selectedRow
        if (row < 0) return
        val symbol = model.symbolAt(table.convertRowIndexToModel(row)) ?: return
        if (symbol.canonical == currentSymbol?.canonical) return
        currentSymbol = symbol
        // 标题立即切到新标的（用缓存里的行情），不等网络
        updateDetail()
        loadChart()
        refineWithHengsheng(symbol)
    }

    /**
     * 用恒生（本机连接器）再取一次权威快照覆盖缓存。
     * 恒生一次调用约 3 秒，所以放在后台线程，且失败不阻塞任何东西。
     */
    private fun refineWithHengsheng(symbol: StockSymbol) {
        val token = ++refineToken
        ApplicationManager.getApplication().executeOnPooledThread {
            val refined = try {
                service.refineWithHengsheng(symbol)
            } catch (e: Exception) {
                null
            } ?: return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater {
                if (token != refineToken) return@invokeLater
                if (currentSymbol?.canonical != symbol.canonical) return@invokeLater
                service.overrideQuote(refined)
                updateDetail()
            }
        }
    }

    private fun selectSymbol(symbol: StockSymbol) {
        val index = service.symbols().indexOfFirst { it.canonical == symbol.canonical }
        if (index < 0) return
        val viewRow = table.convertRowIndexToView(index)
        if (viewRow >= 0) {
            table.setRowSelectionInterval(viewRow, viewRow)
        }
    }

    private fun loadChart() {
        val symbol = currentSymbol ?: return
        // 三条异步路径各自独立的令牌：共用一个令牌会让「恒生慢路径」把
        // 「公网快路径」的结果作废，表现为点了股票图表不切换。
        val fastToken = ++chartFastToken
        val slowToken = ++chartSlowToken
        val mode = if (viewCombo.selectedIndex == 1) ChartPanel.Mode.TREND else ChartPanel.Mode.DAY
        val fq = fqCombo.selectedIndex
        val limit = StockViewSettings.getInstance().state.klineLimit

        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (mode == ChartPanel.Mode.DAY) {
                    val candles = service.loadKlineFast(symbol, klt = 101, fq = fq, limit = limit)
                    ApplicationManager.getApplication().invokeLater {
                        if (fastToken != chartFastToken) return@invokeLater
                        chart.mode = ChartPanel.Mode.DAY
                        chart.candles = candles
                        chart.trends = emptyList()
                        chart.showMA = maCheckBox.isSelected
                        chart.repaint()
                    }
                } else {
                    val trends = service.loadTrendsFast(symbol)
                    val quote = service.quote(symbol)
                    ApplicationManager.getApplication().invokeLater {
                        if (fastToken != chartFastToken) return@invokeLater
                        chart.mode = ChartPanel.Mode.TREND
                        chart.trends = trends
                        chart.candles = emptyList()
                        chart.prevClose = quote?.prevClose ?: 0.0
                        chart.repaint()
                    }
                }
            } catch (e: Exception) {
                ApplicationManager.getApplication().invokeLater {
                    if (fastToken != chartFastToken) return@invokeLater
                    chart.candles = emptyList()
                    chart.trends = emptyList()
                    chart.emptyHint = "加载失败：${e.message ?: e.javaClass.simpleName}"
                    chart.repaint()
                }
            }
        }

        // 慢路径：恒生（本机）权威数据到了就替换上面的结果
        ApplicationManager.getApplication().executeOnPooledThread {
            try {
                if (mode == ChartPanel.Mode.DAY) {
                    val candles = service.loadKlineFromHengsheng(symbol, klt = 101, fq = fq, limit = limit)
                    if (candles.isEmpty()) return@executeOnPooledThread
                    ApplicationManager.getApplication().invokeLater {
                        if (slowToken != chartSlowToken) return@invokeLater
                        chart.candles = candles
                        chart.repaint()
                        updateDetail()
                    }
                } else {
                    val trends = service.loadTrendsFromHengsheng(symbol)
                    if (trends.isEmpty()) return@executeOnPooledThread
                    ApplicationManager.getApplication().invokeLater {
                        if (slowToken != chartSlowToken) return@invokeLater
                        chart.trends = trends
                        chart.repaint()
                        updateDetail()
                    }
                }
            } catch (e: Exception) {
                // 恒生不可用时保持公网结果，不打扰用户
            }
        }
    }

    private fun onQuotesUpdated() {
        refreshTable()
        updateStatus()
        updateDetail()
    }

    private fun refreshTable() {
        // 刷新会触发 fireTableDataChanged，把选中行冲掉；这里先把选中项记下来再恢复，
        // 否则每 3 秒刷新一次，用户刚选中的行就没了，「删除」也就点不动了。
        val selected = if (table.selectedRow >= 0) {
            model.symbolAt(table.convertRowIndexToModel(table.selectedRow))
        } else {
            null
        }
        val symbols = service.symbols()
        model.setData(symbols, service.allQuotes())

        // 当前详情标的已经不在自选股里了 → 清空详情。
        // 否则删除后下面还显示着那只已删掉的股票（截图里就是这么停在风语筑上的）。
        val current = currentSymbol
        if (current != null && symbols.none { it.canonical == current.canonical }) {
            currentSymbol = null
            detailLabel.text = "<html>选择一只标的查看详情</html>"
            chart.candles = emptyList()
            chart.trends = emptyList()
            chart.emptyHint = "暂无数据"
            chart.repaint()
        }

        if (selected != null) {
            val index = symbols.indexOfFirst { it.canonical == selected.canonical }
            if (index >= 0) {
                val viewRow = table.convertRowIndexToView(index)
                if (viewRow >= 0) table.setRowSelectionInterval(viewRow, viewRow)
            }
        }
    }

    private fun updateStatus() {
        val error = service.lastError
        val source = service.activeSource.label
        val oldestLag = service.allQuotes().values
            .map { Format.lagSeconds(it.updateTime) }
            .filter { it > 0 }
            .maxOrNull() ?: 0L
        val lagText = if (oldestLag > 180) " · 最旧 ${oldestLag / 60} 分前" else ""
        val text = if (error != null) {
            "<html><font color='#D93025'>● ${escape(error)}</font></html>"
        } else {
            val time = Format.time(service.lastUpdatedAt)
            "<html><font color='#1E8E3E'>● ${TradingSession.marketStatusLabel()} · $time · $source$lagText</font></html>"
        }
        statusLabel.text = text
    }

    private fun updateDetail() {
        val symbol = currentSymbol ?: return
        val quote = service.quote(symbol)
        if (quote == null) {
            detailLabel.text = "<html><b>${escape(symbol.canonical)}</b> 加载中…</html>"
            return
        }
        // 场外定价是美元计价，必须标出来，否则会被当港元看（29.6 USD ≈ 225.8 HKD）
        if (symbol.market == MarketKind.CG) {
            detailLabel.text = "<html>" +
                "<b>${escape(quote.symbol.canonical)} ${escape(quote.name)}</b> " +
                "<font color='${colorOf(quote)}'><b>${Format.price(quote.price)} USD " +
                "${Format.signed(quote.changeAmount)} (${Format.percent(quote.changePercent)})</b></font><br>" +
                "24h 高 ${Format.price(quote.high)} 低 ${Format.price(quote.low)} | " +
                "24h 合约额 ${Coinglass.formatVolumeUsd(quote.amount)} USD | " +
                "市值 ${Format.marketCap(quote.totalCap)} USD " +
                (quote.volumeRatio?.let { "| 资金费率 ${String.format("%.4f%%", it)} " } ?: "") +
                "<br><font color='#8A8F99'>7×24 场外定价 · 数据时间 ${Format.time(quote.updateTime)} · " +
                "[${quote.source.label}" +
                (if (quote.source == QuoteSource.HYPERLIQUID) "，15 秒级]" else "，约 5 分钟粒度]") +
                "</font>" +
                lagNotice(quote) +
                "</html>"
            return
        }
        val color = colorOf(quote)
        detailLabel.text = "<html>" +
            "<b>${escape(quote.symbol.canonical)} ${escape(quote.name)}</b> " +
            "<font color='$color'><b>${Format.price(quote.price)} " +
            "${Format.signed(quote.changeAmount)} (${Format.percent(quote.changePercent)})</b></font><br>" +
            "开 ${Format.price(quote.open)} 高 ${Format.price(quote.high)} 低 ${Format.price(quote.low)} " +
            "昨 ${Format.price(quote.prevClose)} | 量 ${Format.volume(quote.volume, quote.volumeUnit)} 额 ${Format.amount(quote.amount)} " +
            // 指数没有换手率/量比/PE/PB/市值，这些字段东财返回 "-"，这里统一显示 "--"
            "换手 ${quote.turnoverRate?.let { String.format("%.2f%%", it) } ?: "--"} " +
            "量比 ${quote.volumeRatio?.let { String.format("%.2f", it) } ?: "--"} " +
            "PE ${quote.pe?.let { String.format("%.2f", it) } ?: "--"} " +
            "PB ${quote.pb?.let { String.format("%.2f", it) } ?: "--"} " +
            (if (quote.symbol.isIndex) "" else "总市值 ${Format.marketCap(quote.totalCap)} ") +
            "更新 ${Format.time(quote.updateTime)} " +
            "<font color='#8A8F99'>[${quote.source.label}]</font>" +
            lagNotice(quote) +
            "</html>"
    }

    /** 涨红跌绿，平盘用中性灰。 */
    private fun colorOf(quote: Quote): String = when {
        quote.changeAmount > 0 -> "#E14C4C"
        quote.changeAmount < 0 -> "#18A05E"
        else -> "#4E535C"
    }

    /** 数据明显滞后时给出提醒（腾讯/新浪的港股会延迟 15~25 分钟）。 */
    private fun lagNotice(quote: Quote): String {
        val lag = Format.lagSeconds(quote.updateTime)
        if (lag <= 180) return ""
        return " <font color='#D93025'>⚠ 数据滞后 ${lag / 60} 分钟</font>"
    }

    private fun escape(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private fun quoteTooltip(quote: Quote): String = buildString {
        appendLine("${quote.symbol.canonical} ${quote.name}")
        appendLine("最新 ${Format.price(quote.price)}  ${Format.signed(quote.changeAmount)} (${Format.percent(quote.changePercent)})")
        appendLine("开 ${Format.price(quote.open)}  高 ${Format.price(quote.high)}  低 ${Format.price(quote.low)}  昨 ${Format.price(quote.prevClose)}")
        appendLine("量 ${Format.volume(quote.volume, quote.volumeUnit)}  额 ${Format.amount(quote.amount)}  换手 ${quote.turnoverRate ?: "--"}")
        appendLine("PE ${quote.pe ?: "--"}  PB ${quote.pb ?: "--"}  总市值 ${Format.marketCap(quote.totalCap)}")
        appendLine("更新时间 ${Format.time(quote.updateTime)}")
    }
    companion object {
        /** 当前打开的工具窗口面板，供菜单动作定位选中行。 */
        @Volatile
        var activePanel: StockPanel? = null
            private set
    }
}
