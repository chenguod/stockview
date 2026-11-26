package com.bigfish.stockview.actions

import com.bigfish.stockview.core.QuoteService
import com.bigfish.stockview.core.StockSymbol
import com.bigfish.stockview.ui.SymbolSearchDialog
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.WindowManager

/**
 * 工具菜单里的快捷动作。
 */
class AddSymbolAction : AnAction("添加自选股", "搜索并添加自选股", null) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val dialog = SymbolSearchDialog(project)
        if (dialog.showAndGet()) {
            dialog.selectedSymbol?.let { symbol ->
                service()?.addSymbol(symbol)
                openToolWindow(project, symbol)
            }
        }
    }
}

class RemoveSymbolAction : AnAction("删除自选股", "从自选股中删除选中的标的", null) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        val panel = com.bigfish.stockview.ui.StockPanel.activePanel
        if (panel == null) {
            com.intellij.openapi.ui.Messages.showInfoMessage(
                project,
                "请先打开 StockView 工具窗口（工具 → 打开 StockView）。",
                "删除自选股",
            )
            return
        }
        panel.removeSelectedSymbol()
    }
}

class RefreshQuotesAction : AnAction("刷新行情", "立即拉取一次最新行情", null) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        service()?.refreshNow()
    }
}

class OpenStockViewToolWindowAction : AnAction("打开 StockView", "打开股票行情工具窗口", null) {
    override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.BGT

    override fun actionPerformed(e: AnActionEvent) {
        val project = e.project ?: return
        openToolWindow(project, null)
    }
}

internal fun service(): QuoteService? =
    ApplicationManager.getApplication().getService(QuoteService::class.java)

internal fun openToolWindow(project: com.intellij.openapi.project.Project, symbol: StockSymbol?) {
    val toolWindow: ToolWindow =
        ToolWindowManager.getInstance(project).getToolWindow("StockView") ?: return
    toolWindow.activate(null, true, true)
    if (symbol != null) {
        service()?.addSymbol(symbol)
    }
}
