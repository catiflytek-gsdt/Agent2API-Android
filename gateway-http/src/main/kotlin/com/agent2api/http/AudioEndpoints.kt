package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.RequestStat
import com.agent2api.core.checkModelScope
import com.agent2api.core.copyWith
import com.agent2api.core.str
import com.agent2api.provider.AudioFilePart
import com.agent2api.provider.SpeechRequest
import com.agent2api.provider.TranscriptionRequest
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * OpenAI 语音接口。
 *
 * 已实现 `POST /v1/audio/speech`（文本转语音）：校验 → 解析模型 → [PassthroughForwarder]
 * 选号转发上游 `/audio/speech`，把上游返回的二进制音频原样回给客户端。
 * 以及 `POST /v1/audio/transcriptions`（语音转写）：客户端用 multipart 上传 `file`，
 * 网关校验后交给适配器重建 multipart 转发上游 `/audio/transcriptions`，响应体原样透传。
 * `translations` 同口径实现。`realtime` 等源项目不存在的路径不登记，走 404 兜底。
 *
 * 源项目 `api/` 下没有音频模块，因此这里的参数口径按 OpenAI 公开契约
 * 与移动端实际需要定：`model`、`input`、`voice` 必填，其余字段按允许清单校验。
 */
class AudioEndpoints(private val deps: GatewayDeps, private val config: ServerConfig) {

    private val forwarder = PassthroughForwarder(deps, config, GatewayPipeline(deps, config))

    suspend fun speech(call: ApplicationCall) {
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
            val payload = validate(parsed)

            val resolved = deps.catalogProvider.current().resolve(payload.str("model"))
            checkModelScope(resolved.model, authContext.scopeModels)?.let { throw it }
            model = resolved.model

            val audio = forwarder.forward(
                payload = payload,
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
                label = "语音合成（Audio）",
                supports = { adapter, providerConfig -> adapter.supportsSpeech(providerConfig) },
                send = { adapter, ctx, p -> adapter.speech(SpeechRequest(p, ctx.upstreamModel), ctx) },
            )

            val mime = audio.contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }
                ?: mimeFor(payload.str("response_format"))
            call.response.header(HttpHeaders.ContentType, mime)
            call.respondBytes(audio.bytes, ContentType.parse(mime))
            record(requestId, startedAt, model, tracker, true, 200, null, auth)
        } catch (error: GatewayError) {
            record(requestId, startedAt, model, tracker, false, error.safeStatus, error, auth)
            call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, model, tracker, false, 499, null, auth)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, model, tracker, false, 500, error, auth)
            call.respondGatewayError(error)
        }
    }

    suspend fun transcriptions(call: ApplicationCall) = speechToText(
        call = call,
        supportedFields = TRANSCRIPTION_FIELDS,
        unsupportedLabel = "当前语音转写不支持参数",
        protocol = "audio_transcription",
        label = "语音转写（Audio）",
    )

    suspend fun translations(call: ApplicationCall) = speechToText(
        call = call,
        supportedFields = TRANSLATION_FIELDS,
        unsupportedLabel = "当前语音翻译不支持参数",
        protocol = "audio_translation",
        label = "语音翻译（Audio）",
    )

    private suspend fun speechToText(
        call: ApplicationCall,
        supportedFields: Set<String>,
        unsupportedLabel: String,
        protocol: String,
        label: String,
    ) {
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

            val contentType = call.request.headers[HttpHeaders.ContentType].orEmpty()
            val boundary = MultipartBody.boundaryOf(contentType)
                ?: throw GatewayError.badRequest("请求必须是 multipart/form-data")
            val body = call.receiveBodyBytes(config.maxBodyBytes)
            val parts = runCatching { MultipartBody.parse(body, boundary).parts }
                .getOrElse { throw GatewayError.badRequest("multipart 请求体解析失败") }

            val (fields, file) = validateTranscription(parts, supportedFields, unsupportedLabel)

            val resolved = deps.catalogProvider.current().resolve(fields.str("model"))
            checkModelScope(resolved.model, authContext.scopeModels)?.let { throw it }
            model = resolved.model

            val result = forwarder.forward(
                payload = fields,
                resolved = resolved,
                requestId = requestId,
                nowMs = startedAt,
                tracker = tracker,
                label = label,
                supports = { adapter, providerConfig -> adapter.supportsTranscription(providerConfig) },
                send = { adapter, ctx, p ->
                    adapter.transcribe(
                        TranscriptionRequest(
                            fields = p,
                            file = AudioFilePart(
                                filename = file.filename?.takeIf { it.isNotBlank() } ?: "audio",
                                contentType = file.contentType,
                                bytes = file.bytes,
                            ),
                        ),
                        ctx,
                    )
                },
            )

            val mime = result.contentType?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }
                ?: mimeForTranscription(fields.str("response_format"))
            call.response.header(HttpHeaders.ContentType, mime)
            call.respondBytes(result.bytes, ContentType.parse(mime))
            record(requestId, startedAt, model, tracker, true, 200, null, auth, protocol)
        } catch (error: GatewayError) {
            record(requestId, startedAt, model, tracker, false, error.safeStatus, error, auth, protocol)
            call.respondGatewayError(error)
        } catch (cancelled: CancellationException) {
            record(requestId, startedAt, model, tracker, false, 499, null, auth, protocol)
            throw cancelled
        } catch (unexpected: Exception) {
            val error = GatewayError(500, "网关内部错误：${unexpected.message ?: unexpected.javaClass.simpleName}")
            record(requestId, startedAt, model, tracker, false, 500, error, auth, protocol)
            call.respondGatewayError(error)
        }
    }

    // ───────────────────────── 请求校验 ─────────────────────────

    internal fun validate(payload: JsonObject): JsonObject {
        val input = (payload["input"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?.takeIf { it.isNotEmpty() }
            ?: throw GatewayError.badRequest("input 必须是非空字符串")
        if (input.length > MAX_INPUT_CHARS) throw GatewayError.badRequest("input 最多 $MAX_INPUT_CHARS 个字符")

        val model = (payload["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (model.isEmpty()) throw GatewayError.badRequest("model 必须是非空字符串")

        val voice = payload["voice"]?.takeIf { it !is JsonNull }
        if (voice !is JsonPrimitive || !voice.isString || voice.content.isEmpty()) {
            throw GatewayError.badRequest("voice 必须是非空字符串")
        }
        if (voice.content.length > MAX_VOICE_CHARS) throw GatewayError.badRequest("voice 最多 $MAX_VOICE_CHARS 个字符")

        checkEnum(payload, "response_format", FORMATS)
        checkEnum(payload, "stream_format", setOf("audio"))

        val speed = payload["speed"]?.takeIf { it !is JsonNull }
        if (speed != null) {
            val value = (speed as? JsonPrimitive)?.content?.toDoubleOrNull()
            if (value == null || value < 0.25 || value > 4.0) {
                throw GatewayError.badRequest("speed 必须是 0.25 到 4.0 之间的数字")
            }
        }

        val instructions = payload["instructions"]?.takeIf { it !is JsonNull }
        if (instructions != null) {
            val text = (instructions as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw GatewayError.badRequest("instructions 必须是字符串")
            if (text.length > MAX_INSTRUCTIONS_CHARS) {
                throw GatewayError.badRequest("instructions 最多 $MAX_INSTRUCTIONS_CHARS 个字符")
            }
        }

        payload.keys.firstOrNull { it !in SUPPORTED_FIELDS }?.let {
            throw GatewayError.badRequest("当前语音合成不支持参数 $it")
        }

        var result = payload
        result = result.copyWith("model", JsonPrimitive(model))
        if (result["response_format"] == null || result["response_format"] is JsonNull) {
            result = result.copyWith("response_format", JsonPrimitive("mp3"))
        }
        return result
    }

    private fun checkEnum(payload: JsonObject, field: String, allowed: Set<String>) {
        val value = payload[field]?.takeIf { it !is JsonNull } ?: return
        val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (text !in allowed) throw GatewayError.badRequest("$field 必须是 ${allowed.joinToString(" 或 ")}")
    }

    private fun mimeFor(format: String?): String = when (format) {
        "opus" -> "audio/ogg"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "pcm" -> "audio/pcm"
        else -> "audio/mpeg"
    }

    // ───────────────────────── 语音转写 ─────────────────────────

    internal fun validateTranscription(
        parts: List<MultipartBody.Part>,
        supportedFields: Set<String> = TRANSCRIPTION_FIELDS,
        unsupportedLabel: String = "当前语音转写不支持参数",
    ): Pair<JsonObject, MultipartBody.Part> {
        val file = parts.firstOrNull { it.name == "file" }
            ?: throw GatewayError.badRequest("缺少 file 文件字段")
        if (file.bytes.isEmpty()) throw GatewayError.badRequest("file 不能是空文件")
        if (file.bytes.size > MAX_AUDIO_BYTES) {
            throw GatewayError.badRequest("file 最大 ${MAX_AUDIO_BYTES / 1024 / 1024} MB")
        }

        var result = buildJsonObject {
            parts.filter { it.name != "file" }.forEach { part ->
                put(part.name, JsonPrimitive(part.bytes.toString(Charsets.UTF_8)))
            }
        }
        result.keys.firstOrNull { it !in supportedFields }?.let {
            throw GatewayError.badRequest("$unsupportedLabel $it")
        }

        val model = (result["model"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
        if (model.isEmpty()) throw GatewayError.badRequest("model 必须是非空字符串")
        result = result.copyWith("model", JsonPrimitive(model))

        checkEnum(result, "response_format", TRANSCRIPTION_FORMATS)
        if (result["response_format"] == null || result["response_format"] is JsonNull) {
            result = result.copyWith("response_format", JsonPrimitive("json"))
        }

        result["temperature"]?.takeIf { it !is JsonNull }?.let { value ->
            val number = (value as? JsonPrimitive)?.content?.toDoubleOrNull()
            if (number == null || number < 0.0 || number > 1.0) {
                throw GatewayError.badRequest("temperature 必须是 0 到 1 之间的数字")
            }
        }
        result["language"]?.takeIf { it !is JsonNull }?.let { value ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw GatewayError.badRequest("language 必须是字符串")
            if (text.length > MAX_LANGUAGE_CHARS) {
                throw GatewayError.badRequest("language 最多 $MAX_LANGUAGE_CHARS 个字符")
            }
        }
        result["prompt"]?.takeIf { it !is JsonNull }?.let { value ->
            val text = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: throw GatewayError.badRequest("prompt 必须是字符串")
            if (text.length > MAX_PROMPT_CHARS) {
                throw GatewayError.badRequest("prompt 最多 $MAX_PROMPT_CHARS 个字符")
            }
        }
        return result to file
    }

    internal fun mimeForTranscription(format: String?): String = when (format) {
        "text" -> "text/plain; charset=utf-8"
        "srt" -> "application/x-subrip; charset=utf-8"
        "vtt" -> "text/vtt; charset=utf-8"
        else -> "application/json"
    }

    // ───────────────────────── 记账 ─────────────────────────

    private fun record(
        requestId: String,
        startedAt: Long,
        model: String,
        tracker: AttemptTracker,
        success: Boolean,
        status: Int,
        error: GatewayError?,
        auth: AuthContext?,
        protocol: String = "audio_speech",
    ) {
        runCatching {
            deps.stats.record(
                RequestStat(
                    requestId = requestId,
                    tsMs = startedAt,
                    protocol = protocol,
                    model = model,
                    provider = tracker.provider,
                    accountId = tracker.accountId,
                    stream = false,
                    success = success,
                    status = status,
                    promptTokens = 0,
                    totalTokens = 0,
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
        const val MAX_INPUT_CHARS = 4_096
        const val MAX_VOICE_CHARS = 64
        const val MAX_INSTRUCTIONS_CHARS = 8_192
        const val MAX_AUDIO_BYTES = 25 * 1024 * 1024
        const val MAX_LANGUAGE_CHARS = 64
        const val MAX_PROMPT_CHARS = 1_024

        private val FORMATS = setOf("mp3", "opus", "aac", "flac", "wav", "pcm")

        private val TRANSCRIPTION_FORMATS = setOf("json", "text", "srt", "verbose_json", "vtt")

        private val SUPPORTED_FIELDS = setOf(
            "model", "input", "voice", "response_format", "speed", "instructions", "stream_format", "user",
        )

        private val TRANSCRIPTION_FIELDS = setOf("model", "language", "prompt", "response_format", "temperature")

        private val TRANSLATION_FIELDS = TRANSCRIPTION_FIELDS - "language"
    }
}
