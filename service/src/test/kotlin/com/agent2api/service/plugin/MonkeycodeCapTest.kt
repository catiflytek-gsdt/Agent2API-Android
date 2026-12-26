package com.agent2api.service.plugin

import java.security.MessageDigest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * MonkeyCode 官方计算验证（`crypto.monkeycode-cap.v1`）的求解结果与拒绝路径：
 * 三组参考向量由 C# 独立实现（与桌面端 `monkeycode_cap.rs` 同算法）算出，
 * 参数校验逐条对齐 Rust 的 `invalid` 分支（统一错误码 `monkeycode_cap_unavailable`）。
 */
class MonkeycodeCapTest {
    private val now = 1_700_000_000_000L

    private fun challenge(
        token: JsonPrimitive,
        count: JsonPrimitive = JsonPrimitive(1),
        size: JsonPrimitive = JsonPrimitive(1),
        difficulty: JsonPrimitive = JsonPrimitive(1),
        expires: JsonPrimitive = JsonPrimitive(now + 60_000),
    ): JsonObject = buildJsonObject {
        put("challenge", buildJsonObject {
            put("c", count)
            put("s", size)
            put("d", difficulty)
            put("token", token)
            put("expires", expires)
        })
    }

    private fun solve(challenge: JsonObject, provider: String = "monkeycode", deadlineMs: Long? = null): List<Long> {
        // `challenge(...)` 已经返回宿主调用参数形状：{ "challenge": { c, s, d, token, expires } }
        val result = MonkeycodeCap.solve(provider, challenge, now, deadlineMs)
        return (result["solutions"] as kotlinx.serialization.json.JsonArray).map {
            (it as JsonPrimitive).content.toLong()
        }
    }

    @Test
    fun prngMatchesDesktopReference() {
        assertEquals("40832e47", MonkeycodeCap.prng("ab1", 8))
    }

    @Test
    fun solvesReferenceVectors() {
        // salt 75209df8 / 3aacce76，target 5e / 47
        assertEquals(
            listOf(781L, 2L),
            solve(challenge(JsonPrimitive("0123456789abcdef"), count = JsonPrimitive(2), size = JsonPrimitive(8), difficulty = JsonPrimitive(2))),
        )
        // salt 3208af45dbe38a15，target 7
        assertEquals(
            listOf(31L),
            solve(challenge(JsonPrimitive("deadbeef"), count = JsonPrimitive(1), size = JsonPrimitive(16), difficulty = JsonPrimitive(1))),
        )
        // salt b037 / 103d / 7933，target 58e / d67 / b1a
        assertEquals(
            listOf(98L, 12129L, 1607L),
            solve(challenge(JsonPrimitive("a1b2c3"), count = JsonPrimitive(3), size = JsonPrimitive(4), difficulty = JsonPrimitive(3))),
        )
    }

    @Test
    fun solutionsSatisfyChallengePrefix() {
        val token = "a1b2c3"
        val solutions = solve(challenge(JsonPrimitive(token), count = JsonPrimitive(3), size = JsonPrimitive(4), difficulty = JsonPrimitive(3)))
        val digest = MessageDigest.getInstance("SHA-256")
        solutions.forEachIndexed { index, nonce ->
            val seed = token + (index + 1)
            val salt = MonkeycodeCap.prng(seed, 4)
            val target = MonkeycodeCap.prng("${seed}d", 3)
            digest.update(salt.toByteArray(Charsets.US_ASCII))
            digest.update(nonce.toString().toByteArray(Charsets.US_ASCII))
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            assertEquals(target, hex.substring(0, target.length))
        }
    }

    @Test
    fun rejectsInvalidParametersWithUnifiedError() {
        fun assertInvalid(provider: String = "monkeycode", params: JsonObject) {
            try {
                MonkeycodeCap.solve(provider, params, now)
                fail("应拒绝：$params")
            } catch (error: MonkeycodeCap.MonkeycodeCapException) {
                assertEquals("monkeycode_cap_unavailable", error.code)
                assertEquals("MonkeyCode 官方计算验证无效、过期或超过本次预算，请稍后重试；没有提交签到", error.message)
            }
        }

        val valid = buildJsonObject {
            put("challenge", buildJsonObject {
                put("c", JsonPrimitive(1))
                put("s", JsonPrimitive(4))
                put("d", JsonPrimitive(1))
                put("token", JsonPrimitive("deadbeef"))
                put("expires", JsonPrimitive(now + 60_000))
            })
        }
        // 非 monkeycode / monkeycode-intl 的插件不能调用。
        assertInvalid(provider = "kuku", params = valid)
        // 多余参数 / 缺少 challenge / 内层不是对象。
        assertInvalid(params = buildJsonObject { put("challenge", valid.getValue("challenge")); put("extra", JsonPrimitive(1)) })
        assertInvalid(params = buildJsonObject { put("challenge", JsonPrimitive("x")) })
        assertInvalid(params = buildJsonObject { put("other", JsonPrimitive(1)) })

        // c：仅 1..100，字符串数字也拒绝。
        for (bad in listOf(JsonPrimitive(0), JsonPrimitive(101), JsonPrimitive("1"), JsonPrimitive(true))) {
            assertInvalid(params = buildJsonObject { put("challenge", challenge(JsonPrimitive("ab"), count = bad)) })
        }
        // s：仅 1..64；d：仅 1..4。
        for (bad in listOf(JsonPrimitive(0), JsonPrimitive(65), JsonPrimitive("8"))) {
            assertInvalid(params = buildJsonObject { put("challenge", challenge(JsonPrimitive("ab"), size = bad)) })
        }
        for (bad in listOf(JsonPrimitive(0), JsonPrimitive(5), JsonPrimitive("2"))) {
            assertInvalid(params = buildJsonObject { put("challenge", challenge(JsonPrimitive("ab"), difficulty = bad)) })
        }
        // token：非空、≤256 位、只能十六进制（大小写均可，但必须全是十六进制）。
        for (bad in listOf("", "xyz", "ab cd", "a".repeat(257), "g0")) {
            assertInvalid(params = buildJsonObject { put("challenge", challenge(JsonPrimitive(bad))) })
        }
        // expires：距今 1..600_000 毫秒内；过去 / 恰好现在 / 超过 10 分钟都拒绝。
        for (bad in listOf(now - 1, now, now + 600_001)) {
            assertInvalid(params = buildJsonObject { put("challenge", challenge(JsonPrimitive("ab"), expires = JsonPrimitive(bad))) })
        }
    }

    @Test
    fun acceptsMonkeycodeIntlProviderAndExpiryBoundaries() {
        assertEquals(listOf(31L), solve(challenge(JsonPrimitive("deadbeef"), size = JsonPrimitive(16)), provider = "monkeycode-intl"))
        // 到期时间刚好 1 毫秒内 / 刚好 10 分钟都有效。
        assertEquals(listOf(31L), solve(challenge(JsonPrimitive("deadbeef"), size = JsonPrimitive(16), expires = JsonPrimitive(now + 1))))
        assertEquals(listOf(31L), solve(challenge(JsonPrimitive("deadbeef"), size = JsonPrimitive(16), expires = JsonPrimitive(now + 600_000))))
        // 十六进制大写也接受；token 原样进入 PRNG 种子（不转小写），因此与 "deadbeef" 不是同一解。
        val uppercase = solve(challenge(JsonPrimitive("DEADBEEF"), size = JsonPrimitive(16)))
        val salt = MonkeycodeCap.prng("DEADBEEF1", 16)
        val target = MonkeycodeCap.prng("DEADBEEF1d", 1)
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(salt.toByteArray(Charsets.US_ASCII))
        digest.update(uppercase.single().toString().toByteArray(Charsets.US_ASCII))
        assertEquals(target, digest.digest().joinToString("") { "%02x".format(it) }.substring(0, target.length))
    }

    @Test
    fun abortsOnDeadlineAndCancellation() {
        val params = challenge(JsonPrimitive("0123456789abcdef"), count = JsonPrimitive(2), size = JsonPrimitive(8), difficulty = JsonPrimitive(2))
        try {
            MonkeycodeCap.solve("monkeycode", params, now, deadlineMs = now)
            fail("超过宿主截止时间应中止")
        } catch (error: MonkeycodeCap.MonkeycodeCapException) {
            assertEquals("monkeycode_cap_unavailable", error.code)
        }
        try {
            MonkeycodeCap.solve("monkeycode", params, now, cancelled = { true })
            fail("取消标记应中止求解")
        } catch (error: MonkeycodeCap.MonkeycodeCapException) {
            assertEquals("monkeycode_cap_unavailable", error.code)
        }
    }
}
