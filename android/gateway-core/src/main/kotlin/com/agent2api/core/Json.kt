package com.agent2api.core

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

val GatewayJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** 取字符串或数字形态的文本（源项目 `shape_value_text` 语义）。 */
fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.content?.toIntOrNull()

fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()

fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.booleanOrNull

fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

fun JsonObject.stringList(key: String): List<String> =
    (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content } ?: emptyList()

fun jsonString(value: String): JsonPrimitive = JsonPrimitive(value)

fun jsonNumber(value: Number): JsonPrimitive = JsonPrimitive(value)

fun jsonBool(value: Boolean): JsonPrimitive = JsonPrimitive(value)

fun JsonObject.copyWith(key: String, value: JsonElement): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(this)
    out[key] = value
    return JsonObject(out)
}

fun JsonObject.without(vararg keys: String): JsonObject {
    val out = LinkedHashMap<String, JsonElement>(this)
    keys.forEach { out.remove(it) }
    return JsonObject(out)
}

fun JsonObject.takeIfNotEmpty(): JsonObject? = takeIf { it.isNotEmpty() }

fun JsonElement?.asObjectOrNull(): JsonObject? = this as? JsonObject

fun jsonObject(vararg pairs: Pair<String, JsonElement>): JsonObject =
    JsonObject(linkedMapOf(*pairs))

fun jsonArrayOf(elements: List<JsonElement>): JsonArray = buildJsonArray { elements.forEach { add(it) } }

fun jsonObjectBuilder(block: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
    buildJsonObject(block)
