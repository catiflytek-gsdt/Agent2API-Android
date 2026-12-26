package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Claude Desktop 3P 的模型 ID 校验、无状态编解码与列表视图（对照源 `claude_desktop_models.rs` 单测）。 */
class ClaudeDesktopModelsTest {

    @Test
    fun safeModelIdMatchesDesktopValidator() {
        listOf(
            "claude-sonnet-4-6",
            "claude-opus-5",
            "claude-haiku-4-5-20251001",
            "claude-fable-5",
            "anthropic/claude-sonnet-4-6",
        ).forEach { assertTrue(it, ClaudeDesktopModels.isClaudeSafeModelId(it)) }

        listOf(
            "",
            "claude-sonnet-",
            "claude-3-5-sonnet-20241022",
            "claude-sonnet-4-6[1m]",
            "gpt-5.4",
            "deepseek-v4",
            "kimi-k2",
        ).forEach { assertFalse(it, ClaudeDesktopModels.isClaudeSafeModelId(it)) }
    }

    @Test
    fun encodeDecodeRoundTripsArbitraryModelsAndKeepsSafeIds() {
        assertEquals("claude-sonnet-4-6", ClaudeDesktopModels.encodeGatewayModelId("claude-sonnet-4-6"))
        assertEquals("claude-opus-5", ClaudeDesktopModels.encodeGatewayModelId("claude-opus-5[1M]"))

        listOf(
            "gpt-5.4",
            "deepseek-v4-pro",
            "kimi-k2",
            "claude-3-5-sonnet-20241022",
            "主力写代码",
            "openrouter/google/gemini-2.5-pro",
        ).forEach { raw ->
            val encoded = ClaudeDesktopModels.encodeGatewayModelId(raw)
            assertTrue("must pass desktop validator: $encoded", ClaudeDesktopModels.isClaudeSafeModelId(encoded))
            assertFalse(encoded.lowercase().contains("kimi"))
            assertFalse(encoded.lowercase().contains("gpt"))
            assertFalse(encoded.lowercase().contains("deepseek"))
            assertTrue(encoded.endsWith("x"))
            assertEquals(raw, ClaudeDesktopModels.decodeGatewayModelId(encoded))
            assertEquals(raw, ClaudeDesktopModels.decodeGatewayModelId("$encoded[1m]"))
            assertEquals(raw, ClaudeDesktopModels.decodeGatewayModelId("$encoded[1M]"))
        }
    }

    @Test
    fun normalizePrefersDecodedIdThenExactThenDateThenRole() {
        val catalog = listOf("claude-sonnet-4-6", "claude-opus-5", "deepseek-v4")
        val encoded = ClaudeDesktopModels.encodeGatewayModelId("deepseek-v4")
        assertEquals("deepseek-v4", ClaudeDesktopModels.normalizeRequestModel(encoded, catalog, null))
        assertEquals("claude-opus-5", ClaudeDesktopModels.normalizeRequestModel("claude-opus-5[1m]", catalog, null))
        assertEquals("claude-sonnet-4-6", ClaudeDesktopModels.normalizeRequestModel("claude-sonnet-4-6-20260101", catalog, null))
        assertEquals("claude-opus-5", ClaudeDesktopModels.normalizeRequestModel("claude-fable-5", catalog, null))
        // 非 Claude 角色名且不在目录里：原样返回，不回落（与源一致）。
        assertEquals("some-unknown-model", ClaudeDesktopModels.normalizeRequestModel("some-unknown-model", catalog, "deepseek-v4"))
        // 角色都匹配不上时回落目录首个模型（桌面版还会先看默认模型，这里同样支持）。
        assertEquals("claude-sonnet-4-6", ClaudeDesktopModels.normalizeRequestModel("claude-haiku-9", catalog, null))
        assertEquals("deepseek-v4", ClaudeDesktopModels.normalizeRequestModel("claude-haiku-9", catalog, "deepseek-v4"))
    }

    @Test
    fun desktopViewEncodesIdsAndDeduplicates() {
        val view = ClaudeDesktopModels.desktopModelsView(listOf("claude-sonnet-4-6", "deepseek-v4", "deepseek-v4"))
        val data = view["data"] as JsonArray
        assertEquals(2, data.size)
        val first = data[0] as JsonObject
        assertEquals("claude-sonnet-4-6", (first["id"] as JsonPrimitive).content)
        assertEquals("model", (first["type"] as JsonPrimitive).content)
        val second = data[1] as JsonObject
        val encoded = (second["id"] as JsonPrimitive).content
        assertTrue(ClaudeDesktopModels.isClaudeSafeModelId(encoded))
        assertEquals("deepseek-v4", ClaudeDesktopModels.decodeGatewayModelId(encoded))
        assertTrue((second["description"] as JsonPrimitive).content.contains("deepseek-v4"))
        assertEquals(encoded, (view["last_id"] as JsonPrimitive).content)
        assertEquals("claude-sonnet-4-6", (view["first_id"] as JsonPrimitive).content)
        assertFalse(view.containsKey("supports1m"))
    }

    @Test
    fun decodeRejectsNonEncodedInput() {
        assertNull(ClaudeDesktopModels.decodeGatewayModelId("claude-sonnet-4-6"))
        assertNull(ClaudeDesktopModels.decodeGatewayModelId("claude-fable-a2a-zzx"))
        assertNull(ClaudeDesktopModels.decodeGatewayModelId("claude-fable-a2a-6162"))
    }
}
