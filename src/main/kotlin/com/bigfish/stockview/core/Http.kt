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
        val conn = URL(url).openConnection() as HttpURLConnection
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
