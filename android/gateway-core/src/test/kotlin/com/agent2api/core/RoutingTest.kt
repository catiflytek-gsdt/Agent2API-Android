package com.agent2api.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 选路与模型解析（对照源 `core/routing.rs` 与 `api/pipeline.rs`）。
 *
 * 重点守住三条语义：按 priority 升序、冷却按「上游真名」隔离、已尝试账号不回头。
 */
class RoutingTest {

    private fun account(
        id: Long,
        priority: Int,
        provider: String = "openai-compat",
        enabled: Boolean = true,
        addedAt: Long = 1_000L,
    ) = AccountRecord(
        id = id,
        provider = provider,
        name = "账号$id",
        priority = priority,
        enabled = enabled,
        addedAt = addedAt,
        credentials = buildJsonObject { put("apiKey", JsonPrimitive("key-$id")) },
    )

    private class Store(private val accounts: List<AccountRecord>) : AccountStore {
        override fun listAccounts(): List<AccountRecord> = accounts
        override fun updateCredentials(accountId: Long, credentials: JsonObject) = Unit
        override fun getAccount(accountId: Long): AccountRecord? = accounts.firstOrNull { it.id == accountId }
    }

    private fun selector(accounts: List<AccountRecord>) =
        AccountSelector(Store(accounts), InMemoryCooldownStore())

    @Test
    fun candidatesAreSortedByPriorityThenAddedAtThenId() {
        val picker = selector(
            listOf(
                account(1, priority = 20),
                account(2, priority = 10, addedAt = 2_000L),
                account(3, priority = 10, addedAt = 1_000L),
                account(4, priority = 10, addedAt = 2_000L),
            ),
        )

        val ids = picker.candidates("openai-compat", "gpt-upstream").map { it.id }
        assertEquals(listOf(3L, 2L, 4L, 1L), ids)
    }

    @Test
    fun disabledAccountsAndOtherProvidersAreExcluded() {
        val picker = selector(
            listOf(
                account(1, priority = 0),
                account(2, priority = 1, enabled = false),
                account(3, priority = 2, provider = "other-provider"),
            ),
        )

        assertEquals(listOf(1L), picker.candidates("openai-compat", "gpt-upstream").map { it.id })
        // provider id 比较忽略大小写（源端按字符串 eq_ignore_ascii_case）。
        assertEquals(listOf(1L), picker.candidates("OpenAI-Compat", "gpt-upstream").map { it.id })
    }

    @Test
    fun cooldownIsKeyedByUpstreamModelNotRequestName() {
        val cooldowns = InMemoryCooldownStore()
        val picker = AccountSelector(Store(listOf(account(1, 0), account(2, 1))), cooldowns)

        // 对外两个模型名映射到同一个上游真名，共享同一份额度与冷却。
        picker.markCooldown(accountId = 1, upstreamModel = "gpt-upstream", retryAfterMs = 30_000, reason = "429", nowMs = 10_000L)

        assertTrue(cooldowns.isCooling(1, "gpt-upstream", nowMs = 10_001L))
        assertFalse(cooldowns.isCooling(1, "another-upstream", nowMs = 10_001L))
        assertFalse(cooldowns.isCooling(2, "gpt-upstream", nowMs = 10_001L))

        val candidates = picker.candidates("openai-compat", "gpt-upstream", nowMs = 10_001L)
        assertEquals(listOf(2L), candidates.map { it.id })
    }

    @Test
    fun cooldownExpiresAndIsRemoved() {
        val cooldowns = InMemoryCooldownStore()
        cooldowns.mark(7, "gpt-upstream", untilMs = 20_000L, reason = null, nowMs = 10_000L)

        assertTrue(cooldowns.isCooling(7, "gpt-upstream", nowMs = 19_999L))
        assertFalse(cooldowns.isCooling(7, "gpt-upstream", nowMs = 20_000L))
        assertTrue(cooldowns.active(20_000L).isEmpty())
    }

    @Test
    fun cooldownDurationIsClamped() {
        val cooldowns = InMemoryCooldownStore()
        val picker = AccountSelector(Store(listOf(account(1, 0))), cooldowns)

        picker.markCooldown(1, "m", retryAfterMs = 0, reason = null, nowMs = 1_000L)
        val entry = cooldowns.active(1_000L).single()
        assertEquals(1_000L + AccountSelector.MIN_COOLDOWN_MS, entry.untilMs)

        picker.markCooldown(1, "m", retryAfterMs = 30L * 24 * 3_600_000, reason = null, nowMs = 1_000L)
        val clamped = cooldowns.active(1_000L).single()
        assertEquals(1_000L + InMemoryCooldownStore.MAX_COOLDOWN_MS, clamped.untilMs)
    }

    @Test
    fun excludedAccountsAreSkipped() {
        val picker = selector(listOf(account(1, 0), account(2, 1)))
        assertEquals(listOf(2L), picker.candidates("openai-compat", "m", excluded = setOf(1L)).map { it.id })
    }

    @Test
    fun catalogResolvesWithDefaultModelAndErrors() {
        val catalog = ModelCatalog(
            bindings = listOf(
                ModelBinding(model = "fast", provider = "openai-compat", upstreamModel = "gpt-4o-mini", priority = 1),
                ModelBinding(model = "fast", provider = "openai-compat", upstreamModel = "gpt-4o", priority = 0),
                ModelBinding(model = "off", provider = "openai-compat", upstreamModel = "x", enabled = false),
            ),
            defaultModel = "fast",
        )

        val resolved = catalog.resolve(null)
        assertEquals("fast", resolved.model)
        assertEquals(listOf("gpt-4o", "gpt-4o-mini"), resolved.targets.map { it.upstreamModel })

        assertEquals(listOf("fast"), catalog.openModelIds)
        assertTrue(catalog.hasModel("off"))
        assertFalse(catalog.hasModel("missing"))

        val missing = try {
            catalog.resolve("missing")
            null
        } catch (error: GatewayError) {
            error
        }!!
        assertEquals(404, missing.status)
        assertEquals("model_not_found", missing.code)

        val disabled = try {
            catalog.resolve("off")
            null
        } catch (error: GatewayError) {
            error
        }!!
        assertEquals(404, disabled.status)
        assertEquals("model_not_found", disabled.code)
        assertTrue(disabled.message.contains("关闭"))

        // 空模型名先回落 defaultModel；没有默认模型时才是 400。
        assertEquals("fast", catalog.resolve("   ").model)
        val noDefault = ModelCatalog(
            bindings = listOf(ModelBinding("fast", "openai-compat", "gpt-4o")),
            defaultModel = null,
        )
        val empty = try {
            noDefault.resolve(null)
            null
        } catch (error: GatewayError) {
            error
        }!!
        assertEquals(400, empty.status)
        assertEquals("缺少 model 字段", empty.message)
    }

    @Test
    fun modelScopeAllowsNullAndRejectsOutOfList() {
        assertNull(checkModelScope("fast", null))
        assertNull(checkModelScope("fast", listOf("fast", "slow")))

        val rejected = checkModelScope("fast", listOf("slow"))!!
        assertEquals(404, rejected.status)
        assertEquals("model_not_found", rejected.code)
        assertTrue(rejected.message.contains("允许访问范围"))

        val emptyList = checkModelScope("fast", emptyList())!!
        assertEquals("model_not_found", emptyList.code)
        assertTrue(emptyList.message.contains("模型名单"))
    }
}
