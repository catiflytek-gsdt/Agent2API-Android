package com.agent2api.service

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import com.agent2api.core.GatewayError
import com.agent2api.http.ImageTranscoder
import java.io.ByteArrayOutputStream

/**
 * Android 端的生成图片转码器：`BitmapFactory` 有界解码 + `Bitmap.compress` 重编码，
 * 对应桌面 `image` crate 的解码/编码（见源 `api/image_output.rs`）。
 *
 * 尺寸上限 8192×8192、解码分配上限 256 MiB，超限或解码失败抛 502 `image_generation_error`。
 */
class AndroidImageTranscoder : ImageTranscoder {
    override fun transcode(bytes: ByteArray, target: String, jpegQuality: Int?): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width !in 1..MAX_EDGE || height !in 1..MAX_EDGE ||
            width.toLong() * height * 4 > MAX_ALLOC_BYTES
        ) {
            throw failure("生成图片解码失败或超过尺寸上限")
        }
        val decoded = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (_: OutOfMemoryError) {
            null
        } ?: throw failure("生成图片解码失败或超过尺寸上限")

        val bitmap = if (target == "jpeg" && decoded.hasAlpha()) flattenOnWhite(decoded) else decoded
        val format: Bitmap.CompressFormat = when (target) {
            "jpeg" -> Bitmap.CompressFormat.JPEG
            "webp" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSLESS
            } else {
                legacyWebp()
            }
            else -> Bitmap.CompressFormat.PNG
        }
        val quality = if (target == "jpeg") (jpegQuality ?: 90).coerceIn(1, 100) else 100
        val out = ByteArrayOutputStream()
        val ok = try {
            bitmap.compress(format, quality, out)
        } catch (_: OutOfMemoryError) {
            false
        }
        if (!ok || out.size() == 0) {
            throw failure(if (target == "jpeg") "生成图片 JPEG 编码失败" else "生成图片编码失败")
        }
        return out.toByteArray()
    }

    /** JPEG 不支持透明通道：先铺白底再编码。 */
    private fun flattenOnWhite(source: Bitmap): Bitmap {
        val output = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(source, 0f, 0f, null)
        return output
    }

    @Suppress("DEPRECATION")
    private fun legacyWebp(): Bitmap.CompressFormat = Bitmap.CompressFormat.WEBP

    private fun failure(message: String): GatewayError =
        GatewayError(502, message, code = "image_generation_error")

    companion object {
        private const val MAX_EDGE = 8192
        private const val MAX_ALLOC_BYTES = 256L * 1024 * 1024
    }
}
