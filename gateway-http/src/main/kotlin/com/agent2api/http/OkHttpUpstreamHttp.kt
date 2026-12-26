package com.agent2api.http

import com.agent2api.provider.OutboundRequest
import com.agent2api.provider.UpstreamHttp
import com.agent2api.provider.UpstreamHttpResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 基于 OkHttp 的上游 HTTP 客户端（对应源项目 `upstream/http` 的流式转发）。
 *
 * 约定：`execute` 只负责拿到响应头并把响应体包装成一个冷流；响应体在 collect
 * 期间才真正读取，collect 取消或结束时会关闭底层连接（客户端断开 → 上游取消）。
 */
class OkHttpUpstreamHttp(
    private val client: OkHttpClient = defaultClient(),
) : UpstreamHttp {

    override suspend fun execute(request: OutboundRequest): UpstreamHttpResponse {
        val builder = Request.Builder().url(request.url)
        request.headers.forEach { (k, v) -> builder.header(k, v) }
        val method = request.method.uppercase()
        val body = request.body
        if (method == "GET" || method == "HEAD") {
            builder.method(method, null)
        } else {
            val mediaType = request.headers.entries
                .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }?.value
                ?.toMediaType()
                ?: "application/json".toMediaType()
            val bytes = request.bodyBytes
            builder.method(
                method,
                if (bytes != null) bytes.toRequestBody(mediaType) else (body ?: "").toRequestBody(mediaType),
            )
        }
        val call = client.newCall(builder.build())
        val response = call.execute()
        val headers = buildMap {
            response.headers.forEach { (name, value) -> put(name, value) }
        }
        val stream: Flow<ByteArray> = flow {
            var closed = false
            try {
                val source = response.body?.source() ?: return@flow
                val buffer = okio.Buffer()
                // source.read 是阻塞 IO；整个 flow 已 flowOn(Dispatchers.IO)。
                while (true) {
                    val read = source.read(buffer, 8192)
                    if (read <= 0) break
                    emit(buffer.readByteArray())
                }
                closed = true
            } finally {
                if (!closed) {
                    // 取消/异常：关闭连接，通知上游停止生成。
                    runCatching { call.cancel() }
                }
                runCatching { response.close() }
            }
        }.flowOn(Dispatchers.IO)
        return UpstreamHttpResponse(response.code, headers, stream)
    }

    companion object {
        fun defaultClient(proxy: UpstreamProxy? = null): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(300, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
            proxy?.applyTo(builder)
            return builder.build()
        }
    }
}

/**
 * 工厂函数：让不直接依赖 OkHttp 的模块（如 Android 端）也能拿到默认实现，
 * 而不必在调用处暴露 `okhttp3.OkHttpClient` 类型。
 */
fun defaultUpstreamHttp(proxy: UpstreamProxy? = null): UpstreamHttp =
    OkHttpUpstreamHttp(client = OkHttpUpstreamHttp.defaultClient(proxy))
