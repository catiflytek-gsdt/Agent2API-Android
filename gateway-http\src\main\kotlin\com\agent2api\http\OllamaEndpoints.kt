package com.agent2api.http

import com.agent2api.core.GatewayError
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * Ollama 兼容探针（源 `api/ollama.rs` 的只读端点）：
 *
 *  - `GET /api/version` → `{"version":"0.12.0"}`
 *  - `GET /api/tags`    → 可用模型清单（带 Key 时按模型白名单过滤）
 *  - `GET /api/ps`      → `{"models":[]}`（没有「已加载模型」概念）
 *  - `POST /api/show`   → 模型详情 + capabilities / model_info
 *
 * 这些端点都是**非强制鉴权**：没带 Key 看全量目录，带了就按 Key 的模型名单过滤，
 * 与 `/v1/models` 同一口径（源项目 `optional_key_scope`）。
 * `POST /api/chat` 尚未移植，Ollama 客户端仍可用 `/v1/chat/completions`。
 */
class OllamaEndpoints(private val deps: GatewayDeps) {

    suspend fun version(call: ApplicationCall) {
        call.applyCors()
        call.respondJson(200, buildJsonObject { put("version", COMPAT_VERSION) })
    }

    suspend fun ps(call: ApplicationCall) {
        call.applyCors()
        call.respondJson(200, buildJsonObject { put("models", JsonArray(emptyList())) })
    }

    suspend fun tags(call: ApplicationCall) {
        call.applyCors()
        val scope = optionalScope(call)
        val models = buildJsonArray {
            visibleModelIds(scope).forEach { id -> add(tagItem(id)) }
        }
        call.respondJson(200, buildJsonObject { put("models", models) })
    }

    suspend fun show(call: ApplicationCall) {
        call.applyCors()
        val parsed = try {
            parseJsonBody(call.receiveBodyText())
        } catch (error: GatewayError) {
            return call.respondGatewayError(error)
        }
        if (parsed !is JsonObject) {
            return call.respondGatewayError(GatewayError.badRequest("请求体必须是 JSON 对象"))
        }
        val requested = (parsed["model"] ?: parsed["name"])
            ?.let { (it as? JsonPrimitive)?.content }
            ?.trim()
            .orEmpty()
        if (requested.isEmpty()) {
            return call.respondGatewayError(GatewayError.badRequest("model is required"))
        }

        val scope = optionalScope(call)
        val visible = visibleModelIds(scope)
        val matched = visible.firstOrNull { it.equals(requested, ignoreCase = true) }
            ?: visible.firstOrNull { it.substringBeforeLast(':').equals(requested.substringBeforeLast(':'), ignoreCase = true) }
        val family = inferFamily(requested)
        val capabilities = buildJsonArray {
            add(JsonPrimitive("completion"))
            add(JsonPrimitive("tools"))
            if (looksVision(requested)) add(JsonPrimitive("vision"))
            if (looksThinking(requested)) add(JsonPrimitive("thinking"))
        }

        call.respondJson(
            200,
            buildJsonObject {
                put("modelfile", "FROM $requested")
                put("parameters", "")
                put("template", "{{ .Prompt }}")
                putJsonObject("details") {
                    put("parent_model", "")
                    put("format", "gguf")
                    put("family", family)
                    putJsonArray("families") { add(JsonPrimitive(family)) }
                    put("parameter_size", "unknown")
                    put("quantization_level", "unknown")
                }
                putJsonObject("model_info") {
                    put("general.architecture", family)
                    put("general.basename", requested)
                    put("$family.context_length", DEFAULT_CONTEXT_LENGTH)
                }
                put("capabilities", capabilities)
                // 便于客户端判断是否为网关目录里的模型（源项目用 catalog 命中与否决定能力位）
                put("gateway_model", matched != null)
            },
        )
    }

    private fun visibleModelIds(scope: List<String>?): List<String> =
        deps.catalogProvider.current().openModelIds.filter { scope == null || scope.contains(it) }

    private fun tagItem(id: String) = buildJsonObject {
        val family = inferFamily(id)
        put("name", id)
        put("model", id)
        put("modified_at", MODIFIED_AT)
        put("size", 0)
        put("digest", "")
        putJsonObject("details") {
            put("parent_model", "")
            put("format", "gguf")
            put("family", family)
            putJsonArray("families") { add(JsonPrimitive(family)) }
            put("parameter_size", "unknown")
            put("quantization_level", "unknown")
        }
    }

    /** 鉴权可选：没带 / 带错 Key 都按「不限模型」处理，与 `/v1/models` 一致。 */
    private suspend fun optionalScope(call: ApplicationCall): List<String>? =
        runCatching { call.authenticate(deps) }.getOrNull()?.scopeModels

    companion object {
        const val COMPAT_VERSION = "0.12.0"
        const val DEFAULT_CONTEXT_LENGTH = 128_000L
        private const val MODIFIED_AT = "1970-01-01T00:00:00Z"

        /** 源 `infer_family`：按模型名猜一个 Ollama 家族名（纯展示用）。 */
        fun inferFamily(modelId: String): String {
            val lower = modelId.lowercase()
            return when {
                lower.contains("claude") -> "claude"
                lower.contains("gpt") || lower.contains("o1") || lower.contains("o3") || lower.contains("o4") -> "gpt"
                lower.contains("gemini") -> "gemini"
                lower.contains("deepseek") -> "deepseek"
                lower.contains("qwen") -> "qwen2"
                lower.contains("glm") -> "glm"
                else -> "llama"
            }
        }

        private fun looksVision(modelId: String): Boolean {
            val lower = modelId.lowercase()
            return listOf("vision", "-vl", "vl-", "4o", "gemini", "claude-3", "claude-4").any { lower.contains(it) }
        }

        private fun looksThinking(modelId: String): Boolean {
            val lower = modelId.lowercase()
            return listOf("thinking", "reason", "deepseek-r1", "o1", "o3", "o4").any { lower.contains(it) }
        }
    }
}
