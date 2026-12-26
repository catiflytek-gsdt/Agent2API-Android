package com.agent2api.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import com.agent2api.data.store.RequestDailyEntity
import com.agent2api.data.store.RequestLogEntity
import kotlinx.coroutines.launch

@Composable
fun LogsScreen() {
    val storage = rememberStorage()
    var logs by remember { mutableStateOf<List<RequestLogEntity>>(emptyList()) }
    var daily by remember { mutableStateOf<List<RequestDailyEntity>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var onlyFailed by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf<Set<Long>>(emptySet()) }
    var confirmClear by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }

    LaunchedEffect(version) {
        logs = storage.recentLogs(200)
        daily = storage.dailyStats(7)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        SectionCard(
            title = "近 7 天",
            subtitle = "点击刷新读取最新日志（服务运行中持续写入）",
            trailing = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { version++ }) { Text("刷新") }
                    TextButton(onClick = { confirmClear = true }) { Text("清空日志") }
                }
            },
        ) {
            if (daily.isEmpty()) {
                Text("暂无统计", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            daily.forEach { day ->
                KeyValueRow(
                    day.day,
                    "${day.requests} 次 / ${day.success} 成功 / ${day.totalTokens} tokens",
                )
            }
        }

        if (confirmClear) {
            AlertDialog(
                onDismissRequest = { confirmClear = false },
                title = { Text("清空请求日志？") },
                text = { Text("将删除本机保存的全部请求日志与按日统计，无法恢复。") },
                confirmButton = {
                    TextButton(onClick = {
                        confirmClear = false
                        scope.launch {
                            runCatching { storage.prune(System.currentTimeMillis() + 1_000, 0) }
                            version++
                        }
                    }) { Text("清空") }
                },
                dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            )
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("按模型 / 上游 / Key 过滤") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = onlyFailed,
                onClick = { onlyFailed = !onlyFailed },
                label = { Text("只看失败") },
            )
            FilterChip(
                selected = query.isNotBlank() || onlyFailed,
                onClick = {
                    query = ""
                    onlyFailed = false
                },
                label = { Text("清空筛选") },
            )
        }

        val visible = logs.filter { log ->
            val hit = query.isBlank() ||
                log.model.contains(query, ignoreCase = true) ||
                log.provider.contains(query, ignoreCase = true) ||
                log.apiKeyName.contains(query, ignoreCase = true)
            hit && (!onlyFailed || !log.success)
        }

        Text(
            "请求日志（${visible.size} / ${logs.size}）",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(vertical = 8.dp),
        )

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(visible, key = { it.id }) { log ->
                val open = log.id in expanded
                SectionCard(
                    title = "${log.model} · ${log.protocol}",
                    subtitle = buildString {
                        append(formatTimestamp(log.tsMs))
                        append(" · ")
                        append(log.provider)
                        append(" · 账号 ")
                        append(log.accountId)
                        if (log.apiKeyName.isNotBlank()) {
                            append(" · Key ")
                            append(log.apiKeyName)
                        }
                        append(" · ")
                        append(log.durationMs)
                        append("ms")
                    },
                    trailing = {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Badge(if (log.success) "OK" else "${log.status}", positive = log.success)
                            OutlinedButton(onClick = {
                                expanded = if (open) expanded - log.id else expanded + log.id
                            }) { Text(if (open) "收起" else "详情") }
                        }
                    },
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "tokens ${log.promptTokens}/${log.completionTokens}（共 ${log.totalTokens}）· 尝试 ${log.attempts} 次",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!log.success) {
                        Text(
                            "${log.errorType ?: "error"}: ${log.errorMessage.orEmpty()}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (open) {
                        KeyValueRow("请求 ID", log.requestId)
                        KeyValueRow("协议", if (log.stream) "${log.protocol}（流式）" else log.protocol)
                        KeyValueRow("上游 / 账号", "${log.provider} / #${log.accountId}")
                        KeyValueRow("网关 Key", if (log.apiKeyName.isBlank()) "#${log.apiKeyId}" else "${log.apiKeyName}（#${log.apiKeyId}）")
                        KeyValueRow("状态码 / 尝试", "${log.status} / ${log.attempts} 次")
                        KeyValueRow("tokens", "输入 ${log.promptTokens} · 输出 ${log.completionTokens} · 合计 ${log.totalTokens}")
                        KeyValueRow("耗时", "${log.durationMs}ms")
                        KeyValueRow("时间", formatTimestamp(log.tsMs))
                        if (log.errorType != null) {
                            KeyValueRow("错误类型", log.errorType ?: "")
                        }
                        if (!log.errorMessage.isNullOrBlank()) {
                            KeyValueRow("错误详情", log.errorMessage.orEmpty())
                        }
                    }
                }
            }
        }
    }
}
