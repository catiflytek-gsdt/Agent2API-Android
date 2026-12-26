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
 * 临时探针：用真实插件观察「托管登录（login.managed.v1 + login.loopback.v1）」需要宿主提供什么。
 *
 * 宿主方法按 SDK 的 `login/managed.rs` 形状做最小应答，`login.step.publish` 原样打印，
 * 便于判断某一家是否需要验证码网页/自定义协议回调等安卓侧难移植的私有能力。
 */
class ManagedLoginProbeTest {

    private class MiniHost : PluginHost {
        private val state = mutableMapOf<String, String>()
        val steps = mutableListOf<JsonElement>()
        var flow: String = "probe-flow"
        var interaction: String = "probe-interaction"

        override fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement {
            val obj = params as? JsonObject
            return when (method) {
                "log", "notify" -> JsonNull
                "clock.now" -> JsonPrimitive(System.currentTimeMillis())
                "clock.sleep" -> JsonNull
                "state.get" -> buildJsonObject { put("value", state[key(obj)]?.let(::JsonPrimitive) ?: JsonNull) }
                "state.compare_exchange" -> {
                    val value = (obj?.get("value") as? JsonPrimitive)?.content
                    if (value == null) state.remove(key(obj)) else state[key(obj)] = value
                    buildJsonObject { put("value", JsonPrimitive(value ?: "")) }
                }
                "settings.get" -> JsonNull
                "settings.set" -> JsonNull
                "login.context" -> buildJsonObject {
                    put("provider", str(obj, "provider") ?: "")
                    put("flow", flow)
                    put("methodIndex", 0)
                    put("interaction", interaction)
                    put("expiresAt", System.currentTimeMillis() + 600_000)
                    put("remainingMs", 600_000)
                    put("authorizationOrigins", kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive("https://www.trae.cn"))))
                }
                "login.input.take" -> JsonNull
                "login.loopback.open" -> buildJsonObject {
                    put("leaseId", "probe-lease")
                    put("callbackUrl", "http://127.0.0.1:45678/callback")
                    put("expiresAt", System.currentTimeMillis() + 600_000)
                }
                "login.loopback.close" -> buildJsonObject { put("closed", true) }
                "login.step.publish" -> {
                    steps += obj ?: JsonNull
                    JsonNull
                }
                else -> throw PluginCallException(WireError("探针宿主未实现：$method", code = "unsupported"))
            }
        }

        private fun str(obj: JsonObject?, name: String): String? =
            ((obj?.get(name) as? JsonPrimitive)?.takeIf { it !is JsonNull })?.content

        private fun key(obj: JsonObject?): String =
            "${str(obj, "namespace")}:${str(obj, "key")}"
    }

    @Test
    fun probeManagedLogin() {
        val dir = (System.getProperty("a2a.plugin.dir") ?: System.getenv("A2A_TEST_PLUGIN_DIR"))?.let(::File)
        assumeTrue("未提供插件目录", dir != null && dir.isDirectory)

        val pkg = PluginPackage.readDirectory(dir!!)
        val host = MiniHost().also { it.flow = "login-probe"; it.interaction = "probe-interaction" }
        val plugin = WasmPlugin.load(pkg.manifest, pkg.wasmBytes, host)
        val contract = buildJsonObject {
            put("abi", 1)
            put("capabilities", kotlinx.serialization.json.JsonArray(HOST_CAPABILITIES.sorted().map(::JsonPrimitive)))
            put("limits", buildJsonObject { put("messageBytes", 128 * 1024 * 1024) })
        }
        val initResult = plugin.invoke("init", contract)
        val metadata = when (initResult) {
            is kotlinx.serialization.json.JsonArray -> initResult.firstOrNull()?.jsonObject ?: kotlinx.serialization.json.JsonObject(emptyMap())
            else -> initResult.jsonObject
        }
        println("PROBE[$dir] init=" + metadata.toString().take(400))
        println("PROBE requires=" + metadata["requires"])

        val providerId = pkg.manifest.providers.first().id
        // 宿主必须回给插件与 login.start 完全一致的 flow / interaction，否则插件判为「来源或步骤已失效」。
        host.flow = "login-probe"
        host.interaction = "probe-interaction"
        val start = runCatching { plugin.invoke("login.start", buildJsonObject { put("provider", providerId); put("flow", "login-probe"); put("account", ""); put("method", "browser"); put("interaction", "probe-interaction"); put("payload", kotlinx.serialization.json.JsonObject(emptyMap())) }) }
            .onFailure { println("PROBE login.start error: ${it.message}") }
            .getOrNull()
        println("PROBE login.start=" + start?.toString()?.take(1200))

        val submit = runCatching {
            plugin.invoke("login.submit", buildJsonObject {
                put("provider", providerId)
                put("methodIndex", 0)
                put("input", buildJsonObject { put("channel", "browser") })
            })
        }.onFailure { println("PROBE login.submit error: ${it.message}") }.getOrNull()
        println("PROBE login.submit=" + submit?.toString()?.take(800))
        println("PROBE steps=" + host.steps.toString().take(1200))
        plugin.invoke("shutdown")
    }
}
