package dev.agent2api.provider.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 插件 `wasm.json` 里与宿主能力协商相关的部分。
 *
 * 上游宿主在 `init` 时把同一份 `capabilities` 列表回给插件；插件据此判断自己声明的能力是否被支持，
 * 缺能力时会直接拒绝服务（例如 CatPaw 提示「所需主程序能力暂不可用」）。安卓宿主只能声明自己确实实现的能力。
 */
data class WasmSpec(
    val abi: Int,
    val requires: List<String>,
    val origins: List<String>,
    val helpers: List<String>,
    /** `managed_login.authorization_origins`：托管登录允许的授权来源，宿主在 `login.context` 里回给插件。 */
    val managedLoginOrigins: List<String> = emptyList(),
) {
    companion object {
        val EMPTY = WasmSpec(abi = 1, requires = emptyList(), origins = emptyList(), helpers = emptyList())

        fun parse(json: JsonObject): WasmSpec {
            val managed = json["managed_login"] as? JsonObject
            return WasmSpec(
                abi = (json["abi"] as? JsonPrimitive)?.content?.toIntOrNull() ?: 1,
                requires = (json["requires"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
                origins = (json["origins"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
                helpers = (json["helpers"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
                managedLoginOrigins = (managed?.get("authorization_origins") as? JsonArray)
                    ?.mapNotNull { (it as? JsonPrimitive)?.content }.orEmpty(),
            )
        }

        fun parseOrNull(text: String?): WasmSpec? {
            if (text.isNullOrBlank()) return null
            val json = Json.parseToJsonElement(text) as? JsonObject ?: return null
            return parse(json)
        }
    }
}

/**
 * 安卓宿主实际实现的能力集合：HTTP 转发、账号 CAS 存取、设置/会话/锁、目录与聊天流、表单登录、二进制资源。
 *
 * 其中 `checkin.rolling.v1`、`tasks.v1`、`images.v1`、`protocol.convert.v1` 是“宿主承担契约”的能力：
 * 安卓端不提供签到/任务/生图入口，协议转换由宿主自己的编码器完成而不下放给插件，
 * 因此插件在这些路径上不会被调用（对纯聊天场景安全，但不等于完整实现）。
 */
val HOST_CAPABILITIES: Set<String> = setOf(
    "http.v1",
    "http.timeout.v1",
    "accounts.cas.v1",
    "accounts.identity.v1",
    "clock.v1",
    "random.v1",
    "catalog.v1",
    "catalog.accounts.v1",
    "errors.v1",
    "state.v1",
    "settings.v1",
    "settings.schema.v1",
    "chat.stream.v1",
    "resources.v1",
    "runtime.architecture.v1",
    "login.forms.v1",
    "login.interaction.v1",
    "login.callback.v1",
    // 托管登录：声明式表单与用户材料一次性交接（见 PluginLoginHost）。
    "login.managed.v1",
    // 本机回环回调：手机浏览器直连 127.0.0.1 收授权码；Kiro 两阶段登录也挂在这条契约上
    // （login.loopback.open / close / kiro.exchange）。
    "login.loopback.v1",
    "request.context.v1",
    "runtime.platform.v1",
    "locks.v1",
    "sessions.v1",
    "runtime.client-fingerprint.v1",
    "resources.fetch-public.v1",
    "http.account-origin.v1",
    "checkin.rolling.v1",
    "tasks.v1",
    "images.v1",
    "protocol.convert.v1",
    // 短信验证码登录：宿主把 login.sms.send/verify 转给插件 admin.action，
    // 手机号校验、冷却与 ticket 由插件自己负责（实验性，见 PluginSmsLogin）。
    "login.sms.v1",
    // 短信链路里的人机验证：插件在 login.sms.send 回包 status=captcha 时下发 challenge，
    // 界面在 WebView 内完成 alicom4/阿里云滑块后把结果随 captcha 字段回传（见 PluginSmsLogin）。
    "login.sms.alicom4.v1",
    // 兼容占位：安卓端没有桌面客户端的本机凭据/原生辅助流程，但声明这些能力可以让插件加载，
    // 只在真正调用「导入本机登录态」这类路径时返回明确的不支持错误（见 WasmPluginHost）。
    "native.helpers.v1",
    "desktop.credentials.v1",
    "desktop.launch.v1",
    // Kiro 外部 IdP 续期：宿主拿账号里保存的端点/clientId/refresh 代跑 refresh_token 交换，
    // 并用一次性 stamp 防止重复消费（见 KiroExternalRefresh）。
    "credential.kiro-external-refresh.v1",
    // 华为云 CodeArts：PKCE+DPoP 授权登录（回环回调 + ticket 兜底）与对话会话心跳
    //（见 CodeArtsLogin / CodeArtsSession）。
    "login.codearts.v1",
    "http.codearts-session.v1",
    // 人机验证（login.captcha.*）：宿主把桌面 iframe 版的验证码页移植成 WebView，
    // 用极验 gt.js / 阿里云 ct4.js / AliyunCaptcha.js 渲染，结果经 JS 桥回给
    // LoginInteractions.check 校验（见 LoginInteractions / LoginCaptcha）。
    "login.captcha.geetest.v1",
    "login.captcha.alicom4.v1",
    "login.captcha.aliyun.v1",
)

/** `init` 回包里的宿主契约（与上游 `wasm/mod.rs::contract()` 同名同构，只保留插件会读的字段）。 */
fun hostContract(): JsonObject = buildJsonObject {
    put("abi", 1)
    put("capabilities", JsonArray(HOST_CAPABILITIES.sorted().map { JsonPrimitive(it) }))
    put(
        "limits",
        buildJsonObject {
            put("messageBytes", 128 * 1024 * 1024)
            put("streamChunkBytes", 64 * 1024)
            put("resourceBytes", 128 * 1024 * 1024)
            put("accountStateBytes", 2 * 1024 * 1024)
            put("conversationTtlMs", 86_400_000L)
            put("publicImageBytes", 16 * 1024 * 1024)
            put("publicDownloadBytes", 128 * 1024 * 1024)
        },
    )
    put(
        "state",
        buildJsonObject {
            put("login", "discard_on_reload")
            put("conversation", "preserve_on_reload_reset_on_restart")
            put("account", "encrypted_persistent_compare_exchange")
            put("schema", "plugin_owned")
        },
    )
}

/** 缺少的宿主能力；为空表示该插件可以在安卓宿主上运行。 */
fun WasmSpec.missingCapabilities(): List<String> = requires.filterNot { it in HOST_CAPABILITIES }.distinct()
