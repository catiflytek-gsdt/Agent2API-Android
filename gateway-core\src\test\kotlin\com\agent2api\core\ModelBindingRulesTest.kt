package com.agent2api.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 模型映射的校验与候选排序（对应源 `modelRules` 的「别名 → 多候选」语义）。 */
class ModelBindingRulesTest {

    private fun binding(
        model: String,
        provider: String = "openai-compat",
        upstream: String = model,
        priority: Int = 0,
        enabled: Boolean = true,
    ) = ModelBinding(model = model, provider = provider, upstreamModel = upstream, priority = priority, enabled = enabled)

    @Test
    fun rejectsBlankAndOverlongNames() {
        assertEquals("对外模型名不能为空", ModelBindingRules.conflict(emptyList(), binding("  ")))
        assertEquals(
            "对外模型名最多 128 个字符",
            ModelBindingRules.conflict(emptyList(), binding("x".repeat(129))),
        )
        assertEquals(
            "上游模型名最多 128 个字符",
            ModelBindingRules.conflict(emptyList(), binding("gpt-4o", upstream = "y".repeat(129))),
        )
        assertNull(ModelBindingRules.conflict(emptyList(), binding("gpt-4o", upstream = "y".repeat(128))))
    }

    @Test
    fun rejectsBlankProvider() {
        assertEquals("请选择提供商", ModelBindingRules.conflict(emptyList(), binding("gpt-4o", provider = " ")))
    }

    @Test
    fun duplicateProviderAndUpstreamIsRejected() {
        val existing = listOf(binding("gpt-4o", provider = "raccoon", upstream = "deepseek-v4-pro"))
        val error = ModelBindingRules.conflict(existing, binding("gpt-4o", provider = "raccoon", upstream = "deepseek-v4-pro"))
        assertEquals("该提供商下已有同名映射（gpt-4o → deepseek-v4-pro），可直接调它的优先级或先删除", error)
        // 同一对外名换一家提供商是合法的 failover 候选
        assertNull(
            ModelBindingRules.conflict(existing, binding("gpt-4o", provider = "catpaw", upstream = "deepseek-v4-pro")),
        )
    }

    @Test
    fun failoverOrderSortsByPriorityAndKeepsInsertionOrderOnTies() {
        val bindings = listOf(
            binding("gpt-4o", provider = "a", priority = 5),
            binding("gpt-4o", provider = "b", priority = 1),
            binding("gpt-4o", provider = "c", priority = 1),
            binding("gpt-4o", provider = "d", priority = 0, enabled = false),
            binding("claude", provider = "e", priority = 2),
        )
        val order = ModelBindingRules.failoverOrder(bindings)
        assertEquals(listOf("b", "c", "a"), order.getValue("gpt-4o").map { it.provider })
        assertEquals(listOf("e"), order.getValue("claude").map { it.provider })
    }
}
