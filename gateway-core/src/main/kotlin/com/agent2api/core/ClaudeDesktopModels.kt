package com.agent2api.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Claude Desktop 3P 模式（claude-desktop 的 v1 入口）的模型 ID 校验、无状态编解码与列表视图。
 *
 * 移植自源 `server/core/claude_desktop_models.rs`：
 *  - Claude Desktop 的 `inferenceModels[].name` 只接受 `claude-(sonnet|opus|haiku|fable)-<非空>`
 *    （或 `anthropic/claude-...`），且不能带 `[1m]`、不能含厂商名、不能以 8 位数字日期结尾；
 *  - 其余模型（GPT / DeepSeek / Gemini / Kimi …）一律无状态编码成 `claude-fable-a2a-<hex>x`，
 *    请求回来时再原样解出真实的模型 ID；
 *  - Android 目录没有 `name` / `kind` / `max_input_tokens`，因此列表视图的 `display_name`
 *    回落到 ID 本身，也不打 `supports1m`（与桌面版有目录元数据时不同，属已知差异）。
 */
object ClaudeDesktopModels {

    private const val CLAUDE_ROUTE_PREFIX = "claude-"
    private const val ANTHROPIC_CLAUDE_ROUTE_PREFIX = "anthropic/claude-"
    private const val ONE_M_MARKER = "[1m]"
    private const val ENCODED_PREFIX = "claude-fable-a2a-"
    private const val ENCODED_SUFFIX = "x"
    private const val CREATED_AT = "1970-01-01T00:00:00Z"
    private const val MAX_DESCRIPTION_CHARS = 100
    private val ENCODED_PREFIXES = listOf(
        "claude-fable-a2a-",
        "claude-sonnet-a2a-",
        "claude-opus-a2a-",
        "claude-haiku-a2a-",
    )

    /** 剥掉 Claude Desktop / Claude Code 内嵌 CLI 附带的尾部 `[1m]` 标记。 */
    fun stripOneMSuffix(model: String): String {
        val trimmed = model.trim()
        if (trimmed.length >= ONE_M_MARKER.length &&
            trimmed.regionMatches(trimmed.length - ONE_M_MARKER.length, ONE_M_MARKER, 0, ONE_M_MARKER.length, ignoreCase = true)
        ) {
            return trimmed.substring(0, trimmed.length - ONE_M_MARKER.length).trimEnd()
        }
        return trimmed
    }

    /** 一个模型 ID 能否原样通过 Claude Desktop 3P 的 `inferenceModels` 校验器。 */
    fun isClaudeSafeModelId(model: String): Boolean {
        val normalized = model.trim().lowercase()
        if (normalized.isEmpty() || normalized.contains(ONE_M_MARKER)) return false
        val tail = when {
            normalized.startsWith(ANTHROPIC_CLAUDE_ROUTE_PREFIX) -> normalized.removePrefix(ANTHROPIC_CLAUDE_ROUTE_PREFIX)
            normalized.startsWith(CLAUDE_ROUTE_PREFIX) -> normalized.removePrefix(CLAUDE_ROUTE_PREFIX)
            else -> return false
        }
        return listOf("sonnet-", "opus-", "haiku-", "fable-").any { prefix ->
            tail.startsWith(prefix) && tail.length > prefix.length
        }
    }

    /** 把任意网关模型 ID 转成 Claude Desktop 能安全展示的路由 ID（合法且未撞编码前缀的原样保留）。 */
    fun encodeGatewayModelId(rawId: String): String {
        val clean = stripOneMSuffix(rawId).trim()
        if (clean.isEmpty()) return ""
        if (isClaudeSafeModelId(clean) && decodeGatewayModelId(clean) == null) return clean
        val raw = clean.toByteArray(Charsets.UTF_8)
        val hex = buildString(raw.size * 2) {
            for (byte in raw) {
                append(HEX[(byte.toInt() shr 4) and 0x0f])
                append(HEX[byte.toInt() and 0x0f])
            }
        }
        return ENCODED_PREFIX + hex + ENCODED_SUFFIX
    }

    /** 把 `claude-*-a2a-<hex>x` 无状态还原为原始模型 / 路由组 ID；不是编码形态返回 null。 */
    fun decodeGatewayModelId(routeId: String): String? {
        val clean = stripOneMSuffix(routeId).trim().lowercase()
        val body = ENCODED_PREFIXES.firstOrNull { clean.startsWith(it) }?.let { clean.removePrefix(it) } ?: return null
        if (!body.endsWith(ENCODED_SUFFIX)) return null
        val hex = body.dropLast(ENCODED_SUFFIX.length)
        if (hex.isEmpty() || hex.length % 2 != 0) return null
        val bytes = ByteArray(hex.length / 2)
        for (index in bytes.indices) {
            val hi = hexNibble(hex[index * 2]) ?: return null
            val lo = hexNibble(hex[index * 2 + 1]) ?: return null
            bytes[index] = ((hi shl 4) or lo).toByte()
        }
        val decoded = String(bytes, Charsets.UTF_8)
        // 非法 UTF-8 解出来会带替换符，用回编码比对挡住。
        if (!decoded.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return null
        val trimmed = decoded.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it.code == 0x7f }) return null
        return trimmed
    }

    /**
     * 解析 `/claude-desktop/v1/messages` 请求体里的模型名：
     *  1. 剥 `[1m]`；
     *  2. 命中编码形态直接还原（绝不回退别的模型）；
     *  3. 目录里存在同名 ID 则原样用；
     *  4. 否则去日期后缀匹配 → 同角色（sonnet/opus/haiku/fable，fable 回落 opus）匹配；
     *  5. 再否则回落默认模型 / 目录首个模型（仅当请求是以合法 Claude 角色名发来时）。
     */
    fun normalizeRequestModel(rawModel: String, catalogIds: List<String>, defaultModel: String?): String {
        val clean = stripOneMSuffix(rawModel).trim()
        if (clean.isEmpty()) return ""
        decodeGatewayModelId(clean)?.let { return it }
        if (catalogIds.any { it.equals(clean, ignoreCase = true) }) return clean
        if (!isClaudeSafeModelId(clean)) return clean

        stripDateSuffix(clean)?.let { withoutDate ->
            catalogIds.firstOrNull { it.equals(withoutDate, ignoreCase = true) }?.let { return it }
        }
        roleKeyword(clean)?.let { role ->
            catalogIds.firstOrNull { roleKeyword(it) == role }?.let { return it }
        }
        if (roleKeyword(clean) == "fable") {
            catalogIds.firstOrNull { roleKeyword(it) == "opus" }?.let { return it }
        }
        val fallback = defaultModel?.takeIf { it.isNotBlank() }
        if (fallback != null) {
            catalogIds.firstOrNull { it.equals(fallback, ignoreCase = true) }?.let { return it }
        }
        catalogIds.firstOrNull()?.let { return it }
        return clean
    }

    /** `GET /claude-desktop/v1/models` 的 Anthropic 列表视图（所有 ID 都编码成安全路由 ID）。 */
    fun desktopModelsView(catalogIds: List<String>): JsonObject {
        val seen = mutableSetOf<String>()
        val entries = ArrayList<JsonObject>(catalogIds.size)
        for (rawId in catalogIds) {
            if (rawId.isBlank()) continue
            val routeId = encodeGatewayModelId(rawId)
            if (routeId.isEmpty() || !seen.add(routeId.lowercase())) continue
            val description = "Agent2API · $rawId".take(MAX_DESCRIPTION_CHARS)
            entries += buildJsonObject {
                put("type", "model")
                put("id", routeId)
                put("display_name", rawId)
                put("description", description)
                put("created_at", CREATED_AT)
            }
        }
        return buildJsonObject {
            put("data", buildJsonArray { entries.forEach { add(it) } })
            put("has_more", false)
            put("first_id", entries.firstOrNull()?.let { (it["id"] as? JsonPrimitive)?.content } ?: "")
            put("last_id", entries.lastOrNull()?.let { (it["id"] as? JsonPrimitive)?.content } ?: "")
        }
    }

    private fun stripDateSuffix(model: String): String? {
        val index = model.lastIndexOf('-')
        if (index <= 0) return null
        val suffix = model.substring(index + 1)
        if (suffix.length != 8 || suffix.any { !it.isDigit() }) return null
        return model.substring(0, index)
    }

    private fun roleKeyword(model: String): String? {
        val lower = model.lowercase()
        return when {
            lower.contains("opus") -> "opus"
            lower.contains("haiku") -> "haiku"
            lower.contains("fable") -> "fable"
            lower.contains("sonnet") -> "sonnet"
            else -> null
        }
    }

    private fun hexNibble(char: Char): Int? = when (char) {
        in '0'..'9' -> char - '0'
        in 'a'..'f' -> char - 'a' + 10
        else -> null
    }

    private const val HEX = "0123456789abcdef"
}
