package com.agent2api.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.agent2api.core.AccountRecord
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.openai.OpenAiCompatProvider
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** 内置 Provider id：OpenAI 兼容适配器的默认配置行。 */
private const val BUILTIN_PROVIDER_ID = OpenAiCompatProvider.ID

@Composable
fun AccountsScreen() {
    val storage = rememberStorage()
    val scope = rememberCoroutineScope()
    var accounts by remember { mutableStateOf<List<AccountRecord>>(emptyList()) }
    var configs by remember { mutableStateOf<List<ProviderConfig>>(emptyList()) }
    var version by remember { mutableIntStateOf(0) }
    var editing by remember { mutableStateOf<AccountRecord?>(null) }
    var adding by remember { mutableStateOf(false) }
    var editingProvider by remember { mutableStateOf<ProviderConfig?>(null) }
    var addingProvider by remember { mutableStateOf(false) }

    LaunchedEffect(version) {
        storage.refresh()
        accounts = storage.listAccounts().sortedWith(compareByDescending<AccountRecord> { it.priority })
        configs = storage.all()
    }

    val providerIds = remember(configs) {
        (configs.map { it.providerId } + BUILTIN_PROVIDER_ID).distinct()
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Provider（${configs.size}）", style = MaterialTheme.typography.titleMedium)
                Column(Modifier.weight(1f)) {}
                OutlinedButton(onClick = { addingProvider = true }) { Text("新增") }
            }
        }
        item {
            Text(
                "手机端不加载 WASM 插件：每个 Provider 配置就是一个 OpenAI 兼容上游（id + Base URL），" +
                    "账号按 Provider 绑定。内置 $BUILTIN_PROVIDER_ID 始终可用。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(configs, key = { it.providerId }) { config ->
            SectionCard(
                title = "${config.displayName}（${config.providerId}）",
                subtitle = config.baseUrl ?: "默认 ${OpenAiCompatProvider.DEFAULT_BASE_URL}",
                trailing = { Badge(if (config.enabled) "启用" else "停用", positive = config.enabled) },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { editingProvider = config }) { Text("编辑") }
                    TextButton(onClick = {
                        scope.launch {
                            storage.deleteProviderConfig(config.providerId)
                            version++
                        }
                    }) { Text("删除") }
                }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("账号（${accounts.size}）", style = MaterialTheme.typography.titleMedium)
                Column(Modifier.weight(1f)) {}
                OutlinedButton(onClick = { adding = true }) { Text("添加") }
            }
        }
        items(accounts, key = { it.id }) { account ->
            AccountRow(
                account = account,
                onToggle = { enabled ->
                    scope.launch {
                        storage.setAccountEnabled(account.id, enabled)
                        version++
                    }
                },
                onEdit = { editing = account },
                onDelete = {
                    scope.launch {
                        storage.deleteAccount(account.id)
                        version++
                    }
                },
            )
        }
    }

    if (adding) {
        AccountDialog(
            account = null,
            providers = providerIds,
            onDismiss = { adding = false },
            onSave = { name, provider, priority, apiKey, enabled ->
                scope.launch {
                    storage.addAccount(
                        provider = provider,
                        name = name.ifBlank { "account-${accounts.size + 1}" },
                        credentials = credentialsOf(apiKey),
                        priority = priority,
                        enabled = enabled,
                    )
                    adding = false
                    version++
                }
            },
        )
    }

    editing?.let { account ->
        AccountDialog(
            account = account,
            providers = providerIds,
            onDismiss = { editing = null },
            onSave = { name, _, priority, apiKey, enabled ->
                scope.launch {
                    storage.renameAccount(account.id, name.ifBlank { account.name }, priority)
                    if (apiKey.isNotBlank()) storage.updateCredentials(account.id, credentialsOf(apiKey))
                    storage.setAccountEnabled(account.id, enabled)
                    editing = null
                    version++
                }
            },
        )
    }

    if (addingProvider) {
        ProviderDialog(
            config = null,
            onDismiss = { addingProvider = false },
            onSave = { providerId, displayName, baseUrl, organization, enabled ->
                scope.launch {
                    storage.upsertProviderConfig(
                        ProviderConfig(
                            providerId = providerId,
                            displayName = displayName.ifBlank { providerId },
                            enabled = enabled,
                            baseUrl = baseUrl.ifBlank { null },
                            settings = buildJsonObject {
                                if (organization.isNotBlank()) put("organization", JsonPrimitive(organization))
                            },
                        ),
                    )
                    addingProvider = false
                    version++
                }
            },
        )
    }

    editingProvider?.let { config ->
        ProviderDialog(
            config = config,
            onDismiss = { editingProvider = null },
            onSave = { providerId, displayName, baseUrl, organization, enabled ->
                scope.launch {
                    storage.upsertProviderConfig(
                        ProviderConfig(
                            providerId = providerId,
                            displayName = displayName.ifBlank { providerId },
                            enabled = enabled,
                            baseUrl = baseUrl.ifBlank { null },
                            settings = buildJsonObject {
                                if (organization.isNotBlank()) put("organization", JsonPrimitive(organization))
                            },
                        ),
                    )
                    editingProvider = null
                    version++
                }
            },
        )
    }
}

private fun credentialsOf(apiKey: String): JsonObject = buildJsonObject {
    if (apiKey.isNotBlank()) put("apiKey", JsonPrimitive(apiKey.trim()))
}

private fun JsonObject.apiKeyValue(): String =
    (this["apiKey"] as? JsonPrimitive)?.content.orEmpty()

@Composable
private fun ProviderDialog(
    config: ProviderConfig?,
    onDismiss: () -> Unit,
    onSave: (providerId: String, displayName: String, baseUrl: String, organization: String, enabled: Boolean) -> Unit,
) {
    val editing = config != null
    var providerId by remember { mutableStateOf(config?.providerId ?: "") }
    var displayName by remember { mutableStateOf(config?.displayName ?: "") }
    var baseUrl by remember { mutableStateOf(config?.baseUrl ?: "") }
    var organization by remember { mutableStateOf(config?.settingString("organization") ?: "") }
    var enabled by remember { mutableStateOf(config?.enabled ?: true) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (editing) "编辑 Provider" else "新增 Provider") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = providerId,
                    onValueChange = { if (!editing) providerId = it.trim().lowercase() },
                    label = { Text("Provider ID（如 openrouter）") },
                    singleLine = true,
                    enabled = !editing,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = displayName,
                    onValueChange = { displayName = it },
                    label = { Text("显示名") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("Base URL（留空用 ${OpenAiCompatProvider.DEFAULT_BASE_URL}）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = organization,
                    onValueChange = { organization = it },
                    label = { Text("Organization（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用")
                    Column(Modifier.weight(1f)) {}
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (providerId.isNotBlank()) onSave(providerId, displayName.trim(), baseUrl.trim(), organization.trim(), enabled)
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun AccountRow(
    account: AccountRecord,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    SectionCard(
        title = account.name,
        subtitle = "${account.provider} · 优先级 ${account.priority} · Key ${shortenKey(account.credentials.apiKeyValue())}",
        trailing = { Badge(if (account.enabled) "启用" else "停用", positive = account.enabled) },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = account.enabled, onCheckedChange = onToggle)
            OutlinedButton(onClick = onEdit) { Text("编辑") }
            TextButton(onClick = onDelete) { Text("删除") }
        }
    }
}

@Composable
private fun AccountDialog(
    account: AccountRecord?,
    providers: List<String>,
    onDismiss: () -> Unit,
    onSave: (name: String, provider: String, priority: Int, apiKey: String, enabled: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf(account?.name ?: "") }
    var provider by remember { mutableStateOf(account?.provider ?: providers.firstOrNull() ?: BUILTIN_PROVIDER_ID) }
    var priority by remember { mutableStateOf((account?.priority ?: 0).toString()) }
    var apiKey by remember { mutableStateOf(account?.credentials?.apiKeyValue() ?: "") }
    var enabled by remember { mutableStateOf(account?.enabled ?: true) }
    var providerMenu by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (account == null) "添加账号" else "编辑账号") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (account == null) {
                    Box {
                        OutlinedButton(onClick = { providerMenu = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("Provider：$provider")
                        }
                        DropdownMenu(expanded = providerMenu, onDismissRequest = { providerMenu = false }) {
                            providers.forEach { id ->
                                DropdownMenuItem(
                                    text = { Text(id) },
                                    onClick = {
                                        provider = id
                                        providerMenu = false
                                    },
                                )
                            }
                        }
                    }
                } else {
                    Text(
                        "Provider：${account.provider}（编辑时不可改）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(
                    value = priority,
                    onValueChange = { priority = it.filter { c -> c.isDigit() }.take(4) },
                    label = { Text("优先级（数字越大越先用）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用")
                    Column(Modifier.weight(1f)) {}
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                if (account != null) {
                    Text(
                        "保存会同时写入新的 API Key 与启用状态",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsedPriority = priority.toIntOrNull() ?: 0
                onSave(name.trim(), provider, parsedPriority, apiKey, enabled)
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
