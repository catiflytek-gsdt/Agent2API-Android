package com.agent2api.service.plugin

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/**
 * 插件式网页登录（`login.forms.v1` + `login.interaction.v1` 协议）的宿主侧驱动。
 *
 * 流程与桌面端一致：宿主生成流程标识 → 插件 `login.start` 返回授权地址与轮询间隔 →
 * 用户在浏览器完成授权 → 宿主按间隔 `login.poll` 取回 `Done/Continue/Failed`。
 * 插件自己持有 OAuth 状态（`state.*`），宿主只负责流程编排与展示。
 */
/** 插件方法调用的最小契约，便于在单元测试里用桩替换真实宿主。 */
interface PluginInvoker {
    suspend fun invoke(providerId: String, method: String, params: JsonElement, accountId: Long = 0L): JsonElement
}

class PluginLoginFlow(private val invoker: PluginInvoker) {

    /** `login.start` 的展示信息。 */
    data class Start(
        val flow: String,
        val url: String,
        val instructions: String,
        val pollIntervalMs: Long,
    )

    /** 一步轮询的结果。 */
    sealed interface Poll {
        data class Done(val account: JsonObject) : Poll
        data class Pending(val hint: String?) : Poll
        data class Failed(val message: String) : Poll
    }

    data class Snapshot(
        val phase: String,
        val url: String = "",
        val hint: String? = null,
        val error: String? = null,
        val account: JsonObject? = null,
    )

    private val _state = MutableStateFlow(Snapshot("idle"))
    val state: StateFlow<Snapshot> = _state.asStateFlow()

    /**
     * 发起登录：宿主生成流程标识（插件会校验它来自宿主），并拿回授权地址与轮询间隔。
     *
     * [options] 会原样并入 `login.start` 参数，通常含 `methodIndex`、`localOnly` 等。
     */
    suspend fun start(
        providerId: String,
        options: JsonObject = JsonObject(emptyMap()),
        origins: List<String> = emptyList(),
    ): Start {
        val flow = "login-" + UUID.randomUUID().toString().replace("-", "")
        _state.value = Snapshot("starting")
        val interaction = UUID.randomUUID().toString().replace("-", "")
        val methodIndex = options.pickLong("methodIndex") ?: 0L
        // 托管登录（login.managed.v1）的插件会校验「来源来自宿主」：先把流程上下文交给
        // PluginLoginHost，插件再通过 login.context 取回同一份 flow/interaction。
        PluginLoginHost.begin(
            PluginManagedLoginFlow(
                provider = providerId,
                flow = flow,
                methodIndex = methodIndex,
                interaction = interaction,
                expiresAt = System.currentTimeMillis() + 10 * 60 * 1000,
                authorizationOrigins = origins,
            ),
        )
        val params = buildJsonObject {
            put("provider", providerId)
            put("flow", flow)
            put("account", "")
            put("method", "browser")
            put("interaction", interaction)
            put("payload", options)
            options.forEach { (key, value) -> put(key, value) }
        }
        val reply = invoker.invoke(providerId, "login.start", params, 0L).asObject()
            ?: throw IllegalStateException("插件没有返回登录流程")
        val started = Start(
            flow = reply.string("flow")?.takeIf { it.isNotBlank() } ?: flow,
            url = reply.string("url") ?: reply.string("authUrl").orEmpty(),
            instructions = reply.string("instructions").orEmpty(),
            pollIntervalMs = reply.long("poll_interval_ms") ?: reply.long("pollIntervalMs") ?: 2_000L,
        )
        _state.value = Snapshot("waiting", url = started.url, hint = started.instructions.ifBlank { null })
        return started
    }

    /**
     * 取一次交互描述（`login.interaction.v1`）：插件返回表单/验证码/扫码等声明式步骤。
     *
     * 返回 `null` 表示插件没有交互步骤（例如纯网页授权）。
     */
    suspend fun describe(providerId: String, flow: String): JsonElement? {
        val reply = runCatching {
            invoker.invoke(providerId, "login.interaction", buildJsonObject {
                put("provider", providerId)
                put("flow", flow)
            }, 0L)
        }.getOrNull() ?: return null
        val obj = reply as? JsonObject ?: return reply
        val inner = obj.objectOrNull("interaction")
        if (inner != null) return inner
        return if (obj["fields"] != null || obj.string("step") != null) obj else null
    }

    /** 查询一次当前进度。 */
    suspend fun poll(providerId: String, flow: String): Poll {
        val reply = invoker.invoke(providerId, "login.poll", buildJsonObject {
            put("provider", providerId)
            put("flow", flow)
        }, 0L)
        return parsePoll(reply)
    }

    /** 交互式登录（`login.interaction.v1`）：取当前交互描述（表单/验证码/扫码）。 */    /**
     * 把本机回环收到的回调交给插件（`login.callback`）：流程归属由宿主校验，凭据由插件换取。
     */
    suspend fun callback(providerId: String, flow: String, url: String): Poll {
        val params = buildJsonObject {
            put("provider", providerId)
            put("flow", flow)
            put("url", url)
        }
        return parsePoll(invoker.invoke(providerId, "login.callback", params, 0L))
    }

    suspend fun interaction(providerId: String, flow: String): JsonElement =
        invoker.invoke(providerId, "login.interaction", buildJsonObject {
            put("provider", providerId)
            put("flow", flow)
        }, 0L)

    /** 提交交互输入；回包形状与 [poll] 相同。 */
    suspend fun submit(
        providerId: String,
        flow: String,
        interaction: JsonElement?,
        inputs: JsonObject,
        captcha: JsonElement?,
    ): Poll {
        val params = buildJsonObject {
            put("provider", providerId)
            put("flow", flow)
            put("interaction", interaction ?: JsonNull)
            put("inputs", inputs)
            put("captcha", captcha ?: JsonNull)
        }
        return parsePoll(invoker.invoke(providerId, "login.submit", params, 0L))
    }

    /** 取消流程（尽力而为，插件可能已自行结束）。 */
    suspend fun cancel(providerId: String, flow: String) {
        runCatching {
            invoker.invoke(providerId, "login.cancel", buildJsonObject {
                put("provider", providerId)
                put("flow", flow)
            }, 0L)
        }
        _state.value = Snapshot("idle")
    }

    /**
     * 轮询直到完成/失败/超时。返回 [Poll.Done] 时由调用方落库账号。
     * 只在 [timeoutMs] 内轮询；期间通过 [state] 暴露提示文案给界面。
     */
    suspend fun await(
        providerId: String,
        flow: String,
        intervalMs: Long,
        timeoutMs: Long = 10 * 60 * 1000,
    ): Poll = withTimeoutOrNull(timeoutMs) {
        while (true) {
            when (val result = poll(providerId, flow)) {
                is Poll.Done -> {
                    _state.value = Snapshot("done", account = result.account)
                    return@withTimeoutOrNull result
                }
                is Poll.Pending -> _state.value = Snapshot("waiting", hint = result.hint)
                is Poll.Failed -> {
                    _state.value = Snapshot("failed", error = result.message)
                    return@withTimeoutOrNull result
                }
            }
            delay(intervalMs.coerceAtLeast(500L))
        }
        @Suppress("UNREACHABLE_CODE")
        Poll.Pending(null)
    } ?: Poll.Failed("登录超时，请重新发起").also { _state.value = Snapshot("failed", error = it.message) }

    private fun parsePoll(reply: JsonElement): Poll {
        val obj = reply.asObject() ?: return Poll.Failed("插件返回的登录步骤无效")
        obj.string("message")?.takeIf { obj.string("status") == "failed" }?.let { return Poll.Failed(it) }
        obj.objectOrNull("account")?.let { return Poll.Done(it) }
        obj.objectOrNull("done")?.let { return Poll.Done(it) }
        obj.string("error")?.let { return Poll.Failed(it) }
        val status = obj.string("status")?.lowercase()
        if (status == "failed" || status == "error") {
            return Poll.Failed(obj.string("message") ?: "登录失败")
        }
        if (status == "done" && obj.objectOrNull("session") != null) {
            return Poll.Done(obj.objectOrNull("session")!!)
        }
        val hint = obj.string("hint") ?: obj.objectOrNull("pending")?.string("hint")
        return Poll.Pending(hint)
    }

    private fun JsonElement.asObject(): JsonObject? = this as? JsonObject

    private fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.let {
        if (it.isString) it.content else it.content.takeIf { _ -> true }
    }

    private fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()

    private fun JsonObject.pickLong(key: String): Long? = long(key)
}
