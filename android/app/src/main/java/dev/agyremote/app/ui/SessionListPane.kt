package dev.agyremote.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.agyremote.app.client.ConnectionState
import dev.agyremote.app.client.FailReason
import dev.agyremote.app.protocol.SessionSummary
import dev.agyremote.app.session.RemoteUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionListPane(
    ui: RemoteUiState,
    defaultCwd: String,
    onOpen: (SessionSummary) -> Unit,
    onNewSession: (String) -> Unit,
    onRefresh: () -> Unit,
    onSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var showNewDialog by rememberSaveable { mutableStateOf(false) }
    val grouped = ui.sessions.groupBy { it.cwd.orEmpty() }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text("会话") },
                actions = {
                    IconButton(onClick = onRefresh) { Icon(Icons.Filled.Refresh, contentDescription = "刷新") }
                    IconButton(onClick = onSettings, modifier = Modifier.testTag("open_settings")) {
                        Icon(Icons.Filled.Settings, contentDescription = "设置")
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showNewDialog = true }, modifier = Modifier.testTag("new_session")) {
                Icon(Icons.Filled.Add, contentDescription = "新会话")
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ConnectionBanner(ui.connection)
            if (ui.sessionsLoading && ui.sessions.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            }
            if (ui.error != null && ui.selected == null) {
                Text(ui.error, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            }
            LazyColumn(Modifier.fillMaxSize().testTag("session_list")) {
                grouped.forEach { (cwd, sessions) ->
                    item(key = "h:$cwd") {
                        Text(
                            ToolPresentation.shortPath(cwd).ifEmpty { "（无目录）" },
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 16.dp, top = 16.dp, bottom = 4.dp),
                        )
                    }
                    items(sessions, key = { it.id }) { s ->
                        val selected = ui.selected?.id == s.id
                        Surface(color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface) {
                            ListItem(
                                headlineContent = { Text(s.title ?: "（无标题）", maxLines = 2, overflow = TextOverflow.Ellipsis) },
                                supportingContent = { s.updatedAt?.let { Text(it.replace('T', ' ').removeSuffix("Z")) } },
                                modifier = Modifier.clickable { onOpen(s) }.testTag("session:${s.id}"),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showNewDialog) {
        var cwd by rememberSaveable { mutableStateOf(defaultCwd.ifEmpty { ui.sessions.firstOrNull()?.cwd.orEmpty() }) }
        AlertDialog(
            onDismissRequest = { showNewDialog = false },
            title = { Text("新会话") },
            text = {
                OutlinedTextField(
                    value = cwd,
                    onValueChange = { cwd = it },
                    label = { Text("开发机上的工作目录（绝对路径）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("new_session_cwd"),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = cwd.startsWith("/"),
                    onClick = { showNewDialog = false; onNewSession(cwd.trim()) },
                    modifier = Modifier.testTag("new_session_confirm"),
                ) { Text("创建") }
            },
            dismissButton = { TextButton(onClick = { showNewDialog = false }) { Text("取消") } },
        )
    }
}

/** 连接正常时不占位；其余状态给一行说明，终态要提示用户该做什么。 */
@Composable
fun ConnectionBanner(state: ConnectionState) {
    val (text, isError) = when (state) {
        is ConnectionState.Connected -> return
        ConnectionState.Connecting -> "连接中…" to false
        ConnectionState.Disconnected -> "未连接" to false
        is ConnectionState.Reconnecting -> "连接已断开，${state.retryInMs / 1000} 秒后重试（第 ${state.attempt} 次）" to false
        is ConnectionState.Failed -> when (state.reason) {
            FailReason.Unauthorized -> "token 无效，请在设置里更新" to true
            FailReason.Superseded -> "已被另一台设备顶替，请重新连接" to true
            FailReason.HostNotAllowed -> "主机地址不被允许（只支持 tailnet、*.ts.net、localhost）" to true
        }
    }
    Surface(
        color = if (isError) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth().testTag("connection_banner"),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
