package com.agent2api.http

import com.agent2api.core.GatewayError
import com.agent2api.core.copyWith
import com.agent2api.core.int
import com.agent2api.core.str
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.net.URI
import java.util.Base64

/**
 * 生成图片的重新编码器：解码 [bytes] 后按 [target]（`png` / `jpeg` / `webp`）重新编码。
 *
 * 桌面版用 `image` crate 做有界解码与编码；Android 运行时没有它，由 `service` 模块用
 * `BitmapFactory` + `Bitmap.compress` 实现并在装配 [GatewayDeps.imageTranscoder] 时注入。
 * 解码失败 / 编码失败时抛 502 `image_generation_error`（文案与桌面版一致）。
 */
fun interface ImageTranscoder {
    /**
     * @param target `png` / `jpeg` / `webp`
     * @param jpegQuality 仅 `target == "jpeg"` 时非空，范围 1..100
     */
    fun transcode(bytes: ByteArray, target: String, jpegQuality: Int?): ByteArray
}

/**
 * 生图响应格式归一（对齐源 `api/image_output.rs::normalize`）。
 *
 * 与桌面版的差异：桌面用 `image` crate 做完整的有界解码；Android 无此库，未转码的直通路径只按魔数
 * 与尺寸头校验（[ImageInput.dimensions]），需要转码时由注入的 [ImageTranscoder] 完整解码。
 */
internal class ImageOutputNormalizer(
    private val deps: GatewayDeps,
    private val config: ServerConfig,
) {

    /**
     * 把上游生图响应（`/v1/images/generations`、`/v1/images/edits`）归一成 OpenAI 形状：
     * - `response_format=url` 且未要求转码/压缩时：上游 `url` 原样透传（只校验协议与凭证）；
     * - 其余：`b64_json` 解码 / `url` 安全下载 → 校验与（按需）转码 → 写回 `b64_json`，
     *   或存进 [ImageAssets] 并把 `url` 改写为 `{网关}/v1/images/files/{id}`。
     */
    suspend fun normalize(payload: JsonObject, response: JsonObject, call: ApplicationCall): JsonObject {
        try {
            return withTimeout(config.nonStreamTimeoutMillis) { normalizeInner(payload, response, call) }
        } catch (_: TimeoutCancellationException) {
            throw failure("生成图片下载或编码超时，上游已生成，不会重新请求生图")
        }
    }

    private suspend fun normalizeInner(payload: JsonObject, response: JsonObject, call: ApplicationCall): JsonObject {
        val data = (response["data"] as? JsonArray)?.takeIf { it.isNotEmpty() }
            ?: throw failure("上游没有返回图片数据")
        val n = payload.int("n") ?: 1
        if (data.size < n) throw failure("请求 ${n} 张图片，上游仅返回 ${data.size} 张，未重复调用生图")
        val outputFormat = payload.str("output_format")?.takeIf { it in FORMATS }
        val compression = payload["output_compression"]?.takeIf { it !is JsonNull }
            ?.let { (it as? JsonPrimitive)?.content?.toIntOrNull() }
        val wantUrl = payload.str("response_format") == "url"
        val out = ArrayList<JsonObject>(n)
        val assets = ArrayList<ImageAssets.Stored>()
        val assetIndices = ArrayList<Int>()
        var actualFormat: String? = null

        for (raw in data.take(n)) {
            val item = raw as? JsonObject ?: JsonObject(emptyMap())
            var entry = JsonObject(emptyMap())
            item.str("revised_prompt")?.let { entry = entry.copyWith("revised_prompt", JsonPrimitive(it)) }
            val b64 = item.str("b64_json")?.takeIf { it.isNotEmpty() }
            val link = item.str("url")?.takeIf { it.isNotEmpty() }
            if (wantUrl && b64 == null && outputFormat == null && compression == null) {
                val url = link ?: throw failure("上游图片条目缺少 url 或 b64_json")
                val parsed = try {
                    URI(url)
                } catch (_: Exception) {
                    throw failure("上游返回了无效图片链接")
                }
                val scheme = parsed.scheme?.lowercase()
                if ((scheme != "http" && scheme != "https") || !parsed.userInfo.isNullOrEmpty()) {
                    throw failure("上游返回的图片链接不符合安全要求")
                }
                entry = entry.copyWith("url", JsonPrimitive(url))
            } else {
                val bytes = if (b64 != null) {
                    if (b64.length > MAX_IMAGE_BYTES * 4 / 3 + 4) throw failure("上游内联图片超过 32 MiB 上限")
                    try {
                        Base64.getDecoder().decode(b64)
                    } catch (_: Exception) {
                        throw failure("上游生成图片不是有效 base64")
                    }
                } else {
                    deps.imageFetcher.fetch(link ?: throw failure("上游图片条目缺少 url 或 b64_json"))
                }
                val encoded = encode(bytes, outputFormat, compression)
                actualFormat = encoded.mime.removePrefix("image/")
                if (wantUrl) {
                    assetIndices += out.size
                    assets += encoded
                } else {
                    entry = entry.copyWith("b64_json", JsonPrimitive(Base64.getEncoder().encodeToString(encoded.bytes)))
                }
            }
            out += entry
        }

        if (assets.isNotEmpty()) {
            val base = baseUrl(call)
            val ids = ImageAssets.store(assets)
            for ((index, id) in assetIndices.zip(ids)) {
                out[index] = out[index].copyWith("url", JsonPrimitive("$base/v1/images/files/$id"))
            }
        }

        val created = (response["created"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: (deps.clock() / 1000)
        return buildJsonObject {
            put("created", created)
            put("data", JsonArray(out))
            for (key in PASSTHROUGH_FIELDS) {
                val value = response[key]
                if (value != null && value !is JsonNull) put(key, value)
            }
            actualFormat?.let { put("output_format", it) }
        }
    }

    /** 校验并（按需）转码一张图片；返回最终字节与 MIME。 */
    private fun encode(bytes: ByteArray, requested: String?, compression: Int?): ImageAssets.Stored {
        if (bytes.size > MAX_IMAGE_BYTES) throw failure("生成图片超过 32 MiB 上限")
        val actual = sniffFormat(bytes) ?: throw failure("上游返回的内容不是有效图片")
        if (actual == OTHER_FORMAT) throw failure("上游返回了不支持的图片编码（仅支持 png、jpeg、webp）")
        val format = requested ?: actual
        if (compression != null && format != "jpeg") {
            throw GatewayError.badRequest("output_compression 目前仅支持 output_format=jpeg")
        }
        val dimensions = ImageInput.dimensions(bytes, mimeOf(actual))
        if (dimensions == null || dimensions.first !in 1..MAX_EDGE || dimensions.second !in 1..MAX_EDGE) {
            throw failure("生成图片解码失败或超过尺寸上限")
        }
        if (actual == format && compression == null) return ImageAssets.Stored(bytes, mimeOf(format))

        val transcoder = deps.imageTranscoder ?: throw failure(if (format == "jpeg") "生成图片 JPEG 编码失败" else "生成图片编码失败")
        val quality = if (format == "jpeg") (compression ?: 90).coerceAtLeast(1) else null
        val encoded = try {
            transcoder.transcode(bytes, format, quality)
        } catch (error: GatewayError) {
            throw error
        } catch (_: Exception) {
            throw failure(if (format == "jpeg") "生成图片 JPEG 编码失败" else "生成图片编码失败")
        }
        if (encoded.size > MAX_IMAGE_BYTES) throw failure("生成图片超过 32 MiB 上限")
        return ImageAssets.Stored(encoded, mimeOf(format))
    }

    /** 从请求头构造网关自身的地址（源 `image_output.rs::base_url`）。 */
    private fun baseUrl(call: ApplicationCall): String {
        val host = call.request.headers[HttpHeaders.Host]?.takeIf { it.isNotEmpty() } ?: "127.0.0.1:${config.port}"
        val scheme = if (call.request.headers["X-Forwarded-Proto"] == "https") "https" else "http"
        val parsed = try {
            URI("$scheme://$host")
        } catch (_: Exception) {
            throw GatewayError.badRequest("无法从 Host 构造图片下载地址")
        }
        val path = parsed.rawPath.orEmpty()
        if (!parsed.userInfo.isNullOrEmpty() || (path.isNotEmpty() && path != "/") ||
            parsed.rawQuery != null || parsed.rawFragment != null || parsed.host.isNullOrBlank()
        ) {
            throw GatewayError.badRequest("Host 不是有效的网关地址")
        }
        return ("$scheme://$host").trimEnd('/')
    }

    private fun mimeOf(format: String): String = when (format) {
        "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "image/png"
    }

    private fun failure(message: String): GatewayError = GatewayError(502, message, code = "image_generation_error")

    companion object {
        const val MAX_IMAGE_BYTES: Int = 32 * 1024 * 1024
        private const val MAX_EDGE = 8192

        /** 识别为图片、但不在 png / jpeg / webp 之列时的占位格式名。 */
        private const val OTHER_FORMAT = "other"

        private val FORMATS = setOf("png", "jpeg", "webp")

        /** 原样带回的响应字段（源 `image_output.rs::normalize_inner` 的尾巴）。 */
        private val PASSTHROUGH_FIELDS = listOf("usage", "points_consumed", "quality", "background", "size", "output_format")

        /**
         * 按魔数识别图片格式（近似源 `image::guess_format`）：`png` / `jpeg` / `webp`，
         * 其他能识别出的图片格式返回 [OTHER_FORMAT]，不是图片返回 null。
         */
        internal fun sniffFormat(bytes: ByteArray): String? {
            ImageInput.sniff(bytes)?.let { mime ->
                return when (mime) {
                    "image/png" -> "png"
                    "image/jpeg" -> "jpeg"
                    else -> "webp"
                }
            }
            return if (isOtherImage(bytes)) OTHER_FORMAT else null
        }

        private fun isOtherImage(bytes: ByteArray): Boolean {
            fun ascii(offset: Int, text: String): Boolean {
                if (offset + text.length > bytes.size) return false
                for (index in text.indices) {
                    if (bytes[offset + index].toInt() and 0xff != text[index].code) return false
                }
                return true
            }
            if (bytes.size >= 6 && (ascii(0, "GIF87a") || ascii(0, "GIF89a"))) return true
            if (bytes.size >= 2 && ascii(0, "BM")) return true
            if (bytes.size >= 4 && (ascii(0, "II*\u0000") || ascii(0, "MM\u0000*"))) return true
            if (bytes.size >= 4 && bytes[0].toInt() == 0 && bytes[1].toInt() == 0 &&
                bytes[2].toInt() == 1 && bytes[3].toInt() == 0
            ) return true
            if (bytes.size >= 12 && ascii(4, "ftyp") && isAvifBrand(bytes)) return true
            if (bytes.size >= 4 && ascii(0, "qoif")) return true
            if (bytes.size >= 4 && ascii(0, "\u0076\u002f\u0031\u0001")) return true
            if (bytes.size >= 4 && ascii(0, "#?RADIANCE")) return true
            if (bytes.size >= 10 && ascii(0, "DDS ")) return true
            if (bytes.size >= 4 && ascii(0, "\u000a\u0005\u0001\u0008")) return true
            if (bytes.size >= 4 && bytes[0].toInt() == 0x50 &&
                bytes[1].toInt() in '1'.code..'7'.code && bytes[2].toInt() == 0x0a
            ) return true
            if (bytes.size >= 8 && ascii(0, "farbfeld")) return true
            return false
        }

        private fun isAvifBrand(bytes: ByteArray): Boolean {
            if (bytes.size < 16) return false
            // 「ftyp」box 的 major_brand 位于 8..12，compat 列表从 16 起；源 image crate 只认 avif 品牌。
            val brand = String(bytes, 8, 4, Charsets.ISO_8859_1)
            return brand == "avif" || brand == "avis"
        }
    }
}

/**
 * `GET /v1/images/files/{id}` 的处理（源 `api/image_assets.rs::download`）：
 * 免鉴权的能力令牌下载，只回 `Content-Type`、`Cache-Control: private, no-store` 与
 * `X-Content-Type-Options: nosniff` 三个头；令牌失效统一 404。
 */
internal suspend fun ApplicationCall.respondStoredImage(id: String) {
    val stored = ImageAssets.read(id)
    if (stored == null) {
        respondGatewayError(GatewayError(404, "图片下载链接不存在或已过期"))
        return
    }
    response.header(HttpHeaders.CacheControl, "private, no-store")
    response.header("X-Content-Type-Options", "nosniff")
    respondBytes(stored.bytes, ContentType.parse(stored.mime), HttpStatusCode.OK)
}
