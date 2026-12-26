package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.copyWith
import com.agent2api.core.int
import com.agent2api.core.obj
import com.agent2api.core.str
import com.agent2api.provider.ImageGenerationRequest
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * OpenAI 图片生成入口（源 `api/images.rs` 的 `generate` 分支）：`POST /v1/images/generations`。
 *
 * 只做非流式生成：校验 → 解析模型 → [PassthroughForwarder] 选号透传上游原始响应体
 * （`data[].b64_json` 或 `data[].url` 由上游决定，网关不改写）。
 *
 * 缺省 `model` 时按 [selectImageModel] 从模型目录里挑一个「适配器支持生成」的模型（对齐源
 * `resolve_model` 的行为；Android 的模型绑定没有 provider 清单里的图片能力标记，用适配器能力代替）。
 * `/v1/images/edits` 由 [ImageEditEndpoints] 处理；源项目网关路由表没有 `/v1/images/variations`，本版不登记。
 */
class ImageGenerationEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val forwarder = PassthroughForwarder(deps, config, GatewayPipeline(deps, config))

    suspend fun create(call: ApplicationCall) {
        call.applyCors()
        val startedAt = deps.clock()
        val tracker = AttemptTracker()
        var requestId = ""
        var model = ""
        var auth: AuthContext? = null

        try {
            val authContext = call.authenticate(deps).also { auth = it }
            requestId = call.resolveRequestId(deps)
            call.response.header(ServerConfig.REQUEST_ID_HEADER, requestId)

            val parsed = parseJsonBody(call.receiveBodyText(config.maxBodyBytes))
            if (parsed !is JsonObject) throw GatewayError.badRequest("请求体必须是 JSON 对象")
            var payload = validate(parsed)

            val requested = payload.str("model").orEmpty()
            val modelName = requested.ifEmpty {
                selectImageModel(deps, ImageModelOperation.Generate, authContext.scopeModels)
            }
            if (modelName != requested) payload = payload.copyWith("model", JsonPrimitive(modelName))
            val resolved = deps.catalogProvider.current().resolve(modelName)
            checkModelScope(resolved.model, authContext.scopeModels)?.let { throw it }
            model = resolved.model

            val body = forwarder.forward(
                payload = payload,
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
                label = "图片生成（Images）",
                supports = { adapter, providerConfig -> adapter.supportsImageGeneration(providerConfig) },
                send = { adapter, ctx, p ->
                    adapter.generateImages(ImageGenerationRequest(p, ctx.upstreamModel), ctx)
                },
            )
            val output = ImageOutputNormalizer(deps, config).normalize(payload, body, call)
            call.respondJson(200, output)
            record(requestId, startedAt, model, tracker, true, 200, output, null, auth)
        } catch (error: GatewayError) {
            record(requestId, startedAt, model, tracker, false, error.safeStatus, null, error, auth)
            call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, model, tracker, false, 499, null, null, auth)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, model, tracker, false, 500, null, error, auth)
            call.respondGatewayError(error)
        }
    }

    // ───────────────────────── 请求校验（对齐源 images.rs::validate_parameters） ─────────────────────────

    /**
     * 校验并就地补默认值（`n=1`、`response_format=b64_json`）。
     *
     * [codarMode] 由「出现科搭专属参数或 `size` 用 `:` 分隔」推断，只有这种请求才放行
     * `resolution` / `image_urls` / `mask_url`，其余请求出现未知参数一律按源项目口径拒绝。
     */
    internal fun validate(payload: JsonObject): JsonObject {
        val prompt = (payload["prompt"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.trim().isNotEmpty() }
            ?: throw GatewayError.badRequest("prompt 必须是非空字符串")
        if (prompt.length > MAX_PROMPT_CHARS) throw GatewayError.badRequest("prompt 最多 $MAX_PROMPT_CHARS 个字符")

        val model = payload["model"]
        if (model != null && model !is JsonNull && (model as? JsonPrimitive)?.isString != true) {
            throw GatewayError.badRequest("model 必须是字符串")
        }
        val normalizedModel = (model as? JsonPrimitive)?.content?.trim().orEmpty()

        val n = payload["n"]?.takeIf { it !is JsonNull }?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: 1
        if (n !in 1..10) throw GatewayError.badRequest("n 必须是 1 到 10 之间的整数")

        val codarMode = payload.keys.any { it in CODAR_FIELDS } ||
            (payload["size"] as? JsonPrimitive)?.content?.contains(':') == true

        checkEnum(payload, "response_format", setOf("b64_json", "url"))
        checkEnum(payload, "output_format", setOf("png", "jpeg", "webp"))
        checkEnum(payload, "background", setOf("auto", "opaque", "transparent"))
        checkEnum(payload, "quality", setOf("auto", "standard", "hd", "low", "medium", "high", "xhigh", "max"))
        checkEnum(payload, "style", setOf("natural", "vivid"))
        checkEnum(payload, "moderation", setOf("auto", "low"))

        val size = payload["size"]?.takeIf { it !is JsonNull }
        if (size != null) {
            val text = (size as? JsonPrimitive)?.takeIf { it.isString }?.content
            val valid = text != null && (text == "auto" || dimensionPair(text, 'x') != null ||
                (codarMode && text.length <= 32 && dimensionPair(text, ':') != null))
            if (!valid) throw GatewayError.badRequest("size 必须是 auto 或 WIDTHxHEIGHT，边长不得超过 8192")
        }

        if (codarMode) validateCodarFields(payload)

        val compression = payload["output_compression"]?.takeIf { it !is JsonNull }
        if (compression != null) {
            val value = (compression as? JsonPrimitive)?.content?.toIntOrNull()
            if (value == null || value < 0 || value > 100) {
                throw GatewayError.badRequest("output_compression 必须是 0 到 100 的整数")
            }
            if ((payload["output_format"] as? JsonPrimitive)?.content != "jpeg") {
                throw GatewayError.badRequest("output_compression 目前仅支持 output_format=jpeg")
            }
        }

        val stream = payload["stream"]
        if (stream != null && stream !is JsonNull && !(stream is JsonPrimitive && stream.content == "false")) {
            throw GatewayError.badRequest("当前图片生成仅支持非流式响应，请使用 stream=false")
        }

        val partial = payload["partial_images"]?.takeIf { it !is JsonNull }
        if (partial != null && (partial as? JsonPrimitive)?.content?.toIntOrNull() != 0) {
            throw GatewayError.badRequest("当前图片生成不支持 partial_images")
        }

        if (payload["mask"]?.let { it !is JsonNull } == true || payload["input_fidelity"]?.let { it !is JsonNull } == true) {
            throw GatewayError.badRequest("当前参考图编辑通道不支持 mask 或 input_fidelity，请在 prompt 中描述修改范围")
        }
        if (payload.containsKey("image") || payload.containsKey("images")) {
            throw GatewayError.badRequest("参考图请通过 /v1/images/edits 上传 image 文件或 JSON images[].image_url")
        }

        payload.keys.firstOrNull { it !in SUPPORTED_FIELDS && !(codarMode && it in CODAR_FIELDS) }?.let {
            throw GatewayError.badRequest("当前图片生成不支持参数 $it")
        }

        val user = payload["user"]?.takeIf { it !is JsonNull }
        if (user != null && (user as? JsonPrimitive)?.isString != true) {
            throw GatewayError.badRequest("user 必须是字符串")
        }

        var result = payload
        result = result.copyWith("model", JsonPrimitive(normalizedModel))
        if (result["n"] == null || result["n"] is JsonNull) result = result.copyWith("n", JsonPrimitive(n))
        if (result["response_format"] == null || result["response_format"] is JsonNull) {
            result = result.copyWith("response_format", JsonPrimitive("b64_json"))
        }
        return result
    }

    private fun checkEnum(payload: JsonObject, field: String, allowed: Set<String>) {
        val value = payload[field]?.takeIf { it !is JsonNull } ?: return
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text !in allowed) {
            throw GatewayError.badRequest("$field 必须是 ${allowed.joinToString(" 或 ")}")
        }
    }

    /** `WIDTHxHEIGHT` / `WIDTH:HEIGHT` 解析，边长 1..8192。 */
    private fun dimensionPair(text: String, separator: Char): Pair<Int, Int>? {
        val parts = text.split(separator)
        if (parts.size != 2) return null
        val width = parts[0].toIntOrNull() ?: return null
        val height = parts[1].toIntOrNull() ?: return null
        return if (width in 1..8192 && height in 1..8192) width to height else null
    }

    private fun validateCodarFields(payload: JsonObject) {
        (payload["resolution"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { resolution ->
            if (resolution.uppercase() !in setOf("1K", "2K", "4K")) {
                throw GatewayError.badRequest("科搭 resolution 必须是 1K、2K 或 4K")
            }
        }
        val references = payload["image_urls"]
        if (references != null && references !is JsonNull) {
            if (references !is JsonArray || references.size > 16) {
                throw GatewayError.badRequest("科搭 image_urls 必须是最多 16 项的链接数组")
            }
            references.forEach { validateCodarUrl(it) }
        }
        val mask = payload["mask_url"]?.takeIf { it !is JsonNull } ?: return
        if (references !is JsonArray || references.isEmpty()) {
            throw GatewayError.badRequest("科搭遮罩需要同时提供参考图")
        }
        validateCodarUrl(mask)
    }

    private fun validateCodarUrl(value: JsonElement) {
        val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.length <= 8192 && it.none { char -> char < ' ' || char == '\u007f' } }
            ?: throw GatewayError.badRequest("科搭参考图必须是有效的 HTTPS 链接")
        val url = runCatching { java.net.URI(raw) }.getOrNull()
            ?: throw GatewayError.badRequest("科搭参考图链接无效")
        if (url.scheme != "https" || url.host.isNullOrEmpty() || url.userInfo != null || url.fragment != null) {
            throw GatewayError.badRequest("科搭参考图链接不能带用户凭据或片段")
        }
    }

    // ───────────────────────── 记账 ─────────────────────────

    private fun record(
        requestId: String,
        startedAt: Long,
        model: String,
        tracker: AttemptTracker,
        success: Boolean,
        status: Int,
        body: JsonObject?,
        error: GatewayError?,
        auth: AuthContext?,
    ) {
        val usage = body?.obj("usage")
        runCatching {
            deps.stats.record(
                RequestStat(
                    requestId = requestId,
                    tsMs = startedAt,
                    protocol = "images_generations",
                    model = model,
                    provider = tracker.provider,
                    accountId = tracker.accountId,
                    stream = false,
                    success = success,
                    status = status,
                    promptTokens = usage?.int("prompt_tokens") ?: 0,
                    totalTokens = usage?.int("total_tokens") ?: (usage?.int("prompt_tokens") ?: 0),
                    durationMs = (deps.clock() - startedAt).coerceAtLeast(0),
                    errorType = error?.errorType,
                    errorMessage = error?.message,
                    attempts = tracker.attempts.coerceAtLeast(1),
                    apiKeyId = auth?.keyId ?: 0,
                    apiKeyName = auth?.keyName ?: "",
                ).normalized(),
            )
        }
    }

    companion object {
        const val MAX_PROMPT_CHARS = 32_000

        private val SUPPORTED_FIELDS = setOf(
            "model", "prompt", "n", "size", "response_format", "output_format", "output_compression",
            "quality", "style", "background", "moderation", "user", "stream", "partial_images",
        )
        private val CODAR_FIELDS = setOf("resolution", "image_urls", "mask_url")
    }
}
