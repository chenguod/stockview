package com.bigfish.stockview.ui

import com.bigfish.stockview.core.QuoteService
import com.bigfish.stockview.core.SearchHit
import com.bigfish.stockview.core.StockSymbol
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.JBTable
import com.intellij.util.Alarm
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.DefaultTableModel

/**
 * 自选股搜索：代码、中文名、拼音首字母（茅台 / gzmt / 600519 / 00700）。
 *
 * 搜索链路（2026-11-26 重做）：
 *  1. 快源并行（东财 + 腾讯，3.5 秒预算）—— 东财被限流时自动跳过；
 *  2. 没命中就**按代码直查行情库**—— 搜索索引对新代码会滞后，行情库不会；
 *  3. 还没命中再用恒生连接器后台兜底。
 *
 * 之前是串行「恒生 → 东财 → 腾讯」，恒生一次 3 秒、东财被限流时超时 20 秒，
 * 表现就是「输入了却什么都没出来」，用户分不清是搜错了还是插件坏了。
 */
class SymbolSearchDialog(private val project: Project) : DialogWrapper(project) {

    var selectedSymbol: StockSymbol? = null
        private set

    private val searchField = SearchTextField()
    private val service: QuoteService =
        ApplicationManager.getApplication().getService(QuoteService::class.java)

    private val resultModel = DefaultTableModel(arrayOf("代码", "名称", "市场", "来源"), 0)
    private val resultTable = JBTable(resultModel)
    private val hintLabel = JBLabel()
    private val alarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, null)

    private var hits: List<SearchHit> = emptyList()

    /** 每次输入 +1，用于丢弃过期请求的结果。 */
    private var searchToken = 0

    init {
        title = "添加自选股"
        setOKButtonText("添加")
        init()
        searchField.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = scheduleSearch()
            override fun removeUpdate(e: DocumentEvent?) = scheduleSearch()
            override fun changedUpdate(e: DocumentEvent?) = scheduleSearch()
        })
        setStatus("输入代码或名称后回车可直接添加")
    }

    override fun createCenterPanel(): JComponent {
        resultTable.setShowGrid(false)
        resultTable.selectionModel.selectionMode = ListSelectionModel.SINGLE_SELECTION
        resultTable.rowHeight = 22
        resultTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (e.clickCount == 2 && resultTable.selectedRow >= 0) {
                    doOKAction()
                }
            }
        })

        val searchPanel = JPanel(BorderLayout())
        searchPanel.add(searchField, BorderLayout.CENTER)

        val panel = JPanel(BorderLayout())
        panel.border = JBUI.Borders.empty(4)
        panel.add(searchPanel, BorderLayout.NORTH)

        // 常用指数快捷入口：指数代码容易输错（上证 000001 还会和深市平安银行撞码），直接点按钮最稳
        val presetPanel = JPanel(FlowLayout(FlowLayout.LEFT, 4, 2))
        presetPanel.add(JBLabel("常用指数"))
        StockSymbol.PRESET_INDICES.forEach { (label, symbol) ->
            presetPanel.add(JButton(label).apply {
                toolTipText = "添加 $label（${symbol.canonical}）"
                margin = JBUI.insets(1, 6)
                addActionListener {
                    selectedSymbol = symbol
                    doOKAction()
                }
            })
        }

        val north = JPanel(BorderLayout())
        north.add(searchPanel, BorderLayout.NORTH)
        north.add(presetPanel, BorderLayout.SOUTH)
        panel.remove(searchPanel)
        panel.add(north, BorderLayout.NORTH)

        val tablePanel = JPanel(BorderLayout())
        tablePanel.add(resultTable, BorderLayout.CENTER)
        tablePanel.preferredSize = Dimension(520, 220)
        panel.add(tablePanel, BorderLayout.CENTER)

        val hint = JPanel(FlowLayout(FlowLayout.LEFT, 0, 2))
        hint.add(hintLabel)
        panel.add(hint, BorderLayout.SOUTH)
        return panel
    }

    // ------------------------------------------------------------------ 搜索

    private fun scheduleSearch() {
        val keyword = searchField.text.trim()
        alarm.cancelAllRequests()
        val token = ++searchToken
        if (keyword.isEmpty()) {
            clearResults("输入代码或名称后回车可直接添加")
            return
        }
        setStatus("搜索中…")
        alarm.addRequest({ performSearch(keyword, token) }, 320)
    }

    private fun performSearch(keyword: String, token: Int) {
        // 1) 快源并行
        val fast = try {
            service.searchFast(keyword, 20)
        } catch (e: Exception) {
            emptyList()
        }
        if (token != searchToken) return
        if (fast.isNotEmpty()) {
            showResults(fast, "共 ${fast.size} 条结果，双击或选中后点“添加”")
            return
        }

        // 2) 代码直查行情库（搜索索引没收录但代码确实有效的情况）
        val direct = try {
            service.lookupCode(keyword)
        } catch (e: Exception) {
            null
        }
        if (token != searchToken) return
        if (direct != null) {
            showResults(
                listOf(direct),
                "搜索索引未收录，但行情库确认该代码有效：${direct.name}（${direct.symbol.canonical}）",
            )
            return
        }

        // 3) 恒生连接器后台兜底
        setStatus("搜索索引未命中，正在用恒生连接器查…")
        ApplicationManager.getApplication().executeOnPooledThread {
            val hits = try {
                service.searchHengsheng(keyword, 20)
            } catch (e: Exception) {
                emptyList()
            }
            ApplicationManager.getApplication().invokeLater {
                if (token != searchToken || isDisposed) return@invokeLater
                if (hits.isNotEmpty()) {
                    showResults(hits, "恒生连接器命中 ${hits.size} 条")
                } else {
                    setStatus("没有找到与「$keyword」匹配的标的。\nA 股填 6 位代码（如 600519），港股填 5 位（如 00700），也可以直接输入中文名或拼音首字母。")
                }
            }
        }
    }

    private fun showResults(results: List<SearchHit>, status: String) {
        hits = results
        resultModel.rowCount = 0
        results.forEach {
            resultModel.addRow(arrayOf(it.symbol.canonical, it.name, it.marketLabel, it.typeName))
        }
        if (results.isNotEmpty()) {
            resultTable.setRowSelectionInterval(0, 0)
        }
        resultTable.emptyText.text = "没有匹配的标的"
        setStatus(status)
    }

    private fun clearResults(status: String) {
        hits = emptyList()
        resultModel.rowCount = 0
        resultTable.emptyText.text = "没有匹配的标的"
        setStatus(status)
    }

    private fun setStatus(text: String) {
        hintLabel.text = "<html>$text</html>"
        if (hits.isEmpty()) resultTable.emptyText.text = if (text.contains("搜索中")) "搜索中…" else "没有匹配的标的"
    }

    // ------------------------------------------------------------------ 确认

    override fun doOKAction() {
        alarm.cancelAllRequests()
        val selectedRow = resultTable.selectedRow
        if (selectedRow >= 0 && selectedRow < hits.size) {
            selectedSymbol = hits[selectedRow].symbol
            super.doOKAction()
            return
        }
        // 没有选中结果时，尝试把输入当代码直接解析
        val direct = StockSymbol.parse(searchField.text)
        if (direct != null) {
            selectedSymbol = direct
            super.doOKAction()
            return
        }
        hintLabel.text = "<html>请选择一条结果，或输入有效的股票代码</html>"
    }

    override fun doCancelAction() {
        alarm.cancelAllRequests()
        super.doCancelAction()
    }
}
