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
 * count_tokens。源项目（3.6.11-beta.1）没有的路径不登记，走兜底 404，
 * 文案沿用源项目 `Not found: {method} {path}`；有但 Android 尚未实现的功能
 * （如工具服务 /api/web-search、/mcp 系列、/skill/web-search）当前同样落 404。
 * 注意：源项目 3.6.11-beta.1 中不存在 /v1/gateway 系列、/v1/realtime 系列、/v1/metrics、
 * /v1/session 系列、/v1/internal 系列、/v1/antigravity/models/refresh、/v1/responses/{id}
 * 等路径，此前的 501 占位属历史残留，已移除。
 */
fun Application.gatewayModule(deps: GatewayDeps, config: ServerConfig) {
    install(WebSockets)

    val models = ModelEndpoints(deps)
    val ollama = OllamaEndpoints(deps, config)
    val chats = ChatEndpoints(deps, config)
    val embeddings = EmbeddingEndpoints(deps, config)
    val rerank = RerankEndpoints(deps, config)
    val imageGeneration = ImageGenerationEndpoints(deps, config)
    val imageEdit = ImageEditEndpoints(deps, config)
    val audio = AudioEndpoints(deps, config)
    val gemini = GeminiEndpoints(deps, chats)
    val decisions = DecisionEndpoints(deps, config)

    routing {
        get("/health") {
            call.applyCors()
            call.respondJson(200, buildJsonObject { put("status", "ok") })
        }
        head("/health") { call.respondHeadersOnly(200) }

        get("/v1/models") { models.listModels(call) }
        head("/v1/models") { models.headModels(call) }
        get("/v1/models/{model}") { models.getModel(call, call.parameters["model"].orEmpty()) }

        // Claude Desktop 3P：模型发现用编码路由 ID，对话入口复用 Anthropic 口径并还原模型名。
        get("/claude-desktop/v1/models") { models.claudeDesktopModels(call) }
        post("/claude-desktop/v1/messages") { chats.chat(call, ClientProtocol.ANTHROPIC, claudeDesktop = true) }
        post("/claude-desktop/v1/messages/count_tokens") { chats.countTokens(call, ClientProtocol.ANTHROPIC, claudeDesktop = true) }

        // Google Gemini 原生入站（源 api/gemini.rs）：模型发现 + generateContent/countTokens。
        get("/v1beta/models") { gemini.listModels(call) }
        get("/v1beta/models/{tail...}") { gemini.getModel(call, call.parameters["tail"].orEmpty()) }
        post("/v1beta/models/{tail...}") { gemini.dispatch(call, call.parameters["tail"].orEmpty()) }

        // Ollama 兼容探针（源 api/ollama.rs 的只读端点）：非强制鉴权，带 Key 按名单过滤。
        get("/api/version") { ollama.version(call) }
        get("/api/tags") { ollama.tags(call) }
        get("/api/ps") { ollama.ps(call) }
        post("/api/show") { ollama.show(call) }
        // Ollama 原生对话：请求转 OpenAI 口径复用主链路，响应回 Ollama 形状（stream 缺省为 true）。
        post("/api/chat") { ollama.chat(call) }
        // Ollama 单轮补全：同样转 OpenAI Chat 口径后走主链路。
        post("/api/generate") { ollama.generate(call) }
        // Ollama 嵌入：转 OpenAI Embeddings 口径后复用嵌入链路，响应回 Ollama 形状。
        post("/api/embed") { embeddings.ollamaEmbed(call) }
        post("/api/embeddings") { embeddings.ollamaEmbeddings(call) }

        post("/v1/chat/completions") { chats.chat(call, ClientProtocol.CHAT) }
        post("/openai/v1/chat/completions") { chats.chat(call, ClientProtocol.CHAT) }
        post("/v1/messages") { chats.chat(call, ClientProtocol.ANTHROPIC) }
        post("/v1/responses") { chats.chat(call, ClientProtocol.RESPONSES) }
        // Responses WebSocket 传输：GET 带 Upgrade 走 WS，普通 GET 回 426。
        responsesWebSocket(deps, chats)

        post("/v1/messages/count_tokens") { chats.countTokens(call, ClientProtocol.ANTHROPIC) }
        post("/v1/messages/count-tokens") { chats.countTokens(call, ClientProtocol.ANTHROPIC) }
        post("/v1/chat/completions/count_tokens") { chats.countTokens(call, ClientProtocol.CHAT) }
        post("/v1/responses/count_tokens") { chats.countTokens(call, ClientProtocol.RESPONSES) }

        // OpenAI Embeddings：校验沿用源规则，账号调度复用同一套优先级 + 冷却，响应体原样透传。
        post("/v1/embeddings") { embeddings.create(call) }
        post("/v1/rerank") { rerank.create(call) }
        post("/v1/images/generations") { imageGeneration.create(call) }
        post("/v1/images/edits") { imageEdit.edit(call) }
        // 内联生成图片的短期下载链接：能力令牌免鉴权（源 `api/image_assets.rs`）。
        get("/v1/images/files/{id}") { call.respondStoredImage(call.parameters["id"].orEmpty()) }
        post("/v1/audio/speech") { audio.speech(call) }
        post("/v1/audio/transcriptions") { audio.transcriptions(call) }
        post("/v1/audio/translations") { audio.translations(call) }

        // 决策模型入口（源 api/decisions.rs）：客户端协议由路由决定。
        post("/v1/decisions") { decisions.createDecisions(call) }
        post("/v1/systemone") { decisions.createSystemOne(call) }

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
