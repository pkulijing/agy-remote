package dev.agyremote.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.agyremote.app.client.ConnectionConfig
import dev.agyremote.app.client.HostPolicy

/** 连接设置：主机、端口、token。只接受 tailnet / *.ts.net / 回环地址，其余在这里就拦住。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    initial: ConnectionConfig?,
    onSave: (ConnectionConfig) -> Unit,
    onCancel: (() -> Unit)?,
    onForget: (() -> Unit)?,
    error: String? = null,
    background: BackgroundStatus? = null,
) {
    var host by rememberSaveable { mutableStateOf(initial?.host.orEmpty()) }
    var port by rememberSaveable { mutableStateOf((initial?.port ?: 8765).toString()) }
    var token by rememberSaveable { mutableStateOf(initial?.token.orEmpty()) }
    var showToken by rememberSaveable { mutableStateOf(false) }

    val hostError = host.isNotBlank() && !HostPolicy.isAllowed(host)
    val portValue = port.toIntOrNull()
    val portError = port.isNotBlank() && (portValue == null || portValue !in 1..65535)
    val canSave = host.isNotBlank() && !hostError && portValue != null && !portError && token.isNotBlank()

    Scaffold(topBar = { TopAppBar(title = { Text("连接设置") }) }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(
                    "桥接服务运行在开发机上。主机填开发机的 Tailscale 地址，token 在开发机上运行 agy-remote token 查看。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = host,
                    onValueChange = { host = it },
                    label = { Text("主机") },
                    singleLine = true,
                    isError = hostError,
                    supportingText = {
                        Text(if (hostError) "只允许 100.64.0.0/10、*.ts.net 或 localhost" else "例如 100.100.34.127")
                    },
                    modifier = Modifier.fillMaxWidth().testTag("host"),
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit).take(5) },
                    label = { Text("端口") },
                    singleLine = true,
                    isError = portError,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth().testTag("port"),
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it.trim() },
                    label = { Text("Token") },
                    singleLine = true,
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = { TextButton(onClick = { showToken = !showToken }) { Text(if (showToken) "隐藏" else "显示") } },
                    modifier = Modifier.fillMaxWidth().testTag("token"),
                )
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("save_error"))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = { onSave(ConnectionConfig(host.trim(), portValue ?: 0, token)) },
                        enabled = canSave,
                        modifier = Modifier.testTag("save"),
                    ) { Text("保存并连接") }
                    if (onCancel != null) OutlinedButton(onClick = onCancel) { Text("取消") }
                }
                if (background != null) BackgroundSection(background)
                if (onForget != null) {
                    TextButton(onClick = onForget) { Text("清除已保存的连接信息", color = MaterialTheme.colorScheme.error) }
                }
            }
        }
    }
}
