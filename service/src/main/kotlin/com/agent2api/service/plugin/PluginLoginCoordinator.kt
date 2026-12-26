package com.agent2api.service.plugin

import com.agent2api.data.store.GatewayStorage
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * 把插件式登录接到存储：发起 → （声明式交互 | 浏览器授权）→ 轮询 → 落库账号。
 *
 * 插件回包里的 `account` 是 `NormalizedAccount`（`secret` 为凭据体），
 * 与内置提供商一样直接存进账号 `credentials`，后续请求由插件自行读取。
 */
class PluginLoginCoordinator(
    private val invoker: PluginInvoker,
    private val storage: GatewayStorage,
) {
    /** 便捷构造：直接接真实的 [PluginManager]。 */
    constructor(manager: PluginManager, storage: GatewayStorage) : this(PluginManagerInvoker(manager), storage)

    private val flow = PluginLoginFlow(invoker)
    private var lastFlow: Pair<String, String>? = null

    val state: StateFlow<PluginLoginFlow.Snapshot> get() = flow.state

    /** 一次登录会话：`description` 为空表示插件只给了授权地址（走浏览器授权）。 */
    data class Interaction(
        val providerId: String,
        val flow: String,
        val description: JsonElement?,
        val started: PluginLoginFlow.Start,
    )

    /** 一次登录会话的进展：完成（账号 id）、还要继续（下一步描述）、失败（文案）。 */
    sealed interface Step {
        data class Done(val accountId: Long) : Step
        data class Continue(val interaction: Interaction) : Step
        data class Failed(val message: String) : Step
        data object Pending : Step
    }

    /**
     * 走一遍纯网页登录（不做交互查询）。成功返回新账号 id；失败/取消返回 null（原因在 [state]）。
     *
     * [openUrl] 由界面提供：用系统浏览器/Custom Tab 打开授权地址。
     */
    suspend fun begin(
        providerId: String,
        origins: List<String> = emptyList(),
        openUrl: (String) -> Unit,
    ): Long? {
        val started = flow.start(providerId, origins = origins)
        lastFlow = providerId to started.flow
        if (started.url.isNotBlank()) {
            runCatching { openUrl(started.url) }
        }
        return when (val polled = flow.await(providerId, started.flow, started.pollIntervalMs)) {
            is PluginLoginFlow.Poll.Done -> {
                lastFlow = null
                store(providerId, polled.account)
            }
            else -> {
                lastFlow = null
                null
            }
        }
    }

    /**
     * 发起一次登录并取回插件的声明式步骤（`login.interaction.v1`）。
     *
     * 插件没有交互步骤时 [Interaction.description] 为 `null`，界面应打开 [Interaction.started] 的授权地址后调用 [await]。
     */
    suspend fun beginInteractive(providerId: String, origins: List<String> = emptyList()): Interaction {
        val started = flow.start(providerId, origins = origins)
        lastFlow = providerId to started.flow
        val description = flow.describe(providerId, started.flow)
        // 部分插件（如 Kiro）不在 login.start 里回授权地址，而是通过 login.step.publish
        // 发布 browser 步骤；界面直接用这份地址打开浏览器。
        val published = PluginLoginHost.latestStep(providerId)
            ?.get("browser")?.let { it as? JsonObject }
            ?.get("url")?.let { it as? JsonPrimitive }?.contentOrNull
        val effective = if (started.url.isBlank() && !published.isNullOrBlank()) {
            started.copy(url = published)
        } else {
            started
        }
        return Interaction(providerId, started.flow, description, effective)
    }

    /**
     * 纯浏览器授权：轮询直到完成/失败。
     *
     * 浏览器把回调打到宿主回环后，宿主先把地址交给插件（`login.callback`）再轮询；
     * Kiro 这类两阶段登录就是在这一步之后由插件调用 `login.kiro.exchange` 换取账号。
     */
    suspend fun await(interaction: Interaction, timeoutMs: Long = BROWSER_WAIT_MS): Step {
        val deadline = System.currentTimeMillis() + timeoutMs
        var delivered: String? = null
        var polled = flow.poll(interaction.providerId, interaction.flow)
        while (System.currentTimeMillis() < deadline) {
            when (polled) {
                is PluginLoginFlow.Poll.Done -> {
                    lastFlow = null
                    return Step.Done(store(interaction.providerId, polled.account))
                }
                is PluginLoginFlow.Poll.Failed -> return Step.Failed(polled.message)
                is PluginLoginFlow.Poll.Pending -> Unit
            }
            val url = PluginLoginHost.arrivedLease(interaction.providerId)
                ?.let(PluginLoginHost::arrivedUrl)
            if (url != null && url != delivered) {
                delivered = url
                polled = flow.callback(interaction.providerId, interaction.flow, url)
                continue
            }
            kotlinx.coroutines.delay(interaction.started.pollIntervalMs.coerceIn(500L, 5_000L))
            polled = flow.poll(interaction.providerId, interaction.flow)
        }
        return Step.Pending
    }

    /** 提交一次交互输入；[captcha] 为界面里完成人机验证后的结果（`login.captcha.*`）。 */
    suspend fun submit(
        interaction: Interaction,
        inputs: JsonObject,
        captcha: JsonElement? = null,
    ): Step {
        return when (
            val polled = flow.submit(
                interaction.providerId,
                interaction.flow,
                interaction.description,
                inputs,
                captcha ?: JsonNull,
            )
        ) {
            is PluginLoginFlow.Poll.Done -> {
                lastFlow = null
                Step.Done(store(interaction.providerId, polled.account))
            }
            is PluginLoginFlow.Poll.Pending -> {
                val next = flow.describe(interaction.providerId, interaction.flow)
                Step.Continue(interaction.copy(description = next))
            }
            is PluginLoginFlow.Poll.Failed -> Step.Failed(polled.message)
        }
    }

    /** 用户主动取消。 */
    suspend fun cancel() {
        val (provider, flowId) = lastFlow ?: return
        lastFlow = null
        flow.cancel(provider, flowId)
    }

    /**
     * 导入库库（kuku）官方客户端的 Cookie 数据库。
     *
     * 文件字节只交给宿主：`account.normalize` 带 `source.kind=file_base64` 时宿主先预读，
     * 插件通过 `resource.cookie-file.take` 一次性拿到 Cookie 列表（见 [CookieDatabase]）。
     * 插件回的 `NormalizedAccount` 直接落库，与网页登录的结果同构。
     */
    suspend fun importCookieFile(providerId: String, bytes: ByteArray): Step {
        val content = java.util.Base64.getEncoder().encodeToString(bytes)
        val params = buildJsonObject {
            put("provider", providerId)
            put(
                "source",
                buildJsonObject {
                    put("kind", "file_base64")
                    put("content", content)
                },
            )
        }
        val reply = try {
            invoker.invoke(providerId, "account.normalize", params, 0L)
        } catch (error: Throwable) {
            return Step.Failed(error.message ?: "导入 Cookie 数据库失败")
        }
        val obj = reply as? JsonObject ?: return Step.Failed("插件返回的账号无效")
        (obj["error"] as? JsonPrimitive)?.content?.let { return Step.Failed(it) }
        val account = (obj["account"] as? JsonObject) ?: obj
        if ((account["secret"] as? JsonObject) == null && (account["public"] as? JsonObject) == null) {
            return Step.Failed((obj["message"] as? JsonPrimitive)?.content ?: "插件没有返回可保存的账号")
        }
        return Step.Done(store(providerId, account))
    }

    private suspend fun store(providerId: String, account: JsonObject): Long {
        return PluginAccountWriter.write(storage, providerId, account)
    }

    private companion object {
        /** 浏览器授权等待上限：超过就交回界面提示用户重试。 */
        const val BROWSER_WAIT_MS = 180_000L
    }
}
