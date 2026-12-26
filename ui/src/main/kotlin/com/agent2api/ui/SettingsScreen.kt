package com.agent2api.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agent2api.core.GatewaySettingKeys
import com.agent2api.http.UpstreamProxy
import com.agent2api.http.defaultUpstreamHttp
import com.agent2api.service.GatewayForegroundService
import com.agent2api.service.GatewayStatus
import com.agent2api.service.BackupService
import com.agent2api.service.UsageReporter
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen() {
    val storage = rememberStorage()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val status by GatewayStatus.state.collectAsStateWithLifecycle()

    var port by remember { mutableStateOf("3065") }
    var allowLan by remember { mutableStateOf(false) }
    var autoStart by remember { mutableStateOf(false) }
    var keepalive by remember { mutableStateOf("15") }
    var retention by remember { mutableStateOf("30") }
    var cloudEnabled by remember { mutableStateOf(false) }
    var cloudUrl by remember { mutableStateOf("") }
    var cloudToken by remember { mutableStateOf("") }
    var cloudInterval by remember { mutableStateOf(UsageReporter.DEFAULT_INTERVAL_MINUTES.toString()) }
    var cloudStatus by remember { mutableStateOf("") }
    var reporting by remember { mutableStateOf(false) }
    var proxyUrl by remember { mutableStateOf("") }
    var saveStatus by remember { mutableStateOf("") }
    var backupStatus by remember { mutableStateOf("") }
    var restoring by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }

    val backupExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            backupStatus = try {
                val text = BackupService.exportBackup(storage)
                context.contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                    ?: error("无法写入所选文件")
                "已导出（${text.length} 字符）。文件含明文令牌与凭据，请妥善保管。"
            } catch (error: Exception) {
                "导出失败：${error.message}"
            }
        }
    }

    val backupImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            restoring = true
            backupStatus = try {
                val text = context.contentResolver.openInputStream(uri)?.use {
                    String(it.readBytes(), Charsets.UTF_8)
                } ?: error("无法读取所选文件")
                val backup = BackupService.parse(text)
                val report = BackupService.applyBackup(storage, backup)
                buildString {
                    append("已导入：账号 ${report.accounts}、Key ${report.keys}、Provider ${report.providerConfigs}、")
                    append("模型映射 ${report.bindings}、设置 ${report.settings}；跳过重复 ${report.skipped}。")
                }
            } catch (error: Exception) {
                "导入失败：${error.message}"
            }
            restoring = false
            version++
        }
    }

    LaunchedEffect(version) {
        port = storage.setting(GatewaySettingKeys.PORT, "3065")
        allowLan = storage.setting(GatewaySettingKeys.ALLOW_LAN, "false").toBoolean()
        autoStart = storage.setting(GatewaySettingKeys.AUTO_START, "false").toBoolean()
        keepalive = storage.setting(GatewaySettingKeys.KEEPALIVE_SECONDS, "15")
        retention = storage.setting(GatewaySettingKeys.LOG_RETENTION_DAYS, "30")
        cloudEnabled = storage.setting(GatewaySettingKeys.CLOUD_REPORT_ENABLED, "false").toBoolean()
        cloudUrl = storage.setting(GatewaySettingKeys.CLOUD_REPORT_URL, "")
        cloudToken = storage.setting(GatewaySettingKeys.CLOUD_REPORT_TOKEN, "")
        cloudInterval = storage.setting(
            GatewaySettingKeys.CLOUD_REPORT_INTERVAL_MINUTES,
            UsageReporter.DEFAULT_INTERVAL_MINUTES.toString(),
        )
        proxyUrl = storage.setting(GatewaySettingKeys.UPSTREAM_PROXY_URL, "")
        val lastAt = storage.setting(GatewaySettingKeys.CLOUD_REPORT_LAST_AT, "")
        val lastResult = storage.setting(GatewaySettingKeys.CLOUD_REPORT_LAST_RESULT, "")
        cloudStatus = buildString {
            if (lastResult.isNotBlank()) append(lastResult)
            if (lastAt.isNotBlank()) {
                if (isNotEmpty()) append("；")
                append("上次成功 ")
                append(java.time.Instant.ofEpochMilli(lastAt.toLongOrNull() ?: 0).atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm")))
            }
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard(
            title = "服务",
            subtitle = if (status.running) "运行中：${displayHost(status.host)}:${status.port}" else "已停止",
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status.running) {
                    OutlinedButton(onClick = { GatewayForegroundService.stop(context) }) { Text("停止网关") }
                } else {
                    Button(onClick = { GatewayForegroundService.start(context) }) { Text("启动网关") }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val granted = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.POST_NOTIFICATIONS,
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!granted) {
                        OutlinedButton(onClick = {
                            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }) { Text("允许通知") }
                    }
                }
            }
            if (allowLan) {
                val ip = localIpv4(context)
                val effectivePort = if (status.port != 0) status.port else (port.toIntOrNull() ?: 3065)
                Text(
                    if (ip != null) "局域网地址：http://$ip:$effectivePort/v1" else "局域网访问已开启，但当前未连接 Wi-Fi",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "监听", subtitle = "修改后需重启网关生效") {
            OutlinedTextField(
                value = port,
                onValueChange = { port = it.filter { c -> c.isDigit() }.take(5) },
                label = { Text("端口（默认 3065）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("允许局域网访问", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "开启后监听 0.0.0.0，同一 Wi-Fi 的电脑可直连；仅在可信网络使用。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = allowLan, onCheckedChange = { allowLan = it })
            }
            OutlinedTextField(
                value = keepalive,
                onValueChange = { keepalive = it.filter { c -> c.isDigit() }.take(3) },
                label = { Text("SSE 心跳间隔（秒，0 关闭）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        SectionCard(title = "上游代理", subtitle = "网关访问上游与云端统计走这个出口；修改后需重启网关生效") {
            OutlinedTextField(
                value = proxyUrl,
                onValueChange = { proxyUrl = it.trim() },
                label = { Text("代理地址（如 http://host:1080 或 socks5h://host:1080，留空直连）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            val proxyError = if (proxyUrl.isBlank()) null else runCatching { UpstreamProxy.parse(proxyUrl) }.exceptionOrNull()
            Text(
                "支持 http / socks5 / socks5h；HTTP 代理可带账号密码（http://user:pass@host:port），"
                    + "SOCKS5 不支持账号密码，且域名交给代理远端解析（避免本机 DNS 污染）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (proxyError != null) {
                Text(
                    "地址有误：${proxyError.message}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }

        SectionCard(title = "后台与日志") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("开机自启")
                    Text(
                        "开机后自动拉起前台服务；部分系统需手动允许自启动。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = autoStart, onCheckedChange = { autoStart = it })
            }
            OutlinedTextField(
                value = retention,
                onValueChange = { retention = it.filter { c -> c.isDigit() }.take(3) },
                label = { Text("日志保留天数") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        SectionCard(
            title = "云端统计",
            subtitle = "把本地按天聚合的请求/Token 统计 POST 到你自己的采集端点（关闭则完全不上网）",
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("启用上报", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        "网关运行时按间隔自动上报，内容为最近 90 天的按天聚合快照（幂等）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = cloudEnabled, onCheckedChange = { cloudEnabled = it })
            }
            OutlinedTextField(
                value = cloudUrl,
                onValueChange = { cloudUrl = it.trim() },
                label = { Text("上报地址（https://…）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = cloudToken,
                onValueChange = { cloudToken = it.trim() },
                label = { Text("Bearer Token（可选）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = cloudInterval,
                onValueChange = { cloudInterval = it.filter { c -> c.isDigit() }.take(3) },
                label = { Text("上报间隔（分钟，默认 ${UsageReporter.DEFAULT_INTERVAL_MINUTES}）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !reporting,
                    onClick = {
                        reporting = true
                        scope.launch {
                            runCatching {
                                GatewaySettingKeys.run {
                                    storage.putSetting(CLOUD_REPORT_ENABLED, cloudEnabled.toString())
                                    storage.putSetting(CLOUD_REPORT_URL, cloudUrl)
                                    storage.putSetting(CLOUD_REPORT_TOKEN, cloudToken)
                                    storage.putSetting(CLOUD_REPORT_INTERVAL_MINUTES, (cloudInterval.toIntOrNull() ?: UsageReporter.DEFAULT_INTERVAL_MINUTES).toString())
                                }
                                UsageReporter(
                                    storage,
                                    defaultUpstreamHttp(runCatching { UpstreamProxy.parse(proxyUrl) }.getOrNull()),
                                ).reportNow()
                            }.onSuccess { cloudStatus = it.message }.onFailure {
                                cloudStatus = "上报失败：${it.message ?: it.javaClass.simpleName}"
                            }
                            reporting = false
                        }
                    },
                ) { Text(if (reporting) "上报中…" else "立即上报") }
                if (cloudStatus.isNotBlank()) {
                    Text(
                        cloudStatus,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                scope.launch {
                    val proxyError = if (proxyUrl.isBlank()) null else runCatching { UpstreamProxy.parse(proxyUrl) }.exceptionOrNull()
                    if (proxyError != null) {
                        saveStatus = "未保存：上游代理地址无效（${proxyError.message}）"
                        return@launch
                    }
                    storage.putSetting(GatewaySettingKeys.PORT, (port.toIntOrNull() ?: 3065).toString())
                    storage.putSetting(GatewaySettingKeys.ALLOW_LAN, allowLan.toString())
                    storage.putSetting(GatewaySettingKeys.AUTO_START, autoStart.toString())
                    storage.putSetting(GatewaySettingKeys.KEEPALIVE_SECONDS, (keepalive.toIntOrNull() ?: 15).toString())
                    storage.putSetting(GatewaySettingKeys.LOG_RETENTION_DAYS, (retention.toIntOrNull() ?: 30).toString())
                    storage.putSetting(GatewaySettingKeys.UPSTREAM_PROXY_URL, proxyUrl)
                    storage.putSetting(GatewaySettingKeys.CLOUD_REPORT_ENABLED, cloudEnabled.toString())
                    storage.putSetting(GatewaySettingKeys.CLOUD_REPORT_URL, cloudUrl)
                    storage.putSetting(GatewaySettingKeys.CLOUD_REPORT_TOKEN, cloudToken)
                    storage.putSetting(
                        GatewaySettingKeys.CLOUD_REPORT_INTERVAL_MINUTES,
                        (cloudInterval.toIntOrNull() ?: UsageReporter.DEFAULT_INTERVAL_MINUTES).toString(),
                    )
                    saveStatus = if (GatewayStatus.state.value.running) "已保存；重启网关后代理生效" else "已保存"
                    version++
                }
            }) { Text("保存设置") }
            TextButton(onClick = { version++ }) { Text("重新读取") }
        }
        if (saveStatus.isNotBlank()) {
            Text(
                saveStatus,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "备份与恢复") {
            Text(
                "导出账号（含凭据）、网关 Key（含明文令牌）、Provider 配置、模型映射与关键设置到一份 JSON 文件；"
                    + "导入时账号/Key 按名称或令牌去重，已存在的不会覆盖。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { backupExport.launch("agent2api-backup.json") }) { Text("导出备份") }
                OutlinedButton(enabled = !restoring, onClick = { backupImport.launch(arrayOf("application/json", "text/plain", "*/*")) }) {
                    Text(if (restoring) "导入中…" else "导入备份")
                }
            }
            if (backupStatus.isNotBlank()) {
                Text(
                    backupStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        SectionCard(title = "说明") {
            Text(
                "网关仅在 App 进程内运行；被系统回收后若自启开启会尝试恢复。"
                    + "提供商插件（WASM）可直接在「插件」页安装并运行；"
                    + "哪些插件能完整使用，见仓库 docs/plugin-support.md。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
