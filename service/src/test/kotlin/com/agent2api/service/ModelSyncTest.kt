package com.agent2api.service

import com.agent2api.core.ModelBinding
import org.junit.Assert.assertEquals
import org.junit.Test

class ModelSyncTest {

    private fun binding(
        model: String,
        provider: String = "openai-compat",
        upstream: String = model,
        enabled: Boolean = true,
        priority: Int = 0,
    ) = ModelBinding(model = model, provider = provider, upstreamModel = upstream, enabled = enabled, priority = priority)

    @Test
    fun `merge adds undiscovered models and keeps existing settings`() {
        val existing = listOf(
            binding("gpt-4o", enabled = false, priority = 3),
            binding("claude-3", provider = "anthropic"),
        )
        val discovered = listOf(
            binding("gpt-4o"),
            binding("gpt-4o-mini"),
            binding("claude-3", provider = "anthropic"),
            binding("deepseek-chat", provider = "deepseek"),
        )

        val merged = ModelSync.merge(existing, discovered)

        assertEquals(4, merged.size)
        // 已有条目保留用户的启用开关与优先级
        assertEquals(binding("gpt-4o", enabled = false, priority = 3), merged.first { it.model == "gpt-4o" })
        assertEquals(binding("claude-3", provider = "anthropic"), merged.first { it.model == "claude-3" })
        assertTrue(merged.any { it.model == "gpt-4o-mini" && it.provider == "openai-compat" })
        assertTrue(merged.any { it.model == "deepseek-chat" && it.provider == "deepseek" })
    }

    @Test
    fun `merge updates upstream model when it changes`() {
        val existing = listOf(binding("claude-3", provider = "anthropic", upstream = "claude-3-old"))
        val discovered = listOf(binding("claude-3", provider = "anthropic", upstream = "claude-3-5-sonnet"))

        val merged = ModelSync.merge(existing, discovered)

        assertEquals(1, merged.size)
        assertEquals("claude-3-5-sonnet", merged.single().upstreamModel)
        assertEquals("anthropic", merged.single().provider)
    }

    @Test
    fun `merge ignores duplicate discoveries of the same mapping`() {
        val existing = emptyList<ModelBinding>()
        val discovered = listOf(binding("gpt-4o"), binding("gpt-4o"), binding("gpt-4o", provider = "custom"))

        val merged = ModelSync.merge(existing, discovered)

        assertEquals(2, merged.size)
        assertEquals(1, merged.count { it.model == "gpt-4o" && it.provider == "openai-compat" })
        assertEquals(1, merged.count { it.model == "gpt-4o" && it.provider == "custom" })
    }

    @Test
    fun `merge keeps user priority ordering untouched`() {
        val existing = listOf(binding("a", priority = 9), binding("b", priority = 1))
        val discovered = listOf(binding("b"), binding("c"))

        val merged = ModelSync.merge(existing, discovered)

        assertEquals(listOf("a", "b", "c"), merged.map { it.model })
        assertEquals(9, merged.first { it.model == "a" }.priority)
        assertEquals(1, merged.first { it.model == "b" }.priority)
    }

    private fun assertTrue(value: Boolean) = org.junit.Assert.assertTrue(value)
}
