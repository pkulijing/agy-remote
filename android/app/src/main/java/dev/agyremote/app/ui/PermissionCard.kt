package dev.agyremote.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.agyremote.app.protocol.PermissionOption
import dev.agyremote.app.protocol.PermissionRequest
import dev.agyremote.app.session.ToolState

/** agent 请求批准某个操作：展示它要做什么（命令或 diff），给出协议里的选项。 */
@Composable
fun PermissionCard(
    req: PermissionRequest,
    onAnswer: (PermissionRequest, PermissionOption) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val call = req.toolCall
    val asState = ToolState(
        id = call.id,
        title = call.title,
        kind = call.kind,
        rawInput = call.rawInput,
        content = call.content.orEmpty(),
    )
    Card(
        modifier.fillMaxWidth().testTag("permission_card"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "需要批准 · ${ToolPresentation.kindLabel(call.kind)}",
                style = MaterialTheme.typography.titleSmall,
            )
            Text(call.title.orEmpty(), style = MaterialTheme.typography.bodyMedium)
            ToolPresentation.command(asState)?.let { MonoBlock(it, maxHeight = 120) }
            ToolPresentation.diffs(asState).forEach { DiffView(it) }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                req.options.forEach { option ->
                    if (option.isAllow) {
                        Button(onClick = { onAnswer(req, option) }, enabled = enabled, modifier = Modifier.testTag("permission_${option.id}")) { Text(option.name) }
                    } else {
                        OutlinedButton(onClick = { onAnswer(req, option) }, enabled = enabled, modifier = Modifier.testTag("permission_${option.id}")) { Text(option.name) }
                    }
                }
            }
        }
    }
}
