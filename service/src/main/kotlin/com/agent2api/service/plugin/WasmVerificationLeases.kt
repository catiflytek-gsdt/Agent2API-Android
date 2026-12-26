package com.agent2api.service.plugin

import dev.agent2api.provider.wasm.PluginCallException
import dev.agent2api.provider.wasm.WireError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * `verification.account.v1` / `verification.claim.v1` 的宿主租约登记（`verification.lease.*`）。
 *
 * 对齐桌面端 `wasm/verification.rs` 与 sdk `verification.rs`：领取验证流程由插件发起 `verification.lease.open`
 * 拿到租约（requestId / expiresAt / remainingMs，TTL 上限 50 秒），轮询期间用 `verification.lease.check`
 * 查询状态，结束或失败时 `verification.lease.close` 关闭；租约与当前插件调用绑定，调用结束即随会话释放。
 * 安卓端没有桌面端那套领取验证 UI/审核通道，租约只承担同一调用内的生命周期跟踪（请求标识不对外暴露）。
 */
internal class WasmVerificationLeases(
    private val now: () -> Long = System::currentTimeMillis,
    private val nextId: () -> String = { "wasm-lease-${sequence.incrementAndGet()}" },
) {

    private data class Lease(val expiresAt: Long, @Volatile var closed: Boolean = false)

    private val leases = ConcurrentHashMap<String, Lease>()

    fun open(ttlMs: Long): JsonObject {
        if (ttlMs <= 0) invalid()
        val current = now()
        // 清理已关闭或过期超过一分钟的租约，避免长时间运行后堆积。
        leases.entries.removeIf { it.value.closed || it.value.expiresAt < current - PRUNE_GRACE_MS }
        val bounded = ttlMs.coerceAtMost(MAX_TTL_MS)
        val expiresAt = current + bounded
        val id = nextId()
        if (id.isEmpty() || id.length > 128) invalid()
        leases[id] = Lease(expiresAt)
        return buildJsonObject {
            put("requestId", id)
            put("expiresAt", expiresAt)
            put("remainingMs", bounded)
        }
    }

    fun check(requestId: String): JsonObject {
        if (requestId.isEmpty() || requestId.length > 128) invalid()
        val current = now()
        val lease = leases[requestId] ?: return buildJsonObject {
            put("valid", false)
            put("status", "expired")
        }
        val valid = !lease.closed && lease.expiresAt > current
        val status = when {
            lease.closed -> "closed"
            valid -> "pending"
            else -> "expired"
        }
        return buildJsonObject {
            put("valid", valid)
            put("status", status)
            put("expiresAt", lease.expiresAt)
            put("remainingMs", (lease.expiresAt - current).coerceAtLeast(0L))
        }
    }

    fun close(requestId: String): JsonObject {
        if (requestId.isEmpty() || requestId.length > 128) invalid()
        val lease = leases[requestId]
        val closed = lease != null && !lease.closed
        if (lease != null) lease.closed = true
        return buildJsonObject { put("closed", closed) }
    }

    private fun invalid(): Nothing =
        throw PluginCallException(WireError("验证租约参数无效", code = "bad_params"))

    private companion object {
        const val MAX_TTL_MS = 50_000L
        const val PRUNE_GRACE_MS = 60_000L
        val sequence = AtomicLong()
    }
}
