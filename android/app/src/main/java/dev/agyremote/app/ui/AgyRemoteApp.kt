package dev.agyremote.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.agyremote.app.RemoteViewModel
import dev.agyremote.app.client.ConnectionConfig

/** 宽度达到这个值（dp）就用「左列表右对话」的双栏，平板横屏落在这个区间。 */
private const val TWO_PANE_MIN_WIDTH_DP = 840

@Composable
fun AgyRemoteApp(vm: RemoteViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val config by vm.config.collectAsStateWithLifecycle()
    val saveError by vm.saveError.collectAsStateWithLifecycle()
    var showSettings by rememberSaveable { mutableStateOf(false) }

    AgyTheme {
        if (config == null || showSettings) {
            SettingsScreen(
                initial = config,
                error = saveError,
                onSave = { c: ConnectionConfig ->
                    if (vm.saveAndConnect(c)) showSettings = false
                },
                onCancel = if (config != null) ({ showSettings = false }) else null,
                onForget = if (config != null) ({ vm.forget(); showSettings = false }) else null,
                background = if (config != null) rememberBackgroundStatus() else null,
            )
        } else {
            MainScreen(
                ui = ui,
                defaultCwd = vm.lastCwd,
                onOpen = vm::openSession,
                onBack = vm::closeSession,
                onNewSession = vm::newSession,
                onRefresh = vm::refresh,
                onSettings = { showSettings = true },
                onSend = vm::send,
                onCancel = vm::cancel,
                onAnswer = vm::answer,
                onDismissError = vm::clearError,
            )
        }
    }
}

@Composable
private fun MainScreen(
    ui: dev.agyremote.app.session.RemoteUiState,
    defaultCwd: String,
    onOpen: (dev.agyremote.app.protocol.SessionSummary) -> Unit,
    onBack: () -> Unit,
    onNewSession: (String) -> Unit,
    onRefresh: () -> Unit,
    onSettings: () -> Unit,
    onSend: (String) -> Unit,
    onCancel: () -> Unit,
    onAnswer: (dev.agyremote.app.protocol.PermissionRequest, dev.agyremote.app.protocol.PermissionOption) -> Unit,
    onDismissError: () -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val twoPane = maxWidth >= TWO_PANE_MIN_WIDTH_DP.dp
        BackHandler(enabled = !twoPane && ui.selected != null, onBack = onBack)

        val list: @Composable (Modifier) -> Unit = { modifier ->
            SessionListPane(
                ui = ui,
                defaultCwd = defaultCwd,
                onOpen = onOpen,
                onNewSession = onNewSession,
                onRefresh = onRefresh,
                onSettings = onSettings,
                modifier = modifier,
            )
        }
        val chat: @Composable (Modifier, Boolean) -> Unit = { modifier, showBack ->
            ChatPane(
                ui = ui,
                onBack = if (showBack) onBack else null,
                onSend = onSend,
                onCancel = onCancel,
                onAnswer = onAnswer,
                onDismissError = onDismissError,
                modifier = modifier,
            )
        }

        if (twoPane) {
            Row(Modifier.fillMaxSize()) {
                list(Modifier.width(360.dp).fillMaxHeight())
                VerticalDivider()
                chat(Modifier.weight(1f).fillMaxHeight(), false)
            }
        } else if (ui.selected == null) {
            list(Modifier.fillMaxSize())
        } else {
            chat(Modifier.fillMaxSize(), true)
        }
    }
}
