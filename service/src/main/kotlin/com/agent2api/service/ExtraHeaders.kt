package com.agent2api.service

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Provider 设置里的 `extraHeaders`：用户在界面上按「Name: value」逐行填写，
 * 由适配器原样附加到上游请求头，用来适配非 `Authorization: Bearer` 的第三方端点。
 */
object ExtraHeaders {

    /** 把多行文本解析成 JSON 对象；空行与 `#` 开头的注释行忽略，同名头以最后一行为准。 */
    fun parse(text: String): JsonObject {
        val headers = LinkedHashMap<String, String>()
        text.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val separator = line.indexOfFirst { it == ':' || it == '=' }
            if (separator <= 0) return@forEach
            val name = line.substring(0, separator).trim()
            val value = line.substring(separator + 1).trim()
            if (name.isEmpty()) return@forEach
            headers[name] = value
        }
        return buildJsonObject { headers.forEach { (name, value) -> put(name, JsonPrimitive(value)) } }
    }

    /** 反向渲染，供编辑对话框回填；空对象返回空串。 */
    fun format(headers: JsonObject?): String {
        if (headers == null || headers.isEmpty()) return ""
        return headers.entries
            .mapNotNull { (name, value) ->
                val text = (value as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content ?: return@mapNotNull null
                "$name: $text"
            }
            .joinToString("\n")
    }
}
