package dev.agyremote.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.agyremote.app.client.ConnectionState
import dev.agyremote.app.protocol.PermissionOption
import dev.agyremote.app.protocol.PermissionRequest
import dev.agyremote.app.session.RemoteUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatPane(
    ui: RemoteUiState,
    onBack: (() -> Unit)?,
    onSend: (String) -> Unit,
    onCancel: () -> Unit,
    onAnswer: (PermissionRequest, PermissionOption) -> Unit,
    onDismissError: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val session = ui.selected
    val chat = ui.chat

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            chat.title ?: session?.title ?: if (session == null) "对话" else "新会话",
                            maxLines = 1,
                            style = MaterialTheme.typography.titleMedium,
                        )
                        if (session != null) {
                            Text(
                                ToolPresentation.shortPath(session.cwd),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    if (onBack != null) {
                        IconButton(onClick = onBack, modifier = Modifier.testTag("back")) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                        }
                    }
                },
                actions = {
                    chat.usage?.takeIf { it.size > 0 }?.let { u ->
                        Text("上下文 ${u.used * 100 / u.size}%", style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(end = 16.dp))
                    }
                },
            )
        },
        bottomBar = {
            if (session != null) {
                Column(Modifier.imePadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val connected = ui.connection is ConnectionState.Connected
                    chat.pendingPermissions.forEach { req ->
                        PermissionCard(req, onAnswer, Modifier.padding(horizontal = 12.dp), enabled = connected)
                    }
                    InputBar(
                        busy = chat.busy,
                        connected = connected,
                        loading = ui.loadingHistory,
                        sessionId = session.id,
                        onSend = onSend,
                        onCancel = onCancel,
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            ConnectionBanner(ui.connection)
            ui.error?.takeIf { session != null }?.let { err ->
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(err, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDismissError) { Text("知道了") }
                }
            }
            if (ui.historyUnavailable) {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth().testTag("history_unavailable")) {
                    Text(
                        "这个会话的历史记录不能在这里查看（它不是通过 ACP 创建的），但可以继续对话。",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            if (session == null) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("选择一个会话，或点「+」新建", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                MessageList(ui)
            }
        }
    }
}

@Composable
private fun MessageList(ui: RemoteUiState) {
    val state = rememberLazyListState()
    val items = ui.chat.items
    // 流式输出时末尾条目的文字在变，用它做 key，保证一直滚到底
    LaunchedEffect(items.size, items.lastOrNull(), ui.chat.pendingPermissions.size) {
        if (items.isNotEmpty()) state.scrollToItem(items.lastIndex)
    }
    LazyColumn(
        state = state,
        modifier = Modifier.fillMaxSize().testTag("messages"),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (ui.loadingHistory) {
            item(key = "loading") {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(24.dp)) }
            }
        }
        itemsIndexed(items, key = { index, item -> "$index:${item::class.simpleName}" }) { _, item -> ChatItemView(item) }
        if (ui.chat.busy) {
            item(key = "busy") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text("agent 工作中…", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        ui.chat.lastStopReason?.takeIf { it == "cancelled" && !ui.chat.busy }?.let {
            item(key = "stop") {
                Text("已取消", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun InputBar(
    busy: Boolean,
    connected: Boolean,
    loading: Boolean,
    sessionId: String,
    onSend: (String) -> Unit,
    onCancel: () -> Unit,
) {
    var text by rememberSaveable(sessionId) { mutableStateOf("") }
    Surface(tonalElevation = 2.dp) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("给 agent 发指令…") },
                maxLines = 5,
                modifier = Modifier.weight(1f).testTag("chat_input"),
            )
            if (busy) {
                // 未连接时不能发取消：附带的权限答复也发不出去
                OutlinedButton(onClick = onCancel, enabled = connected, modifier = Modifier.testTag("stop_button")) { Text("停止") }
            } else {
                Button(
                    onClick = { onSend(text.trim()); text = "" },
                    enabled = connected && !loading && text.isNotBlank(),
                    modifier = Modifier.testTag("send_button"),
                ) { Text("发送") }
            }
        }
    }
}
