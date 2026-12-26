package com.agent2api.service.plugin

import java.util.Base64
import java.util.Random
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WASM 宿主 ABI 的纯逻辑校验（对齐桌面 `plugin_host/wasm/services.rs`）：
 * `random.bytes` 长度与编码、`ledger.*` 的 kind 规则、`account.update` 的 `expect` 兼容形态、
 * 公开视图安全校验与 `settings.get` / `session.*` 取值规则。
 */
class WasmHostAbiTest {
    @Test
    fun randomBytesRejectsOutOfRangeLengths() {
        for (length in listOf(null, 0L, -1L, 257L)) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                WasmHostAbi.randomBytes(length, Random(1))
            }
            assertEquals("随机字节长度无效", error.message)
        }
    }

    @Test
    fun randomBytesEncodesStandardBase64OfRequestedLength() {
        val expected = ByteArray(32).also { Random(42).nextBytes(it) }
        val encoded = WasmHostAbi.randomBytes(32, Random(42))
        assertEquals(44, encoded.length)
        assertEquals(Base64.getEncoder().encodeToString(expected), encoded)
        assertEquals(32, Base64.getDecoder().decode(encoded).size)
    }

    @Test
    fun ledgerKindValidatesPresenceAndLength() {
        val missing = assertThrows(IllegalArgumentException::class.java) {
            WasmHostAbi.ledgerKind(JsonObject(emptyMap()))
        }
        assertEquals("台账名称无效", missing.message)
        assertThrows(IllegalArgumentException::class.java) {
            WasmHostAbi.ledgerKind(buildJsonObject { put("kind", JsonPrimitive("")) })
        }
        assertThrows(IllegalArgumentException::class.java) {
            WasmHostAbi.ledgerKind(buildJsonObject { put("kind", JsonPrimitive("a".repeat(81))) })
        }
        assertEquals(
            "a".repeat(80),
            WasmHostAbi.ledgerKind(buildJsonObject { put("kind", JsonPrimitive("a".repeat(80))) }),
        )
        assertEquals("quota", WasmHostAbi.ledgerKind(buildJsonObject { put("kind", JsonPrimitive("quota")) }))
    }

    @Test
    fun expectedSecretAcceptsObjectAndLegacyJsonString() {
        val secret = buildJsonObject { put("accessToken", JsonPrimitive("t")) }
        assertEquals(secret, WasmHostAbi.expectedSecret(secret))
        assertEquals(secret, WasmHostAbi.expectedSecret(JsonPrimitive(secret.toString())))
        assertNull(WasmHostAbi.expectedSecret(JsonPrimitive("not json")))
        assertNull(WasmHostAbi.expectedSecret(JsonPrimitive("[1,2]")))
        assertNull(WasmHostAbi.expectedSecret(JsonPrimitive(5)))
        assertNull(WasmHostAbi.expectedSecret(JsonNull))
        val tooLong = "{\"a\":\"" + "x".repeat(256 * 1024) + "\"}"
        assertNull(WasmHostAbi.expectedSecret(JsonPrimitive(tooLong)))
    }

    @Test
    fun publicViewAcceptsSafeProjection() {
        val secret = buildJsonObject { put("accessToken", JsonPrimitive("abcdefghij")) }
        val view = buildJsonObject {
            put("name", JsonPrimitive("user@example.com"))
            put("hasAccessToken", JsonPrimitive(true))
            put("tokenTail", JsonPrimitive("ghij"))
            put("tokenExpiresAt", JsonPrimitive(0))
        }
        assertNull(WasmHostAbi.publicViewProblem(view, secret))
    }

    @Test
    fun publicViewRejectsProtectedContentOrUnsafeFields() {
        val secret = buildJsonObject { put("accessToken", JsonPrimitive("abcdefghij")) }
        val message = "插件公开视图包含受保护内容或字段类型无效"
        // 明文令牌出现在公开字段（含嵌套对象/数组）
        assertEquals(message, WasmHostAbi.publicViewProblem(buildJsonObject { put("name", JsonPrimitive("x-abcdefghij")) }, secret))
        assertEquals(
            message,
            WasmHostAbi.publicViewProblem(
                buildJsonObject { put("meta", buildJsonArray { add(JsonPrimitive("abcdefghij")) }) },
                secret,
            ),
        )
        // 受保护字段名夹带真实令牌
        assertEquals(message, WasmHostAbi.publicViewProblem(buildJsonObject { put("accessToken", JsonPrimitive("abcdefghij")) }, secret))
        // 布尔字段须为布尔
        assertEquals(message, WasmHostAbi.publicViewProblem(buildJsonObject { put("hasAccessToken", JsonPrimitive("yes")) }, secret))
        // 时间戳须非负数字或 null
        assertEquals(message, WasmHostAbi.publicViewProblem(buildJsonObject { put("tokenExpiresAt", JsonPrimitive("2026")) }, secret))
        assertNull(WasmHostAbi.publicViewProblem(buildJsonObject { put("tokenExpiresAt", JsonNull) }, secret))
        // tokenTail 最多 6 位
        assertEquals(message, WasmHostAbi.publicViewProblem(buildJsonObject { put("tokenTail", JsonPrimitive("abcdefg")) }, secret))
        assertNull(WasmHostAbi.publicViewProblem(buildJsonObject { put("tokenTail", JsonPrimitive("abc")) }, secret))
        // 其它受保护字段名一律禁止
        assertEquals(message, WasmHostAbi.publicViewProblem(buildJsonObject { put("refreshToken", JsonPrimitive(true)) }, secret))
    }

    @Test
    fun publicViewRejectsOversizedOrNonObjectInputs() {
        val message = "插件公开视图或凭据格式无效、超出大小限制"
        val secret = buildJsonObject { put("accessToken", JsonPrimitive("abcdefghij")) }
        assertEquals(message, WasmHostAbi.publicViewProblem(JsonPrimitive("x"), secret))
        assertEquals(message, WasmHostAbi.publicViewProblem(buildJsonObject { put("name", JsonPrimitive("x")) }, JsonPrimitive("x")))
        val bigPublic = buildJsonObject { put("name", JsonPrimitive("x".repeat(64 * 1024))) }
        assertEquals(message, WasmHostAbi.publicViewProblem(bigPublic, secret))
        val bigSecret = buildJsonObject { put("blob", JsonPrimitive("x".repeat(256 * 1024))) }
        assertEquals(message, WasmHostAbi.publicViewProblem(buildJsonObject { put("name", JsonPrimitive("ok")) }, bigSecret))
    }

    @Test
    fun settingsKeyAndSessionLimitsMatchDesktop() {
        assertNull(WasmHostAbi.settingsKeyProblem("theme"))
        assertEquals("插件设置名称无效", WasmHostAbi.settingsKeyProblem(""))
        assertEquals("插件设置名称无效", WasmHostAbi.settingsKeyProblem("a".repeat(129)))
        assertNull(WasmHostAbi.settingsKeyProblem("a".repeat(128)))

        assertNull(WasmHostAbi.sessionIdProblem("sid"))
        assertEquals("插件临时会话标识无效", WasmHostAbi.sessionIdProblem(""))
        assertEquals("插件临时会话标识无效", WasmHostAbi.sessionIdProblem("a".repeat(257)))

        assertEquals(300_000L, WasmHostAbi.sessionTtl(null))
        assertEquals(1_000L, WasmHostAbi.sessionTtl(0))
        assertEquals(900_000L, WasmHostAbi.sessionTtl(Long.MAX_VALUE))
        assertEquals(5_000L, WasmHostAbi.sessionTtl(5_000L))

        assertFalse(WasmHostAbi.sessionValueTooLarge(JsonPrimitive("ok")))
        assertTrue(WasmHostAbi.sessionValueTooLarge(JsonPrimitive("x".repeat(64 * 1024))))
    }
}
