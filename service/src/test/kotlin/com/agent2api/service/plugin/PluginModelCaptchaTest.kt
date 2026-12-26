package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginModelCaptchaTest {

    private class Recorder(private val reply: JsonElement) : PluginInvoker {
        val calls = mutableListOf<Triple<String, String, JsonObject>>()
        var accountId: Long = 0L

        override suspend fun invoke(
            providerId: String,
            method: String,
            params: JsonElement,
            accountId: Long,
        ): JsonElement {
            val obj = params as JsonObject
            calls += Triple(method, params["action"]!!.jsonPrimitive.content, obj)
            this.accountId = accountId
            return reply
        }
    }

    private fun configJson(
        enabled: Boolean = true,
        engine: String = if (enabled) "aliyun" else "none",
        protocol: String? = null,
        provider: String = "zcode",
        accountId: String = "7",
    ): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("prefix", if (enabled) "prefix" else "")
        put("sceneId", if (enabled) "scene" else "")
        put("region", if (enabled) "cn" else "")
        put("skipModelRequest", false)
        put("engine", engine)
        put("provider", provider)
        put("accountId", accountId)
        put("configId", "cfg-1")
        if (protocol != null) put("protocol", protocol)
    }

    private fun statsJson(
        ready: Int = 2,
        required: Boolean = true,
        config: JsonObject? = configJson(),
        error: String? = null,
    ): JsonObject = buildJsonObject {
        put("provider", "zcode")
        put("accountId", "7")
        put("ready", ready)
        put("required", required)
        put("demandActive", true)
        put("minted", 5)
        put("consumed", 3)
        put("ttlMs", 120000)
        put("lastChallengeAt", 1766700000000L)
        put("config", config ?: JsonNull)
        if (error != null) put("error", error)
        put("localGates", kotlinx.serialization.json.JsonArray(emptyList()))
        put("unknownField", "ignored")
    }

    @Test
    fun `configuration 解析启用中的验证配置`() = runBlocking {
        val recorder = Recorder(configJson(protocol = "v2"))
        val config = PluginModelCaptcha(recorder).configuration("zcode", 7L)

        assertTrue(config.enabled)
        assertEquals("aliyun", config.engine)
        assertEquals("cfg-1", config.configId)
        assertEquals("prefix", config.prefix)
        assertEquals("v2", config.protocolVersion)
        assertEquals("7", config.accountId)
        assertFalse(config.skipModelRequest)

        val (method, action, params) = recorder.calls.single()
        assertEquals("admin.action", method)
        assertEquals("claim.captcha-config", action)
        assertEquals("zcode", params["provider"]!!.jsonPrimitive.content)
        assertEquals(7L, recorder.accountId)
    }

    @Test
    fun `configuration 拒绝启用但缺少 prefix 的配置`() = runBlocking {
        val bad = buildJsonObject {
            put("enabled", true)
            put("prefix", "")
            put("sceneId", "scene")
            put("region", "cn")
            put("skipModelRequest", false)
            put("engine", "aliyun")
            put("provider", "zcode")
            put("accountId", "7")
            put("configId", "cfg-1")
        }
        val error = assertThrows(IllegalStateException::class.java) {
            runBlocking { PluginModelCaptcha(Recorder(bad)).configuration("zcode", 7L) }
        }
        assertTrue(error.message!!.contains("配置字段不完整"))
    }

    @Test
    fun `configuration 拒绝账号不一致与未知 protocol`() = runBlocking {
        val other = assertThrows(IllegalStateException::class.java) {
            runBlocking { PluginModelCaptcha(Recorder(configJson(accountId = "8"))).configuration("zcode", 7L) }
        }
        assertTrue(other.message!!.contains("不一致"))
        val badProtocol = assertThrows(IllegalStateException::class.java) {
            runBlocking { PluginModelCaptcha(Recorder(configJson(protocol = "v1"))).configuration("zcode", 7L) }
        }
        assertTrue(badProtocol.message!!.contains("protocol"))
    }

    @Test
    fun `configuration 未指定 protocol 时回落到 v3`() = runBlocking {
        val config = PluginModelCaptcha(Recorder(configJson())).configuration("zcode", 7L)
        assertNull(config.protocol)
        assertEquals("v3", config.protocolVersion)
    }

    @Test
    fun `stats 解析池状态与错误文案`() = runBlocking {
        val recorder = Recorder(statsJson(ready = 4, required = false, error = "配置过期"))
        val stats = PluginModelCaptcha(recorder).stats("zcode", 7L)

        assertEquals(4, stats.ready)
        assertFalse(stats.required)
        assertTrue(stats.demandActive)
        assertEquals(5L, stats.minted)
        assertEquals(3L, stats.consumed)
        assertEquals(120_000L, stats.ttlMs)
        assertEquals("配置过期", stats.error)
        assertEquals("cfg-1", stats.config!!.configId)
        assertEquals("captcha.stats", recorder.calls.single().second)
    }

    @Test
    fun `stats 配置缺失时 config 为 null 并保留错误`() = runBlocking {
        val recorder = Recorder(statsJson(config = null, error = "验证码配置已过期或不存在"))
        val stats = PluginModelCaptcha(recorder).stats("zcode", 7L)
        assertNull(stats.config)
        assertEquals("验证码配置已过期或不存在", stats.error)
    }

    @Test
    fun `stats 拒绝账号不一致的库存`() {
        val bad = statsJson().let { original ->
            buildJsonObject {
                original.forEach { (key, value) -> put(key, value) }
                put("accountId", "99")
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { PluginModelCaptcha(Recorder(bad)).stats("zcode", 7L) }
        }
    }

    @Test
    fun `push 透传绑定字段并解析 accepted`() = runBlocking {
        val recorder = Recorder(buildJsonObject { put("accepted", 1) })
        val captcha = PluginModelCaptcha(recorder)
        val config = PluginModelCaptcha(Recorder(configJson())).configuration("zcode", 7L)
        val accepted = captcha.push("zcode", 7L, config, "  param-value  ")

        assertEquals(1, accepted)
        val (method, action, params) = recorder.calls.single()
        assertEquals("admin.action", method)
        assertEquals("captcha.push", action)
        assertEquals(7L, recorder.accountId)
        val payload = params["payload"] as JsonObject
        assertEquals("zcode", payload["provider"]!!.jsonPrimitive.content)
        assertEquals("7", payload["accountId"]!!.jsonPrimitive.content)
        assertEquals("cfg-1", payload["configId"]!!.jsonPrimitive.content)
        val tokens = payload["tokens"]!!.jsonArray
        assertEquals("param-value", tokens.single().jsonObject["param"]!!.jsonPrimitive.content)
    }

    @Test
    fun `push 拒绝空令牌与缺失 accepted 的回包`() = runBlocking {
        val captcha = PluginModelCaptcha(Recorder(buildJsonObject { put("accepted", 1) }))
        val config = PluginModelCaptcha(Recorder(configJson())).configuration("zcode", 7L)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { captcha.push("zcode", 7L, config, "   ") }
        }
        val noAccepted = assertThrows(IllegalStateException::class.java) {
            runBlocking {
                PluginModelCaptcha(Recorder(buildJsonObject { put("reason", "disabled") }))
                    .push("zcode", 7L, config, "param")
            }
        }
        assertTrue(noAccepted.message!!.contains("accepted"))
    }

    @Test
    fun `push 接受 0 与超量回包会裁剪到 12`() = runBlocking {
        val config = PluginModelCaptcha(Recorder(configJson())).configuration("zcode", 7L)
        val zero = PluginModelCaptcha(Recorder(buildJsonObject { put("accepted", 0) })).push("zcode", 7L, config, "p")
        assertEquals(0, zero)
        val many = PluginModelCaptcha(Recorder(buildJsonObject { put("accepted", 99) })).push("zcode", 7L, config, "p")
        assertEquals(12, many)
    }

    @Test
    fun `cancel 走 captcha cancel`() = runBlocking {
        val recorder = Recorder(JsonNull)
        PluginModelCaptcha(recorder).cancel("zcode", 7L)
        val (method, action, params) = recorder.calls.single()
        assertEquals("admin.action", method)
        assertEquals("captcha.cancel", action)
        assertEquals(7L, recorder.accountId)
        assertEquals("zcode", params["provider"]!!.jsonPrimitive.content)
    }
}