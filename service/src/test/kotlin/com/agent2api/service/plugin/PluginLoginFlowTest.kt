package com.agent2api.service.plugin

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 用桩 [PluginInvoker] 验证声明式登录的协议解析，不依赖真实 WASM 插件。 */
class PluginLoginFlowTest {

    private class StubInvoker(private val replies: Map<String, JsonElement>) : PluginInvoker {
        val calls = mutableListOf<String>()
        override suspend fun invoke(providerId: String, method: String, params: JsonElement, accountId: Long): JsonElement {
            calls += method
            return replies[method] ?: JsonObject(emptyMap())
        }
    }

    @Test
    fun `start reads url and poll interval`() = runBlocking {
        val invoker = StubInvoker(
            mapOf("login.start" to buildJsonObject {
                put("flow", "login-1")
                put("url", "https://example.com/auth")
                put("instructions", "在浏览器完成授权")
                put("poll_interval_ms", 1500)
            }),
        )
        val started = PluginLoginFlow(invoker).start("officeace")
        assertEquals("login-1", started.flow)
        assertEquals("https://example.com/auth", started.url)
        assertEquals(1500L, started.pollIntervalMs)
        assertTrue(invoker.calls.contains("login.start"))
    }

    @Test
    fun `describe returns declaration form fields`() = runBlocking {
        val invoker = StubInvoker(
            mapOf(
                "login.start" to buildJsonObject { put("flow", "login-2") },
                "login.interaction" to buildJsonObject {
                    put("fields", kotlinx.serialization.json.buildJsonArray {
                        add(buildJsonObject { put("name", "token"); put("label", "令牌"); put("type", "password") })
                    })
                },
            ),
        )
        val flow = PluginLoginFlow(invoker)
        val started = flow.start("modelscope")
        val described = flow.describe("modelscope", started.flow)
        assertNotNull(described)
        assertTrue((described as JsonObject).containsKey("fields"))
    }

    @Test
    fun `describe returns null when plugin has no interaction`() = runBlocking {
        val invoker = StubInvoker(mapOf("login.interaction" to JsonObject(emptyMap())))
        val flow = PluginLoginFlow(invoker)
        assertNull(flow.describe("officeace", "login-3"))
    }

    @Test
    fun `submit reports done account and failure message`() = runBlocking {
        val invoker = StubInvoker(
            mapOf(
                "login.submit" to buildJsonObject {
                    put("account", buildJsonObject {
                        put("label", "网页账号")
                        put("secret", buildJsonObject { put("cookie", "abc") })
                    })
                },
            ),
        )
        val flow = PluginLoginFlow(invoker)
        val poll = flow.submit("officeace", "login-4", null, buildJsonObject { put("code", "1234") }, null)
        assertTrue(poll is PluginLoginFlow.Poll.Done)
        assertEquals("网页账号", ((poll as PluginLoginFlow.Poll.Done).account)["label"]?.let {
            (it as JsonPrimitive).content
        })

        val failing = PluginLoginFlow(
            StubInvoker(mapOf("login.poll" to buildJsonObject { put("status", "failed"); put("message", "授权被拒绝") })),
        )
        val failed = failing.poll("officeace", "login-5")
        assertTrue(failed is PluginLoginFlow.Poll.Failed)
        assertEquals("授权被拒绝", (failed as PluginLoginFlow.Poll.Failed).message)
    }
}
