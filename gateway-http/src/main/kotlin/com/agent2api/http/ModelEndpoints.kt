package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.ClaudeDesktopModels
import com.agent2api.core.checkModelScope
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * `/v1/models` 系列（源 `api/model_access.rs` 的 list_models / get_model）。
 *
 * 源项目的 `/v1/models` 是**非强制鉴权**：带了 Key 就按 Key 的模型名单过滤，
 * 没带 / 带错也返回全量目录（这样客户端在没有 Key 时也能展示可用模型）。
 */
class ModelEndpoints(private val deps: GatewayDeps) {

    suspend fun listModels(call: ApplicationCall) {
        call.applyCors()
        val scope = optionalScope(call)
        val payload = modelListPayload(deps.catalogProvider.current(), scope)
        if (call.wantsAnthropicView()) {
            call.respondJson(200, anthropicView(payload.dataArray()))
        } else {
            call.respondJson(200, payload)
        }
    }

    /** HEAD /v1/models：与 GET 相同的判定与 CORS 头，但只回状态码。 */
    suspend fun headModels(call: ApplicationCall) {
        call.applyCors()
        optionalScope(call)
        call.respondHeadersOnly(200)
    }

    suspend fun getModel(call: ApplicationCall, modelId: String) {
        call.applyCors()
        val auth = call.authenticate(deps)
        checkModelScope(modelId, auth.scopeModels)?.let { return call.respondGatewayError(it) }
        val catalog = deps.catalogProvider.current()
        if (!catalog.hasModel(modelId)) return call.respondGatewayError(GatewayError.modelNotFound(modelId))
        if (modelId !in catalog.openModelIds) return call.respondGatewayError(GatewayError.modelDisabled(modelId))

        val model = buildJsonObject {
            put("id", modelId)
            put("object", "model")
            put("created", 0)
            put("owned_by", "agent2api")
        }
        if (call.wantsAnthropicView()) {
            call.respondJson(200, anthropicModel(modelId))
        } else {
            call.respondJson(200, model)
        }
    }

    /**
     * `GET /claude-desktop/v1/models`：Claude Desktop 3P 的模型发现入口。
     *
     * 与 `/v1/models` 一样鉴权可选（带 Key 按名单过滤，不带给全量），但输出是 Anthropic
     * 列表形态，且每个 ID 都换成 Claude Desktop 校验器能接受的路由 ID（见 [ClaudeDesktopModels]）。
     */
    suspend fun claudeDesktopModels(call: ApplicationCall) {
        call.applyCors()
        val scope = optionalScope(call)
        val ids = modelListPayload(deps.catalogProvider.current(), scope).dataArray().mapNotNull { element ->
            (element as? JsonObject)?.get("id")?.let { (it as? JsonPrimitive)?.content }
        }
        call.respondJson(200, ClaudeDesktopModels.desktopModelsView(ids))
    }

    /** 鉴权可选：失败（未带 Key / Key 无效）时按「不限模型」处理，与源一致。 */
    private suspend fun optionalScope(call: ApplicationCall): List<String>? =
        runCatching { call.authenticate(deps) }.getOrNull()?.scopeModels

    private fun anthropicView(models: JsonArray): JsonObject = buildJsonObject {
        put("data", buildJsonArray {
            models.forEach { element ->
                val id = (element as? JsonObject)?.get("id")?.toString()?.trim('"')
                if (id != null) add(anthropicModel(id))
            }
        })
        put("has_more", false)
    }

    private fun anthropicModel(id: String): JsonObject = buildJsonObject {
        put("id", id)
        put("type", "model")
        put("display_name", id)
        put("created_at", "1970-01-01T00:00:00Z")
    }
}

/** `modelListPayload` 的 data 数组（结构固定，取不到时回退空数组）。 */
private fun JsonObject.dataArray(): JsonArray = (this["data"] as? JsonArray) ?: JsonArray(emptyList())
