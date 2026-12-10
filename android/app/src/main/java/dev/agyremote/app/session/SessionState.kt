package dev.agyremote.app.session

import dev.agyremote.app.protocol.PermissionRequest
import dev.agyremote.app.protocol.SessionUpdate
import dev.agyremote.app.protocol.ToolContent
import kotlinx.serialization.json.JsonElement

data class ToolState(
    val id: String,
    val title: String? = null,
    val kind: String? = null,
    val status: String? = null,
    val name: String? = null,
    val rawInput: JsonElement? = null,
    val rawOutput: JsonElement? = null,
    val content: List<ToolContent> = emptyList(),
    val locations: List<String> = emptyList(),
)

sealed interface ChatItem {
    /** 可以按分片追加文字的条目。 */
    sealed interface TextItem : ChatItem {
        val text: String

        fun append(more: String): TextItem
    }

    data class UserMessage(override val text: String) : TextItem {
        override fun append(more: String) = copy(text = text + more)
    }

    data class AgentMessage(override val text: String) : TextItem {
        override fun append(more: String) = copy(text = text + more)
    }

    data class Thought(override val text: String) : TextItem {
        override fun append(more: String) = copy(text = text + more)
    }

    data class Tool(val call: ToolState) : ChatItem
}

data class SessionState(
    val items: List<ChatItem> = emptyList(),
    val pendingPermissions: List<PermissionRequest> = emptyList(),
    val busy: Boolean = false,
    val title: String? = null,
    val usage: SessionUpdate.Usage? = null,
    val lastStopReason: String? = null,
    val unknownUpdates: List<SessionUpdate.Unknown> = emptyList(),
)
