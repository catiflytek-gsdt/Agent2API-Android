package com.agent2api.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.agent2api.http.ApiKeyRecord
import kotlinx.coroutines.launch

private const val DAY_MS = 24L * 60 * 60 * 1000

/** 近 200 条请求按网关 Key 汇总（迁移前的历史记录 apiKeyId=0，忽略）。 */
private fun usageByKey(logs: List<com.agent2api.data.store.RequestLogEntity>): Map<Long, ModelUsage> =
    logs.filter { it.apiKeyId > 0 }
        .groupBy { it.apiKeyId }
        .mapValues { (_, rows) ->
            ModelUsage(
                requests = rows.size,
                successes = rows.count { it.success },
                tokens = rows.sumOf { it.totalTokens },
            )
        }

@Composable
fun KeysScreen() {
    val storage = rememberStorage()
    val scope = rememberCoroutineScope()
    var keys by remember { mutableStateOf<List<ApiKeyRecord>>(emptyList()) }
    var keyUsage by remember { mutableStateOf<Map<Long, ModelUsage>>(emptyMap()) }
    var lastUsed by remember { mutableStateOf<Map<Long, Long>>(emptyMap()) }
    var version by remember { mutableIntStateOf(0) }
    var creating by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ApiKeyRecord?>(null) }
    var revealed by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(version) {
        runCatching { storage.refresh() }
            .onFailure { error = "读取失败：${it.message ?: it.javaClass.simpleName}" }
        keys = storage.listApiKeys()
        val logs = storage.recentLogs(200)
        keyUsage = usageByKey(logs)
        lastUsed = logs.filter { it.apiKeyId > 0 }
            .groupBy { it.apiKeyId }
            .mapValues { (_, rows) -> rows.maxOf { it.tsMs } }
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        SectionCard(
            title = "网关 API Key",
            subtitle = "客户端调用时放在 Authorization: Bearer 或 x-api-key 里",
            trailing = { OutlinedButton(onClick = { creating = true }) { Text("新建") } },
        ) {
            Text(
                "Key 只在创建时完整展示一次，之后只保留预览。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        LazyColumn(Modifier.weight(1f).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(keys, key = { it.id }) { key ->
                SectionCard(
                    title = key.name.ifBlank { "未命名 Key" },
                    subtitle = buildString {
                        append(shortenKey(key.key))
                        append(" · ")
                        append(
                            when {
                                key.scopeModels == null -> "全部模型"
                                key.scopeModels!!.isEmpty() -> "禁止所有模型"
                                else -> key.scopeModels!!.joinToString(", ")
                            },
                        )
                        append(" · ")
                        append(key.expiresAt?.let { "到期 ${formatTimestamp(it)}" } ?: "永不过期")
                    },
                    trailing = { Badge(if (key.enabled) "启用" else "停用", positive = key.enabled) },
                ) {
                    val stats = keyUsage[key.id]
                    if (stats != null) {
                        Text(
                            "近 200 条请求：${stats.requests} 次 · ${stats.tokens} tokens · 成功率 ${stats.successRate}%",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            "近 200 条请求里还没有用这把 Key 的调用",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        lastUsed[key.id]?.let { "最近使用：${formatTimestamp(it)}" } ?: "尚未使用",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(
                            checked = key.enabled,
                            onCheckedChange = { enabled ->
                                scope.launch {
                                    runCatching { storage.setApiKeyEnabled(key.id, enabled) }
                                        .onSuccess {
                                            error = null
                                            version++
                                        }
                                        .onFailure { error = "切换失败：${it.message ?: it.javaClass.simpleName}" }
                                }
                            },
                        )
                        TextButton(onClick = { editing = key }) { Text("编辑") }
                        TextButton(onClick = {
                            scope.launch {
                                runCatching { storage.deleteApiKey(key.id) }
                                    .onSuccess {
                                        error = null
                                        version++
                                    }
                                    .onFailure { error = "删除失败：${it.message ?: it.javaClass.simpleName}" }
                            }
                        }) { Text("删除") }
                    }
                }
            }
        }
    }

    if (creating) {
        CreateKeyDialog(
            onDismiss = { creating = false },
            onCreate = { name, scopeText, days ->
                scope.launch {
                    val models = scopeText.split(',', '，')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    runCatching {
                        storage.createApiKey(
                            name = name.ifBlank { "key-${keys.size + 1}" },
                            scopeModels = if (models.isEmpty()) null else models,
                            expiresAt = days?.let { System.currentTimeMillis() + it * DAY_MS },
                        )
                    }.onSuccess { plaintext ->
                        error = null
                        creating = false
                        revealed = plaintext
                        version++
                    }.onFailure {
                        error = "创建失败：${it.message ?: it.javaClass.simpleName}"
                    }
                }
            },
        )
    }

    editing?.let { key ->
        EditKeyDialog(
            key = key,
            onDismiss = { editing = null },
            onSave = { name, scopeText, days ->
                scope.launch {
                    val models = scopeText.split(',', '，')
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                    val expiresAt = when {
                        days == null -> key.expiresAt
                        days == 0L -> null
                        else -> System.currentTimeMillis() + days * DAY_MS
                    }
                    runCatching {
                        storage.updateApiKey(
                            id = key.id,
                            name = name.ifBlank { key.name },
                            scopeModels = if (models.isEmpty()) null else models,
                            expiresAt = expiresAt,
                        )
                    }.onSuccess {
                        error = null
                        editing = null
                        version++
                    }.onFailure {
                        error = "保存失败：${it.message ?: it.javaClass.simpleName}"
                    }
                }
            },
        )
    }

    revealed?.let { plaintext ->
        val clipboard = LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { revealed = null },
            title = { Text("Key 已创建") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "请立刻复制保存，此后再也无法查看完整内容。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(plaintext, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clipboard.setText(AnnotatedString(plaintext))
                    revealed = null
                }) { Text("复制并关闭") }
            },
            dismissButton = { TextButton(onClick = { revealed = null }) { Text("关闭") } },
        )
    }
}

@Composable
private fun CreateKeyDialog(
    onDismiss: () -> Unit,
    onCreate: (name: String, scopeText: String, days: Long?) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var scopeText by remember { mutableStateOf("") }
    var days by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新建网关 Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = scopeText,
                    onValueChange = { scopeText = it },
                    label = { Text("允许的模型（逗号分隔，留空=全部）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = days,
                    onValueChange = { days = it.filter { c -> c.isDigit() }.take(4) },
                    label = { Text("有效天数（留空=永不过期）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onCreate(name.trim(), scopeText, days.toLongOrNull()?.takeIf { it > 0 })
            }) { Text("创建") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun EditKeyDialog(
    key: ApiKeyRecord,
    onDismiss: () -> Unit,
    onSave: (name: String, scopeText: String, days: Long?) -> Unit,
) {
    var name by remember { mutableStateOf(key.name) }
    var scopeText by remember { mutableStateOf(key.scopeModels?.joinToString(", ").orEmpty()) }
    var days by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑网关 Key") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = scopeText,
                    onValueChange = { scopeText = it },
                    label = { Text("允许的模型（逗号分隔，留空=全部）") },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = days,
                    onValueChange = { days = it.filter { c -> c.isDigit() }.take(4) },
                    label = { Text("重置有效期（天，留空=不变，0=永不过期）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "当前到期：" + (key.expiresAt?.let { formatTimestamp(it) } ?: "永不过期"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(name.trim(), scopeText, days.toLongOrNull()?.takeIf { it >= 0 })
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
