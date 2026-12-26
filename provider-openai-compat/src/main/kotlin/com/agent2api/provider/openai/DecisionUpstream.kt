package com.agent2api.provider.openai

import com.agent2api.provider.DecisionProtocol
import com.agent2api.provider.ProviderConfig

/**
 * 自定义上游的决策端点 URL 解析（源 `custom/forward/decisions.rs::resolve_endpoint_url`）。
 *
 * 规则：
 *  - Decisions：基址已以 `/decisions` 结尾则原样使用，否则拼 `/decisions`；
 *  - System One：基址已以 `/systemone` 结尾则原样使用；
 *  - OpenCode Zen / Go（`*.opencode.ai` 且已以 `/inference/v1` 或 `/zen/go/v1` 结尾）
 *    固定拼到 `{origin}/inference/systemone/v1/systemone`；
 *  - 火山方舟（`*.volces.com`）先去掉 `/api/coding/v3` 或 `/api/v3`，再拼 `/api/v1/systemone`；
 *  - 其余标准上游拼 `{base}/systemone`。
 *
 * 与源项目一致：这里直接使用配置里的 baseUrl（用户通常会带 `/v1`）；
 * 为了容忍省略 `/v1` 的写法，标准分支在基址缺少版本段时补 `/v1`。
 */
object DecisionUpstream {
    fun endpointUrl(config: ProviderConfig, upstream: DecisionProtocol): String {
        val base = decisionBase(config)
        val lower = base.lowercase()
        return when (upstream) {
            DecisionProtocol.DECISIONS ->
                if (lower.endsWith("/decisions")) base else "$base/decisions"

            DecisionProtocol.SYSTEM_ONE -> when {
                lower.endsWith("/systemone") -> base
                isOpencodeHost(lower) &&
                    (lower.endsWith("/inference/v1") || lower.endsWith("/zen/go/v1")) ->
                    originOf(base)?.let { "$it/inference/systemone/v1/systemone" } ?: "$base/systemone"

                isVolcengineArk(lower, config) && stripSuffixIgnoreCase(base, "/api/coding/v3") != null ->
                    stripSuffixIgnoreCase(base, "/api/coding/v3") + "/api/v1/systemone"

                isVolcengineArk(lower, config) && stripSuffixIgnoreCase(base, "/api/v3") != null ->
                    stripSuffixIgnoreCase(base, "/api/v3") + "/api/v1/systemone"

                else -> "$base/systemone"
            }
        }
    }

    /** 决策端点使用的基址：去掉尾部斜杠；标准上游缺少版本段时补 `/v1`。 */
    fun decisionBase(config: ProviderConfig): String {
        val raw = (config.baseUrl ?: config.settingString("baseUrl") ?: OpenAiCompatProvider.DEFAULT_BASE_URL)
            .trim()
            .trimEnd('/')
        if (raw.isEmpty()) return raw
        val lower = raw.lowercase()
        if (lower.endsWith("/decisions") || lower.endsWith("/systemone")) return raw
        if (isOpencodeHost(lower) || isVolcengineArk(lower, config)) return raw
        if (Regex("/v\\d+$").containsMatchIn(lower)) return raw
        return "$raw/v1"
    }

    fun isVolcengineArk(lowerBase: String, config: ProviderConfig): Boolean {
        val preset = config.settingString("presetKey")?.lowercase()
        if (preset == "volcengine-ark") return true
        val host = hostOf(lowerBase) ?: return false
        return host == "volces.com" || host.endsWith(".volces.com")
    }

    fun isOpencodeHost(lowerBase: String): Boolean {
        val host = hostOf(lowerBase) ?: return false
        return host == "opencode.ai" || host.endsWith(".opencode.ai")
    }

    private fun hostOf(url: String): String? {
        val authority = url.substringAfter("://", "").substringBefore('/')
        if (authority.isEmpty()) return null
        return authority.substringAfter('@', authority).substringBefore(':').lowercase().ifEmpty { null }
    }

    private fun originOf(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = url.substring(0, schemeEnd)
        val authority = url.substring(schemeEnd + 3).substringBefore('/')
        if (authority.isEmpty()) return null
        return "$scheme://$authority"
    }

    private fun stripSuffixIgnoreCase(text: String, suffix: String): String? {
        if (text.length < suffix.length) return null
        val tail = text.substring(text.length - suffix.length)
        return if (tail.equals(suffix, ignoreCase = true)) text.substring(0, text.length - suffix.length) else null
    }
}
