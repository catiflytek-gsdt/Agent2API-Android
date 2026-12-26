package com.agent2api.service.plugin

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class PluginLoginHostTest {

    @After
    fun cleanup() {
        PluginLoginHost.end("demo")
    }

    private fun begin(provider: String = "demo") {
        PluginLoginHost.begin(
            PluginManagedLoginFlow(
                provider = provider,
                flow = "flow-1",
                methodIndex = 0,
                interaction = "abc123",
                expiresAt = System.currentTimeMillis() + 60_000,
            ),
        )
    }

    @Test
    fun contextExposesFlowAndRemainingTime() {
        begin()
        val context = PluginLoginHost.context("demo").toString()
        assertTrue(context.contains("\"flow\":\"flow-1\""))
        assertTrue(context.contains("\"interaction\":\"abc123\""))
    }

    @Test
    fun takeInputIsSingleUse() {
        begin()
        PluginLoginHost.offerInput("demo", buildJsonObject { put("url", "http://x/cb?code=1") })
        assertEquals("http://x/cb?code=1", PluginLoginHost.takeInput("demo").toString().let { it.substringAfter("\"url\":\"").substringBefore("\"") })
        assertNull(runCatching { PluginLoginHost.takeInput("demo") }.getOrNull())
    }

    @Test
    fun loopbackCollectsMatchingCallback() {
        begin()
        val lease = PluginLoginHost.openLoopback("demo", "demo.v1", "abc123")
        assertTrue(lease.callbackUrl.startsWith("http://127.0.0.1:"))
        val connection = URL(lease.callbackUrl + "?code=the-code&state=abc123").openConnection() as HttpURLConnection
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        assertEquals(200, connection.responseCode)
        connection.disconnect()

        val url = PluginLoginHost.awaitCallback("demo", lease.leaseId, 5_000)
        assertNotNull(url)
        assertTrue(url!!.contains("code=the-code"))
        assertTrue(url.startsWith(lease.callbackUrl))
    }

    @Test
    fun loopbackIgnoresWrongState() {
        begin()
        val lease = PluginLoginHost.openLoopback("demo", "demo.v1", "abc123")
        runCatching { (URL(lease.callbackUrl + "?code=bad&state=other").openConnection() as HttpURLConnection).run {
            connectTimeout = 3_000
            readTimeout = 3_000
            responseCode
            disconnect()
        } }
        assertNull(PluginLoginHost.awaitCallback("demo", lease.leaseId, 500))
        assertTrue(PluginLoginHost.closeLoopback(lease.leaseId))
    }
}
