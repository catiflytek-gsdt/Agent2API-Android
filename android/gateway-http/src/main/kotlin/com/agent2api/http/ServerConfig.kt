package com.agent2api.http

/**
 * 网关监听与行为配置（对应源项目 `AGENT2API_PROXY_PORT` / `AGENT2API_HOST` 等环境变量）。
 *
 * 默认绑定回环地址：源项目默认 `0.0.0.0`，Android 版出于最小权限原则默认只监听
 * `127.0.0.1`，需要局域网访问时由调用方显式改为 [ANY_HOST]。
 */
data class ServerConfig(
    val host: String = LOOPBACK_HOST,
    /** 0 = 由系统分配端口（测试用）。 */
    val port: Int = DEFAULT_PORT,
    /** SSE 心跳间隔（毫秒）；0 = 关闭心跳。源项目默认 15 秒，范围 1..300 秒。 */
    val keepaliveMillis: Long = DEFAULT_KEEPALIVE_MILLIS,
    /** 非流式请求的整段超时（毫秒）。 */
    val nonStreamTimeoutMillis: Long = DEFAULT_NON_STREAM_TIMEOUT_MILLIS,
    /** 单次请求体上限（字节）。 */
    val maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,
) {
    init {
        require(port in 0..65535) { "端口必须在 0..65535 之间: $port" }
        require(keepaliveMillis >= 0L) { "心跳间隔不能为负: $keepaliveMillis" }
        require(maxBodyBytes > 0L) { "请求体上限必须为正: $maxBodyBytes" }
    }

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"
        const val ANY_HOST = "0.0.0.0"
        const val DEFAULT_PORT = 3065
        const val DEFAULT_KEEPALIVE_MILLIS = 15_000L
        const val DEFAULT_KEEPALIVE_MAX_MILLIS = 300_000L
        const val DEFAULT_NON_STREAM_TIMEOUT_MILLIS = 300_000L

        /** 与源 `count_tokens` 的 32 MiB 上限一致。 */
        const val DEFAULT_MAX_BODY_BYTES = 32L * 1024 * 1024

        /** SSE 注释行心跳：客户端会忽略，但能防止中间层把空闲连接掐掉。 */
        const val SSE_KEEPALIVE = ": keepalive\n\n"

        const val ANTHROPIC_VERSION_HEADER = "anthropic-version"
        const val REQUEST_ID_HEADER = "x-request-id"
    }
}
