package com.bigfish.stockview.ui

import com.bigfish.stockview.core.Format
import com.bigfish.stockview.core.QuoteService
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.StatusBar
import com.intellij.openapi.wm.StatusBarWidget
import com.intellij.openapi.wm.StatusBarWidgetFactory
import com.intellij.util.Consumer
import java.awt.Component
import java.awt.event.MouseEvent

/**
 * 状态栏行情条：不用打开工具窗口也能看到自选股价格。
 */
class StockStatusBarWidgetFactory : StatusBarWidgetFactory {
    override fun getId(): String = "StockViewStatusBarWidget"

    override fun getDisplayName(): String = "StockView 行情"

    override fun createWidget(project: Project): StatusBarWidget = StockStatusBarWidget(project)

    override fun isAvailable(project: Project): Boolean = true

    override fun disposeWidget(widget: StatusBarWidget) {
        (widget as? StockStatusBarWidget)?.dispose()
    }

    override fun canBeEnabledOn(statusBar: StatusBar): Boolean = true
}

class StockStatusBarWidget(private val project: Project) :
    StatusBarWidget, StatusBarWidget.TextPresentation {

    private val service: QuoteService =
        ApplicationManager.getApplication().getService(QuoteService::class.java)

    private var statusBar: StatusBar? = null

    private val listener = QuoteService.QuoteListener {
        statusBar?.updateWidget(ID())
    }

    override fun ID(): String = "StockView.StatusBarWidget"

    override fun getPresentation(): StatusBarWidget.WidgetPresentation = this

    override fun install(statusBar: StatusBar) {
        this.statusBar = statusBar
        service.addListener(listener)
        service.start()
    }

    override fun dispose() {
        service.removeListener(listener)
        statusBar = null
    }

    override fun getText(): String {
        val mode = com.bigfish.stockview.settings.StockViewSettings.getInstance().state.statusBarMode
        if (mode == "OFF") return ""
        val symbols = service.symbols()
        if (symbols.isEmpty()) return ""
        val quotes = service.allQuotes()
        val limit = if (mode == "ALL") 3 else 1
        return symbols.take(limit).mapNotNull { symbol ->
            val quote = quotes[symbol.canonical] ?: return@mapNotNull null
            "${symbol.code} ${Format.price(quote.price)} ${Format.percent(quote.changePercent)}"
        }.joinToString("  |  ")
    }

    override fun getTooltipText(): String? {
        val symbols = service.symbols()
        if (symbols.isEmpty()) return null
        val quotes = service.allQuotes()
        val text = symbols.mapNotNull { symbol ->
            val quote = quotes[symbol.canonical] ?: return@mapNotNull null
            "${symbol.code} ${quote.name} ${Format.price(quote.price)} ${Format.percent(quote.changePercent)}"
        }.joinToString("\n")
        return text.ifEmpty { null }
    }

    override fun getAlignment(): Float = Component.LEFT_ALIGNMENT

    /** 点击状态栏行情条时打开工具窗口。 */
    override fun getClickConsumer(): Consumer<MouseEvent>? = Consumer {
        com.bigfish.stockview.actions.openToolWindow(project, null)
    }
}
