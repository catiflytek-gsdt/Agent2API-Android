package com.agent2api.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agent2api.core.GatewaySettingKeys
import com.agent2api.core.ModelBinding
import com.agent2api.core.ModelBindingRules
import com.agent2api.data.store.RequestLogEntity
import com.agent2api.provider.openai.OpenAiCompatProvider
import com.agent2api.service.GatewayRuntime
import com.agent2api.service.ModelSync
import kotlinx.coroutines.launch

/** 近 200 条请求里某个模型的用量概况（首页/模型页共用口径）。 */
data class ModelUsage(val requests: Int, val successes: Int, val tokens: Int) {
    val successRate: Int get() = if (requests == 0) 0 else successes * 100 / requests
}

/** 模型映射对话框的状态；[index] 为空表示新增。 */
private data class BindingDialogState(val index: Int?, val initial: ModelBinding?)

@Composable
fun ModelsScreen() {
    val storage = rememberStorage()
    val scope = rememberCoroutineScope()
    val pluginProviders by GatewayRuntime.plugins().providers.collectAsState()
    var bindings by remember { mutableStateOf<List<ModelBinding>>(emptyList()) }
    var defaultModel by remember { mutableStateOf("") }
    var usage by remember { mutableStateOf<Map<String, ModelUsage>>(emptyMap()) }
    var version by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf<BindingDialogState?>(null) }
    var syncMessage by remember { mutableStateOf<String?>(null) }

    // 可选提供商：插件提供商 + 已建的自定义上游 + 内置 OpenAI 兼容。
    val providerOptions = remember(pluginProviders, bindings, version) {
        runCatching { storage.all().map { it.providerId } }.getOrDefault(emptyList())
            .let { configured ->
                (pluginProviders.map { it.id } + configured + OpenAiCompatProvider.ID).distinct().sorted()
            }
    }

    LaunchedEffect(version) {
        storage.refresh()
        bindings = storage.listModelBindings().sortedWith(compareBy({ it.model }, { it.priority }))
        defaultModel = storage.setting(GatewaySettingKeys.DEFAULT_MODEL, "")
        usage = usageOf(storage.recentLogs(200))
    }

    val chains = remember(bindings) { ModelBindingRules.failoverOrder(bindings) }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        SectionCard(
            title = "默认模型",
            subtitle = "请求体未带 model 时使用；留空则返回 400 model_required",
        ) {
            OutlinedTextField(
                value = defaultModel,
                onValueChange = { defaultModel = it },
                label = { Text("model") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    scope.launch {
                        storage.setDefaultModel(defaultModel.trim().ifBlank { null })
                        version++
                    }
                }) { Text("保存") }
                OutlinedButton(onClick = { version++ }) { Text("刷新") }
            }
        }

        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("模型映射（${bindings.size}）", style = MaterialTheme.typography.titleMedium)
                Text(
                    "对外名可挂在任意提供商上；同一对外名多条候选按优先级做故障转移",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(onClick = { dialog = BindingDialogState(index = null, initial = null) }) { Text("添加") }
            OutlinedButton(
                onClick = {
                    scope.launch {
                        val outcome = ModelSync.run(storage, GatewayRuntime.plugins())
                        syncMessage = buildString {
                            append("发现 ${outcome.discovered} 个模型")
                            if (outcome.added > 0) append("，新增 ${outcome.added} 条映射")
                            if (outcome.providers.isNotEmpty()) append("（${outcome.providers.joinToString(", ")}）")
                            if (outcome.errors.isNotEmpty()) append("；失败：${outcome.errors.joinToString("；")}")
                        }
                        version++
                    }
                },
            ) { Text("同步模型") }
        }

        syncMessage?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(bindings) { index, binding ->
                val chain = chains[binding.model].orEmpty()
                val position = chain.indexOfFirst { it === binding }.let { if (it < 0) 0 else it + 1 }
                SectionCard(
                    title = binding.model,
                    subtitle = "→ ${binding.provider} / ${binding.upstreamModel} · 优先级 ${binding.priority}" +
                        if (chain.size > 1) " · 候选 $position/${chain.size}" else "",
                    trailing = { Badge(if (binding.enabled) "启用" else "停用", positive = binding.enabled) },
                ) {
                    usage[binding.model]?.let { stats ->
                        Text(
                            "近 200 条请求：${stats.requests} 次 · ${stats.tokens} tokens · 成功率 ${stats.successRate}%",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Switch(
                            checked = binding.enabled,
                            onCheckedChange = { enabled ->
                                scope.launch {
                                    storage.replaceModelBindings(
                                        bindings.mapIndexed { i, item ->
                                            if (i == index) item.copy(enabled = enabled) else item
                                        },
                                    )
                                    version++
                                }
                            },
                        )
                        TextButton(onClick = { dialog = BindingDialogState(index = index, initial = binding) }) {
                            Text("编辑")
                        }
                        TextButton(onClick = {
                            scope.launch {
                                storage.replaceModelBindings(bindings.filterIndexed { i, _ -> i != index })
                                version++
                            }
                        }) { Text("删除") }
                    }
                }
            }
        }
    }

    dialog?.let { state ->
        BindingDialog(
            existing = bindings.filterIndexed { i, _ -> i != state.index },
            providerOptions = providerOptions,
            initial = state.initial,
            onDismiss = { dialog = null },
            onSave = { binding ->
                scope.launch {
                    val next = if (state.index == null) bindings + binding
                    else bindings.mapIndexed { i, item -> if (i == state.index) binding else item }
                    storage.replaceModelBindings(next)
                    dialog = null
                    version++
                }
            },
        )
    }
}

private fun usageOf(logs: List<RequestLogEntity>): Map<String, ModelUsage> =
    logs.groupBy { it.model }
        .mapValues { (_, rows) ->
            ModelUsage(
                requests = rows.size,
                successes = rows.count { it.success },
                tokens = rows.sumOf { it.totalTokens },
            )
        }

@Composable
private fun BindingDialog(
    existing: List<ModelBinding>,
    providerOptions: List<String>,
    initial: ModelBinding?,
    onDismiss: () -> Unit,
    onSave: (ModelBinding) -> Unit,
) {
    var model by remember { mutableStateOf(initial?.model.orEmpty()) }
    var upstream by remember { mutableStateOf(initial?.upstreamModel.orEmpty()) }
    var priority by remember { mutableStateOf((initial?.priority ?: 0).toString()) }
    var provider by remember {
        mutableStateOf(initial?.provider ?: providerOptions.firstOrNull() ?: OpenAiCompatProvider.ID)
    }
    var providerMenu by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "添加模型映射" else "编辑模型映射") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it; error = null },
                    label = { Text("对外模型名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = { providerMenu = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(provider, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text("选择", style = MaterialTheme.typography.bodySmall)
                }
                DropdownMenu(expanded = providerMenu, onDismissRequest = { providerMenu = false }) {
                    providerOptions.forEach { id ->
                        DropdownMenuItem(
                            text = { Text(id) },
                            onClick = { provider = id; providerMenu = false; error = null },
                        )
                    }
                }
                OutlinedTextField(
                    value = upstream,
                    onValueChange = { upstream = it; error = null },
                    label = { Text("上游模型名（留空同名）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = priority,
                    onValueChange = { priority = it.filter { c -> c.isDigit() }.take(4) },
                    label = { Text("优先级（数字小的先试）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (error != null) {
                    Text(error!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val candidate = ModelBinding(
                    model = model.trim(),
                    provider = provider,
                    upstreamModel = upstream.trim().ifBlank { model.trim() },
                    priority = priority.toIntOrNull() ?: 0,
                )
                val conflict = ModelBindingRules.conflict(existing, candidate)
                if (conflict != null) error = conflict else onSave(candidate)
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
