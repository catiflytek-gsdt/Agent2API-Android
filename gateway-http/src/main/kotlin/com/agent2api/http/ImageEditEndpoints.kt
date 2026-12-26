package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.copyWith
import com.agent2api.core.int
import com.agent2api.core.obj
import com.agent2api.core.str
import com.agent2api.provider.ImageEditRequest
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.Json

/**
 * OpenAI 图片编辑入口（源 `api/images.rs` 的 `edits` 分支）：`POST /v1/images/edits`。
 *
 * 支持两种请求体：
 * - `multipart/form-data`：`image` / `image[]` / `images` / `images[]` / `image[<index>]` 文件字段，
 *   其余字段按表单文本解析（数字字段仍按 JSON 数字解析）；
 * - `application/json`：`images[].image_url`，只接受 `data:image/...;base64` 内联图。
 *
 * - 外链参考图（无凭证的 http/https）由 [SafeImageDownloader] 安全下载回源后再归一成 data URL；
 * - 缺省 `model` 时按 [selectImageModel] 从模型目录里挑一个「适配器支持编辑」的模型。
 *
 * 与桌面版的差异：`file_id` 引用、`mask`/`input_fidelity` 与部分桌面专属字段不支持。
 */
class ImageEditEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val forwarder = PassthroughForwarder(deps, config, GatewayPipeline(deps, config))

    suspend fun edit(call: ApplicationCall) {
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

            var payload = try {
                withTimeout(REFERENCE_READ_TIMEOUT_MILLIS) { validate(parseRequest(call)) }
            } catch (_: TimeoutCancellationException) {
                throw GatewayError.badRequest("参考图读取超时，尚未发起图片编辑请求")
            }
            val requested = payload.str("model").orEmpty()
            val modelName = requested.ifEmpty {
                selectImageModel(deps, ImageModelOperation.Edit, authContext.scopeModels)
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
                label = "图片编辑（Images）",
                supports = { adapter, providerConfig -> adapter.supportsImageEditing(providerConfig) },
                send = { adapter, ctx, p -> adapter.editImages(ImageEditRequest(p, ctx.upstreamModel), ctx) },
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

    // ───────────────────────── 请求体解析 ─────────────────────────

    private suspend fun parseRequest(call: ApplicationCall): JsonObject {
        val contentType = call.request.headers[HttpHeaders.ContentType].orEmpty().lowercase()
        return when {
            contentType.startsWith("application/json") -> {
                val parsed = parseJsonBody(call.receiveBodyText(config.maxBodyBytes))
                parsed as? JsonObject ?: throw GatewayError.badRequest("图片编辑请求必须有效 JSON")
            }
            contentType.startsWith("multipart/form-data") -> parseMultipart(call, contentType)
            else -> throw GatewayError.badRequest("图片编辑请使用 multipart/form-data，或 JSON images[].image_url")
        }
    }

    private suspend fun parseMultipart(call: ApplicationCall, contentType: String): JsonObject {
        val boundary = MultipartBody.boundaryOf(contentType)
            ?: throw GatewayError.badRequest("图片编辑请使用 multipart/form-data，或 JSON images[].image_url")
        val bytes = call.receiveBodyBytes(ImageInput.MAX_REQUEST_BYTES)
        val parts = MultipartBody.parse(bytes, boundary).parts

        val fields = LinkedHashMap<String, JsonElement>()
        val images = ArrayList<JsonElement>()
        for (part in parts) {
            val name = part.name
            when {
                name in IMAGE_FIELDS -> {
                    if (images.size >= ImageInput.MAX_IMAGES) {
                        throw GatewayError.badRequest("图片编辑最多支持 ${ImageInput.MAX_IMAGES} 张参考图")
                    }
                    if (part.bytes.size > ImageInput.MAX_IMAGE_BYTES) {
                        throw GatewayError(413, "单张参考图不得超过 10 MiB")
                    }
                    val mime = ImageInput.sniff(part.bytes)
                        ?: throw GatewayError.badRequest("参考图仅支持 PNG、JPEG、WebP")
                    val inline = "data:$mime;base64," + java.util.Base64.getEncoder().encodeToString(part.bytes)
                    images += buildJsonObject { put("image_url", JsonPrimitive(inline)) }
                }
                name == "mask" || name == "input_fidelity" -> {
                    throw GatewayError.badRequest("当前参考图编辑通道不支持 $name，请在 prompt 中描述修改范围")
                }
                else -> {
                    if (name !in SUPPORTED_FIELDS) throw GatewayError.badRequest("图片编辑不支持参数 $name")
                    if (fields.containsKey(name)) throw GatewayError.badRequest("参数 $name 不能重复提交")
                    val text = String(part.bytes, Charsets.UTF_8)
                    fields[name] = if (name in NUMERIC_FIELDS) parseNumericField(name, text) else JsonPrimitive(text)
                }
            }
        }
        if (images.isEmpty()) throw GatewayError.badRequest("图片编辑需要 1 到 16 张参考图")
        fields["images"] = JsonArray(images)
        return JsonObject(fields)
    }

    private fun parseNumericField(name: String, text: String): JsonElement {
        val element = runCatching { Json.parseToJsonElement(text) }.getOrNull()
            ?: throw GatewayError.badRequest("参数 $name 格式无效")
        if (element !is JsonPrimitive || element.isString) throw GatewayError.badRequest("参数 $name 格式无效")
        return element
    }

    // ───────────────────────── 请求校验（对齐源 images.rs::validate_parameters） ─────────────────────────

    internal suspend fun validate(payload: JsonObject): JsonObject {
        val prompt = (payload["prompt"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.trim().isNotEmpty() }
            ?: throw GatewayError.badRequest("prompt 必须是非空字符串")
        if (prompt.length > MAX_PROMPT_CHARS) throw GatewayError.badRequest("prompt 最多 $MAX_PROMPT_CHARS 个字符")

        val model = payload["model"]
        if (model != null && model !is JsonNull && (model as? JsonPrimitive)?.isString != true) {
            throw GatewayError.badRequest("model 必须是字符串")
        }
        val normalizedModel = (model as? JsonPrimitive)?.content?.trim().orEmpty()

        if (payload["mask"]?.let { it !is JsonNull } == true ||
            payload["input_fidelity"]?.let { it !is JsonNull } == true
        ) {
            throw GatewayError.badRequest("当前参考图编辑通道不支持 mask 或 input_fidelity，请在 prompt 中描述修改范围")
        }
        if (payload.containsKey("image")) {
            throw GatewayError.badRequest("参考图请通过 /v1/images/edits 上传 image 文件或 JSON images[].image_url")
        }

        val images = payload["images"]
        if (images !is JsonArray || images.isEmpty()) throw GatewayError.badRequest("图片编辑需要 1 到 16 张参考图")
        if (images.size > ImageInput.MAX_IMAGES) throw GatewayError.badRequest("图片编辑需要 1 到 16 张参考图")

        var inlineTotal = 0L
        val normalizedImages = images.map { element ->
            val item = element as? JsonObject
                ?: throw GatewayError.badRequest("参考图必须是带 image_url 的对象")
            if (item.keys != setOf("image_url")) {
                throw GatewayError.badRequest("参考图仅支持 image_url，不支持 file_id 或其它字段")
            }
            val url = (item["image_url"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?.takeIf { it.isNotBlank() }
                ?: throw GatewayError.badRequest("参考图缺少 image_url")
            val canonical = ImageInput.normalize(url, deps.imageFetcher)
            inlineTotal += canonical.length
            if (inlineTotal > ImageInput.MAX_INLINE_BYTES) {
                throw GatewayError(413, "参考图内联数据总大小不得超过 14 MiB")
            }
            buildJsonObject { put("image_url", JsonPrimitive(canonical)) }
        }

        val n = payload["n"]?.takeIf { it !is JsonNull }?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() } ?: 1
        if (n !in 1..10) throw GatewayError.badRequest("n 必须是 1 到 10 之间的整数")

        checkEnum(payload, "response_format", setOf("b64_json", "url"))
        checkEnum(payload, "output_format", setOf("png", "jpeg", "webp"))
        checkEnum(payload, "background", setOf("auto", "opaque", "transparent"))
        checkEnum(payload, "quality", setOf("auto", "standard", "hd", "low", "medium", "high", "xhigh", "max"))
        checkEnum(payload, "style", setOf("natural", "vivid"))
        checkEnum(payload, "moderation", setOf("auto", "low"))

        val size = payload["size"]?.takeIf { it !is JsonNull }
        if (size != null) {
            val text = (size as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (!(text == "auto" || dimensionPair(text ?: "") != null)) {
                throw GatewayError.badRequest("size 必须是 auto 或 WIDTHxHEIGHT，边长不得超过 8192")
            }
        }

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

        if (payload.keys.any { it in CODAR_FIELDS }) throw GatewayError.badRequest("科搭专属图片参数只用于图片生成")

        payload.keys.firstOrNull { it !in SUPPORTED_FIELDS }?.let {
            throw GatewayError.badRequest("图片编辑不支持参数 $it")
        }

        val user = payload["user"]?.takeIf { it !is JsonNull }
        if (user != null && (user as? JsonPrimitive)?.isString != true) {
            throw GatewayError.badRequest("user 必须是字符串")
        }

        var result = payload
        result = result.copyWith("model", JsonPrimitive(normalizedModel))
        result = result.copyWith("images", JsonArray(normalizedImages))
        if (result["n"] == null || result["n"] is JsonNull) result = result.copyWith("n", JsonPrimitive(n))
        if (result["response_format"] == null || result["response_format"] is JsonNull) {
            result = result.copyWith("response_format", JsonPrimitive("b64_json"))
        }
        val serializedBytes = result.toString().toByteArray(Charsets.UTF_8).size
        if (serializedBytes > ImageInput.MAX_INLINE_BYTES) {
            throw GatewayError(413, "图片编辑内联请求总大小不得超过 14 MiB")
        }
        return result
    }

    private fun checkEnum(payload: JsonObject, field: String, allowed: Set<String>) {
        val value = payload[field]?.takeIf { it !is JsonNull } ?: return
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text !in allowed) throw GatewayError.badRequest("$field 必须是 ${allowed.joinToString(" 或 ")}")
    }

    private fun dimensionPair(text: String): Pair<Int, Int>? {
        val parts = text.split('x')
        if (parts.size != 2) return null
        val width = parts[0].toIntOrNull() ?: return null
        val height = parts[1].toIntOrNull() ?: return null
        return if (width in 1..8192 && height in 1..8192) width to height else null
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
                    protocol = "images_edits",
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

        /** 参考图准备（含外链下载回源）的总时限，超时尚未向上游发起图片编辑请求。 */
        const val REFERENCE_READ_TIMEOUT_MILLIS = 15_000L

        private val IMAGE_FIELDS = setOf("image", "image[]", "images", "images[]")
        private val NUMERIC_FIELDS = setOf("n", "output_compression", "partial_images", "stream")
        private val SUPPORTED_FIELDS = setOf(
            "model", "prompt", "images", "n", "size", "response_format", "output_format", "output_compression",
            "quality", "style", "background", "moderation", "user", "stream", "partial_images",
        )
        private val CODAR_FIELDS = setOf("resolution", "image_urls", "mask_url")
    }
}
