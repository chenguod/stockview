# StockView —— IntelliJ IDEA 股票行情插件

[![build](https://github.com/chenguod/stockview/actions/workflows/build.yml/badge.svg)](https://github.com/chenguod/stockview/actions/workflows/build.yml)
[![license](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)
[![release](https://img.shields.io/github/v/release/chenguod/stockview?label=release)](https://github.com/chenguod/stockview/releases)

在 IDE 里盯盘：**A 股 / 港股 / 北交所实时行情，秒级刷新**。形态参考 JetBrains Marketplace 上的
[Stocker](https://plugins.jetbrains.com/plugin/12757-stocker)，但数据源换成了实时性更好的公开通道，
并补上了 Stocker 没有的状态栏行情条和 K 线图。

## 安装到 IDEA（图文）

**要求**：IntelliJ IDEA 2022.3 及以上（Community / Ultimate 均可），JDK 17（2022.3 起 IDE 自带 JBR 17，一般无需另装）。

### 方式一：装 Release 的 zip（推荐）

1. 打开 [Releases](https://github.com/chenguod/stockview/releases)，下载最新版的 `stockview-1.2.4.zip`（**不要解压**）。
2. 打开 IDEA 设置：`File → Settings…`（Windows 快捷键 `Ctrl+Alt+S`；macOS `⌘,`）。

![File → Settings…](https://cdn.jsdelivr.net/gh/chenguod/stockview@v1.2.4/docs/images/install-1-file-settings.png)

3. 左侧选 **Plugins**，点右上角齿轮 **⚙** → **Install Plugin from Disk…**。

![Settings → Plugins → ⚙ → Install Plugin from Disk…](https://cdn.jsdelivr.net/gh/chenguod/stockview@v1.2.4/docs/images/install-2-install-from-disk.png)

4. 在文件选择框里选中 `stockview-1.2.4.zip` → 点 **Open**。
5. 按提示点 **Restart IDE** 重启；重启后生效。

重启后你会看到：右侧边栏出现 **StockView** 工具窗口，底部状态栏出现行情条，`Tools` 菜单多出 4 个动作（打开 / 添加 / 删除 / 刷新）。

首次打开工具窗口会预置 6 个通用默认标的（上证指数、深证成指、贵州茅台、腾讯控股、科创50ETF、纳斯达克），直接可用；老版本升级会自动把原来的自选股迁入默认分组「自选」。

### 方式二：JetBrains Marketplace

IDEA → `Settings` → `Plugins` → `Marketplace` 搜 `StockView` → `Install` → 重启 IDE。
（目前尚未上架，现阶段请用方式一安装。）

## 功能

| 模块 | 说明 |
| --- | --- |
| 工具窗口 | 自选股表格：最新价、涨跌幅、涨跌额、成交量额、换手率、市盈率；列可排序，**红涨绿跌**，成交量以**万手**、成交额以**亿**显示 |
| 排序 / 固定 / 分组 | 分组下拉切换（新建 / 重命名 / 删除，右键「移动到分组」）；工具栏与右键菜单支持上移、下移、置顶、置底；**固定**的标的带 ★ 始终排在最上面；手工顺序持久化保存 |
| 状态栏行情条 | 不打开窗口也能看到价格与涨跌幅（可配置显示第一只 / 前三只 / 关闭） |
| 搜索添加 | 支持代码、中文名称、拼音首字母；**股票 / ETF / LOF / 指数** 都能搜到 |
| 日 K 图 | 自绘蜡烛图 + MA5/MA10/MA20 + 成交量，支持不复权 / 前复权 / 后复权 |
| 分时图 | 自绘价格线 + 均价线 + 成交量，昨收为中轴对称 |
| 设置页 | 工具 → 设置 → StockView：盘中/休市刷新间隔、日K 根数、状态栏模式 |

## 数据源：两个，各司其职

| 源 | 覆盖 | 实时性 | 角色 | 触发方式 |
|---|---|---|---|---|
| **东方财富** | A股 / 港股 / 北交所 | A股实时、**港股实时** | 主源，秒级轮询 | 每 1–30 秒 |
| **腾讯财经** | A股 / 港股 | A股实时，港股延迟 15~25 分钟 | 兜底源 | 东财失败时自动接管 |

### 为什么是两个源

2026-11-26 实测：东财对同一 IP 连续高频请求会**直接断开连接**（`push2` / `push2his` 全系失效，
本地 6 次探针只有 1 次通）。单数据源的插件会整屏黑掉，所以必须有独立域名的兜底源。
腾讯在同一个网络环境下始终可用 —— 它就是这条命脉。

### 搜索链路

点「搜索添加」后：

1. **快源并行**（东财 + 腾讯，3.5 秒预算）—— 东财被限流时直接跳过，不白等 20 秒；
2. 没命中就**按代码直查行情库**（`qt.gtimg.cn` / `push2`）—— 搜索索引对新代码会滞后，行情库不会；
3. 都没命中就直接告诉你「没有找到」。

界面会明确区分「搜索中」「找到 N 条」「搜索索引没收录但代码有效」「确实没有这个代码」，
不会出现"输入了却什么都没出来、也不知道哪里错了"的情况。

> 注意：搜索索引和行情库里都可能存在**无效代码占位**。例如 `603460` 在腾讯返回
> `v_pv_none_match`、东财返回 `TotalCount:0` —— 这个代码确实不存在（相邻的 `603459`
> 红板科技、`603461` 都正常）。遇到这种情况插件会直接告诉你"没有找到"，而不是列表空白。

## 从东方财富获取 Cookie（可选，图文）

**先说清楚：Cookie 是可选项，不填也能正常用。** 实测东财行情接口并不强制校验 Cookie，真正的限流是按 IP
的速率限制（见下文「限流」一节）。这段是给「某个出口 IP 只认浏览器会话」的情况准备的：把你自己浏览器访问
quote.eastmoney.com 时带的 Cookie 粘进设置页，插件请求时就会带上它。Cookie 只保存在你本机的 IDEA 配置
（`stockview.xml`）里，不会上传到别处。

### 第 1 步：打开东方财富行情页，抓一条请求

1. 用 Chrome / Edge 打开 <https://quote.eastmoney.com/>。
2. 按 **F12**（或页面空白处右键 → **检查**）打开开发者工具。
3. 切到 **网络（Network）** 面板，点一下 **Fetch/XHR** 筛选。
4. 按 **F5** 刷新页面，在请求列表里找一条 `push2.eastmoney.com` 的请求（通常叫 `ulist.np/get?ut=…` 或 `trends2/get?…`），点它。

![打开东方财富行情页，F12 → 网络 → 刷新 → 点一条 push2 请求](https://cdn.jsdelivr.net/gh/chenguod/stockview@v1.2.4/docs/images/cookie-1-open-network.png)

### 第 2 步：复制 Cookie，粘贴到 StockView 设置页

5. 右侧切到 **标头（Headers）** → 展开 **请求标头（Request Headers）** → 找到 **`Cookie:`** 这一行。**双击整行**复制，然后去掉开头的 `Cookie:` 前缀，只保留值（形如 `qgqp_b_id=2f8c…; ...`）。
6. 回到 IDEA：`Settings → Tools → StockView` → 找到 **「自定义 Cookie（可选）」** 输入框，粘贴进去 → 点 **Apply**。

![在请求标头里复制 Cookie，粘贴到 StockView 设置页](https://cdn.jsdelivr.net/gh/chenguod/stockview@v1.2.4/docs/images/cookie-2-copy-cookie.png)

小提示：

- 复制出来的 Cookie 是一串 `key=value; key=value` 文本，**不要带引号、不要带换行**；
- 只保留 `qgqp_b_id=…` 这一段通常就够用（浏览器访问 quote.eastmoney.com 时就是它在起作用）；
- Cookie 失效后（过一段时间 / 重新打开浏览器）按上面步骤重新复制一次即可；清空输入框就回到不带 Cookie 的模式；
- Cookie 属于你浏览器的会话标识，**不要贴给别人的电脑，或提交到代码仓库**。

### 支持的标的类型

| 类型 | 例子 | 写法 |
| --- | --- | --- |
| A股 | 600519 贵州茅台 | `600519` / `sh600519` / `600519.SH` |
| 港股 | 00700 腾讯控股 | `00700` / `hk00700` |
| 北交所 | 920002 万达轴承 | `920002` / `bj920002` |
| **ETF / LOF** | 588080 科创50ETF易方达 | `588080` / `510300` / 直接搜「科创50ETF」 |
| **沪深指数** | 上证指数 / 深证成指 / 科创50 | `000001.IDX` / `sh000001` / `399001.IDX` |
| **港股指数** | 恒生指数 / **恒生科技** / 国企指数 | `HSI` / `HSTECH` / `HSCEI` |
| **海外指数** | **纳斯达克** / 道琼斯 / 标普500 / **韩国KOSPI** / 日经225 | `NDX` / `DJIA` / `SPX` / `KS11` / `N225` |

搜索框里还有一排**「常用指数」快捷按钮**（15 个），点一下直接加，不用记代码。

关于指数的几个坑（都已在代码里处理）：

- **裸 `000001` 是深市平安银行**。要取上证指数请用 `000001.IDX` 或 `sh000001`
  （指数 secid 是 `1.000001`，个股是 `0.000001`，代码相同、市场号不同 —— 插件按「请求时的 secid」对齐结果，不会混淆）；
- **恒生科技在东财是 `124.HSTECH`**，其他港股指数是 `100.xxx` —— 这是东财唯一的 124 特例；
- **同一个指数在东财和腾讯的代码不同**：东财 `100.NDX`（纳斯达克综合）≠ 腾讯 `usNDX`（纳斯达克100）。
  代码里做了映射（`NDX→IXIC` / `DJIA→DJI` / `SPX→INX`），否则会取错指数；
- 韩国 KOSPI 腾讯没有行情，只能靠东财 —— 东财被限流时那几行会显示 `--`。

### 数据时效（重要）

不同源的**港股**时效差别很大，插件会在「更新」列和详情区直接标出来：

| 源 | A股 | 港股 |
| --- | --- | --- |
| 东方财富 | 实时 | **实时** |
| 东方财富（分时兜底） | 实时 | **实时**（1 分钟粒度，但限流期也可能一起挂） |
| 腾讯财经 | 实时 | 延迟 **15~25 分钟** |
| 新浪 | 实时 | 延迟 ~25 分钟 |

- 延迟超过 3 分钟时，「更新」列显示 `10:20:23 ⚠16分前`，详情区红字提示 `⚠ 数据滞后 16 分钟`；
- 状态栏会显示当前实际在用的源，以及自选股里最旧的一条数据滞后了多少分钟。

### 限流是「IP 速率限制」，不是缺 token 或 cookie

这一点实测过（2026-11-27，低频 + 突发各 15 次对照），网上很多说法并不准确：

| 请求组合 | 低频结果 | 突发 15 次 |
| --- | --- | --- |
| 无 ut + 无 header | 3/3 ✅ | — |
| 无 ut + UA + Referer | 3/3 ✅ | — |
| 无 ut + UA + Referer + Cookie | 3/3 ✅ | — |
| 有 ut + UA + Referer | 3/3 ✅ | **0/15 ❌** |
| 有 ut + UA + Referer + Cookie | 2/3 ✅ | **0/15 ❌** |

结论：

- **`ut` 公共 token、Cookie、User-Agent、Referer 都不是硬性必需** —— 低频下不带任何一样都能正常返回；
- **真正的拦截是按 IP 的速率限制**：连续 15 次快速请求（间隔 120ms）就会进限流窗口，而且
  `push2` 和 `push2his` **会一起挂**（限流是 IP 级，不是按域名区分的）；
- 所以插件**不再自动去握手东财首页拿 cookie**（那只是多打一次请求、多个失败点）；
  但设置页仍保留「自定义 Cookie」入口，万一某个出口 IP 确实认会话，可以自己粘一个；
- 插件默认 3 秒一轮（**一次请求批量取全部自选股**，不是每只一次），这个频率是安全的；
  工具栏上有「⚠ 1秒易触发东财限流」提示 —— 实测 1 秒一刷确实很容易被打断；
- 被打断时的行为：指数退避（3s → 12s → 24s → … → 5min 封顶）+ 东财冷却 5 分钟 + 自动切腾讯源，
  界面上会标出数据滞后多少分钟，不会拿延迟价冒充实时价。

### 出现「东方财富 返回空数据」/ 数据长时间不动：去浏览器过一次人机验证

典型现象：

- 状态栏红字 `● 东方财富 返回空数据`，表格停在最后一次成功获取的时间（详情区标 `⚠ 数据滞后 N 分钟`），点「刷新」也不动；
- 分时图底部显示 `加载失败: GET failed: https://push2his.eastmoney.com/...`。

原因：东方财富的风控弹了人机验证（把刷新间隔调到 **1 秒**、或同一出口 IP 短时间请求过多之后很常见）。

**解决办法**：在**本机浏览器**访问东方财富（如 <https://quote.eastmoney.com/> ），页面会弹出验证窗口/验证码，按提示手动完成验证；验证通过后回到 IDEA 点一下「刷新」（或等下一轮轮询），东方财富通道即可恢复正常，**不需要重启 IDE，也不用改任何配置**。

> 建议把工具栏「间隔」调回默认的 **3 秒**，并把「轮询数据源」保持为「自动（东财优先，腾讯兜底）」：即使东财偶尔要求验证，插件也会先用腾讯兜底顶着，不至于整张表卡在旧数据上。

### 单只标的这一轮没取到数据时会怎样

不会出现「整行空白不知道是哪只」：

- **保留上一轮的数据**（行情是合并更新，不是整体替换），「更新」列会标出 `⚠N分前`；
- 如果是首次就没取到（没有任何历史数据），那一行仍然显示**代码**，其余列显示 `--`，
  这样一眼能看出是哪只标的出了问题，而不是面对一行空白。

> 触发场景通常是：把刷新间隔调成 **1 秒**后偶发请求失败（见上面的限流说明）。默认 3 秒更稳。

### 代理设置（可选）

设置 → StockView → 网络代理：

- **自动（跟随 IDE 的 HTTP 代理设置）**：默认。IDEA 里配了代理（设置 → HTTP Proxy）插件就跟着走，
  这也是 IntelliJ 插件的本分 —— 不该绕过用户/公司的代理。
- **手动指定**：填 host:port（例如本机的 `127.0.0.1` + `7890`）。当直连出口被东财「降权」时，
  换个出口能立刻恢复。
- **直连**：强制不走代理。

> 说清楚：**代理不是限流的主因**。实测浏览器和插件走的是同一条直连出口，浏览器照样不被限流 ——
> 差别在请求频率（浏览器看一次盘几个请求，插件是持续轮询）。主解仍是控制频率 + 退避 + 标注滞后。

### 踩过的坑（都已在代码里处理）

- 东财的 `ut` 是页面公共 token（`fa5fd1943c7b386f172d6893dbfba10b`），实测低频下不带也能通，真正会带时用这个固定值；
- 缺失数值用字符串 `"-"` 表示，不能当 0 处理；
- secid 前缀：沪市 `1.`、深市/北交所 `0.`、港股 `116.`；
- 腾讯行情是 **GBK** 编码，必须按 GBK 解码；
- 腾讯日K 的 `count` 参数会多给 1 行（含当日），需要 `takeLast`；
- 腾讯的复权 key 不统一：A股是 `qfqday`，港股返回 `day`，两个都要兜；
- 图表异步取数必须带令牌：切换标的后旧请求回来要丢弃，否则会覆盖新标的的图。

### 数值口径

| 字段 | 口径 | 示例 |
| --- | --- | --- |
| 成交量 | 万手（A 股）/ 万股（港股） | 534,811 手 → `53.48万手` |
| 成交额 | 亿（不足 1 亿回落成万） | 187,914,254 元 → `1.88亿`；5,000,000 元 → `500.00万` |
| 涨跌幅 / 涨跌额 | 带正负号 | `+5.00%` / `-0.03` |
| 市盈率 | 两位小数，可为负 | `-18.87` |

## 构建

编译目标直接指向本机安装的 IDEA，因此产物与实际运行的 IDE 完全一致，也不用下载 600MB 的发行包。

```powershell
# 1. 确认 gradle.properties 里的 ideaHome 指向你的 IDEA 安装目录
#    默认值：D:/cdd/IntelliJ IDEA 2022.3.3

# 2. 构建（需要 JDK 17）
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-17.0.1'
.\gradlew.bat clean buildPlugin verifyPluginStructure

# 产物：build\dist\stockview-1.2.4.zip
```

`verifyPluginStructure` 会解析 `plugin.xml`，逐个核对其中声明的类是否真的存在于产物 jar 里，
用来替代需要联网下载 IDE 的官方 Plugin Verifier。

### 冒烟测试

数据层不依赖 IntelliJ 平台，可以直接在普通 JVM 上跑真实接口：

```powershell
.\gradlew.bat smokeTest
```

覆盖：符号规范化（沪/深/北/港，12 种写法）、批量行情（A 股 + 港股 + 北交所）、日 K、分时、
中文名 / 拼音首字母 / 代码三种搜索、代码直查、无效代码识别，以及**表格渲染器的红涨绿跌**（无头 Swing）。

> 渲染器这块出过两个静默 bug：
> 1. `DefaultTableCellRenderer` 返回的是普通 `JLabel` 而不是 `JBLabel`，
>    代码里写 `if (comp is JBLabel)` 导致上色逻辑一次都没执行过（表格全是白字）；
> 2. `table.setDefaultRenderer(Any::class.java, renderer)` 在 **JBTable** 上对数值列不生效——
>    JBTable 会按列的 Class 走自己的数字渲染器，结果成交量显示成 `534,811`、价格不上色。
>    修法是**逐列设置** `TableColumn.setCellRenderer`（`JTable.getDefaultRenderer(int)` 的第一优先级）。
>
> 所以渲染器被抽成独立类 `QuoteCellRenderer`，并补了无头 Swing 回归测试——
> **测试必须用 JBTable、必须走 `table.getCellRenderer()` 的真实查找路径**，
> 直接调渲染器等于没测（我第一版就是这么漏掉的）。
> **UI 行为必须有测试，光靠编译通过不算数**。

> 本机网络对 `services.gradle.org` 只有 ~7KB/s，所以 `gradle-wrapper.properties` 里的
> distributionUrl 指向了腾讯云镜像；`settings.gradle.kts` 的依赖仓库也优先走阿里云镜像。

## 兼容性

- 编译目标：IntelliJ IDEA 2022.3（`since-build=223`），IDEA 2023 / 2024 / 2025 同样可用；
- 只依赖 `com.intellij.modules.platform`，Community 与 Ultimate 都能装；
- 需要 JDK 17 运行（2022.3 起 IDE 本身即基于 JBR 17）。

## 目录

```
src/main/kotlin/com/bigfish/stockview/
├── core/        # 数据层：行情客户端、JSON 解析、符号规范化、轮询服务
├── settings/    # 持久化配置 + 设置页
├── ui/          # 工具窗口、状态栏组件、搜索对话框、自绘图表、单元格渲染器
└── actions/     # 工具菜单动作
```

## 发布到 GitHub / Marketplace

### 自动发布（推荐）

`.github/workflows/build.yml` 已经串好整条发布链：

1. 改代码，并同步升版本号：`gradle.properties` 的 `pluginVersion`、`plugin.xml` 的 `<version>` 与 `<change-notes>`、`CHANGELOG.md`、README 里的 zip 名；
2. 推送 `main`：CI 自动 `buildPlugin verifyPluginStructure` 并把产物作为 artifact 上传（不对外发布）；
3. 打 tag 并推送（`git tag v1.2.4 && git push origin v1.2.4`）：CI 自动构建、把 `build/dist/stockview-<version>.zip` 挂到 GitHub Release（workflow 里已声明 `permissions: contents: write`）、再上传到 JetBrains Marketplace 送审（`POST https://plugins.jetbrains.com/api/updates/upload`，`Authorization: Bearer` + `xmlId=com.bigfish.stockview` + zip）。

需要配置：仓库 `Settings → Secrets and variables → Actions` 里添加 secret `JETBRAINS_TOKEN`，值为 [plugins.jetbrains.com/author/me/tokens](https://plugins.jetbrains.com/author/me/tokens) 生成的 Permanent Token。
首次上架必须先在 Marketplace 网页手动上传一次，之后才能用 API 更新版本；**每个版本号只能上传一次**（重复会报 `already contains version`），新版本同样需要审核。

### 手动发布（备用）

```powershell
# 1. 构建
.\gradlew.bat buildPlugin verifyPluginStructure smokeTest

# 2. 建仓库 → 推 main → 打 tag → 建 Release 并挂 zip（版本号读自 gradle.properties）
$env:GH_TOKEN = '<your fine-grained PAT>'
.\scripts\publish-github.ps1 -GitHubUser <你的用户名> -Token $env:GH_TOKEN
```

单独把 zip 传到 Marketplace（与 CI 同一条 API）：

```powershell
curl.exe -sS --fail-with-body `
  -H "Authorization: Bearer <Permanent Token>" `
  -F "xmlId=com.bigfish.stockview" `
  -F "file=@build\dist\stockview-1.2.4.zip" `
  https://plugins.jetbrains.com/api/updates/upload
```

## License

[Apache License 2.0](LICENSE)
