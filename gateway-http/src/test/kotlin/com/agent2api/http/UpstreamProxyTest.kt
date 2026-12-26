package com.agent2api.http

import java.net.Proxy
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 上游代理地址解析：与桌面版 egress 口径对齐（http / socks5 / socks5h）。 */
class UpstreamProxyTest {

    @Test
    fun blankMeansDirect() {
        assertNull(UpstreamProxy.parse(""))
        assertNull(UpstreamProxy.parse("   "))
    }

    @Test
    fun parsesHttpProxy() {
        val proxy = UpstreamProxy.parse("  http://127.0.0.1:7890  ")!!
        assertEquals(Proxy.Type.HTTP, proxy.type)
        assertEquals("127.0.0.1", proxy.address.hostString)
        assertEquals(7890, proxy.address.port)
        assertFalse(proxy.address.isUnresolved)
        assertNull(proxy.username)
        assertEquals("http://127.0.0.1:7890", proxy.describe())
    }

    @Test
    fun parsesHttpProxyWithCredentialsAndDecodes() {
        val proxy = UpstreamProxy.parse("http://alice:p%40ss%3A1@proxy.local:8080")!!
        assertEquals(Proxy.Type.HTTP, proxy.type)
        assertEquals("alice", proxy.username)
        assertEquals("p@ss:1", proxy.password)
        assertEquals("http://alice@proxy.local:8080", proxy.describe())
    }

    @Test
    fun parsesSocks5WithRemoteDns() {
        val proxy = UpstreamProxy.parse("socks5://example.com:1080")!!
        assertEquals(Proxy.Type.SOCKS, proxy.type)
        assertEquals("example.com", proxy.address.hostString)
        assertEquals(1080, proxy.address.port)
        assertTrue("SOCKS5 应交给代理远端解析主机名", proxy.address.isUnresolved)
        assertEquals("socks5://example.com:1080", proxy.describe())
    }

    @Test
    fun parsesSocks5hAsSocks() {
        val proxy = UpstreamProxy.parse("SOCKS5H://10.0.0.2:1080")!!
        assertEquals(Proxy.Type.SOCKS, proxy.type)
        assertEquals("10.0.0.2", proxy.address.hostString)
        assertTrue(proxy.address.isUnresolved)
    }

    @Test
    fun rejectsSocksWithCredentials() {
        val error = runCatching { UpstreamProxy.parse("socks5://user:pass@host:1080") }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message!!.contains("SOCKS5 代理暂不支持用户名密码"))
    }

    @Test
    fun rejectsUnsupportedScheme() {
        listOf("https://host:8080", "ftp://host:21", "host:8080").forEach { raw ->
            val error = runCatching { UpstreamProxy.parse(raw) }.exceptionOrNull()
            assertNotNull("应拒绝 $raw", error)
        }
        assertTrue(runCatching { UpstreamProxy.parse("https://host:8080") }.exceptionOrNull()!!.message!!.contains("暂不支持"))
    }

    @Test
    fun rejectsMissingHostOrBadPort() {
        assertNotNull(runCatching { UpstreamProxy.parse("http://:8080") }.exceptionOrNull())
        assertNotNull(runCatching { UpstreamProxy.parse("http://host") }.exceptionOrNull())
        assertNotNull(runCatching { UpstreamProxy.parse("http://host:0") }.exceptionOrNull())
        assertNotNull(runCatching { UpstreamProxy.parse("http://host:70000") }.exceptionOrNull())
    }

    @Test
    fun rejectsPathQueryFragment() {
        assertNotNull(runCatching { UpstreamProxy.parse("http://host:8080/path") }.exceptionOrNull())
        assertNotNull(runCatching { UpstreamProxy.parse("http://host:8080/?a=1") }.exceptionOrNull())
        assertNotNull(runCatching { UpstreamProxy.parse("http://host:8080/#frag") }.exceptionOrNull())
    }

    @Test
    fun rejectsIncompleteCredentials() {
        val error = runCatching { UpstreamProxy.parse("http://alice@host:8080") }.exceptionOrNull()
        assertNotNull(error)
        assertTrue(error!!.message!!.contains("user:pass"))
    }

    @Test
    fun appliesProxyAndAuthenticatorToOkHttpClient() {
        val proxy = UpstreamProxy.parse("http://alice:secret@127.0.0.1:7890")!!
        val client = proxy.applyTo(OkHttpClient.Builder()).build()
        assertEquals(Proxy.Type.HTTP, client.proxy!!.type())
        assertEquals(7890, (client.proxy!!.address() as java.net.InetSocketAddress).port)

        val plain = UpstreamProxy.parse("socks5://example.com:1080")!!
        val socksClient = plain.applyTo(OkHttpClient.Builder()).build()
        assertEquals(Proxy.Type.SOCKS, socksClient.proxy!!.type())
    }
}
