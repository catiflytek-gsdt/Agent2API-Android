package com.agent2api.service.plugin

import com.agent2api.http.UpstreamProxy
import java.net.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** 插件子系统出口：代理切换后客户端重建、未设置时代理为空。 */
class PluginEgressTest {

    @Test
    fun defaultsToDirectAndRebuildsAfterProxyChanges() {
        PluginEgress.update(null)
        val direct = PluginEgress.client()
        assertNull(direct.proxy)

        val proxy = UpstreamProxy.parse("socks5://127.0.0.1:1080")!!
        PluginEgress.update(proxy)
        val throughProxy = PluginEgress.client()
        assertEquals(Proxy.Type.SOCKS, throughProxy.proxy!!.type())

        // 同一个代理下复用同一个客户端实例。
        assertSame(throughProxy, PluginEgress.client())

        // 清空代理后换回直连客户端。
        PluginEgress.update(null)
        assertNull(PluginEgress.client().proxy)
    }
}
