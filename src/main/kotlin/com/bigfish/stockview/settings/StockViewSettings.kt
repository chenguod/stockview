package com.bigfish.stockview.settings

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.bigfish.stockview.core.Watchlist

/**
 * 插件配置。自选股存 canonical 代码（600519.SH / 00700.HK / 920002.BJ），按分组保存。
 */
@State(name = "StockViewSettings", storages = [Storage("stockview.xml")])
class StockViewSettings : PersistentStateComponent<StockViewSettings.State> {

    class State {
        /** 旧版扁平自选股列表（已废弃，只在升级时迁移进 [groups]）。 */
        @JvmField
        var symbols: MutableList<String> = ArrayList()

        /** 自选股分组（每组自带顺序；[pinned] 里的标的始终排最前）。 */
        @JvmField
        var groups: MutableList<WatchGroup> = ArrayList()

        /** 当前选中的分组名。 */
        @JvmField
        var activeGroup: String = ""

        /** 固定在最前面的标的（canonical 代码，跨分组生效）。 */
        @JvmField
        var pinned: MutableList<String> = ArrayList()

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
        // 升级迁移：旧版本只有扁平 symbols，迁进默认分组；解析不出来的旧条目（如已下线标的）直接丢掉
        Watchlist.migrateLegacy(state.groups, state.symbols)
        Watchlist.normalizeAll(state.groups, state.pinned)
        if (state.groups.none { it.name == state.activeGroup }) {
            state.activeGroup = state.groups.firstOrNull()?.name ?: Watchlist.DEFAULT_GROUP
        }
        this.state = state
    }

    companion object {
        fun getInstance(): StockViewSettings =
            com.intellij.openapi.application.ApplicationManager.getApplication()
                .getService(StockViewSettings::class.java)
    }
}
