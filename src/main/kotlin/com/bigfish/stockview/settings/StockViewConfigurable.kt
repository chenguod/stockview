package com.bigfish.stockview.settings

import com.bigfish.stockview.core.QuoteService
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBTextField
import com.intellij.openapi.ui.ComboBox
import com.intellij.util.ui.FormBuilder
import com.intellij.util.ui.JBUI
import javax.swing.JComponent
import javax.swing.JPanel

/**
 * 「工具 → 设置 → StockView」配置页。
 */
class StockViewConfigurable : Configurable {

    private val refreshField = JBTextField(6)
    private val idleField = JBTextField(6)
    private val limitField = JBTextField(6)
    private val statusCombo = ComboBox(arrayOf("关闭", "只显示第一只", "显示前 3 只"))
    private val sourceCombo = ComboBox(arrayOf("自动（东财优先，腾讯兜底）", "仅东方财富", "仅腾讯财经"))
    private val cookieField = JBTextField(40)
    private val hengshengCheck = JBCheckBox("详情层优先使用恒生（本机连接器，需 MiniMax Code 在运行）", true)
    private val cliField = JBTextField(40)
    private val proxyCombo = ComboBox(arrayOf("自动（跟随 IDE 的 HTTP 代理设置）", "手动指定", "直连（不用代理）"))
    private val proxyHostField = JBTextField(20)
    private val proxyPortField = JBTextField(8)

    override fun getDisplayName(): String = "StockView"

    override fun getHelpTopic(): String? = null

    override fun createComponent(): JComponent {
        val panel = FormBuilder.createFormBuilder()
        panel.addLabeledComponent(JBLabel("盘中刷新间隔（秒）"), refreshField)
        panel.addLabeledComponent(JBLabel("休市刷新间隔（秒）"), idleField)
        panel.addLabeledComponent(JBLabel("日K 显示根数"), limitField)
        panel.addLabeledComponent(JBLabel("状态栏行情"), statusCombo)
        panel.addLabeledComponent(JBLabel("轮询数据源"), sourceCombo)
        panel.addLabeledComponent(JBLabel("自定义 Cookie（可选）"), cookieField)
        panel.addComponent(hengshengCheck)
        panel.addLabeledComponent(JBLabel("恒生 CLI 路径（空=自动）"), cliField)
        panel.addLabeledComponent(JBLabel("网络代理"), proxyCombo)
        panel.addLabeledComponent(JBLabel("代理地址"), proxyHostField)
        panel.addLabeledComponent(JBLabel("代理端口"), proxyPortField)
        panel.addComponentFillVertically(JPanel(), 0)
        val result = panel.panel
        result.border = JBUI.Borders.empty(8)
        return result
    }

    override fun isModified(): Boolean {
        val state = StockViewSettings.getInstance().state
        return refreshField.text.trim().toIntOrNull() != state.refreshIntervalSeconds ||
            idleField.text.trim().toIntOrNull() != state.idleRefreshIntervalSeconds ||
            limitField.text.trim().toIntOrNull() != state.klineLimit ||
            statusCombo.selectedIndex != statusIndex(state.statusBarMode) ||
            sourceCombo.selectedIndex != sourceIndex(state.sourceMode) ||
            cookieField.text.trim() != state.customCookie.trim() ||
            hengshengCheck.isSelected != state.useHengsheng ||
            cliField.text.trim() != state.hengshengCliPath.trim() ||
            proxyCombo.selectedIndex != proxyIndex(state.proxyMode) ||
            proxyHostField.text.trim() != state.proxyHost.trim() ||
            proxyPortField.text.trim() != state.proxyPort.toString()
    }

    override fun apply() {
        val state = StockViewSettings.getInstance().state
        refreshField.text.trim().toIntOrNull()?.let { state.refreshIntervalSeconds = it.coerceIn(1, 600) }
        idleField.text.trim().toIntOrNull()?.let { state.idleRefreshIntervalSeconds = it.coerceIn(5, 3600) }
        limitField.text.trim().toIntOrNull()?.let { state.klineLimit = it.coerceIn(30, 1000) }
        state.statusBarMode = modeOf(statusCombo.selectedIndex)
        state.sourceMode = sourceModeOf(sourceCombo.selectedIndex)
        state.customCookie = cookieField.text.trim()
        state.useHengsheng = hengshengCheck.isSelected
        state.hengshengCliPath = cliField.text.trim()
        state.proxyMode = proxyModeOf(proxyCombo.selectedIndex)
        state.proxyHost = proxyHostField.text.trim()
        state.proxyPort = proxyPortField.text.trim().toIntOrNull() ?: 0
        // 立即生效：换 cookie / 代理 / 源后重新握手
        service()?.applyRuntimeSettings()
        service()?.refreshNow()
    }

    override fun reset() {
        val state = StockViewSettings.getInstance().state
        refreshField.text = state.refreshIntervalSeconds.toString()
        idleField.text = state.idleRefreshIntervalSeconds.toString()
        limitField.text = state.klineLimit.toString()
        statusCombo.selectedIndex = statusIndex(state.statusBarMode)
        sourceCombo.selectedIndex = sourceIndex(state.sourceMode)
        cookieField.text = state.customCookie
        hengshengCheck.isSelected = state.useHengsheng
        cliField.text = state.hengshengCliPath
        proxyCombo.selectedIndex = proxyIndex(state.proxyMode)
        proxyHostField.text = state.proxyHost
        proxyPortField.text = state.proxyPort.toString()
    }

    private fun service(): QuoteService? =
        ApplicationManager.getApplication().getService(QuoteService::class.java)

    private fun statusIndex(mode: String): Int = when (mode) {
        "OFF" -> 0
        "ALL" -> 2
        else -> 1
    }

    private fun modeOf(index: Int): String = when (index) {
        0 -> "OFF"
        2 -> "ALL"
        else -> "FIRST"
    }

    private fun sourceIndex(mode: String): Int = when (mode) {
        "EASTMONEY" -> 1
        "TENCENT" -> 2
        else -> 0
    }

    private fun sourceModeOf(index: Int): String = when (index) {
        1 -> "EASTMONEY"
        2 -> "TENCENT"
        else -> "AUTO"
    }

    private fun proxyIndex(mode: String): Int = when (mode) {
        "MANUAL" -> 1
        "DIRECT" -> 2
        else -> 0
    }

    private fun proxyModeOf(index: Int): String = when (index) {
        1 -> "MANUAL"
        2 -> "DIRECT"
        else -> "AUTO"
    }
}
