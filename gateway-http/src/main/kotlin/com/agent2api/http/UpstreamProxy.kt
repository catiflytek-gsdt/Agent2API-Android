package com.agent2api.http

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URI
import okhttp3.Credentials
import okhttp3.OkHttpClient

/**
 * 上游出口代理：把用户在设置页填的一行地址（`http://…` / `socks5://…` / `socks5h://…`）
 * 解析成 OkHttp 能直接用的 [Proxy]。
 *
 * 与桌面版 `server/src/egress.rs` 的口径保持一致：
 * - 只支持 http / socks5 两种协议；`socks5h` 等价于 socks5，但主机名交给代理远端解析（`createUnresolved`）。
 * - 用户名密码只对 HTTP 代理生效；SOCKS5 没有标准用户名密码握手，配了直接报错。
 * - 未配置（空白）返回 null，表示跟随系统默认出口。
 */
data class UpstreamProxy(
    val type: Proxy.Type,
    val address: InetSocketAddress,
    val username: String? = null,
    val password: String? = null,
) {

    /** 给 OkHttp 客户端挂上代理与（HTTP 代理的）代理认证。 */
    fun applyTo(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        builder.proxy(Proxy(type, address))
        if (username != null && password != null) {
            builder.proxyAuthenticator { _, response ->
                response.request.newBuilder()
                    .header("Proxy-Authorization", Credentials.basic(username, password))
                    .build()
            }
        }
        return builder
    }

    /** 打日志/界面回显用的脱敏描述，不含密码。 */
    fun describe(): String {
        val auth = if (username != null) "$username@" else ""
        val scheme = if (type == Proxy.Type.SOCKS) "socks5" else "http"
        return "$scheme://$auth${address.hostString}:${address.port}"
    }

    companion object {
        fun parse(raw: String): UpstreamProxy? {
            val text = raw.trim()
            if (text.isEmpty()) return null

            val uri = runCatching { URI(text) }.getOrNull()
                ?: throw IllegalArgumentException("上游代理地址无效：$text")
            val scheme = uri.scheme?.lowercase()
                ?: throw IllegalArgumentException("上游代理地址必须带协议前缀（http:// 或 socks5://）")
            if (scheme !in SCHEMES) {
                throw IllegalArgumentException("暂不支持的上游代理协议：$scheme（仅支持 http / socks5 / socks5h）")
            }
            val host = uri.host?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("上游代理地址缺少主机名：$text")
            if (host.any { it.isWhitespace() }) {
                throw IllegalArgumentException("上游代理主机名不能包含空白：$text")
            }
            val port = uri.port
            if (port !in 1..65535) {
                throw IllegalArgumentException("上游代理端口必须在 1-65535 之间：$text")
            }
            if (uri.path?.isNotEmpty() == true && uri.path != "/") {
                throw IllegalArgumentException("上游代理地址不能带路径：$text")
            }
            if (uri.query != null || uri.fragment != null) {
                throw IllegalArgumentException("上游代理地址不能带查询参数或片段：$text")
            }

            val socks = scheme.startsWith("socks")
            val userInfo = uri.rawUserInfo
            if (userInfo != null && socks) {
                throw IllegalArgumentException("SOCKS5 代理暂不支持用户名密码，请改用 HTTP 代理")
            }
            val username = userInfo?.substringBefore(':')?.let { decode(it) }?.takeIf { it.isNotEmpty() }
            val password = userInfo?.substringAfter(':', "")?.let { decode(it) }?.takeIf { it.isNotEmpty() }
            if (userInfo != null && username != null && password == null) {
                throw IllegalArgumentException("上游代理用户名密码格式应为 user:pass@host:port")
            }

            val address = if (socks) {
                // socks5h：主机名交给代理远端解析，避免本机 DNS 污染（与桌面版同口径）。
                InetSocketAddress.createUnresolved(host, port)
            } else {
                InetSocketAddress(host, port)
            }
            return UpstreamProxy(
                type = if (socks) Proxy.Type.SOCKS else Proxy.Type.HTTP,
                address = address,
                username = username,
                password = password,
            )
        }

        private val SCHEMES = setOf("http", "socks5", "socks5h")

        private fun decode(text: String): String =
            runCatching { java.net.URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") }.getOrDefault(text)
    }
}
