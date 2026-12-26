package com.agent2api.http

import com.agent2api.core.ClientProtocol
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.options
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 网关路由表 —— 1:1 对齐源项目 `http.rs::gateway_router`。
 *
 * 本期实现：health、models 系列、chat/messages/responses 三种对话入口与各自的
 * count_tokens。其余源路由全部登记为 **501 `not_implemented`**，而不是 404：
 * 客户端能据此区分「路径拼错」与「Android 版暂未支持」。未登记的路径落到兜底 404，
 * 文案沿用源项目 `Not found: {method} {path}`。
 */
fun Application.gatewayModule(deps: GatewayDeps, config: ServerConfig) {
    install(WebSockets)

    val models = ModelEndpoints(deps)
    val ollama = OllamaEndpoints(deps)
    val chats = ChatEndpoints(deps, config)

    routing {
        get("/health") {
            call.applyCors()
            call.respondJson(200, buildJsonObject { put("status", "ok") })
        }
        head("/health") { call.respondHeadersOnly(200) }

        get("/v1/models") { models.listModels(call) }
        head("/v1/models") { models.headModels(call) }
        get("/v1/models/{model}") { models.getModel(call, call.parameters["model"].orEmpty()) }

        // Ollama 兼容探针（源 api/ollama.rs 的只读端点）：非强制鉴权，带 Key 按名单过滤。
        get("/api/version") { ollama.version(call) }
        get("/api/tags") { ollama.tags(call) }
        get("/api/ps") { ollama.ps(call) }
        post("/api/show") { ollama.show(call) }

        post("/v1/chat/completions") { chats.chat(call, ClientProtocol.CHAT) }
        post("/openai/v1/chat/completions") { chats.chat(call, ClientProtocol.CHAT) }
        post("/v1/messages") { chats.chat(call, ClientProtocol.ANTHROPIC) }
        post("/v1/responses") { chats.chat(call, ClientProtocol.RESPONSES) }

        post("/v1/messages/count_tokens") { chats.countTokens(call, ClientProtocol.ANTHROPIC) }
        post("/v1/messages/count-tokens") { chats.countTokens(call, ClientProtocol.ANTHROPIC) }
        post("/v1/chat/completions/count_tokens") { chats.countTokens(call, ClientProtocol.CHAT) }
        post("/v1/responses/count_tokens") { chats.countTokens(call, ClientProtocol.RESPONSES) }

        // ── 源项目已存在、Android 版尚未实现的路由：501 ──
        notImplemented("POST", "/v1/embeddings")
        notImplemented("POST", "/v1/images/generations")
        notImplemented("POST", "/v1/images/edits")
        notImplemented("POST", "/v1/audio/speech")
        notImplemented("POST", "/v1/audio/transcriptions")
        notImplemented("POST", "/v1/audio/translations")
        notImplemented("POST", "/v1/audio/realtime")
        notImplemented("GET", "/v1/audio/realtime/ws")
        notImplemented("POST", "/v1/realtime")
        notImplemented("GET", "/v1/realtime/ws")
        notImplemented("POST", "/v1/rerank")
        notImplemented("GET", "/v1/gateway/cooldowns")
        notImplemented("GET", "/v1/gateway/requests")
        notImplemented("GET", "/v1/gateway/health-history")
        notImplemented("GET", "/v1/gateway/queue")
        notImplemented("GET", "/v1/gateway/stats")
        notImplemented("GET", "/v1/metrics")
        notImplemented("POST", "/v1/antigravity/models/refresh")
        notImplemented("POST", "/v1/session/compact")
        notImplemented("POST", "/v1/session/context")
        notImplemented("POST", "/v1/internal/codex-intent")
        notImplemented("POST", "/v1/internal/requests")
        notImplemented("POST", "/v1/internal/usage")
        notImplemented("POST", "/v1/internal/usage/history")
        notImplemented("GET", "/v1/responses/{response_id}")

        // 兜底：未登记路径回 404（源 `Not found: {method} {path}`），
        // 预检请求回 200 + CORS 头（源项目对未知路径也放行 OPTIONS）。
        route("{...}") {
            get { call.respondNotFound() }
            post { call.respondNotFound() }
            put { call.respondNotFound() }
            patch { call.respondNotFound() }
            delete { call.respondNotFound() }
            head { call.respondNotFound() }
            options { call.respondOptions() }
        }
    }
}

/** 注册一个固定方法 + 固定路径的 501 路由。 */
private fun io.ktor.server.routing.Routing.notImplemented(method: String, path: String) {
    when (method.uppercase()) {
        "GET" -> get(path) { call.respondNotImplemented("$method $path") }
        "HEAD" -> head(path) { call.respondNotImplemented("$method $path") }
        "POST" -> post(path) { call.respondNotImplemented("$method $path") }
        else -> error("未支持的方法: $method")
    }
}
