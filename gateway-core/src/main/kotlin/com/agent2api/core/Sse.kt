package com.agent2api.core

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.ByteArrayOutputStream

/**
 * 一条 SSE 帧。`event == null` 时输出为 `data: ...\n\n`（OpenAI Chat 的风格）；
 * 非空时输出为 `event: <event>\ndata: ...\n\n`（Anthropic / Responses 的风格）。
 */
data class SseFrame(val event: String? = null, val data: String) {

    /** 序列化成线上字节格式；data 中的多行按 SSE 规范拆成多条 data 行。 */
    fun encode(): String {
        val sb = StringBuilder()
        if (event != null) sb.append("event: ").append(event).append('\n')
        data.split('\n').forEach { line ->
            sb.append("data: ").append(line).append('\n')
        }
        sb.append('\n')
        return sb.toString()
    }
}

/**
 * 字节级 SSE 解析器：按行切分，单行完整后再做 UTF-8 解码，因此跨 chunk 的
 * 多字节字符不会被截坏。容错 `data:[DONE]`（冒号后无空格）、CRLF/LF。
 *
 * 源项目要求：上游中途失败时在流内补 `data: {"error":...}` + `data: [DONE]`；
 * 尾帧已含终止信号时不重复补。本解析器只做分帧，终止判定在编码器/转发层。
 */
class SseByteParser {
    private val line = ByteArrayOutputStream()
    private var eventName: String? = null
    private val dataLines = ArrayList<String>()

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size): List<SseFrame> {
        val out = ArrayList<SseFrame>()
        var i = offset
        val end = offset + length
        while (i < end) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0x0A) {
                processLine(out, line.toString(Charsets.UTF_8.name()))
                line.reset()
            } else {
                line.write(b)
            }
            i++
        }
        return out
    }

    fun feedText(text: String): List<SseFrame> = feed(text.toByteArray(Charsets.UTF_8))

    fun finish(): List<SseFrame> {
        val out = ArrayList<SseFrame>()
        if (line.size() > 0) {
            processLine(out, line.toString(Charsets.UTF_8.name()))
            line.reset()
        }
        dispatch(out)
        return out
    }

    private fun processLine(out: MutableList<SseFrame>, rawLine: String) {
        val text = rawLine.trimEnd('\r')
        if (text.isEmpty()) {
            dispatch(out)
            return
        }
        if (text.startsWith(":")) return // 注释行（keepalive）
        val colon = text.indexOf(':')
        val field: String
        var value: String
        if (colon < 0) {
            field = text
            value = ""
        } else {
            field = text.substring(0, colon)
            value = text.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
        }
        when (field) {
            "event" -> eventName = value
            "data" -> dataLines.add(value)
            else -> Unit // id / retry 忽略
        }
    }

    private fun dispatch(out: MutableList<SseFrame>) {
        if (dataLines.isNotEmpty()) {
            out.add(SseFrame(eventName?.takeIf { it.isNotEmpty() }, dataLines.joinToString("\n")))
        }
        eventName = null
        dataLines.clear()
    }
}

/** 收集整个字节流为 UTF-8 文本（用于非流式响应与错误体）。 */
suspend fun Flow<ByteArray>.collectText(): String {
    val buffer = ByteArrayOutputStream()
    collect { buffer.write(it) }
    return buffer.toString(Charsets.UTF_8.name())
}

/** 收集整个字节流为原始字节（用于音频等二进制响应）。 */
suspend fun Flow<ByteArray>.collectBytes(): ByteArray {
    val buffer = ByteArrayOutputStream()
    collect { buffer.write(it) }
    return buffer.toByteArray()
}

/** 把上游字节流拆成 SSE 帧；流结束时把未以空行结尾的最后一帧也交出去。 */
fun Flow<ByteArray>.toSseFrames(): Flow<SseFrame> = flow {
    val parser = SseByteParser()
    collect { bytes ->
        for (frame in parser.feed(bytes)) emit(frame)
    }
    for (frame in parser.finish()) emit(frame)
}
