package com.agent2api.service.plugin

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 插件临时状态：与桌面端 `plugin_host/wasm/state.rs` 的 `state.*` 语义对齐。
 *
 * - `state.get` 返回 `{revision, schema, value, compatible, expires_at}`，无记录时 `revision=0`、`value=null`；
 * - `state.compare_exchange` 必须带读取到的 `revision`，版本不符只回 `{updated:false, revision}`，
 *   不覆盖内容；条目按 `expires_at` 过期、单值不超过 256 KiB、每个命名空间不超过 64 条。
 *
 * 状态跨调用存活（同一进程内），登录轮询需要用它在 `login.start` 与 `login.poll` 之间传递快照。
 */
class PluginStateStore {

    private data class Entry(val revision: Long, val schema: Long, val expiresAt: Long, val value: JsonElement)

    private val entries = HashMap<String, Entry>()
    private var sequence = 0L

    @Synchronized
    fun get(namespace: String, key: String, schema: Long): JsonObject {
        purge()
        val entry = entries[id(namespace, key)]
        if (entry == null || entry.schema != schema) {
            return buildJsonObject {
                put("revision", 0)
                put("schema", schema)
                put("value", JsonNull)
                put("compatible", true)
            }
        }
        return buildJsonObject {
            put("revision", entry.revision)
            put("schema", entry.schema)
            put("value", entry.value)
            put("compatible", true)
            put("expires_at", entry.expiresAt)
        }
    }

    @Synchronized
    fun compareExchange(
        namespace: String,
        key: String,
        schema: Long,
        expected: Long,
        value: JsonElement,
        ttlMs: Long,
    ): JsonObject {
        purge()
        val id = id(namespace, key)
        val previous = entries[id]
        val revision = previous?.revision ?: 0L
        if (revision != expected) return buildJsonObject { put("updated", false); put("revision", revision) }
        if (value.toString().length > 256 * 1024) throw IllegalStateException("插件临时状态超过容量限制")
        val namespaced = entries.keys.count { it.startsWith("$namespace\u0000") }
        if (previous == null && namespaced >= 64) throw IllegalStateException("插件临时状态超过容量限制")
        val next = sequence.checkedAdd() ?: throw IllegalStateException("状态版本已耗尽")
        sequence = next
        entries[id] = Entry(next, schema, System.currentTimeMillis() + ttlMs.coerceIn(1_000L, 900_000L), value)
        return buildJsonObject { put("updated", true); put("revision", next) }
    }

    private fun Long.checkedAdd(): Long? = if (this == Long.MAX_VALUE) null else this + 1

    private fun id(namespace: String, key: String) = "$namespace\u0000$key"

    private fun purge() {
        val now = System.currentTimeMillis()
        entries.entries.removeIf { it.value.expiresAt <= now }
    }
}
