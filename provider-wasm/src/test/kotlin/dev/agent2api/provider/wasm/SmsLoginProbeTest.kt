package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 临时探针：用真实插件验证「短信登录」链路的前提——
 * 1) 宿主契约里的 `login.sms.v1` 被插件接受；
 * 2) `login.start` 能正常返回（不解包账号）。
 */
class SmsLoginProbeTest {

    private class MiniHost : PluginHost {
        private val state = mutableMapOf<String, String>()

        override fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement {
            val obj = params as? JsonObject
            return when (method) {
                "log", "notify" -> JsonNull
                "clock.now" -> JsonPrimitive(System.currentTimeMillis())
                "state.get" -> buildJsonObject {
                    put("value", state[key(obj)]?.let(::JsonPrimitive) ?: JsonNull)
                }
                "state.compare_exchange" -> {
                    val expect = state[key(obj)]
                    val expected = (obj?.get("expect") as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
                    if (expect != expected && expected != null) {
                        throw PluginCallException(WireError("expect 不匹配", code = "conflict"))
                    }
                    val value = (obj?.get("value") as? JsonPrimitive)?.content
                    if (value == null) state.remove(key(obj)) else state[key(obj)] = value
                    buildJsonObject { put("value", JsonPrimitive(value ?: "")) }
                }
                "settings.get" -> JsonNull
                else -> throw PluginCallException(WireError("探针宿主未实现 $method", code = "unsupported"))
            }
        }

        private fun key(obj: JsonObject?): String =
            "${(obj?.get("namespace") as? JsonPrimitive)?.content}:${(obj?.get("key") as? JsonPrimitive)?.content}"
    }

    @Test
    fun probeInitAndLoginStart() {
        val dir = (System.getProperty("a2a.plugin.dir") ?: System.getenv("A2A_TEST_PLUGIN_DIR"))?.let(::File)
        assumeTrue("未提供插件目录", dir != null && dir.isDirectory)

        val pkg = PluginPackage.readDirectory(dir!!)
        val plugin = WasmPlugin.load(pkg.manifest, pkg.wasmBytes, MiniHost())
        val contract = buildJsonObject {
            put("abi", 1)
            put("capabilities", kotlinx.serialization.json.JsonArray(HOST_CAPABILITIES.sorted().map(::JsonPrimitive)))
            put("limits", buildJsonObject { put("messageBytes", 128 * 1024 * 1024) })
        }
        val metadata = plugin.invoke("init", contract)
        println("PROBE[$dir] init=" + metadata.toString().take(600))

        val providerId = pkg.manifest.providers.first().id
        val start = try {
            plugin.invoke("login.start", buildJsonObject { put("provider", providerId) })
        } catch (error: Throwable) {
            println("PROBE login.start error: ${error.message}")
            JsonNull
        }
        println("PROBE login.start=" + start.toString().take(800))
        val methods = (start as? JsonObject)?.get("methods")
        println("PROBE login.start.methods=" + methods.toString().take(800))
        plugin.invoke("shutdown")
    }
}
