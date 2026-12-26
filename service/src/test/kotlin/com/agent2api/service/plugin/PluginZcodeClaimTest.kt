package com.agent2api.service.plugin

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginZcodeClaimTest {

    private class Recorder(private val reply: (String) -> JsonElement) : PluginInvoker {
        val calls = mutableListOf<Pair<String, JsonObject>>()
        var accountId: Long = 0L

        override suspend fun invoke(
            providerId: String,
            method: String,
            params: JsonElement,
            accountId: Long,
        ): JsonElement {
            val obj = params as JsonObject
            val action = obj["action"]!!.jsonPrimitive.content
            calls += action to obj
            this.accountId = accountId
            return reply(action)
        }
    }

    private fun config(enabled: Boolean = true): PluginModelCaptcha.Config = PluginModelCaptcha.Config(
        enabled = enabled,
        engine = if (enabled) "aliyun" else "none",
        protocol = "v2",
        provider = "zcode",
        accountId = "7",
        configId = "cfg-1",
        prefix = if (enabled) "prefix" else "",
        sceneId = if (enabled) "scene" else "",
        region = if (enabled) "cn" else "",
        skipModelRequest = false,
    )

    private fun configJson(enabled: Boolean = true): JsonObject = buildJsonObject {
        put("enabled", enabled)
        put("engine", if (enabled) "aliyun" else "none")
        put("protocol", "v2")
        put("provider", "zcode")
        put("accountId", "7")
        put("configId", "cfg-1")
        put("prefix", if (enabled) "prefix" else "")
        put("sceneId", if (enabled) "scene" else "")
        put("region", if (enabled) "cn" else "")
        put("skipModelRequest", false)
    }

    private fun plan(
        id: String,
        name: String = "每日积分 $id",
        claimed: Boolean = false,
        state: String? = null,
    ): JsonObject = buildJsonObject {
        put("planId", id)
        put("name", name)
        put("description", "每天签到可领")
        put("startsAt", 1766700000L)
        put("endsAt", 1766800000L)
        put("claimed", claimed)
        if (state != null) put("claimState", state)
        put("claimMessage", "今日已领")
    }

    private fun previewJson(plans: List<JsonObject>, deployed: Boolean = true): JsonObject = buildJsonObject {
        put("deployed", deployed)
        put("plans", buildJsonArray { plans.forEach { add(it) } })
        put("activated", true)
        put("previewError", "官方提示：稍后再试")
        put("unknownField", "ignored")
    }

    private fun claimJson(ok: Boolean, failure: String? = null): JsonObject = buildJsonObject {
        put("ok", ok)
        if (failure != null) {
            put("failure", failure)
            put("failureLabel", "本次未成功")
        }
        put("planId", "plan-a")
        put("claimedAt", 1766710000000L)
        put("message", "领取成功，积分已到账")
        put("marketingError", JsonNull)
    }

    @Test
    fun `preview 解析套餐并保留领取状态与错误提示`() = runBlocking {
        val recorder = Recorder {
            previewJson(
                listOf(
                    plan("plan-a"),
                    plan("plan-b", claimed = true, state = "claimed"),
                    plan("plan-c", state = "ineligible"),
                ),
            )
        }
        val result = PluginZcodeClaim(recorder).preview("zcode", 7L)

        assertTrue(result.deployed)
        assertEquals(true, result.activated)
        assertEquals(3, result.plans.size)
        assertTrue(result.plans[0].claimable)
        assertEquals("每日积分 plan-a", result.plans[0].name)
        assertEquals("可领取", result.plans[0].stateLabel)
        assertFalse(result.plans[1].claimable)
        assertTrue(result.plans[1].claimed)
        assertEquals("已领取", result.plans[1].stateLabel)
        assertFalse(result.plans[2].claimable)
        assertEquals("不可领取", result.plans[2].stateLabel)
        assertEquals(listOf("官方提示：稍后再试"), result.errors)

        val (action, params) = recorder.calls.single()
        assertEquals("claim.preview", action)
        assertEquals("claim.preview", params["action"]!!.jsonPrimitive.content)
        assertEquals("zcode", params["provider"]!!.jsonPrimitive.content)
        assertEquals("", params["account"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, params["payload"])
        assertEquals(7L, recorder.accountId)
    }

    @Test
    fun `preview 跳过缺少 planId 的计划并容忍字段缺失`() = runBlocking {
        val recorder = Recorder {
            buildJsonObject {
                put(
                    "plans",
                    buildJsonArray {
                        add(buildJsonObject { put("name", "缺标识") })
                        add(buildJsonObject { put("planId", "plan-x") })
                    },
                )
            }
        }
        val result = PluginZcodeClaim(recorder).preview("zcode", 7L)

        assertFalse(result.deployed)
        assertEquals(1, result.plans.size)
        assertEquals("plan-x", result.plans[0].planId)
        assertTrue(result.plans[0].claimable)
        assertEquals("claimable", result.plans[0].claimState)
        assertNull(result.plans[0].description)
    }

    @Test
    fun `preview 拒绝非对象回包与未知 claimState 回落到 claimed 标志`() = runBlocking {
        assertThrows(IllegalStateException::class.java) {
            runBlocking { PluginZcodeClaim(Recorder { JsonPrimitive("nope") }).preview("zcode", 7L) }
        }
        val recorder = Recorder {
            previewJson(listOf(plan("plan-a", claimed = true, state = "weird")))
        }
        val result = PluginZcodeClaim(recorder).preview("zcode", 7L)
        assertEquals("claimed", result.plans[0].claimState)
        assertTrue(result.plans[0].claimed)
    }

    @Test
    fun `claim 绑定当前账号验证配置并提交验证码结果`() = runBlocking {
        val recorder = Recorder { claimJson(ok = true) }
        val result = PluginZcodeClaim(recorder).claim("zcode", 7L, config(), "plan-a", " param-123 ")

        assertTrue(result.ok)
        assertEquals("领取成功", result.summary)
        assertEquals(1766710000000L, result.claimedAt)
        assertEquals("plan-a", result.planId)

        val (action, params) = recorder.calls.single()
        assertEquals("claim.claim", action)
        assertEquals("claim.claim", params["action"]!!.jsonPrimitive.content)
        assertEquals("zcode", params["provider"]!!.jsonPrimitive.content)
        assertEquals(7L, recorder.accountId)
        val payload = params["payload"]!!.jsonObject
        assertEquals("zcode", payload["provider"]!!.jsonPrimitive.content)
        assertEquals("7", payload["accountId"]!!.jsonPrimitive.content)
        assertEquals("cfg-1", payload["configId"]!!.jsonPrimitive.content)
        assertEquals("aliyun", payload["engine"]!!.jsonPrimitive.content)
        assertEquals("plan-a", payload["planId"]!!.jsonPrimitive.content)
        assertEquals("param-123", payload["captchaVerifyParam"]!!.jsonPrimitive.content)
        assertEquals("cn", payload["captchaRegion"]!!.jsonPrimitive.content)
    }

    @Test
    fun `claim 在配置禁用验证时允许空验证码`() = runBlocking {
        val recorder = Recorder { claimJson(ok = true) }
        PluginZcodeClaim(recorder).claim("zcode", 7L, config(enabled = false), "plan-a", "")
        val payload = recorder.calls.single().second["payload"]!!.jsonObject
        assertEquals("none", payload["engine"]!!.jsonPrimitive.content)
        assertEquals("", payload["captchaVerifyParam"]!!.jsonPrimitive.content)
        assertEquals("", payload["captchaRegion"]!!.jsonPrimitive.content)
    }

    @Test
    fun `claim 在启用验证时拒绝空验证码与错误配置归属`() = runBlocking {
        val recorder = Recorder { claimJson(ok = true) }
        val claim = PluginZcodeClaim(recorder)
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { claim.claim("zcode", 7L, config(), "plan-a", "  ") }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { claim.claim("zcode", 7L, config().copy(accountId = "8"), "plan-a", "p") }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking { claim.claim("zcode", 7L, config().copy(provider = "zcode-intl"), "plan-a", "p") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { claim.claim("zcode", 7L, config(), "plan-a", "bad\nparam") }
        }
        assertTrue(recorder.calls.isEmpty())
    }

    @Test
    fun `claim 把 already_claimed 视为此前已领取`() = runBlocking {
        val result = PluginZcodeClaim(Recorder { claimJson(ok = false, failure = "already_claimed") })
            .claim("zcode", 7L, config(), "plan-a", "p")
        assertFalse(result.ok)
        assertTrue(result.alreadyClaimed)
        assertTrue(result.summary.contains("此前已领取"))
    }

    @Test
    fun `claim 对未确认回包与套餐不一致回包抛错`() = runBlocking<Unit> {
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                PluginZcodeClaim(Recorder { buildJsonObject { put("message", "缺 ok") } })
                    .claim("zcode", 7L, config(), "plan-a", "p")
            }
        }
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                PluginZcodeClaim(Recorder {
                    buildJsonObject { put("ok", true); put("planId", "plan-b") }
                }).claim("zcode", 7L, config(), "plan-a", "p")
            }
        }
    }

    @Test
    fun `claim 失败时展示插件文案或 failureLabel`() = runBlocking {
        val withMessage = PluginZcodeClaim(Recorder {
            buildJsonObject { put("ok", false); put("failure", "captcha"); put("message", "验证码已过期") }
        }).claim("zcode", 7L, config(), "plan-a", "p")
        assertEquals("验证码已过期", withMessage.summary)

        val withLabel = PluginZcodeClaim(Recorder {
            buildJsonObject { put("ok", false); put("failure", "busy"); put("failureLabel", "本次未成功") }
        })
            .claim("zcode", 7L, config(), "plan-a", "p")
        assertEquals("本次未成功", withLabel.summary)
    }

    @Test
    fun `configuration 走 claim captcha-config 获取共享配置`() = runBlocking {
        val recorder = Recorder { configJson() }
        val cfg = PluginZcodeClaim(recorder).configuration("zcode", 7L)
        assertEquals("cfg-1", cfg.configId)
        assertEquals("v2", cfg.protocolVersion)
        assertEquals("claim.captcha-config", recorder.calls.single().first)
    }
}
