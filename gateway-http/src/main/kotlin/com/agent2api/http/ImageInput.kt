package com.agent2api.http

import com.agent2api.core.GatewayError
import java.util.Base64

/**
 * 参考图输入归一（对齐源 `api/image_input.rs` 的校验口径）。
 *
 * 接受 `data:image/...;base64` 内联图，也接受无凭证的 http(s) 外链：外链先经 [ImageFetcher]
 * 安全下载（对齐源 `image_output::download`），下载或校验失败都按桌面版口径回 400。
 */
internal object ImageInput {

    const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
    const val MAX_IMAGES = 16
    const val MAX_REQUEST_BYTES = 16 * 1024 * 1024L
    const val MAX_INLINE_BYTES = 14 * 1024 * 1024
    private const val MAX_EDGE = 8192

    /** 把 `image_url` 归一成规范的 data URL；外链会下载回源。不合法时抛 400，图片过大时抛 413。 */
    suspend fun normalize(url: String, fetcher: ImageFetcher): String {
        if (!url.startsWith("data:")) {
            return canonical(download(url, fetcher))
        }
        val comma = url.indexOf(',')
        if (comma < 0) throw GatewayError.badRequest("参考图 data URL 无效")
        val meta = url.substring("data:".length, comma)
        if (!meta.endsWith(";base64") || !meta.substringBefore(';').startsWith("image/")) {
            throw GatewayError.badRequest("参考图 data URL 无效")
        }
        val bytes = runCatching { Base64.getDecoder().decode(url.substring(comma + 1)) }.getOrNull()
            ?: throw GatewayError.badRequest("参考图 base64 无效")
        return canonical(bytes)
    }

    private suspend fun download(url: String, fetcher: ImageFetcher): ByteArray {
        val uri = try {
            java.net.URI(url)
        } catch (_: Exception) {
            throw GatewayError.badRequest("参考图 URL 无效")
        }
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") {
            if (uri.scheme.isNullOrEmpty()) throw GatewayError.badRequest("参考图 URL 无效")
            throw GatewayError.badRequest("参考图只接受无凭证的 HTTP(S) URL")
        }
        if (!uri.userInfo.isNullOrEmpty()) throw GatewayError.badRequest("参考图只接受无凭证的 HTTP(S) URL")
        val bytes = try {
            fetcher.fetch(url)
        } catch (error: GatewayError) {
            throw GatewayError.badRequest("参考图下载失败：${error.message}")
        }
        return bytes
    }

    private fun canonical(bytes: ByteArray): String {
        if (bytes.size > MAX_IMAGE_BYTES) {
            throw GatewayError(413, "单张参考图不得超过 10 MiB")
        }
        val mime = sniff(bytes) ?: throw GatewayError.badRequest("参考图仅支持 PNG、JPEG、WebP")
        val dimensions = dimensions(bytes, mime)
            ?: throw GatewayError.badRequest("图片解码失败或边长超过 8192")
        if (dimensions.first !in 1..MAX_EDGE || dimensions.second !in 1..MAX_EDGE) {
            throw GatewayError.badRequest("图片解码失败或边长超过 8192")
        }
        return "data:$mime;base64," + Base64.getEncoder().encodeToString(bytes)
    }

    /** 按魔数识别图片类型；不认识的返回 null。 */
    fun sniff(bytes: ByteArray): String? = when {
        bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte() -> "image/png"
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() ->
            "image/jpeg"
        bytes.size >= 16 && ascii(bytes, 0, 4) == "RIFF" && ascii(bytes, 8, 4) == "WEBP" -> "image/webp"
        else -> null
    }

    /** 读取宽高（不完整/损坏返回 null）。 */
    fun dimensions(bytes: ByteArray, mime: String): Pair<Int, Int>? = when (mime) {
        "image/png" -> pngSize(bytes)
        "image/jpeg" -> jpegSize(bytes)
        "image/webp" -> webpSize(bytes)
        else -> null
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        if (offset + length > bytes.size) "" else String(bytes, offset, length, Charsets.ISO_8859_1)

    private fun pngSize(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 24) return null
        if (ascii(bytes, 12, 4) != "IHDR") return null
        val width = int32(bytes, 16)
        val height = int32(bytes, 20)
        return if (width > 0 && height > 0) width to height else null
    }

    private fun int32(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xff) shl 24) or
            ((bytes[offset + 1].toInt() and 0xff) shl 16) or
            ((bytes[offset + 2].toInt() and 0xff) shl 8) or
            (bytes[offset + 3].toInt() and 0xff)

    private fun jpegSize(bytes: ByteArray): Pair<Int, Int>? {
        var index = 2
        while (index + 9 < bytes.size) {
            if (bytes[index].toInt() and 0xff != 0xff) {
                index++
                continue
            }
            var marker = bytes[index + 1].toInt() and 0xff
            if (marker == 0xff) {
                index++
                continue
            }
            if (marker == 0xd8 || marker == 0x01 || marker in 0xd0..0xd7) {
                index += 2
                continue
            }
            if (index + 4 > bytes.size) return null
            val length = ((bytes[index + 2].toInt() and 0xff) shl 8) or (bytes[index + 3].toInt() and 0xff)
            val isSof = marker in 0xc0..0xcf && marker != 0xc4 && marker != 0xc8 && marker != 0xcc
            if (isSof) {
                if (index + 9 >= bytes.size) return null
                val height = ((bytes[index + 5].toInt() and 0xff) shl 8) or (bytes[index + 6].toInt() and 0xff)
                val width = ((bytes[index + 7].toInt() and 0xff) shl 8) or (bytes[index + 8].toInt() and 0xff)
                return if (width > 0 && height > 0) width to height else null
            }
            index += 2 + length
        }
        return null
    }

    private fun webpSize(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 30) return null
        return when (ascii(bytes, 12, 4)) {
            "VP8 " -> {
                // 20 起是帧头：3 字节帧标签 + 3 字节起始码 9D 01 2A，随后是 16 位宽 / 高。
                val data = 20
                if (bytes.size < data + 10) return null
                val width = ((bytes[data + 7].toInt() and 0xff) shl 8 or (bytes[data + 6].toInt() and 0xff)) and 0x3fff
                val height = ((bytes[data + 9].toInt() and 0xff) shl 8 or (bytes[data + 8].toInt() and 0xff)) and 0x3fff
                if (width > 0 && height > 0) width to height else null
            }
            "VP8L" -> {
                // 20 起是 VP8L 数据：签名 0x2F 之后紧跟 4 字节位域（宽 14 位、高 14 位，均减 1 存储）。
                val data = 20
                if (bytes.size < data + 5) return null
                val bits = (bytes[data + 1].toInt() and 0xff) or
                    ((bytes[data + 2].toInt() and 0xff) shl 8) or
                    ((bytes[data + 3].toInt() and 0xff) shl 16) or
                    ((bytes[data + 4].toInt() and 0xff) shl 24)
                val width = (bits and 0x3fff) + 1
                val height = ((bits ushr 14) and 0x3fff) + 1
                if (width > 0 && height > 0) width to height else null
            }
            "VP8X" -> {
                // 20 起是 VP8X 扩展头：1 字节标志 + 3 字节保留 + 24 位宽减一 + 24 位高减一。
                val data = 20
                if (bytes.size < data + 10) return null
                val width = 1 + (bytes[data + 4].toInt() and 0xff) + ((bytes[data + 5].toInt() and 0xff) shl 8) +
                    ((bytes[data + 6].toInt() and 0xff) shl 16)
                val height = 1 + (bytes[data + 7].toInt() and 0xff) + ((bytes[data + 8].toInt() and 0xff) shl 8) +
                    ((bytes[data + 9].toInt() and 0xff) shl 16)
                if (width > 0 && height > 0) width to height else null
            }
            else -> null
        }
    }
}
