package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.GeminiProtocol
import com.agent2api.core.str
import io.ktor.server.application.ApplicationCall
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Google Gemini 原生入站 `/v1beta` 系列路由（源 `api/gemini.rs`）。
 *
 * 覆盖面：`GET /v1beta/models`、`GET /v1beta/models/{model}`、`POST /v1beta/models/{spec}`
 * 的 `:generateContent` / `:streamGenerateContent` / `:countTokens` 分派。所有错误统一
 * Gemini 错误信封；未知动作回 404 信封。`streamGenerateContent` 默认输出 JSON 数组流，
 * 带 `?alt=sse` 时输出 SSE。
 */
class GeminiEndpoints(private val deps: GatewayDeps, private val chats: ChatEndpoints) {

    suspend fun listModels(call: ApplicationCall) {
        call.applyCors()
        try {
            val scope = geminiScope(call)
            val data = modelListPayload(deps.catalogProvider.current(), scope)["data"] as? JsonArray
                ?: JsonArray(emptyList())
            call.respondJson(200, buildJsonObject {
                put("models", buildJsonArray {
                    data.forEach { element -> (element as? JsonObject)?.let { add(GeminiProtocol.modelView(it)) } }
                })
            })
        } catch (error: GatewayError) {
            call.respondGeminiError(error)
        }
    }

    suspend fun getModel(call: ApplicationCall, tail: String) {
        call.applyCors()
        try {
            geminiScope(call)
            val target = GeminiProtocol.stripModelsPrefix(tail.trimStart('/'))
            if (target.isEmpty()) throw GatewayError(404, "模型不存在")
            val data = modelListPayload(deps.catalogProvider.current(), null)["data"] as? JsonArray
                ?: JsonArray(emptyList())
            val found = data.firstOrNull { element ->
                (element as? JsonObject)?.str("id")?.equals(target, ignoreCase = true) == true
            } as? JsonObject
            if (found == null) throw GatewayError(404, "模型不存在或不可用: $target")
            call.respondJson(200, GeminiProtocol.modelView(found))
        } catch (error: GatewayError) {
            call.respondGeminiError(error)
        }
    }

    suspend fun dispatch(call: ApplicationCall, tail: String) {
        val decoded = tail.trimStart('/')
        val splitAt = decoded.lastIndexOf(':')
        if (splitAt <= 0) {
            call.applyCors()
            call.respondGeminiError(GatewayError(404, "无效的 Gemini 端点路径，缺少动作后缀（如 :generateContent）"))
            return
        }
        val model = GeminiProtocol.stripModelsPrefix(decoded.substring(0, splitAt))
        when (val action = decoded.substring(splitAt + 1)) {
            "generateContent" -> chats.geminiGenerate(call, model)
            "countTokens" -> chats.geminiCountTokens(call, model)
            "streamGenerateContent" -> {
                val sse = call.request.queryParameters["alt"]?.equals("sse", ignoreCase = true) == true
                chats.geminiStream(call, model, sse)
            }
            else -> {
                call.applyCors()
                call.respondGeminiError(GatewayError(404, "不支持的 Gemini 动作 :$action"))
            }
        }
    }

    /** 带 Gemini 凭据（`?key=` 或 `x-goog-api-key`）时严格鉴权；无效 Key 直接抛 401 信封。 */
    private suspend fun geminiScope(call: ApplicationCall): List<String>? {
        val keyQuery = call.request.queryParameters["key"]
        val keyHeader = call.request.headers["x-goog-api-key"]
        if (keyQuery.isNullOrBlank() && keyHeader.isNullOrBlank()) return null
        return call.authenticateGemini(deps).scopeModels
    }
}
