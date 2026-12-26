package com.agent2api.ui

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.wifi.WifiManager
import androidx.core.content.FileProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agent2api.data.store.RequestDailyEntity
import com.agent2api.data.store.RequestLogEntity
import com.agent2api.data.store.GatewayStorage
import com.agent2api.service.GatewayForegroundService
import com.agent2api.service.GatewayStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
fun DashboardScreen() {
    val context = LocalContext.current
    val storage = rememberStorage()
    val status by GatewayStatus.state.collectAsStateWithLifecycle()
    var today by remember { mutableStateOf<RequestDailyEntity?>(null) }
    var recent by remember { mutableStateOf<List<RequestLogEntity>>(emptyList()) }
    var days by remember { mutableStateOf<List<RequestDailyEntity>>(emptyList()) }
    var month by remember { mutableStateOf<List<RequestDailyEntity>>(emptyList()) }
    var year by remember { mutableStateOf<List<RequestDailyEntity>>(emptyList()) }
    var modelRows by remember { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }
    var providerRows by remember { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }
    var accountRows by remember { mutableStateOf<List<Pair<String, Int>>>(emptyList()) }
    var exportResult by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }

    LaunchedEffect(version, status.running) {
        today = storage.dailyStats(1).firstOrNull()
        days = storage.dailyStats(7).sortedBy { it.day }
        month = storage.dailyStats(30)
        year = storage.dailyStats(365)
        recent = storage.recentLogs(10)
        val logs = storage.recentLogs(200).filter { it.success && it.totalTokens > 0 }
        modelRows = logs.groupBy { it.model }
            .map { (model, rows) -> model.ifBlank { "未知模型" } to rows.sumOf { it.totalTokens } }
            .sortedByDescending { it.second }
            .take(5)
        providerRows = logs.groupBy { it.provider }
            .map { (provider, rows) -> provider.ifBlank { "自定义上游" } to rows.sumOf { it.totalTokens } }
            .sortedByDescending { it.second }
            .take(5)
        val names = runCatching { storage.listAccounts().associate { it.id to it.name } }.getOrDefault(emptyMap())
        accountRows = logs.filter { it.accountId > 0 }
            .groupBy { it.accountId }
            .map { (id, rows) -> (names[id] ?: "账号 #$id") to rows.sumOf { it.totalTokens } }
            .sortedByDescending { it.second }
            .take(5)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SectionCard(
            title = if (status.running) "网关运行中" else "网关已停止",
            subtitle = if (status.running) "监听 ${displayHost(status.host)}:${status.port}" else "启动后可在本机客户端调用 /v1 接口",
            trailing = { Badge(if (status.running) "运行中" else "已停止", positive = status.running) },
        ) {
            if (status.error != null) {
                Text(status.error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status.running) {
                    OutlinedButton(onClick = { GatewayForegroundService.stop(context) }) { Text("停止") }
                } else {
                    Button(onClick = { GatewayForegroundService.start(context) }) { Text("启动") }
                }
                OutlinedButton(onClick = { version++ }) { Text("刷新") }
            }
            KeyValueRow("OpenAI 兼容地址", baseUrl(status.host, status.port, "/v1"), mono = true)
            KeyValueRow("Anthropic 兼容地址", baseUrl(status.host, status.port, ""), mono = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    copyToClipboard(context, "OpenAI Base URL", baseUrl(status.host, status.port, "/v1"))
                }) { Text("复制 OpenAI 地址") }
                OutlinedButton(onClick = {
                    copyToClipboard(context, "Anthropic Base URL", baseUrl(status.host, status.port, ""))
                }) { Text("复制 Anthropic 地址") }
            }
            Text(
                "客户端里把 Base URL 指向上面的地址，API Key 填「API 密钥」页创建的值。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        SectionCard(title = "今日用量") {
            KeyValueRow("请求数", (today?.requests ?: 0).toString())
            KeyValueRow("成功", (today?.success ?: 0).toString())
            KeyValueRow("输入 tokens", (today?.promptTokens ?: 0).toString())
            KeyValueRow("输出 tokens", (today?.completionTokens ?: 0).toString())
            KeyValueRow("缓存命中 tokens", (today?.cacheReadTokens ?: 0).toString())
            KeyValueRow("缓存命中率", cacheHitRate(today?.cacheReadTokens ?: 0, today?.promptTokens ?: 0))
        }

        if (days.isNotEmpty()) {
            SectionCard(title = "近 7 天趋势", subtitle = "按天请求数（最高 = 本地最大值）") {
                val peak = (days.maxOfOrNull { it.requests } ?: 1).coerceAtLeast(1)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.Bottom,
                ) {
                    days.forEach { day ->
                        Column(
                            modifier = Modifier.weight(1f),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height((6 + (64 * day.requests / peak)).toInt().dp)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.8f)),
                            )
                            Text(
                                dayLabel(day.day),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(day.requests.toString(), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }

        if (month.isNotEmpty()) {
            val requests = month.sumOf { it.requests }
            val cacheRead = month.sumOf { it.cacheReadTokens }
            val prompt = month.sumOf { it.promptTokens }
            SectionCard(title = "近 30 天汇总", subtitle = "口径同桌面：命中率 = 缓存读取 / 输入 tokens") {
                KeyValueRow("请求数", requests.toString())
                KeyValueRow("成功率", if (requests > 0) "%.1f%%".format(Locale.US, month.sumOf { it.success } * 100.0 / requests) else "—")
                KeyValueRow("输入 tokens", prompt.toString())
                KeyValueRow("输出 tokens", month.sumOf { it.completionTokens }.toString())
                KeyValueRow("总 tokens", month.sumOf { it.totalTokens }.toString())
                KeyValueRow("缓存命中 tokens", cacheRead.toString())
                KeyValueRow("缓存命中率", cacheHitRate(cacheRead, prompt))
            }
        }

        if (year.isNotEmpty()) {
            SectionCard(title = "近一年请求热力图", subtitle = "每格一天，按当日请求数分成 4 档") {
                RequestHeatmap(year)
            }
        }

        if (modelRows.isNotEmpty() || providerRows.isNotEmpty() || accountRows.isNotEmpty()) {
            SectionCard(title = "用量分布", subtitle = "近 200 条成功请求") {
                Text("按模型", style = MaterialTheme.typography.labelMedium)
                modelRows.forEach { (model, tokens) ->
                    KeyValueRow(model, "$tokens tokens")
                }
                Text("按上游", style = MaterialTheme.typography.labelMedium)
                providerRows.forEach { (provider, tokens) ->
                    KeyValueRow(provider, "$tokens tokens")
                }
                if (accountRows.isNotEmpty()) {
                    Text("按账号", style = MaterialTheme.typography.labelMedium)
                    accountRows.forEach { (name, tokens) ->
                        KeyValueRow(name, "$tokens tokens")
                    }
                }
            }
        }

        SectionCard(
            title = "报表导出",
            subtitle = exportResult ?: "请求明细（最近 1000 条）+ 近 30 天汇总，导出为 CSV",
        ) {
            OutlinedButton(
                onClick = {
                    scope.launch {
                        exportResult = runCatching { exportReports(context, storage) }
                            .fold(
                                onSuccess = { path -> "已导出：$path" },
                                onFailure = { error -> "导出失败：${error.message ?: error::class.simpleName}" },
                            )
                    }
                },
            ) { Text("导出 CSV") }
        }

        SectionCard(title = "最近请求", subtitle = if (recent.isEmpty()) "还没有请求记录" else "最新 ${recent.size} 条") {
            recent.forEach { log ->
                Row(Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${log.model} · ${log.protocol}",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        Text(
                            "${formatTimestamp(log.tsMs)} · ${log.totalTokens} tokens · ${log.durationMs}ms",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (!log.success) {
                            Text(
                                log.errorMessage ?: "失败",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Badge(if (log.success) "OK" else "${log.status}", positive = log.success)
                }
            }
        }
    }
}

fun displayHost(host: String): String = if (host == "0.0.0.0") "0.0.0.0" else host

/** `2025-12-19` → `12-19`，图表横轴用短标签。 */
fun dayLabel(day: String): String = if (day.length >= 10) day.substring(5) else day

/** 导出请求明细与日汇总为 CSV，写到应用外部目录并用系统分享面板打开。 */
suspend fun exportReports(context: Context, storage: GatewayStorage): String {
    val dir = context.getExternalFilesDir("exports") ?: error("无法创建导出目录")
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val file = File(dir, "agent2api-report-$stamp.csv")
    val logs = storage.recentLogs(1000)
    val days = storage.dailyStats(30)
    file.bufferedWriter().use { writer ->
        writer.appendLine("时间,协议,模型,上游,账号,流式,成功,状态,输入tokens,输出tokens,总tokens,缓存读取tokens,缓存写入tokens,耗时ms,错误")
        logs.forEach { log ->
            writer.appendLine(
                listOf(
                    csvIso(log.tsMs),
                    csvCell(log.protocol),
                    csvCell(log.model),
                    csvCell(log.provider),
                    log.accountId.toString(),
                    log.stream.toString(),
                    log.success.toString(),
                    log.status.toString(),
                    log.promptTokens.toString(),
                    log.completionTokens.toString(),
                    log.totalTokens.toString(),
                    log.cacheReadTokens.toString(),
                    log.cacheCreationTokens.toString(),
                    log.durationMs.toString(),
                    csvCell(log.errorMessage ?: ""),
                ).joinToString(","),
            )
        }
        writer.appendLine()
        writer.appendLine("汇总日期,请求数,成功,输入tokens,输出tokens,总tokens,缓存读取tokens,缓存写入tokens")
        days.forEach { day ->
            writer.appendLine(
                listOf(
                    day.day, day.requests, day.success, day.promptTokens, day.completionTokens, day.totalTokens,
                    day.cacheReadTokens, day.cacheCreationTokens,
                )
                    .joinToString(","),
            )
        }
    }
    val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file)
    val share = Intent(Intent.ACTION_SEND).apply {
        type = "text/csv"
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(
        Intent.createChooser(share, "导出报表").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
    return file.absolutePath
}

private fun csvIso(tsMs: Long): String =
    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(tsMs))

private fun csvCell(value: String): String =
    if (value.any { it == ',' || it == '"' || it == '\n' }) "\"" + value.replace("\"", "\"\"") + "\"" else value

fun baseUrl(host: String, port: Int, suffix: String): String {
    val effective = if (host == "0.0.0.0") "127.0.0.1" else host
    val portPart = if (port == 0) "" else ":$port"
    return "http://$effective$portPart$suffix"
}

@Suppress("DEPRECATION")
fun localIpv4(context: Context): String? {
    val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
    val ip = wifi.connectionInfo?.ipAddress ?: return null
    if (ip == 0) return null
    return "${ip and 0xff}.${ip shr 8 and 0xff}.${ip shr 16 and 0xff}.${ip shr 24 and 0xff}"
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    manager.setPrimaryClip(ClipData.newPlainText(label, text))
}
