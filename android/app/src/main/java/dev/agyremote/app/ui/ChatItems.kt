package dev.agyremote.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.agyremote.app.protocol.ToolContent
import dev.agyremote.app.session.ChatItem
import dev.agyremote.app.session.ToolState

@Composable
fun ChatItemView(item: ChatItem, modifier: Modifier = Modifier) {
    when (item) {
        is ChatItem.UserMessage -> UserBubble(item.text, modifier)
        is ChatItem.AgentMessage -> SelectionContainer(modifier) {
            Text(item.text, style = MaterialTheme.typography.bodyLarge)
        }
        is ChatItem.Thought -> ThoughtView(item.text, modifier)
        is ChatItem.Tool -> ToolCard(item.call, modifier)
    }
}

@Composable
private fun UserBubble(text: String, modifier: Modifier) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.widthIn(max = 640.dp),
        ) {
            SelectionContainer {
                Text(text, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyLarge)
            }
        }
    }
}

@Composable
private fun ThoughtView(text: String, modifier: Modifier) {
    var expanded by rememberSaveable(text.length < 0) { mutableStateOf(false) }
    Column(modifier.clickable { expanded = !expanded }) {
        Text(
            if (expanded) "思考 ▾" else "思考 ▸",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (expanded) {
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                fontStyle = FontStyle.Italic,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun ToolCard(call: ToolState, modifier: Modifier = Modifier) {
    var expanded by rememberSaveable(call.id) { mutableStateOf(false) }
    val failed = call.status == "failed"
    Card(modifier.fillMaxWidth().testTag("tool:${call.id}")) {
        Column(Modifier.clickable { expanded = !expanded }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(ToolPresentation.kindLabel(call.kind), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Text(call.title ?: call.name.orEmpty(), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = if (expanded) 5 else 1)
                Text(
                    ToolPresentation.statusLabel(call.status),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) ToolDetails(call)
        }
    }
}

@Composable
private fun ToolDetails(call: ToolState) {
    ToolPresentation.command(call)?.let { MonoBlock(it) }
    ToolPresentation.diffs(call).forEach { DiffView(it) }
    ToolPresentation.output(call)?.let { out -> MonoBlock(out, maxHeight = 240) }
}

@Composable
fun MonoBlock(text: String, maxHeight: Int = 160) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(8.dp)) {
        Box(Modifier.heightIn(max = maxHeight.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
            SelectionContainer {
                Text(text, fontFamily = FontFamily.Monospace, fontSize = 12.sp, modifier = Modifier.padding(8.dp))
            }
        }
    }
}

private val AddedBg = Color(0x3328A745)
private val RemovedBg = Color(0x33D73A49)

@Composable
fun DiffView(diff: ToolContent.Diff, modifier: Modifier = Modifier) {
    val lines = remember(diff) { LineDiff.compute(diff.oldText, diff.newText) }
    val rows = remember(lines) { LineDiff.fold(lines, context = 3) }
    val added = lines.count { it.kind == DiffKind.Added }
    val removed = lines.count { it.kind == DiffKind.Removed }
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp)).testTag("diff"),
    ) {
        Text(
            "${diff.path.substringAfterLast('/')}  +$added −$removed",
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant).padding(horizontal = 8.dp, vertical = 4.dp),
        )
        Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()).horizontalScroll(rememberScrollState())) {
            rows.forEach { row ->
                when (row) {
                    is DiffRow.Skipped -> Text(
                        "⋯ ${row.count} 行未改动",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                    is DiffRow.Line -> {
                        val (bg, mark) = when (row.line.kind) {
                            DiffKind.Added -> AddedBg to "+ "
                            DiffKind.Removed -> RemovedBg to "- "
                            DiffKind.Context -> Color.Transparent to "  "
                        }
                        Text(
                            mark + row.line.text,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            softWrap = false,
                            modifier = Modifier.background(bg).padding(horizontal = 8.dp),
                        )
                    }
                }
            }
        }
    }
}
