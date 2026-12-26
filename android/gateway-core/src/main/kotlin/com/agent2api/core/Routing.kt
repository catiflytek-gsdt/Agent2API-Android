package com.agent2api.core

import com.agent2api.provider.ProviderConfig
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.min

/** 冷却记录：某账号在某上游真名上被限流到 `untilMs`。 */
data class CooldownEntry(
    val accountId: Long,
    val upstreamModel: String,
    val untilMs: Long,
    val reason: String?,
    val recordedAtMs: Long,
)

/**
 * 冷却存储（源 `policy_cooldowns` / `routing.rs` 的 cooling 判定）。
 *
 * 键是 **(账号, 上游真名)** —— 不是请求名：请求名映射到同一个上游真名时，
 * 它们共享同一份额度，也必须共享同一条冷却（见 routing.rs 头注释）。
 */
interface CooldownStore {
    fun isCooling(accountId: Long, upstreamModel: String, nowMs: Long = System.currentTimeMillis()): Boolean
    fun mark(accountId: Long, upstreamModel: String, untilMs: Long, reason: String?, nowMs: Long = System.currentTimeMillis())
    fun clear(accountId: Long, upstreamModel: String)
    fun active(nowMs: Long = System.currentTimeMillis()): List<CooldownEntry>
    fun clearAll()
}

class InMemoryCooldownStore : CooldownStore {
    private val data = ConcurrentHashMap<Pair<Long, String>, CooldownEntry>()

    override fun isCooling(accountId: Long, upstreamModel: String, nowMs: Long): Boolean {
        val entry = data[accountId to upstreamModel] ?: return false
        if (entry.untilMs <= nowMs) {
            data.remove(accountId to upstreamModel, entry)
            return false
        }
        return true
    }

    override fun mark(accountId: Long, upstreamModel: String, untilMs: Long, reason: String?, nowMs: Long) {
        val clamped = min(untilMs, nowMs + MAX_COOLDOWN_MS)
        data[accountId to upstreamModel] = CooldownEntry(accountId, upstreamModel, clamped, reason, nowMs)
    }

    override fun clear(accountId: Long, upstreamModel: String) {
        data.remove(accountId to upstreamModel)
    }

    override fun active(nowMs: Long): List<CooldownEntry> =
        data.values.filter { it.untilMs > nowMs }.sortedBy { it.untilMs }

    override fun clearAll() = data.clear()

    companion object {
        /** 冷却上限 8 天（源 policy_cooldowns 的 8 天上限行为）。 */
        const val MAX_COOLDOWN_MS: Long = 8L * 24 * 60 * 60 * 1000
    }
}

/** 选路候选（按 priority 升序的账号 + 它的凭证快照）。 */
data class AccountCandidate(
    val account: AccountRecord,
    val priority: Int,
) {
    val id: Long get() = account.id
}

/**
 * 账号选择器（源 `core/routing.rs`）：
 *
 *   1. 候选 = 启用（enabled）且未对**该上游真名**处于冷却期的账号；
 *   2. 按 priority 数值升序（数值小的先用；同一 provider 内 priority 唯一）；
 *   3. 排除本次已尝试过的账号（429 降级不回头）。
 */
class AccountSelector(
    private val accounts: AccountStore,
    private val cooldowns: CooldownStore,
) {
    fun candidates(providerId: String, upstreamModel: String, excluded: Set<Long> = emptySet(), nowMs: Long = System.currentTimeMillis()): List<AccountCandidate> =
        accounts.listAccounts()
            .asSequence()
            .filter { it.provider.equals(providerId, ignoreCase = true) }
            .filter { it.enabled }
            .filter { it.id !in excluded }
            .filter { !cooldowns.isCooling(it.id, upstreamModel, nowMs) }
            .map { AccountCandidate(it, it.priority) }
            .sortedWith(compareBy({ it.priority }, { it.account.addedAt }, { it.account.id }))
            .toList()

    fun markCooldown(accountId: Long, upstreamModel: String, retryAfterMs: Long?, reason: String?, nowMs: Long = System.currentTimeMillis()) {
        val until = nowMs + (retryAfterMs ?: DEFAULT_COOLDOWN_MS).coerceIn(MIN_COOLDOWN_MS, InMemoryCooldownStore.MAX_COOLDOWN_MS)
        cooldowns.mark(accountId, upstreamModel, until, reason, nowMs)
    }

    companion object {
        const val DEFAULT_COOLDOWN_MS: Long = 60_000
        const val MIN_COOLDOWN_MS: Long = 1_000
    }
}

/** Provider 配置快照提供者（gateway-core 不依赖 data 模块）。 */
class StaticProviderConfigStore(private val configs: Map<String, ProviderConfig>) : ProviderConfigStore {
    override fun get(providerId: String): ProviderConfig =
        configs[providerId] ?: ProviderConfig(providerId = providerId)

    override fun all(): List<ProviderConfig> = configs.values.toList()
}
