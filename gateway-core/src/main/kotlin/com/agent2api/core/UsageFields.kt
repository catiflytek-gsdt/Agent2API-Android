package com.agent2api.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * usage 对象里的缓存读数提取（对齐桌面 `core/protocol/usage.rs` 的别名表与口径）。
 *
 * - 别名按「第一个正数」挑：上游常同时给出嵌套与顶层两份，嵌套那份可能是恒 0 的废值
 *   （`{"prompt_tokens_details":{"cached_tokens":0},"cache_read_input_tokens":4800}`），
 *   按「存在与否」挑会被 0 挡住整条缓存用量。
 * - 数字字符串也认（实测 `cached_tokens: "7"`）。
 * - 写入缓存不计入命中率，只作单独一列存储。
 */
object UsageFields {
    private val CACHE_CONTAINERS = listOf("prompt_tokens_details", "input_tokens_details")
    private val CACHE_READ_KEYS = listOf(
        "cached_tokens",
        "cached_input_tokens",
        "cache_read_tokens",
        "cache_read_input_tokens",
        "cacheReadTokens",
        "cacheReadInputTokens",
        "cachedInputTokens",
        "prompt_cache_hit_tokens",
    )
    private val CACHE_CREATION_KEYS = listOf(
        "cache_creation_input_tokens",
        "cache_creation_tokens",
        "cache_write_tokens",
        "cached_creation_tokens",
        "cache_write_input_tokens",
        "cacheCreationInputTokens",
        "cacheCreationTokens",
        "cacheWriteTokens",
        "cacheWriteInputTokens",
    )

    /** 缓存读取（命中）tokens；没有读数返回 0。 */
    fun cacheRead(usage: JsonObject): Int = firstPositive(usage, CACHE_CONTAINERS, CACHE_READ_KEYS)

    /** 缓存写入 tokens；没有读数返回 0。 */
    fun cacheCreation(usage: JsonObject): Int = firstPositive(usage, CACHE_CONTAINERS, CACHE_CREATION_KEYS)

    private fun firstPositive(usage: JsonObject, containers: List<String>, keys: List<String>): Int {
        for (container in containers) {
            val nested = usage[container] as? JsonObject ?: continue
            for (key in keys) positive(nested[key])?.let { return it }
        }
        for (key in keys) positive(usage[key])?.let { return it }
        return 0
    }

    private fun positive(element: JsonElement?): Int? {
        val primitive = element as? JsonPrimitive ?: return null
        return primitive.content.toIntOrNull()?.takeIf { it > 0 }
    }
}
