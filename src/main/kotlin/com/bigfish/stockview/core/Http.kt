package com.bigfish.stockview.core

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * 轻量 HTTP 客户端。刻意使用 [HttpURLConnection] 而不是 java.net.http：
 * 后者不一定存在于 JetBrains Runtime 的 jlink 镜像中。
 *
 * 东方财富接口偶发「连接被意外关闭」，因此这里必须带重试 + 会话 cookie：
 *  - 浏览器访问 quote.eastmoney.com 会带 `qgqp_b_id` 等会话标识，
 *    带上它能让请求更像正常浏览器的会话，降低被风控直接断连的概率；
 *  - 用户也可以在设置页粘贴自己的 cookie（有些接口在特定出口 IP 下只认有效会话）。
 */
object Http {

    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    const val CONNECT_TIMEOUT_MS = 4_000
    const val READ_TIMEOUT_MS = 8_000

    /** 自定义 cookie（用户在设置页粘贴），优先级最高。 */
    @Volatile
    var customCookie: String? = null

    const val PROXY_AUTO = "AUTO"
    const val PROXY_MANUAL = "MANUAL"
    const val PROXY_DIRECT = "DIRECT"

    /**
     * 代理模式：
     * - [PROXY_AUTO] 跟随 IDE 的 HTTP 代理设置（设置 → HTTP Proxy）；
     * - [PROXY_MANUAL] 用设置页手填的 host:port；
     * - [PROXY_DIRECT] 强制直连。
     *
     * 为什么需要这个：
     * 1. **平台惯例** —— 插件不该绕过用户/公司的代理，IDE 配了代理就跟着走；
     * 2. **逃生舱** —— 东财的限流是按出口 IP 触发的（实测突发 15 次即进限流窗口，
     *    push2 / push2his 一起挂）。直连出口要是被"降权"，换个出口就能立刻恢复。
     *
     * 注意：**这不是限流的主因**。实测（2026-11-27）浏览器和插件走的是同一条直连出口，
     * 浏览器照样不被限流 —— 差别在请求频率（浏览器看一次盘几个请求，插件是持续轮询）。
     * 所以真正的解法是控制频率 + 退避 + 把滞后标出来，代理只是备选。
     */
    @Volatile
    var proxyMode: String = PROXY_AUTO

    @Volatile
    var proxyHost: String = ""

    @Volatile
    var proxyPort: Int = 0



    /**
     * @param retries 额外重试次数（总请求次数 = retries + 1）
     */
    fun get(
        url: String,
        charset: Charset = StandardCharsets.UTF_8,
        retries: Int = 4,
        referer: String? = null,
        withCookie: Boolean = true,
    ): String {
        var lastError: Exception? = null
        repeat(retries + 1) { attempt ->
            try {
                return getOnce(url, charset, referer, withCookie)
            } catch (e: Exception) {
                lastError = e
                if (attempt < retries) {
                    // 东财偶发「连接被意外关闭」，退避后重试基本都能拿到数据
                    Thread.sleep(250L * (attempt + 1))
                }
            }
        }
        throw IllegalStateException("GET failed: $url", lastError)
    }

    private fun getOnce(url: String, charset: Charset, referer: String?, withCookie: Boolean): String {
        val target = URL(url)
        // 注意：JDK 的 URLConnection 没有 setProxy()，带代理要用 JDK11+ 的 URL.openConnection(Proxy)
        val proxy = resolveProxy(target)
        val conn = (if (proxy != null) target.openConnection(proxy) else target.openConnection()) as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9")
            conn.setRequestProperty("Accept-Encoding", "identity")
            conn.setRequestProperty("Connection", "close")
            referer?.let { conn.setRequestProperty("Referer", it) }
            if (withCookie) {
                currentCookie()?.let { conn.setRequestProperty("Cookie", it) }
            }

            val code = conn.responseCode
            if (code !in 200..299) {
                val body = readAll(conn.errorStream, charset)
                throw IllegalStateException("HTTP $code ${body.take(160)}")
            }
            return readAll(conn.inputStream, charset)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 决定这次请求走不走代理。
     *
     * AUTO 模式复用 IDE 自己的代理选择器（`CommonProxy`），所以只要用户在
     * 设置 → HTTP Proxy 里配了代理，插件就自动跟上；IDE 没配时退回直连。
     */
    private fun resolveProxy(target: URL): java.net.Proxy? {
        return try {
            when (proxyMode) {
                PROXY_DIRECT -> null
                PROXY_MANUAL -> {
                    val host = proxyHost.trim()
                    if (host.isEmpty() || proxyPort <= 0) null
                    else java.net.Proxy(
                        java.net.Proxy.Type.HTTP,
                        java.net.InetSocketAddress(host, proxyPort),
                    )
                }
                else -> {
                    val selected = com.intellij.util.proxy.CommonProxy.getInstance().select(target)
                    selected?.firstOrNull { it.type() != java.net.Proxy.Type.DIRECT }
                }
            }
        } catch (e: Throwable) {
            // IDE 平台 API 在非 IDE 环境不可用 → 退回直连
            null
        }
    }

    /** POST JSON（Hyperliquid 的 API 只接受 POST）。 */
    fun postJson(url: String, body: String, retries: Int = 2, referer: String? = null): String {
        val target = URL(url)
        var lastError: Exception? = null
        repeat(retries + 1) { attempt ->
            try {
                val proxy = resolveProxy(target)
                val conn = (if (proxy != null) target.openConnection(proxy) else target.openConnection()) as HttpURLConnection
                try {
                    conn.requestMethod = "POST"
                    conn.connectTimeout = CONNECT_TIMEOUT_MS
                    conn.readTimeout = READ_TIMEOUT_MS
                    conn.doOutput = true
                    conn.setRequestProperty("User-Agent", USER_AGENT)
                    conn.setRequestProperty("Content-Type", "application/json")
                    conn.setRequestProperty("Accept", "application/json")
                    conn.setRequestProperty("Connection", "close")
                    referer?.let { conn.setRequestProperty("Referer", it) }
                    conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code ${readAll(conn.errorStream, StandardCharsets.UTF_8).take(160)}")
                    }
                    return readAll(conn.inputStream, StandardCharsets.UTF_8)
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < retries) Thread.sleep(300L * (attempt + 1))
            }
        }
        throw IllegalStateException("POST failed: $url", lastError)
    }

    /**
     * 当前要带上的 cookie：只有用户显式配置的才带。
     *
     * 实测结论（2026-11-27，低频 + 突发各 15 次对照）：
     * 东财 push2 系列接口**不强制校验 cookie**，带不带返回值完全一样；
     * 真正的拦截是**按 IP 的速率限制**（突发 15 次就进限流窗口，且 push2 / push2his 一起挂）。
     * 所以这里不再自动去握手东财首页拿 cookie（那只是多打一次请求、多个失败点），
     * 但保留用户自定义入口 —— 万一某些出口 IP 确实认会话，可以自己粘一个。
     */
    fun currentCookie(): String? = customCookie?.takeIf { it.isNotBlank() }

    private fun readAll(stream: InputStream?, charset: Charset): String {
        if (stream == null) return ""
        return stream.use { input ->
            val buffer = ByteArray(16 * 1024)
            val out = java.io.ByteArrayOutputStream()
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                out.write(buffer, 0, n)
            }
            String(out.toByteArray(), charset)
        }
    }

    /** GBK 不可用时退化为 UTF-8，避免整条链路崩掉。 */
    val GBK: Charset by lazy {
        try {
            Charset.forName("GBK")
        } catch (e: Exception) {
            StandardCharsets.UTF_8
        }
    }
}
