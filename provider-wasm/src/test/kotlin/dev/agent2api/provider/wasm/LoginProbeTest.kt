package dev.agent2api.provider.wasm

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64

/**
 * 临时探针：用「带真实网络的假宿主」跑一遍真实插件的登录协议
 * （`login.start` → 轮询 `login.poll`），打印插件原始回包与宿主侧的 HTTP 往返。
 *
 * 通过 `-Pa2aPluginDir=<目录>` 运行；缺省跳过。它是开发期诊断工具，不属于产品用例。
 */
class LoginProbeTest {

    private class Reply(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        var offset = 0
    }

    private val states = HashMap<String, JsonElement>()
    private val revisions = HashMap<String, Long>()
    private val schemas = HashMap<String, Long>()
    private val sessions = HashMap<String, JsonElement>()
    private val replies = HashMap<String, Reply>()
    private var sequence = 0L

    private val host = object : PluginHost {
        override fun dispatch(plugin: WasmPlugin, method: String, params: JsonElement): JsonElement {
            val obj = params as? JsonObject ?: JsonObject(emptyMap())
            println("<<< host.$method ${params.toString().take(200)}")
            fun text(name: String): String? = (obj[name] as? JsonPrimitive)?.content
            fun key(): String = text("key").orEmpty()
            return when (method) {
                "clock.now" -> JsonPrimitive(System.currentTimeMillis())
                "clock.sleep" -> JsonNull
                "random.bytes" -> {
                    val size = text("length")?.toIntOrNull() ?: 32
                    JsonPrimitive(Base64.getEncoder().encodeToString(ByteArray(size) { (it * 7).toByte() }))
                }
                "state.get" -> {
                    val schema = text("schema")?.toLongOrNull() ?: 0L
                    val value = states[key()]
                    buildJsonObject {
                        put("revision", revisions[key()] ?: 0L)
                        put("schema", schemas[key()] ?: schema)
                        put("value", value ?: JsonNull)
                        put("compatible", true)
                    }
                }
                "state.compare_exchange" -> {
                    val expected = text("revision")?.toLongOrNull() ?: 0L
                    val current = revisions[key()] ?: 0L
                    if (expected != current) {
                        buildJsonObject { put("updated", false); put("revision", current) }
                    } else {
                        sequence += 1
                        states[key()] = obj["value"] ?: JsonNull
                        schemas[key()] = text("schema")?.toLongOrNull() ?: 0L
                        revisions[key()] = sequence
                        buildJsonObject { put("updated", true); put("revision", sequence) }
                    }
                }
                "session.get" -> sessions[key()] ?: JsonNull
                "session.put" -> { sessions[key()] = obj["value"] ?: JsonNull; JsonNull }
                "session.remove" -> { sessions.remove(key()); JsonNull }
                "http.open", "http.open_account", "stream.open" -> open(obj)
                "http.read" -> read(text("id").orEmpty())
                "http.close" -> JsonNull
                "store.get", "settings.get", "store.ledger_get", "account.get" -> JsonNull
                "store.list" -> JsonArray(emptyList())
                "log", "notify", "lock.acquire", "lock.release" -> JsonNull
                "runtime.platform" -> JsonPrimitive("win")
                "runtime.architecture" -> JsonPrimitive("x86_64")
                "request.context" -> JsonNull
                else -> throw PluginCallException(WireError("probe 宿主未实现 $method", code = "unsupported"))
            }
        }
    }

    private fun open(obj: JsonObject): JsonElement {
        val url = (obj["url"] as? JsonPrimitive)?.content
            ?: throw PluginCallException(WireError("probe 只支持相对 URL 的 http.open", code = "unsupported"))
        val method = (obj["method"] as? JsonPrimitive)?.content ?: "GET"
        val headers = (obj["headers"] as? JsonObject)?.entries?.associate { it.key to (it.value as? JsonPrimitive)?.content.orEmpty() }
            ?: emptyMap()
        // SDK 约定：body 是原始字节的 Base64（插件侧已编码）。
        val body = (obj["body"] as? JsonPrimitive)?.content?.let { Base64.getDecoder().decode(it) }
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 20_000
        connection.readTimeout = (obj["timeout_ms"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 20_000
        connection.instanceFollowRedirects = false
        headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
        if (body != null) {
            connection.doOutput = true
            connection.outputStream.use { it.write(body) }
        }
        val status = connection.responseCode
        val replyHeaders = connection.headerFields.entries
            .filter { it.key != null }
            .associate { it.key to it.value.joinToString(", ") }
        val bytes = (if (status >= 400) connection.errorStream else connection.inputStream)?.use { it.readBytes() } ?: ByteArray(0)
        println(
            ">>> HTTP $method $url -> $status, ct=${replyHeaders["Content-Type"]}, bytes=${bytes.size}, " +
                "body=${String(bytes, Charsets.UTF_8).replace("\n", " ").take(300)}",
        )
        val id = "resp-${replies.size + 1}"
        replies[id] = Reply(status, replyHeaders, bytes)
        return buildJsonObject {
            put("status", status)
            put("headers", buildJsonObject { replyHeaders.forEach { (name, value) -> put(name, value) } })
            put("id", id)
        }
    }

    private fun read(id: String): JsonElement {
        val reply = replies[id] ?: throw PluginCallException(WireError("probe 响应标识无效：$id", code = "bad_params"))
        val remaining = reply.body.size - reply.offset
        if (remaining <= 0) return buildJsonObject { put("done", true) }
        val take = minOf(remaining, 64 * 1024)
        val chunk = reply.body.copyOfRange(reply.offset, reply.offset + take)
        reply.offset += take
        // 与生产宿主一致：done=true 的那次不回 data，SDK 会直接丢弃 data。
        return buildJsonObject { put("data", Base64.getEncoder().encodeToString(chunk)) }
    }

    @Test
    fun probe() {
        val dir = (System.getProperty("a2a.plugin.dir") ?: System.getenv("A2A_TEST_PLUGIN_DIR"))?.let(::File)
        assumeTrue("未提供插件目录，跳过", dir != null && dir.isDirectory)
        val pkg = PluginPackage.readDirectory(dir!!)
        val plugin = WasmPlugin.load(pkg.manifest, pkg.wasmBytes, host)
        val provider = pkg.manifest.primaryProvider?.id ?: ""
        val log = StringBuilder()

        fun call(method: String, params: JsonObject = JsonObject(emptyMap())) {
            val result = runCatching { plugin.invoke(method, params) }
            log.append("=== $method\n")
            log.append(result.fold({ it.toString().take(4000) }, { "${it::class.simpleName}: ${it.message}" }))
            log.append("\n\n")
        }

        call("init", hostContract())
        val flow = "login-probe-1"
        call("login.start", buildJsonObject { put("provider", provider); put("flow", flow) })
        repeat(2) {
            call("login.poll", buildJsonObject { put("provider", provider); put("flow", flow) })
        }
        call("login.cancel", buildJsonObject { put("provider", provider); put("flow", flow) })
        println(log)
    }
}
