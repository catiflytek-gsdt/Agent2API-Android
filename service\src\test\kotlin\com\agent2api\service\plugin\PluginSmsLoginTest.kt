package com.agent2api.service.plugin

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginSmsLoginTest {

    private class Recorder(private val reply: JsonElement) : PluginInvoker {
        val calls = mutableListOf<Pair<String, JsonObject>>()

        override suspend fun invoke(
            providerId: String,
            method: String,
            params: JsonElement,
            accountId: Long,
        ): JsonElement {
            calls += method to (params as JsonObject)
            return reply
        }
    }

    private val target = PluginSmsLogin.Target("catpaw", methodIndex = 1L)

    @Test
    fun `send 走 admin action 并解析票据`() = runBlocking {
        val recorder = Recorder(buildJsonObject {
            put("status", "sent")
            put("ticket", "t-1")
        })
        val result = PluginSmsLogin(recorder).send(target, "13800000000", "+86")

        assertTrue(result is PluginSmsLogin.Result.Sent)
        assertEquals("t-1", (result as PluginSmsLogin.Result.Sent).ticket.jsonPrimitive.content)

        val (method, params) = recorder.calls.single()
        assertEquals("admin.action", method)
        assertEquals("catpaw", params["provider"]!!.jsonPrimitive.content)
        assertEquals("login.sms.send", params["action"]!!.jsonPrimitive.content)
        val payload = params["payload"] as JsonObject
        assertEquals("13800000000", payload["phone"]!!.jsonPrimitive.content)
        assertEquals("1", payload["methodIndex"]!!.jsonPrimitive.content)
    }

    @Test
    fun `verify 回包里的 account 变成 Done`() = runBlocking {
        val recorder = Recorder(buildJsonObject {
            put("account", buildJsonObject {
                put("label", "sms-account")
                put("secret", buildJsonObject { put("user", "u1") })
            })
            put("status", "success")
        })
        val result = PluginSmsLogin(recorder).verify(target, "13800000000", "+86", "123456")

        assertTrue(result is PluginSmsLogin.Result.Done)
        val account = (result as PluginSmsLogin.Result.Done).account
        assertEquals("sms-account", account["label"]!!.jsonPrimitive.content)

        val payload = recorder.calls.single().second["payload"] as JsonObject
        assertEquals(
            "login.sms.verify",
            recorder.calls.single().second["action"]!!.jsonPrimitive.content,
        )
        assertEquals("123456", payload["code"]!!.jsonPrimitive.content)
    }

    @Test
    fun `人机验证要求返回 Challenge，失败返回 Failed`() = runBlocking {
        val captcha = PluginSmsLogin(
            Recorder(buildJsonObject {
                put("status", "captcha")
                put("captcha", buildJsonObject { put("kind", "slider") })
            }),
        ).send(target, "13800000000", "+86")
        assertTrue(captcha is PluginSmsLogin.Result.Challenge)

        val failed = PluginSmsLogin(
            Recorder(buildJsonObject {
                put("status", "failed")
                put("message", "验证码错误")
            }),
        ).verify(target, "13800000000", "+86", "000000")
        assertEquals("验证码错误", (failed as PluginSmsLogin.Result.Failed).message)
    }

    @Test
    fun `短信链路的 alicom4 challenge 需要插件声明能力`() = runBlocking {
        val reply = buildJsonObject {
            put("status", "captcha")
            put("challenge", buildJsonObject {
                put("type", "alicom4")
                put("captchaId", "captcha-1")
            })
        }
        val allowed = PluginSmsLogin(Recorder(reply)).send(
            target.copy(capabilities = setOf("login.sms.alicom4.v1")),
            "13800000000",
            "+86",
        )
        assertTrue(allowed is PluginSmsLogin.Result.Challenge)
        assertEquals(
            "captcha-1",
            ((allowed as PluginSmsLogin.Result.Challenge).challenge as JsonObject)["captchaId"]!!
                .jsonPrimitive.content,
        )

        val denied = PluginSmsLogin(Recorder(reply)).send(target, "13800000000", "+86")
        assertTrue(denied is PluginSmsLogin.Result.Failed)
        assertTrue((denied as PluginSmsLogin.Result.Failed).message.contains("人机验证"))
    }

    @Test
    fun `阿里云与外部验证 challenge 的能力门禁`() = runBlocking {
        fun reply(type: String) = buildJsonObject {
            put("status", "captcha")
            put("challenge", buildJsonObject { put("type", type) })
        }

        val aliyun = PluginSmsLogin(Recorder(reply("aliyun"))).send(target, "13800000000", "+86")
        assertTrue(aliyun is PluginSmsLogin.Result.Failed)

        val aliyunAllowed = PluginSmsLogin(Recorder(reply("aliyun"))).send(
            target.copy(capabilities = setOf("login.captcha.aliyun.v1")),
            "13800000000",
            "+86",
        )
        assertTrue(aliyunAllowed is PluginSmsLogin.Result.Challenge)

        val external = PluginSmsLogin(Recorder(reply("external"))).send(
            target.copy(capabilities = setOf("login.captcha.aliyun.v1", "login.sms.alicom4.v1")),
            "13800000000",
            "+86",
        )
        assertTrue(external is PluginSmsLogin.Result.Failed)
        assertTrue((external as PluginSmsLogin.Result.Failed).message.contains("外部验证链接"))
    }
}
