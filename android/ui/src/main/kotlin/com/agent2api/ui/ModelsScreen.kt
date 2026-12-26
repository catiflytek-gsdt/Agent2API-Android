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
import androidx.compose.ui.unit.dp
import com.agent2api.core.GatewaySettingKeys
import com.agent2api.core.ModelBinding
import com.agent2api.provider.openai.OpenAiCompatProvider
import kotlinx.coroutines.launch

@Composable
fun ModelsScreen() {
    val storage = rememberStorage()
    val scope = rememberCoroutineScope()
    var bindings by remember { mutableStateOf<List<ModelBinding>>(emptyList()) }
    var defaultModel by remember { mutableStateOf("") }
    var version by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }

    LaunchedEffect(version) {
        storage.refresh()
        bindings = storage.listModelBindings().sortedWith(compareBy({ it.model }, { it.priority }))
        defaultModel = storage.setting(GatewaySettingKeys.DEFAULT_MODEL, "")
    }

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
            Text("模型映射（${bindings.size}）", style = MaterialTheme.typography.titleMedium)
            Column(Modifier.weight(1f)) {}
            OutlinedButton(onClick = { adding = true }) { Text("添加") }
        }

        LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            itemsIndexed(bindings) { index, binding ->
                SectionCard(
                    title = binding.model,
                    subtitle = "→ ${binding.provider} / ${binding.upstreamModel} · 优先级 ${binding.priority}",
                    trailing = { Badge(if (binding.enabled) "启用" else "停用", positive = binding.enabled) },
                ) {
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

    if (adding) {
        BindingDialog(
            existing = bindings.map { it.model }.toSet(),
            onDismiss = { adding = false },
            onSave = { binding ->
                scope.launch {
                    storage.replaceModelBindings(bindings + binding)
                    adding = false
                    version++
                }
            },
        )
    }
}

@Composable
private fun BindingDialog(
    existing: Set<String>,
    onDismiss: () -> Unit,
    onSave: (ModelBinding) -> Unit,
) {
    var model by remember { mutableStateOf("") }
    var upstream by remember { mutableStateOf("") }
    var priority by remember { mutableStateOf("0") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加模型映射") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it; error = null },
                    label = { Text("对外模型名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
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
                    label = { Text("优先级") },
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
                val name = model.trim()
                when {
                    name.isBlank() -> error = "模型名不能为空"
                    existing.contains(name) -> error = "模型 $name 已存在"
                    else -> onSave(
                        ModelBinding(
                            model = name,
                            provider = OpenAiCompatProvider.ID,
                            upstreamModel = upstream.trim().ifBlank { name },
                            priority = priority.toIntOrNull() ?: 0,
                        ),
                    )
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
