package com.bigfish.stockview.ui

import com.bigfish.stockview.core.Format
import com.bigfish.stockview.core.Quote
import com.bigfish.stockview.core.QuoteService
import com.bigfish.stockview.core.StockSymbol
import com.bigfish.stockview.core.TradingSession
import com.bigfish.stockview.settings.StockViewSettings
import com.bigfish.stockview.ui.chart.ChartPanel
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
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
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.RowSorter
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
    private val groupCombo = JComboBox<String>()
    private val pinButton = JButton("固定")
    private val viewCombo = JComboBox(arrayOf("日K", "分时"))
    private val fqCombo = JComboBox(arrayOf("不复权", "前复权", "后复权"))
    private val maCheckBox = JCheckBox("MA", true)

    private var currentSymbol: StockSymbol? = null

    /** 正在重建分组下拉框（避免程序改动触发选中事件）。 */
    private var updatingGroups = false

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
        // 右键菜单：上移/下移/置顶/置底、固定、移动到分组、从当前分组删除
        table.addMouseListener(object : MouseAdapter() {
            override fun mousePressed(e: MouseEvent) = maybeShowPopup(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowPopup(e)

            private fun maybeShowPopup(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val row = table.rowAtPoint(e.point)
                if (row >= 0) {
                    table.setRowSelectionInterval(row, row)
                    showRowMenu(e.x, e.y)
                }
            }
        })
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
        val bar = JPanel(GridLayout(2, 1))
        bar.add(buildGroupBar())
        bar.add(buildActionBar())
        return bar
    }

    /** 第一行：分组切换 + 分组管理 + 排序/固定。 */
    private fun buildGroupBar(): JPanel {
        val panel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2))
        panel.border = JBUI.Borders.empty(2, 4, 0, 4)

        panel.add(JBLabel("分组"))
        groupCombo.addActionListener {
            if (updatingGroups) return@addActionListener
            val name = groupCombo.selectedItem as? String ?: return@addActionListener
            if (name != service.activeGroupName()) {
                service.setActiveGroup(name)
                updatePinButton()
            }
        }
        panel.add(groupCombo)
        panel.add(compactButton("新建") { createGroup() })
        panel.add(compactButton("重命名") { renameGroup() })
        panel.add(compactButton("删组") { deleteGroup() })
        panel.add(compactButton("↑") { reorderSelected("上移") { service.moveUp(it) } }.apply { toolTipText = "上移一位" })
        panel.add(compactButton("↓") { reorderSelected("下移") { service.moveDown(it) } }.apply { toolTipText = "下移一位" })
        panel.add(compactButton("置顶") { reorderSelected("置顶") { service.moveToTop(it) } }.apply { toolTipText = "移到最上面" })
        pinButton.margin = JBUI.insets(1, 5)
        pinButton.toolTipText = "固定到最顶部（再点一次取消固定）"
        pinButton.addActionListener { togglePinSelected() }
        panel.add(pinButton)
        return panel
    }

    /** 第二行：搜索/删除/刷新/间隔/状态。 */
    private fun buildActionBar(): JPanel {
        val panel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2))
        panel.border = JBUI.Borders.empty(0, 4, 2, 4)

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

    private fun compactButton(text: String, action: () -> Unit): JButton =
        JButton(text).apply {
            margin = JBUI.insets(1, 5)
            addActionListener { action() }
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
            } else {
                Messages.showInfoMessage(
                    project,
                    "「${symbol.canonical}」已在当前分组「${service.activeGroupName()}」中。",
                    "添加自选股",
                )
                selectSymbol(symbol)
            }
        }
    }

    private fun removeSelected() {
        val symbol = selectedSymbol()
        if (symbol == null) {
            Messages.showInfoMessage(project, "请先在表格中选中要删除的标的。", "删除自选股")
            return
        }
        deleteSymbol(symbol)
    }

    private fun deleteSymbol(symbol: StockSymbol) {
        service.removeSymbol(symbol)
        if (currentSymbol?.canonical == symbol.canonical) {
            currentSymbol = null
            detailLabel.text = "<html>选择一只标的查看详情</html>"
            chart.candles = emptyList()
            chart.trends = emptyList()
            chart.emptyHint = "暂无数据"
            chart.repaint()
        }
    }

    /** 供「工具 → 删除自选股」菜单动作调用。 */
    fun removeSelectedSymbol() = removeSelected()

    // ------------------------------------------------------------- 排序 / 固定 / 分组

    private fun selectedSymbol(): StockSymbol? {
        val row = table.selectedRow
        if (row < 0) return null
        return model.symbolAt(table.convertRowIndexToModel(row))
    }

    /** 点列头排序后视图顺序会盖掉手工顺序；做排序/固定操作前先恢复手工顺序。 */
    private fun resetSort() {
        val sorter = table.rowSorter as? TableRowSorter<*> ?: return
        if (sorter.sortKeys.isNotEmpty()) sorter.sortKeys = emptyList<RowSorter.SortKey>()
    }

    private fun reorderSelected(title: String, action: (StockSymbol) -> Unit) {
        val symbol = selectedSymbol()
        if (symbol == null) {
            Messages.showInfoMessage(project, "请先在表格中选中一只标的。", title)
            return
        }
        resetSort()
        action(symbol)
        // 排序后选中行跟着被移动的标的走，方便连续点上移/下移
        selectSymbol(symbol)
        updatePinButton()
    }

    private fun togglePinSelected() {
        val symbol = selectedSymbol()
        if (symbol == null) {
            Messages.showInfoMessage(project, "请先在表格中选中一只标的。", "固定自选股")
            return
        }
        resetSort()
        service.togglePin(symbol)
        selectSymbol(symbol)
        updatePinButton()
    }

    private fun updatePinButton() {
        val symbol = selectedSymbol()
        pinButton.text = if (symbol != null && service.isPinned(symbol)) "取消固定" else "固定"
    }

    /** 分组下拉框与当前分组保持同步（行情每轮刷新都会调；内容没变就不重建，避免闪）。 */
    private fun syncGroupCombo() {
        val names = service.groups().map { it.name }
        val active = service.activeGroupName()
        var same = groupCombo.itemCount == names.size
        if (same) {
            for (i in names.indices) {
                if (groupCombo.getItemAt(i) != names[i]) {
                    same = false
                    break
                }
            }
        }
        updatingGroups = true
        try {
            if (!same) {
                groupCombo.removeAllItems()
                names.forEach { groupCombo.addItem(it) }
            }
            if (groupCombo.selectedItem != active) groupCombo.selectedItem = active
        } finally {
            updatingGroups = false
        }
    }

    private fun createGroup() {
        val input = Messages.showInputDialog(
            project, "新分组名称：", "新建分组", Messages.getQuestionIcon(), suggestGroupName(), null,
        )?.trim() ?: return
        if (input.isEmpty()) return
        if (!service.createGroup(input)) {
            Messages.showMessageDialog(project, "分组「$input」已存在或名称无效。", "新建分组", Messages.getWarningIcon())
        }
    }

    private fun suggestGroupName(): String {
        val names = service.groups().map { it.name }.toSet()
        var i = 1
        while ("分组$i" in names) i++
        return "分组$i"
    }

    private fun renameGroup() {
        val active = service.activeGroupName()
        val input = Messages.showInputDialog(
            project, "分组「$active」的新名称：", "重命名分组", Messages.getQuestionIcon(), active, null,
        )?.trim() ?: return
        if (input.isEmpty() || input == active) return
        if (!service.renameGroup(active, input)) {
            Messages.showMessageDialog(project, "分组「$input」已存在。", "重命名分组", Messages.getWarningIcon())
        }
    }

    private fun deleteGroup() {
        val active = service.activeGroupName()
        val group = service.groups().firstOrNull { it.name == active } ?: return
        if (service.groups().size <= 1) {
            Messages.showInfoMessage(project, "至少保留一个分组，不能删除最后一个分组。", "删除分组")
            return
        }
        val answer = Messages.showYesNoDialog(
            project,
            "删除分组「$active」及其中 ${group.symbols.size} 只标的？",
            "删除分组",
            Messages.getQuestionIcon(),
        )
        if (answer == Messages.YES) service.deleteGroup(active)
    }

    private fun showRowMenu(x: Int, y: Int) {
        val symbol = selectedSymbol() ?: return
        val pinned = service.isPinned(symbol)
        val active = service.activeGroupName()
        val menu = JPopupMenu()

        fun item(text: String, action: () -> Unit): JMenuItem =
            JMenuItem(text).apply { addActionListener { action() } }

        menu.add(item("上移") { reorderSelected("上移") { service.moveUp(it) } })
        menu.add(item("下移") { reorderSelected("下移") { service.moveDown(it) } })
        menu.add(item("置顶（移到最上面）") { reorderSelected("置顶") { service.moveToTop(it) } })
        menu.add(item("置底（移到最下面）") { reorderSelected("置底") { service.moveToBottom(it) } })
        menu.addSeparator()
        menu.add(item(if (pinned) "取消固定" else "固定到顶部") { togglePinSelected() })
        menu.addSeparator()

        val moveMenu = JMenu("移动到分组")
        val targets = service.groups().map { it.name }.filter { it != active }
        if (targets.isEmpty()) {
            moveMenu.add(JMenuItem("（没有其它分组）").apply { isEnabled = false })
        } else {
            targets.forEach { target ->
                moveMenu.add(item(target) { service.moveToGroup(symbol, target) })
            }
        }
        menu.add(moveMenu)
        menu.addSeparator()
        menu.add(item("从当前分组删除") { deleteSymbol(symbol) })
        menu.show(table, x, y)
    }

    private fun onSelectionChanged() {
        val row = table.selectedRow
        if (row < 0) return
        val symbol = model.symbolAt(table.convertRowIndexToModel(row)) ?: return
        updatePinButton()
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
        model.setData(symbols, service.allQuotes(), service.pinnedSymbols())
        syncGroupCombo()

        // 当前详情标的已经不在当前分组里了 → 清空详情。
        // 否则删除/切分组后下面还显示着那只不在这组里的股票。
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
        updatePinButton()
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
