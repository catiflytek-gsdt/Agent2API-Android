package com.agent2api.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.agent2api.service.GatewayRuntime
import com.agent2api.service.plugin.PluginManagerInvoker
import com.agent2api.service.plugin.PluginModelCaptcha
import com.agent2api.service.plugin.PluginZcodeClaim
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * `zcode` / `zcode-intl` 的每日签到套餐领取（手动领取）：`claim.preview` 列出套餐，
 * 用户点「领取」后（官方启用验证时先过阿里云滑块）连同验证结果提交 `claim.claim`。
 *
 * 桌面端的自动领取 / 等待式 `claim.verification.poll/complete` 需要常驻轮询的验证码池界面，
 * 安卓这里只做手动领取；返回 `already_claimed` 视为此前已领取成功。
 */
@Composable
fun ClaimPlanDialog(
    providerId: String,
    accountId: Long,
    accountName: String,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var configError by remember { mutableStateOf<String?>(null) }
    var preview by remember { mutableStateOf<PluginZcodeClaim.Preview?>(null) }
    var config by remember { mutableStateOf<PluginModelCaptcha.Config?>(null) }
    var pendingPlan by remember { mutableStateOf<PluginZcodeClaim.Plan?>(null) }
    var captchaResult by remember { mutableStateOf<JsonObject?>(null) }
    var captchaReload by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var result by remember { mutableStateOf<PluginZcodeClaim.ClaimResult?>(null) }
    var failedSubmit by remember { mutableStateOf(false) }

    LaunchedEffect(reload) {
        loading = true
        error = null
        configError = null
        val invoker = runCatching { PluginManagerInvoker(GatewayRuntime.plugins()) }.getOrNull()
        if (invoker == null) {
            error = "插件管理器未就绪"
            loading = false
            return@LaunchedEffect
        }
        val claim = PluginZcodeClaim(invoker)
        preview = runCatching { claim.preview(providerId, accountId) }
            .onFailure { error = "读取套餐列表失败：${it.message ?: it::class.simpleName}" }
            .getOrNull()
        config = runCatching { claim.configuration(providerId, accountId) }
            .onFailure { configError = "重新获取领取验证配置失败：${it.message ?: it::class.simpleName}" }
            .getOrNull()
        loading = false
    }

    fun submit(plan: PluginZcodeClaim.Plan, param: String) {
        if (busy) return
        val current = config
        if (current == null) {
            notice = "领取验证配置不可用，请刷新后重试"
            return
        }
        busy = true
        failedSubmit = false
        scope.launch {
            runCatching {
                PluginZcodeClaim(PluginManagerInvoker(GatewayRuntime.plugins()))
                    .claim(providerId, accountId, current, plan.planId, param)
            }.onSuccess { outcome ->
                result = outcome
                notice = outcome.summary
                pendingPlan = null
                captchaResult = null
                reload++
            }.onFailure {
                failedSubmit = true
                notice = "领取失败：${it.message ?: it::class.simpleName}"
                pendingPlan = null
                captchaResult = null
                captchaReload++
            }
            busy = false
        }
    }

    // 滑块通过后提交一次领取；不会自动重复提交。
    LaunchedEffect(captchaResult) {
        val value = captchaResult ?: return@LaunchedEffect
        val plan = pendingPlan ?: run {
            captchaResult = null
            return@LaunchedEffect
        }
        val param = (value["param"] as? JsonPrimitive)?.content.orEmpty()
        if (param.isBlank()) {
            notice = "验证组件没有返回 param，请重试"
            captchaResult = null
            captchaReload++
            return@LaunchedEffect
        }
        submit(plan, param)
    }

    val pending = pendingPlan
    val activeConfig = config
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("每日签到领取 · $accountName") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "套餐由 zcode 官方活动下发，点「领取」逐个提交；领取会消耗一次官方验证码结果，" +
                        "不会自动重复领取。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (loading) {
                    Text("正在读取套餐列表…", style = MaterialTheme.typography.bodySmall)
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                configError?.let {
                    Text(
                        "领取验证配置不可用：$it",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                result?.let { outcome ->
                    Text(
                        outcome.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (outcome.ok || outcome.alreadyClaimed) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.error
                        },
                        fontWeight = FontWeight.Medium,
                    )
                }
                preview?.let { p ->
                    if (!p.deployed && p.plans.isEmpty()) {
                        Text(
                            "活动尚未部署或当前账号暂时没有可领取的签到套餐。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (p.plans.isNotEmpty()) {
                        Text("套餐（${p.plans.size}）", style = MaterialTheme.typography.titleSmall)
                    }
                    p.plans.forEachIndexed { index, plan ->
                        if (index > 0) HorizontalDivider()
                        PlanRow(
                            plan = plan,
                            enabled = !busy && !loading && pending == null && activeConfig != null,
                            onClaim = {
                                if (activeConfig == null) {
                                    notice = "领取验证配置不可用，请刷新后重试"
                                } else if (activeConfig.enabled) {
                                    notice = null
                                    result = null
                                    pendingPlan = plan
                                    captchaResult = null
                                    captchaReload++
                                } else {
                                    notice = null
                                    result = null
                                    submit(plan, "")
                                }
                            },
                        )
                    }
                    if (p.errors.isNotEmpty()) {
                        p.errors.forEach { message ->
                            Text(
                                "插件提示：$message",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                if (pending != null && activeConfig?.enabled == true) {
                    Text(
                        "正在领取「${pending.name}」：请完成阿里云滑块，验证通过后会自动提交领取。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (busy) {
                        Text("正在提交领取…", style = MaterialTheme.typography.bodySmall)
                    } else {
                        key(captchaReload) {
                            LoginCaptchaView(
                                spec = LoginCaptchaSpec.Aliyun(
                                    protocol = activeConfig.protocolVersion,
                                    prefix = activeConfig.prefix,
                                    sceneId = activeConfig.sceneId,
                                    region = activeConfig.region,
                                ),
                                onVerified = { captchaResult = it },
                                onClose = {
                                    pendingPlan = null
                                    captchaReload++
                                },
                                onError = {
                                    notice = "验证组件加载失败，请重试"
                                    captchaReload++
                                },
                            )
                        }
                        Text(
                            "滑块组件由阿里云加载，需要联网；通过后只提交一次领取。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            enabled = !busy,
                            onClick = {
                                pendingPlan = null
                                captchaResult = null
                                captchaReload++
                            },
                        ) { Text("取消本次领取") }
                    }
                }
                notice?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (failedSubmit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && !loading,
                onClick = {
                    pendingPlan = null
                    captchaResult = null
                    notice = null
                    captchaReload++
                    reload++
                },
            ) { Text("刷新套餐") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun PlanRow(
    plan: PluginZcodeClaim.Plan,
    enabled: Boolean,
    onClaim: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) {
                Text(plan.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                plan.description?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Badge(
                plan.stateLabel,
                positive = plan.claimState == PluginZcodeClaim.STATE_CLAIMED ||
                    plan.claimState == PluginZcodeClaim.STATE_CLAIMABLE,
            )
        }
        val period = periodText(plan)
        if (period != null) {
            Text(period, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        plan.claimMessage?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (plan.claimable) {
            OutlinedButton(enabled = enabled, onClick = onClaim) { Text("领取") }
        }
    }
}

private fun periodText(plan: PluginZcodeClaim.Plan): String? {
    val start = formatTime(plan.claimStartsAt ?: plan.startsAt) ?: return null
    val end = formatTime(plan.claimEndsAt ?: plan.endsAt)
    if (end == null) return "开始：$start"
    return "有效：$start ~ $end"
}

private fun formatTime(raw: Long?): String? {
    val seconds = raw ?: return null
    if (seconds <= 0) return null
    val millis = if (seconds > 100_000_000_000L) seconds else seconds * 1000L
    return runCatching { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis)) }.getOrNull()
}