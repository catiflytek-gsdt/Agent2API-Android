package com.agent2api.service.plugin

import com.agent2api.http.UpstreamProxy
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient

/**
 * 插件子系统共用出口：插件市场目录拉取、插件包下载、插件运行时的宿主网络调用都从这里拿客户端。
 *
 * 代理来自设置页「上游代理」；网关启动时由 [com.agent2api.service.GatewayRuntime] 注入，
 * 代理变化会丢弃缓存的客户端，下次调用重建（OkHttpClient 本身不可变）。
 */
object PluginEgress {

    @Volatile
    private var proxy: UpstreamProxy? = null

    private val lock = Any()

    @Volatile
    private var cached: OkHttpClient? = null

    /** 换代理（null = 直连）；旧客户端下次调用时重建。 */
    fun update(proxy: UpstreamProxy?) {
        synchronized(lock) {
            this.proxy = proxy
            cached = null
        }
    }

    fun currentProxy(): UpstreamProxy? = proxy

    fun client(): OkHttpClient {
        cached?.let { return it }
        synchronized(lock) {
            cached?.let { return it }
            val built = build(proxy)
            cached = built
            return built
        }
    }

    private fun build(proxy: UpstreamProxy?): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
        proxy?.applyTo(builder)
        return builder.build()
    }
}
