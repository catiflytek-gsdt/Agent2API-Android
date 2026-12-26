package com.agent2api.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.agent2api.service.GatewayRuntime
import com.agent2api.service.plugin.PluginManager
import com.agent2api.service.plugin.PluginReleaseCatalog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 插件中心：安装官方提供商插件包（wasm32-unknown-unknown），安装后其 provider 立即出现在
 * 账号页的 Provider 列表里，请求由插件自行完成鉴权与上游转发。
 */
@Composable
fun PluginsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val manager = remember { GatewayRuntime.plugins() }
    val providers by manager.providers.collectAsState()

    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var version by remember { mutableIntStateOf(0) }
    var catalogOpen by remember { mutableStateOf(false) }
    var catalogBusy by remember { mutableStateOf(false) }
    var catalogError by remember { mutableStateOf<String?>(null) }
    var catalog by remember { mutableStateOf<List<PluginReleaseCatalog.WasmAsset>>(emptyList()) }
    var updates by remember { mutableStateOf<Map<String, PluginReleaseCatalog.WasmAsset>>(emptyMap()) }
    var updateBusy by remember { mutableStateOf(false) }

    LaunchedEffect(version) { manager.scan() }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = true
            message = null
            try {
                val temp = File(context.cacheDir, "plugin-pick-${System.currentTimeMillis()}.zip")
                withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        temp.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                val manifest = manager.install(temp)
                temp.delete()
                message = "已安装 ${manifest.name}（${manifest.providerCount} 个提供商）"
                version += 1
            } catch (error: Exception) {
                message = "安装失败：${error.message ?: error.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    val packs = providers.groupBy { it.packId }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            SectionCard(
                title = "安装插件包",
                subtitle = "官方发布包：agent2api-wasm-<id>-<ver>-wasm32-unknown-unknown.zip",
            ) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it.trim() },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("插件下载地址（zip）") },
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = {
                            scope.launch {
                                busy = true
                                message = null
                                try {
                                    val manifest = manager.installFromUrl(url)
                                    message = "已安装 ${manifest.name}（${manifest.providerCount} 个提供商）"
                                    version += 1
                                } catch (error: Exception) {
                                    message = "安装失败：${error.message ?: error.javaClass.simpleName}"
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        enabled = !busy && url.isNotBlank(),
                    ) { Text(if (busy) "安装中…" else "从 URL 安装") }
                    OutlinedButton(onClick = { picker.launch(arrayOf("application/zip", "*/*")) }, enabled = !busy) {
                        Text("选择本地 zip")
                    }
                    OutlinedButton(
                        enabled = !busy && !catalogBusy,
                        onClick = {
                            catalogOpen = true
                            catalogError = null
                            scope.launch {
                                catalogBusy = true
                                catalog = runCatching { withContext(Dispatchers.IO) { PluginReleaseCatalog.fetch() } }
                                    .onFailure { catalogError = "读取发布目录失败：${it.message ?: it.javaClass.simpleName}" }
                                    .getOrDefault(emptyList())
                                catalogBusy = false
                            }
                        },
                    ) { Text(if (catalogBusy) "读取中…" else "官方发布") }
                    OutlinedButton(
                        enabled = !busy && !updateBusy && packs.isNotEmpty(),
                        onClick = {
                            updateBusy = true
                            scope.launch {
                                val found = runCatching { withContext(Dispatchers.IO) { PluginReleaseCatalog.fetch() } }
                                    .getOrElse { emptyList() }
                                val latest = PluginReleaseCatalog.latestPerProvider(found)
                                val map = mutableMapOf<String, PluginReleaseCatalog.WasmAsset>()
                                packs.forEach { (packId, group) ->
                                    val providerId = packId.removePrefix("agent2api-wasm-")
                                    val asset = latest[providerId] ?: return@forEach
                                    if (PluginReleaseCatalog.isNewer(group.first().packVersion, asset.version)) map[packId] = asset
                                }
                                updates = map
                                message = if (found.isEmpty()) "读取发布目录失败，请检查网络" else if (map.isEmpty()) "已是最新版本" else "有 ${map.size} 个插件可更新"
                                updateBusy = false
                            }
                        },
                    ) { Text(if (updateBusy) "检查中…" else "检查更新") }
                }
                message?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
            }
        }

        if (packs.isEmpty()) {
            item {
                SectionCard(title = "尚未安装插件", subtitle = "安装后即可在账号页为对应提供商添加账号") {
                    Text(
                        "支持的提供商（节选）：trae、catpaw、qoder、cline-free、kiro、atomcode、accio、zcode、workbuddy、qwenwork …",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        items(packs.keys.toList(), key = { it }) { packId ->
            val group = packs.getValue(packId)
            SectionCard(
                title = group.first().packName,
                subtitle = "$packId · ${group.size} 个提供商",
                trailing = {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        updates[packId]?.let { asset ->
                            OutlinedButton(onClick = {
                                scope.launch {
                                    busy = true
                                    message = null
                                    try {
                                        manager.installFromUrl(asset.url)
                                        updates = updates - packId
                                        message = "已更新到 v${asset.version}"
                                        version += 1
                                    } catch (error: Exception) {
                                        message = "更新失败：${error.message ?: error.javaClass.simpleName}"
                                    } finally {
                                        busy = false
                                    }
                                }
                            }) { Text("更新 v${asset.version}") }
                        }
                        OutlinedButton(onClick = {
                            scope.launch {
                                manager.removePack(packId)
                                version += 1
                            }
                        }) { Text("删除") }
                    }
                },
            ) {
                group.forEach { provider ->
                    var status by remember(provider.id) { mutableStateOf<String?>(null) }
                    var reportOpen by remember(provider.id) { mutableStateOf(false) }
                    val report = remember(provider.id, provider.capabilities) {
                        PluginManager.capabilityInfo(provider.capabilities)
                    }
                    val blocked = report.filter { it.state != "supported" }
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(provider.label, style = MaterialTheme.typography.bodyLarge)
                            Text(
                                provider.id + (status?.let { " · $it" } ?: ""),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                if (report.isEmpty()) "不需要宿主能力"
                                else "需要 ${report.size} 项宿主能力 · 已实现 ${report.size - blocked.size} 项" +
                                    if (blocked.isEmpty()) "" else " · ${blocked.size} 项未支持",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (blocked.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant
                                else MaterialTheme.colorScheme.error,
                            )
                        }
                        TextButton(onClick = { reportOpen = true }) { Text("能力") }
                        OutlinedButton(enabled = blocked.isEmpty(), onClick = {
                            scope.launch {
                                status = "自检中…"
                                status = runCatching {
                                    manager.selfCheck(provider.id)
                                    "ready"
                                }.getOrElse { "失败：${it.message ?: it.javaClass.simpleName}" }
                            }
                        }) { Text("自检") }
                    }
                    if (reportOpen) {
                        AlertDialog(
                            onDismissRequest = { reportOpen = false },
                            title = { Text("${provider.label} 所需能力") },
                            text = {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (report.isEmpty()) {
                                        Text("该插件没有声明宿主能力。", style = MaterialTheme.typography.bodySmall)
                                    }
                                    report.forEach { item ->
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    item.name,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.Medium,
                                                )
                                                item.note?.let {
                                                    Text(
                                                        it,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    )
                                                }
                                            }
                                            Text(
                                                item.label,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = when (item.state) {
                                                    "supported" -> MaterialTheme.colorScheme.primary
                                                    "placeholder" -> MaterialTheme.colorScheme.tertiary
                                                    else -> MaterialTheme.colorScheme.error
                                                },
                                            )
                                        }
                                    }
                                }
                            },
                            confirmButton = { TextButton(onClick = { reportOpen = false }) { Text("关闭") } },
                        )
                    }
                }
            }
        }

        item { VerticalGap(24) }
    }

    if (catalogOpen) {
        AlertDialog(
            onDismissRequest = { if (!busy) catalogOpen = false },
            title = { Text("官方发布包") },
            text = {
                Column {
                    catalogError?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (!catalogError.isNullOrBlank()) return@Column
                    if (catalogBusy) {
                        Text("正在读取发布列表…", style = MaterialTheme.typography.bodySmall)
                    }
                    val latest = remember(catalog) { PluginReleaseCatalog.latestPerProvider(catalog) }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                        items(latest.entries.toList(), key = { it.key }) { entry ->
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(entry.key, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        entry.value.version,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                TextButton(enabled = !busy, onClick = {
                                    scope.launch {
                                        busy = true
                                        message = null
                                        try {
                                            val manifest = manager.installFromUrl(entry.value.url)
                                            message = "已安装 ${manifest.name}（${manifest.providerCount} 个提供商）"
                                            catalogOpen = false
                                            version += 1
                                        } catch (error: Exception) {
                                            message = "安装失败：${error.message ?: error.javaClass.simpleName}"
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }) { Text("下载") }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { catalogOpen = false }, enabled = !busy) { Text("关闭") }
            },
        )
    }
}
