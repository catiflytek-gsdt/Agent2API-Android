package com.agent2api.http

import com.agent2api.core.SseFrame
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeString
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 把 SSE 帧流写到响应通道，并在空闲超过 [keepaliveMillis] 时插入心跳注释行。
 *
 * 源项目 `stream_keepalive` 的语义：心跳只在「上游长时间没有新帧」时发出，
 * 不会打断或重复任何真实事件；[keepaliveMillis] <= 0 关闭心跳。
 */
suspend fun ByteWriteChannel.writeSse(frames: Flow<SseFrame>, keepaliveMillis: Long) {
    coroutineScope {
        val channel = frames.produceIn(this)
        try {
            if (keepaliveMillis <= 0L) {
                while (true) {
                    val frame = channel.receiveCatching().getOrNull() ?: break
                    writeFrame(frame)
                }
            } else {
                while (true) {
                    val tick = withTimeoutOrNull(keepaliveMillis) { channel.receiveCatching() }
                    if (tick == null) {
                        writeString(ServerConfig.SSE_KEEPALIVE)
                        flush()
                        continue
                    }
                    val frame = tick.getOrNull() ?: break
                    writeFrame(frame)
                }
            }
        } finally {
            // 客户端断开或编码器抛错：取消上游 producer，让 provider 侧关闭连接。
            channel.cancel()
        }
    }
}

/**
 * 把帧流写成 JSON 数组流（源 `gemini::json_array_stream`）：首帧前写 `[\n`、帧间 `,\n`，
 * 结束时已写过帧则补 `\n]\n`，一帧都没有则写 `[]\n`。只取每帧的 data（帧本身不带 `event:` 行）。
 */
suspend fun ByteWriteChannel.writeJsonArray(frames: Flow<SseFrame>) {
    coroutineScope {
        val channel = frames.produceIn(this)
        var wroteAny = false
        try {
            while (true) {
                val frame = channel.receiveCatching().getOrNull() ?: break
                if (wroteAny) writeString(",\n") else {
                    writeString("[\n")
                    wroteAny = true
                }
                writeString(frame.data)
                flush()
            }
            writeString(if (wroteAny) "\n]\n" else "[]\n")
            flush()
        } finally {
            channel.cancel()
        }
    }
}

private suspend fun ByteWriteChannel.writeFrame(frame: SseFrame) {
    writeString(frame.encode())
    flush()
}
