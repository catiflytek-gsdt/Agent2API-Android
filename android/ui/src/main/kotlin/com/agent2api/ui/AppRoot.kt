package com.agent2api.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier

enum class AppTab(val label: String, val glyph: String) {
    Dashboard("网关", "◎"),
    Accounts("账号", "☰"),
    Models("模型", "◇"),
    Keys("密钥", "⚿"),
    Logs("日志", "≡"),
    Settings("设置", "⚙"),
}

/** 应用根：底部导航 + 六个页面（无 navigation-compose，用状态切换保持依赖精简）。 */
@Composable
fun Agent2ApiApp() {
    Agent2ApiTheme {
        var current by rememberSaveable { mutableStateOf(AppTab.Dashboard.name) }
        val tab = AppTab.entries.firstOrNull { it.name == current } ?: AppTab.Dashboard

        Scaffold(
            bottomBar = {
                NavigationBar {
                    AppTab.entries.forEach { item ->
                        NavigationBarItem(
                            selected = item == tab,
                            onClick = { current = item.name },
                            icon = { Text(item.glyph) },
                            label = { Text(item.label) },
                        )
                    }
                }
            },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                when (tab) {
                    AppTab.Dashboard -> DashboardScreen()
                    AppTab.Accounts -> AccountsScreen()
                    AppTab.Models -> ModelsScreen()
                    AppTab.Keys -> KeysScreen()
                    AppTab.Logs -> LogsScreen()
                    AppTab.Settings -> SettingsScreen()
                }
            }
        }
    }
}
