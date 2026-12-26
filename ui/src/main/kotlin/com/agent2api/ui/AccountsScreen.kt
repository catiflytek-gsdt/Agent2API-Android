package com.agent2api.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import androidx.compose.material3.FilterChip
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
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.agent2api.core.AccountRecord
import com.agent2api.provider.ProviderConfig
import com.agent2api.provider.openai.OpenAiCompatProvider
import com.agent2api.service.AccountProbe
import com.agent2api.service.ExtraHeaders
import com.agent2api.service.GatewayRuntime
import com.agent2api.service.plugin.PluginLoginCoordinator
import com.agent2api.service.plugin.PluginAccountWriter
import com.agent2api.service.plugin.PluginManagerInvoker
import com.agent2api.service.plugin.PluginModelCaptcha
import com.agent2api.service.plugin.PluginZcodeClaim
import com.agent2api.service.plugin.PluginSmsLogin
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** 内置 Provider id：OpenAI 兼容适配器的默认配置行。 */
private const val BUILTIN_PROVIDER_ID = OpenAiCompatProvider.ID

/** 支持导入官方客户端 Cookie 数据库的插件 Provider（桌面端同款限制，见 CookieDatabase）。 */
private const val COOKIE_IMPORT_PROVIDER = "kuku"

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
    var accountUsage by remember { mutableStateOf<Map<Long, ModelUsage>>(emptyMap()) }

    LaunchedEffect(version) {
        storage.refresh()
        accounts = storage.listAccounts().sortedWith(compareByDescending<AccountRecord> { it.priority })
        configs = storage.all()
        accountUsage = storage.recentLogs(200)
            .filter { it.accountId > 0 }
            .groupBy { it.accountId }
            .mapValues { (_, rows) ->
                ModelUsage(
                    requests = rows.size,
                    successes = rows.count { it.success },
                    tokens = rows.sumOf { it.totalTokens },
                )
            }
    }

    val pluginProviders by GatewayRuntime.plugins().providers.collectAsState()
    val smsProviders = remember(pluginProviders) {
        pluginProviders
            .filter { "login.sms.v1" in it.capabilities }
            .associate { it.id to it.capabilities.toSet() }
    }
    val modelCaptchaProviders = remember(pluginProviders) {
        pluginProviders
            .filter { PluginModelCaptcha.CAPABILITY in it.capabilities }
            .map { it.id }
            .toSet()
    }
    val claimPlanProviders = remember(pluginProviders) {
        pluginProviders
            .filter {
                PluginZcodeClaim.CAPABILITY in it.capabilities &&
                    PluginZcodeClaim.CAPABILITY_PROOF in it.capabilities
            }
            .map { it.id }
            .toSet()
    }
    val providerIds = remember(configs, pluginProviders) {
        (pluginProviders.map { it.id } + configs.map { it.providerId } + BUILTIN_PROVIDER_ID).distinct()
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
                "Provider 有两种来源：插件中心安装的 WASM 提供商（如 trae / catpaw / qoder），" +
                    "以及这里新增的 OpenAI 兼容配置（id + Base URL）。账号按 Provider 绑定。",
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
                usage = accountUsage[account.id],
                onToggle = { enabled ->
                    scope.launch {
                        storage.setAccountEnabled(account.id, enabled)
                        version++
                    }
                },
                onEdit = { editing = account },
                onUsage = {
                    PluginManagerInvoker(GatewayRuntime.plugins()).invoke(
                        account.provider,
                        "usage.query",
                        kotlinx.serialization.json.buildJsonObject {
                            put("provider", kotlinx.serialization.json.JsonPrimitive(account.provider))
                            put("account", kotlinx.serialization.json.JsonPrimitive(account.id.toString()))
                        },
                        account.id,
                    )
                },
                onProbe = { AccountProbe.run(storage, account, runCatching { GatewayRuntime.plugins() }.getOrNull()) },
                onChat = { model ->
                    AccountProbe.chat(
                        storage,
                        account,
                        model,
                        runCatching { GatewayRuntime.plugins() }.getOrNull(),
                    )
                },
                onDelete = {
                    scope.launch {
                        storage.deleteAccount(account.id)
                        version++
                    }
                },
                showModelCaptcha = account.provider in modelCaptchaProviders,
                showClaim = account.provider in claimPlanProviders,
            )
        }
    }

    if (adding) {
        AccountDialog(
            account = null,
            providers = providerIds,
            pluginProviders = remember(pluginProviders) { pluginProviders.map { it.id }.toSet() },
            pluginLoginOrigins = remember(pluginProviders) { pluginProviders.associate { it.id to it.managedLoginOrigins } },
            pluginLogin = PluginLoginCoordinator(GatewayRuntime.plugins(), storage),
            pluginSmsProviders = smsProviders,
            onSmsAccount = { pid, account ->
                PluginAccountWriter.write(storage, pid, account)
                version++
                Unit
            },
            onSaved = {
                adding = false
                version++
            },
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
            pluginProviders = emptySet(),
            pluginLoginOrigins = emptyMap(),
            pluginLogin = null,
            pluginSmsProviders = emptyMap(),
            onSmsAccount = { _, _ -> },
            onSaved = { editing = null },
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
            onSave = { providerId, displayName, baseUrl, organization, extraHeaders, protocol, enabled ->
                scope.launch {
                    storage.upsertProviderConfig(
                        ProviderConfig(
                            providerId = providerId,
                            displayName = displayName.ifBlank { providerId },
                            enabled = enabled,
                            baseUrl = baseUrl.ifBlank { null },
                            settings = buildJsonObject {
                                if (organization.isNotBlank()) put("organization", JsonPrimitive(organization))
                                if (protocol != "openai") put("upstreamProtocol", JsonPrimitive(protocol))
                                val headers = ExtraHeaders.parse(extraHeaders)
                                if (headers.isNotEmpty()) put("extraHeaders", headers)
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
            onSave = { providerId, displayName, baseUrl, organization, extraHeaders, protocol, enabled ->
                scope.launch {
                    storage.upsertProviderConfig(
                        ProviderConfig(
                            providerId = providerId,
                            displayName = displayName.ifBlank { providerId },
                            enabled = enabled,
                            baseUrl = baseUrl.ifBlank { null },
                            settings = buildJsonObject {
                                if (organization.isNotBlank()) put("organization", JsonPrimitive(organization))
                                if (protocol != "openai") put("upstreamProtocol", JsonPrimitive(protocol))
                                val headers = ExtraHeaders.parse(extraHeaders)
                                if (headers.isNotEmpty()) put("extraHeaders", headers)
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
    onSave: (
        providerId: String,
        displayName: String,
        baseUrl: String,
        organization: String,
        extraHeaders: String,
        protocol: String,
        enabled: Boolean,
    ) -> Unit,
) {
    val editing = config != null
    var providerId by remember { mutableStateOf(config?.providerId ?: "") }
    var displayName by remember { mutableStateOf(config?.displayName ?: "") }
    var baseUrl by remember { mutableStateOf(config?.baseUrl ?: "") }
    var organization by remember { mutableStateOf(config?.settingString("organization") ?: "") }
    var extraHeaders by remember {
        mutableStateOf(ExtraHeaders.format(config?.settings?.get("extraHeaders") as? JsonObject))
    }
    var protocol by remember { mutableStateOf(config?.settingString("upstreamProtocol") ?: "openai") }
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
                OutlinedTextField(
                    value = extraHeaders,
                    onValueChange = { extraHeaders = it },
                    label = { Text("额外请求头（每行 Name: value，如 x-api-key: sk-…）") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = protocol == "openai",
                        onClick = { protocol = "openai" },
                        label = { Text("OpenAI 兼容") },
                    )
                    FilterChip(
                        selected = protocol == "anthropic",
                        onClick = { protocol = "anthropic" },
                        label = { Text("Anthropic 兼容") },
                    )
                    FilterChip(
                        selected = protocol == "responses",
                        onClick = { protocol = "responses" },
                        label = { Text("Responses 兼容") },
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = protocol == "decisions",
                        onClick = { protocol = "decisions" },
                        label = { Text("Decisions 兼容") },
                    )
                    FilterChip(
                        selected = protocol == "systemone",
                        onClick = { protocol = "systemone" },
                        label = { Text("System One 兼容") },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用")
                    Column(Modifier.weight(1f)) {}
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (providerId.isNotBlank()) {
                    onSave(providerId, displayName.trim(), baseUrl.trim(), organization.trim(), extraHeaders, protocol, enabled)
                }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun AccountRow(
    account: AccountRecord,
    usage: ModelUsage?,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onUsage: suspend () -> kotlinx.serialization.json.JsonElement,
    onProbe: suspend () -> com.agent2api.provider.ValidationResult,
    onChat: suspend (String) -> com.agent2api.provider.ValidationResult,
    onDelete: () -> Unit,
    showModelCaptcha: Boolean = false,
    showClaim: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    var probing by remember { mutableStateOf(false) }
    var probe by remember { mutableStateOf<com.agent2api.provider.ValidationResult?>(null) }
    var chatOpen by remember { mutableStateOf(false) }
    var captchaOpen by remember { mutableStateOf(false) }
    var claimOpen by remember { mutableStateOf(false) }
    var quotaRows by remember { mutableStateOf<List<Pair<String, String>>?>(null) }
    var quotaStatus by remember { mutableStateOf<String?>(null) }
    var loadingQuota by remember { mutableStateOf(false) }
    SectionCard(
        title = account.name,
        subtitle = "${account.provider} · 优先级 ${account.priority} · Key ${shortenKey(account.credentials.apiKeyValue())}",
        trailing = { Badge(if (account.enabled) "启用" else "停用", positive = account.enabled) },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (usage != null) {
                Text(
                    "近 200 条请求：${usage.requests} 次 · ${usage.tokens} tokens · 成功率 ${usage.successRate}%",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(checked = account.enabled, onCheckedChange = onToggle)
                OutlinedButton(onClick = onEdit) { Text("编辑") }
                OutlinedButton(
                    enabled = !probing,
                    onClick = {
                        probing = true
                        scope.launch {
                            probe = runCatching { onProbe() }
                                .getOrElse { com.agent2api.provider.ValidationResult(false, "测试失败：${it.message}") }
                            probing = false
                        }
                    },
                ) { Text(if (probing) "测试中…" else "测试") }
                TextButton(onClick = onDelete) { Text("删除") }
                OutlinedButton(onClick = { chatOpen = true }) { Text("试聊") }
                TextButton(
                    enabled = !loadingQuota,
                    onClick = {
                        loadingQuota = true
                        scope.launch {
                            runCatching { onUsage() }
                                .onSuccess { element ->
                                    quotaRows = quotaOf(element)
                                    quotaStatus = if (quotaRows.isNullOrEmpty()) "插件未返回额度字段" else null
                                }
                                .onFailure { error ->
                                    quotaRows = null
                                    quotaStatus = "额度查询失败：${error.message ?: error::class.simpleName}"
                                }
                            loadingQuota = false
                        }
                    },
                ) { Text(if (loadingQuota) "查询中…" else "额度") }
                if (showModelCaptcha) {
                    OutlinedButton(onClick = { captchaOpen = true }) { Text("验证码") }
                }
                if (showClaim) {
                    OutlinedButton(onClick = { claimOpen = true }) { Text("领取") }
                }
            }
            quotaStatus?.let { status ->
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (quotaRows == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            quotaRows?.forEach { (name, value) -> KeyValueRow(name, value) }
            probe?.let { result ->
                Text(
                    text = (if (result.ok) "✓ " else "✗ ") + (result.message ?: if (result.ok) "可用" else "不可用"),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (result.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
            if (chatOpen) {
                ChatProbeDialog(
                    accountName = account.name,
                    onDismiss = { chatOpen = false },
                    onSend = onChat,
                )
            }
            if (captchaOpen) {
                ModelCaptchaDialog(
                    providerId = account.provider,
                    accountId = account.id,
                    accountName = account.name,
                    onDismiss = { captchaOpen = false },
                )
            }
            if (claimOpen) {
                ClaimPlanDialog(
                    providerId = account.provider,
                    accountId = account.id,
                    accountName = account.name,
                    onDismiss = { claimOpen = false },
                )
            }
        }
    }
}

@Composable
private fun AccountDialog(
    account: AccountRecord?,
    providers: List<String>,
    pluginProviders: Set<String>,
    pluginLoginOrigins: Map<String, List<String>>,
    pluginLogin: PluginLoginCoordinator?,
    pluginSmsProviders: Map<String, Set<String>>,
    onSmsAccount: suspend (provider: String, account: JsonObject) -> Unit,
    onSaved: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (name: String, provider: String, priority: Int, apiKey: String, enabled: Boolean) -> Unit,
) {
    var name by remember { mutableStateOf(account?.name ?: "") }
    var provider by remember { mutableStateOf(account?.provider ?: providers.firstOrNull() ?: BUILTIN_PROVIDER_ID) }
    var priority by remember { mutableStateOf((account?.priority ?: 0).toString()) }
    var apiKey by remember { mutableStateOf(account?.credentials?.apiKeyValue() ?: "") }
    var enabled by remember { mutableStateOf(account?.enabled ?: true) }
    var providerMenu by remember { mutableStateOf(false) }
    var pluginBusy by remember { mutableStateOf(false) }
    var pluginStatus by remember { mutableStateOf<String?>(null) }
    var pluginError by remember { mutableStateOf<String?>(null) }
    var pluginSession by remember { mutableStateOf<PluginLoginCoordinator.Interaction?>(null) }
    var smsOpen by remember { mutableStateOf(false) }
    var smsCountry by remember { mutableStateOf("+86") }
    var smsPhone by remember { mutableStateOf("") }
    var smsCode by remember { mutableStateOf("") }
    var smsTicket by remember { mutableStateOf<JsonElement?>(null) }
    var smsSent by remember { mutableStateOf(false) }
    var smsBusy by remember { mutableStateOf(false) }
    var smsStatus by remember { mutableStateOf<String?>(null) }
    var smsError by remember { mutableStateOf<String?>(null) }
    var smsChallenge by remember { mutableStateOf<JsonObject?>(null) }
    var smsCaptcha by remember { mutableStateOf<JsonObject?>(null) }
    var smsCaptchaReload by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val smsLogin = remember { PluginSmsLogin(PluginManagerInvoker(GatewayRuntime.plugins())) }

    /** 插件在短信链路里回的人机验证 challenge：交给 WebView 渲染，结果通过 `smsCaptcha` 回传。 */
    fun applySmsChallenge(challenge: JsonElement) {
        smsChallenge = challenge as? JsonObject
        smsCaptcha = null
        smsCaptchaReload++
        smsError = null
    }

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
                if (account == null && provider in pluginProviders && pluginLogin != null) {
                    Text(
                        "该 Provider 由 WASM 插件提供：插件声明了网页授权或登录表单，宿主会按声明渲染，成功后自动保存账号。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedButton(
                        enabled = !pluginBusy,
                        onClick = {
                            pluginBusy = true
                            pluginStatus = "正在发起登录…"
                            pluginError = null
                            scope.launch {
                                try {
                val session = pluginLogin.beginInteractive(provider, origins = pluginLoginOrigins[provider].orEmpty())
                                    if (session.description != null) {
                                        pluginSession = session
                                    } else if (session.started.url.isNotBlank()) {
                                        runCatching {
                                            context.startActivity(
                                                Intent(Intent.ACTION_VIEW, android.net.Uri.parse(session.started.url)),
                                            )
                                        }
                                        when (val step = pluginLogin.await(session)) {
                                            is PluginLoginCoordinator.Step.Done -> {
                                                pluginStatus = "登录成功，已保存账号"
                                                onSaved()
                                            }
                                            is PluginLoginCoordinator.Step.Failed -> pluginError = step.message
                                            else -> pluginStatus = "登录未完成（可能需要浏览器授权或验证码）"
                                        }
                                    } else {
                                        pluginError = "插件没有返回登录步骤，可先在插件详情里点「自检」查看原因"
                                    }
                                } catch (error: Throwable) {
                                    pluginError = error.message ?: "发起登录失败"
                                } finally {
                                    pluginBusy = false
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(if (pluginBusy) "登录进行中…" else "插件登录") }
                    pluginStatus?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    pluginError?.let {
                        Text(
                            it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (provider == COOKIE_IMPORT_PROVIDER) {
                        // 库库官方客户端把 Baidu 系 Cookie 存在本地 .db 里；桌面端据此导入，
                        // 安卓端在系统文件选择器里挑出同一个库交给宿主解析（见 CookieDatabase）。
                        val cookiePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                            if (uri != null) {
                                pluginBusy = true
                                pluginStatus = "正在导入 Cookie 数据库…"
                                pluginError = null
                                scope.launch {
                                    try {
                                        val bytes = withContext(Dispatchers.IO) {
                                            runCatching {
                                                context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                                            }.getOrNull()
                                        }
                                        if (bytes == null) {
                                            pluginError = "读取文件失败，请重新选择"
                                        } else {
                                            when (val step = pluginLogin.importCookieFile(provider, bytes)) {
                                                is PluginLoginCoordinator.Step.Done -> {
                                                    pluginStatus = "导入成功，已保存账号"
                                                    onSaved()
                                                }
                                                is PluginLoginCoordinator.Step.Failed -> pluginError = step.message
                                                else -> pluginError = "导入未完成，请先在桌面端完成登录"
                                            }
                                        }
                                    } catch (error: Throwable) {
                                        pluginError = error.message ?: "导入 Cookie 数据库失败"
                                    } finally {
                                        pluginBusy = false
                                    }
                                }
                            }
                        }
                        TextButton(
                            enabled = !pluginBusy,
                            onClick = { cookiePicker.launch(arrayOf("*/*")) },
                        ) { Text("导入库库客户端 Cookie 库（.db）") }
                    }
                }
                if (account == null && provider in pluginSmsProviders) {
                    if (!smsOpen) {
                        TextButton(onClick = {
                            smsOpen = true
                            smsError = null
                            smsStatus = null
                        }) { Text("短信验证码登录（实验）") }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedTextField(
                                    value = smsCountry,
                                    onValueChange = { smsCountry = it.filter { ch -> ch.isDigit() || ch == '+' } },
                                    label = { Text("国家码") },
                                    singleLine = true,
                                    modifier = Modifier.width(110.dp),
                                )
                                Column(Modifier.weight(1f)) {}
                                OutlinedTextField(
                                    value = smsPhone,
                                    onValueChange = { smsPhone = it.filter { ch -> ch.isDigit() } },
                                    label = { Text("手机号") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            OutlinedTextField(
                                value = smsCode,
                                onValueChange = { smsCode = it.filter { ch -> ch.isDigit() } },
                                label = { Text("验证码") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            val smsSpec = remember(smsChallenge) { parseLoginCaptcha(smsChallenge) }
                            if (smsChallenge != null && smsSpec != null) {
                                androidx.compose.runtime.key(smsCaptchaReload) {
                                    LoginCaptchaView(
                                        spec = smsSpec,
                                        modifier = Modifier.fillMaxWidth().height(300.dp),
                                        onVerified = { smsCaptcha = it },
                                        onClose = { smsCaptchaReload++ },
                                        onError = { smsCaptchaReload++ },
                                    )
                                }
                            } else if (smsChallenge != null) {
                                Text(
                                    "插件下发的人机验证格式无法识别",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                OutlinedButton(
                                    enabled = !smsBusy && smsPhone.isNotBlank() &&
                                        (smsChallenge == null || smsCaptcha != null),
                                    onClick = {
                                        smsBusy = true
                                        smsError = null
                                        smsStatus = "正在发送验证码…"
                                        scope.launch {
                                            try {
                                                when (
                                                    val result = smsLogin.send(
                                                        target = PluginSmsLogin.Target(
                                                            provider,
                                                            capabilities = pluginSmsProviders[provider].orEmpty(),
                                                        ),
                                                        phone = smsPhone.trim(),
                                                        countryCode = smsCountry.trim(),
                                                        ticket = smsTicket,
                                                        captcha = smsCaptcha,
                                                    )
                                                ) {
                                                    is PluginSmsLogin.Result.Sent -> {
                                                        smsTicket = result.ticket
                                                        smsSent = true
                                                        smsStatus = "验证码已发送，请输入后登录"
                                                    }
                                                    is PluginSmsLogin.Result.Done -> {
                                                        smsStatus = "已直接登录，正在保存…"
                                                        onSmsAccount(provider, result.account)
                                                        onSaved()
                                                    }
                                                    is PluginSmsLogin.Result.Challenge ->
                                                        applySmsChallenge(result.challenge)
                                                    is PluginSmsLogin.Result.Failed -> smsError = result.message
                                                }
                                            } catch (error: Throwable) {
                                                smsError = error.message ?: "发送验证码失败"
                                            } finally {
                                                smsBusy = false
                                            }
                                        }
                                    },
                                ) { Text("发送验证码") }
                                Column(Modifier.weight(1f)) {}
                                Button(
                                    enabled = !smsBusy && smsSent && smsCode.isNotBlank() &&
                                        (smsChallenge == null || smsCaptcha != null),
                                    onClick = {
                                        smsBusy = true
                                        smsError = null
                                        smsStatus = "正在校验验证码…"
                                        scope.launch {
                                            try {
                                                when (
                                                    val result = smsLogin.verify(
                                                        target = PluginSmsLogin.Target(
                                                            provider,
                                                            capabilities = pluginSmsProviders[provider].orEmpty(),
                                                        ),
                                                        phone = smsPhone.trim(),
                                                        countryCode = smsCountry.trim(),
                                                        code = smsCode.trim(),
                                                        ticket = smsTicket,
                                                        captcha = smsCaptcha,
                                                    )
                                                ) {
                                                    is PluginSmsLogin.Result.Done -> {
                                                        smsStatus = "登录成功，正在保存…"
                                                        onSmsAccount(provider, result.account)
                                                        onSaved()
                                                    }
                                                    is PluginSmsLogin.Result.Challenge ->
                                                        applySmsChallenge(result.challenge)
                                                    is PluginSmsLogin.Result.Failed -> smsError = result.message
                                                    is PluginSmsLogin.Result.Sent -> smsStatus = "验证码已重新发送"
                                                }
                                            } catch (error: Throwable) {
                                                smsError = error.message ?: "校验验证码失败"
                                            } finally {
                                                smsBusy = false
                                            }
                                        }
                                    },
                                ) { Text("登录") }
                            }
                            smsStatus?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            smsError?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                            TextButton(onClick = { smsOpen = false }) { Text("收起") }
                        }
                    }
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

    pluginSession?.let { session ->
        PluginLoginStepDialog(
            session = session,
            busy = pluginBusy,
            error = pluginError,
            onDismiss = {
                pluginSession = null
                scope.launch { pluginLogin?.cancel() }
            },
            onSubmit = { inputs, captcha ->
                pluginBusy = true
                pluginError = null
                scope.launch {
                    when (val step = pluginLogin?.submit(session, inputs, captcha)) {
                        is PluginLoginCoordinator.Step.Done -> {
                            pluginSession = null
                            pluginStatus = "登录成功，已保存账号"
                            onSaved()
                        }
                        is PluginLoginCoordinator.Step.Continue -> pluginSession = step.interaction
                        is PluginLoginCoordinator.Step.Failed -> pluginError = step.message
                        else -> pluginStatus = "等待插件返回下一步…"
                    }
                    pluginBusy = false
                }
            },
        )
    }
}

/** 插件声明的登录字段（`login.interaction.v1` 的 `fields`）。 */
private data class PluginField(val name: String, val label: String, val secret: Boolean)

private fun pluginFields(description: JsonElement?): List<PluginField> {
    val array = ((description as? JsonObject)?.get("fields")) as? JsonArray ?: return emptyList()
    return array.mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val name = (obj["name"] ?: obj["key"])?.let { (it as? JsonPrimitive)?.content } ?: return@mapNotNull null
        PluginField(
            name = name,
            label = (obj["label"] as? JsonPrimitive)?.content.orEmpty(),
            secret = (obj["type"] as? JsonPrimitive)?.content in setOf("password", "secret"),
        )
    }
}

private fun pluginMessage(description: JsonElement?): String? {
    val obj = description as? JsonObject ?: return null
    return listOf("message", "text", "title", "hint", "instructions")
        .firstNotNullOfOrNull { key -> (obj[key] as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() } }
}

/** 该登录步骤声明的人机验证（`login.captcha.*`）；无则返回 null。 */
private fun pluginCaptcha(description: JsonElement?): LoginCaptchaSpec? =
    parseLoginCaptcha((description as? JsonObject)?.get("captcha"))


@Composable
private fun PluginLoginStepDialog(
    session: PluginLoginCoordinator.Interaction,
    busy: Boolean,
    error: String?,
    onDismiss: () -> Unit,
    onSubmit: (inputs: JsonObject, captcha: JsonObject?) -> Unit,
) {
    val description = session.description
    val fields = remember(description) { pluginFields(description) }
    val message = remember(description) { pluginMessage(description) }
    val captcha = remember(description) { pluginCaptcha(description) }
    var values by remember(description) { mutableStateOf(fields.associate { it.name to "" }) }
    var captchaResult by remember(description) { mutableStateOf<JsonObject?>(null) }
    var captchaReload by remember(description) { mutableIntStateOf(0) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("插件登录") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                message?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                fields.forEach { field ->
                    OutlinedTextField(
                        value = values[field.name].orEmpty(),
                        onValueChange = { values = values + (field.name to it) },
                        label = { Text(field.label.ifBlank { field.name }) },
                        singleLine = true,
                        visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (fields.isEmpty() && message == null) {
                    Text(
                        "插件没有给出可填写的字段，提交后将按插件默认方式继续。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                captcha?.let { spec ->
                    val result = captchaResult
                    if (result == null) {
                        androidx.compose.runtime.key(captchaReload) {
                            LoginCaptchaView(
                                spec = spec,
                                onVerified = { captchaResult = it },
                                onClose = { captchaReload++ },
                                onError = { captchaReload++ },
                            )
                        }
                        Text(
                            "请先完成上方的人机验证，再提交登录信息。验证码组件由第三方加载，需要联网。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Text(
                            "✓ 人机验证已通过",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }
                error?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && (captcha == null || captchaResult != null),
                onClick = {
                    val inputs = buildJsonObject {
                        values.forEach { (key, value) -> if (value.isNotBlank()) put(key, JsonPrimitive(value)) }
                    }
                    onSubmit(inputs, captchaResult)
                },
            ) { Text(if (busy) "提交中…" else "提交") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun quotaOf(element: kotlinx.serialization.json.JsonElement): List<Pair<String, String>> {
    val obj = element as? kotlinx.serialization.json.JsonObject ?: return emptyList()
    return obj.entries.flatMap { (key, value) ->
        when (value) {
            is kotlinx.serialization.json.JsonObject ->
                value.entries.map { (child, childValue) -> "$key.$child" to childValue.plainText() }
            is kotlinx.serialization.json.JsonArray ->
                listOf(key to value.joinToString(", ") { it.plainText() })
            else -> listOf(key to value.plainText())
        }
    }
}

private fun kotlinx.serialization.json.JsonElement.plainText(): String =
    (this as? kotlinx.serialization.json.JsonPrimitive)?.content ?: toString()

@Composable
private fun ChatProbeDialog(
    accountName: String,
    onDismiss: () -> Unit,
    onSend: suspend (String) -> com.agent2api.provider.ValidationResult,
) {
    val scope = rememberCoroutineScope()
    var model by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<com.agent2api.provider.ValidationResult?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("试聊：$accountName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("模型名（上游真实模型，例如 gpt-4o-mini）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "会用该账号发一条 ping，验证从适配器到上游的完整链路。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                result?.let {
                    Text(
                        (if (it.ok) "✓ " else "✗ ") + (it.message ?: if (it.ok) "成功" else "失败"),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (it.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    busy = true
                    scope.launch {
                        result = runCatching { onSend(model) }
                            .getOrElse { com.agent2api.provider.ValidationResult(false, "测试失败：${it.message}") }
                        busy = false
                    }
                },
            ) { Text(if (busy) "发送中…" else "发送") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("关闭") } },
    )
}
