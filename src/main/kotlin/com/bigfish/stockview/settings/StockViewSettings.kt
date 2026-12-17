package com.bigfish.stockview.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.bigfish.stockview.core.StockSymbol

/**
 * 插件配置。自选股存 canonical 代码（600519.SH / 00700.HK / 920002.BJ）。
 */
@State(name = "StockViewSettings", storages = [Storage("stockview.xml")])
class StockViewSettings : PersistentStateComponent<StockViewSettings.State> {

    class State {
        @JvmField
        var symbols: MutableList<String> = ArrayList()

        @JvmField
        var refreshIntervalSeconds: Int = 3

        /** OFF / FIRST / ALL —— 状态栏展示模式。 */
        @JvmField
        var statusBarMode: String = "FIRST"

        /** 日K 根数。 */
        @JvmField
        var klineLimit: Int = 120

        /** 复权：0 不复权 / 1 前复权 / 2 后复权。 */
        @JvmField
        var klineFq: Int = 1

        /** 休市时的轮询间隔（秒）。 */
        @JvmField
        var idleRefreshIntervalSeconds: Int = 60

        /** 数据源：AUTO 自动（东财优先、腾讯兜底） / EASTMONEY / TENCENT。 */
        @JvmField
        var sourceMode: String = "AUTO"

        /** 用户自定义 cookie（可选）。东财部分接口在特定出口 IP 下需要有效会话。 */
        @JvmField
        var customCookie: String = ""

        /** 详情层是否优先用恒生（本机连接器）。 */
        @JvmField
        var useHengsheng: Boolean = true

        /** 恒生 CLI 路径，空表示自动探测。 */
        @JvmField
        var hengshengCliPath: String = ""

        /** 代理模式：AUTO 跟随 IDE 设置 / MANUAL 手填 / DIRECT 直连。 */
        @JvmField
        var proxyMode: String = "AUTO"

        @JvmField
        var proxyHost: String = ""

        @JvmField
        var proxyPort: Int = 0

        /** 是否已初始化过默认自选股（老用户升级不会被打扰）。 */
        @JvmField
        var seeded: Boolean = false
    }

    private var state = State()

    override fun getState(): State = state

    override fun loadState(state: State) {
        // 升级清理：旧版本可能把已下线的标的写进了自选股，解析不出来的条目直接丢掉
        state.symbols.removeAll { StockSymbol.parse(it) == null }
        this.state = state
    }

    companion object {
        fun getInstance(): StockViewSettings =
            com.intellij.openapi.application.ApplicationManager.getApplication()
                .getService(StockViewSettings::class.java)
    }
}
