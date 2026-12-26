package com.agent2api.ui

import android.content.Context
import android.net.wifi.WifiManager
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agent2api.data.store.RequestDailyEntity
import com.agent2api.data.store.RequestLogEntity
import com.agent2api.service.GatewayForegroundService
import com.agent2api.service.GatewayStatus

@Composable
fun DashboardScreen() {
    val context = LocalContext.current
    val storage = rememberStorage()
    val status by GatewayStatus.state.collectAsStateWithLifecycle()
    var today by remember { mutableStateOf<RequestDailyEntity?>(null) }
    var recent by remember { mutableStateOf<List<RequestLogEntity>>(emptyList()) }
    var version by remember { mutableIntStateOf(0) }

    LaunchedEffect(version, status.running) {
        today = storage.dailyStats(1).firstOrNull()
        recent = storage.recentLogs(10)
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
