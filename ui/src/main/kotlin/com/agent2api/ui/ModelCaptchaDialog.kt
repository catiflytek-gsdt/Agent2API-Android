package com.agent2api.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agent2api.service.GatewayRuntime
import com.agent2api.service.plugin.PluginManagerInvoker
import com.agent2api.service.plugin.PluginModelCaptcha
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 模型验证码池管理（`verification.account.v1`，当前面向 `zcode` / `zcode-intl`）：
 * 读取插件的 `captcha.stats` 展示池状态；官方启用模型验证时渲染阿里云滑块
 * （配置来自 `claim.captcha-config`），通过后自动 `captcha.push` 把令牌写回插件，
 * 也可清空验证码池。桌面端由 `/api/zcode/captcha` 管理接口 + 面板承担，这里直接调插件 `admin.action`。
 */
@Composable
fun ModelCaptchaDialog(
    providerId: String,
    accountId: Long,
    accountName: String,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var forceConfig by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var configError by remember { mutableStateOf<String?>(null) }
    var stats by remember { mutableStateOf<PluginModelCaptcha.Stats?>(null) }
    var config by remember { mutableStateOf<PluginModelCaptcha.Config?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var captchaResult by remember { mutableStateOf<JsonObject?>(null) }
    var captchaReload by remember { mutableIntStateOf(0) }

    LaunchedEffect(reload) {
        val refresh = forceConfig
        loading = true
        error = null
        configError = null
        val invoker = runCatching { PluginManagerInvoker(GatewayRuntime.plugins()) }.getOrNull()
        if (invoker == null) {
            error = "插件管理器未就绪"
            loading = false
            return@LaunchedEffect
        }
        val captcha = PluginModelCaptcha(invoker)
        var loaded: PluginModelCaptcha.Stats? = null
        if (!refresh) {
            loaded = runCatching { captcha.stats(providerId, accountId) }
                .onFailure { error = it.message ?: "读取验证码状态失败" }
                .getOrNull()
        }
        var active = loaded?.config
        if (active == null) {
            active = runCatching { captcha.configuration(providerId, accountId) }
                .onFailure { configError = it.message ?: "重新获取验证配置失败" }
                .getOrNull()
            if (active != null) {
                loaded = runCatching { captcha.stats(providerId, accountId) }.getOrNull() ?: loaded
            }
        }
        if (loaded?.config != null) active = loaded.config
        stats = loaded
        config = active
        loading = false
    }

    // 滑块通过后自动提交一次并刷新池状态；不会自动重复提交。
    LaunchedEffect(captchaResult) {
        val result = captchaResult ?: return@LaunchedEffect
        val invoker = runCatching { PluginManagerInvoker(GatewayRuntime.plugins()) }.getOrNull()
        val current = config
        if (invoker == null || current == null) {
            captchaResult = null
            return@LaunchedEffect
        }
        val param = (result["param"] as? JsonPrimitive)?.content.orEmpty()
        if (param.isBlank()) {
            notice = "验证组件没有返回 param，请重试"
            captchaResult = null
            captchaReload++
            return@LaunchedEffect
        }
        busy = true
        runCatching { PluginModelCaptcha(invoker).push(providerId, accountId, current, param) }
            .onSuccess { accepted ->
                if (accepted > 0) {
                    notice = "已提交 $accepted 个验证令牌"
                    forceConfig = false
                    reload++
                } else {
                    notice = "插件未接受该令牌（可能验证配置已过期或池已满），请刷新配置后重试"
                }
            }
            .onFailure { notice = "提交验证码失败：${it.message ?: it::class.simpleName}" }
        busy = false
        captchaResult = null
        captchaReload++
    }

    val activeConfig = config
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("模型验证码池 · $accountName") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "插件在请求官方模型前会检查验证码池；被要求验证时先完成阿里云滑块，令牌会自动加入池中。" +
                        "令牌最多 12 个、2 分钟内有效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (loading) {
                    Text("正在读取验证码池状态…", style = MaterialTheme.typography.bodySmall)
                }
                stats?.let { s ->
                    KeyValueRow("池内可用令牌", "${s.ready} 个")
                    KeyValueRow("当前需要验证", if (s.required) "是" else "否")
                    if (s.demandActive) KeyValueRow("需求活跃", "是")
                    KeyValueRow("累计生成 / 使用", "${s.minted} / ${s.consumed}")
                    s.error?.let { message ->
                        Text(
                            "插件提示：$message",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                configError?.let {
                    Text(
                        "获取验证配置失败：$it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (!loading && activeConfig != null) {
                    if (!activeConfig.enabled) {
                        Text(
                            "官方未对该账号启用模型验证，无需向验证码池提交令牌。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (busy) {
                        Text("正在提交验证结果…", style = MaterialTheme.typography.bodySmall)
                    } else if (captchaResult == null) {
                        key(captchaReload) {
                            LoginCaptchaView(
                                spec = LoginCaptchaSpec.Aliyun(
                                    protocol = activeConfig.protocolVersion,
                                    prefix = activeConfig.prefix,
                                    sceneId = activeConfig.sceneId,
                                    region = activeConfig.region,
                                ),
                                onVerified = { captchaResult = it },
                                onClose = { captchaReload++ },
                                onError = { captchaReload++ },
                            )
                        }
                        Text(
                            "滑块组件由阿里云加载，需要联网；通过后会自动提交到验证码池。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                notice?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                if (activeConfig?.enabled == true) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            enabled = !busy && !loading,
                            onClick = {
                                busy = true
                                scope.launch {
                                    val invoker = runCatching { PluginManagerInvoker(GatewayRuntime.plugins()) }.getOrNull()
                                    if (invoker == null) {
                                        notice = "插件管理器未就绪"
                                    } else {
                                        runCatching { PluginModelCaptcha(invoker).cancel(providerId, accountId) }
                                            .onSuccess {
                                                notice = "已清空验证码池"
                                                forceConfig = false
                                                reload++
                                            }
                                            .onFailure { notice = "清空失败：${it.message ?: it::class.simpleName}" }
                                    }
                                    busy = false
                                    captchaResult = null
                                    captchaReload++
                                }
                            },
                        ) { Text("清空验证码池") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && !loading,
                onClick = {
                    forceConfig = true
                    captchaResult = null
                    notice = null
                    captchaReload++
                    reload++
                },
            ) { Text("刷新配置") }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    enabled = !busy && !loading,
                    onClick = {
                        forceConfig = false
                        reload++
                    },
                ) { Text("刷新状态") }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
    )
}