package dev.agyremote.app.session

import dev.agyremote.app.protocol.PermissionRequest
import dev.agyremote.app.protocol.SessionUpdate
import kotlinx.serialization.json.JsonElement

/** 纯函数：把 ACP 事件归并成界面状态。不做任何 IO，便于用真实抓包回放测试。 */
object SessionReducer {
    private const val MAX_UNKNOWN = 50

    fun onPromptStarted(s: SessionState, text: String): SessionState = s.copy(
        items = s.items + ChatItem.UserMessage(text),
        busy = true,
        lastStopReason = null,
    )

    /** 一轮结束：权限请求只在一轮之内有效，结束后一律清掉（取消时尤其如此）。 */
    fun onPromptFinished(s: SessionState, stopReason: String): SessionState =
        s.copy(busy = false, lastStopReason = stopReason, pendingPermissions = emptyList())

    fun onPermissionRequest(s: SessionState, req: PermissionRequest): SessionState =
        s.copy(pendingPermissions = s.pendingPermissions.filterNot { it.rpcId == req.rpcId } + req)

    fun onPermissionAnswered(s: SessionState, rpcId: JsonElement): SessionState =
        s.copy(pendingPermissions = s.pendingPermissions.filterNot { it.rpcId == rpcId })

    /** 取消一轮：所有挂起的权限请求都已以 cancelled 作答，卡片不该再显示。 */
    fun onPermissionsCancelled(s: SessionState): SessionState = s.copy(pendingPermissions = emptyList())

    fun onUpdate(s: SessionState, u: SessionUpdate): SessionState = when (u) {
        is SessionUpdate.UserText -> s.copy(items = s.items.appendText(u.text, ChatItem::UserMessage))
        is SessionUpdate.AgentText -> s.copy(items = s.items.appendText(u.text, ChatItem::AgentMessage))
        is SessionUpdate.AgentThought -> s.copy(items = s.items.appendText(u.text, ChatItem::Thought))
        is SessionUpdate.ToolCall -> mergeToolCall(s, u)
        is SessionUpdate.Usage -> s.copy(usage = u)
        is SessionUpdate.Title -> s.copy(title = u.title)
        is SessionUpdate.Unknown -> s.copy(unknownUpdates = (s.unknownUpdates + u).takeLast(MAX_UNKNOWN))
        SessionUpdate.Ignored -> s
    }

    /** 末尾已经是同类文本条目就续写，否则新开一条：连续的流式分片合成一条消息。 */
    private inline fun <reified T : ChatItem.TextItem> List<ChatItem>.appendText(
        text: String,
        create: (String) -> T,
    ): List<ChatItem> {
        val last = lastOrNull()
        return if (last is T) dropLast(1) + last.append(text) else this + create(text)
    }

    private fun mergeToolCall(s: SessionState, u: SessionUpdate.ToolCall): SessionState {
        val index = s.items.indexOfFirst { it is ChatItem.Tool && it.call.id == u.id }
        val merged = if (index >= 0) {
            val old = (s.items[index] as ChatItem.Tool).call
            ToolState(
                id = u.id,
                title = u.title ?: old.title,
                kind = u.kind ?: old.kind,
                status = u.status ?: old.status,
                name = u.name ?: old.name,
                rawInput = u.rawInput ?: old.rawInput,
                rawOutput = u.rawOutput ?: old.rawOutput,
                content = u.content ?: old.content,
                locations = u.locations ?: old.locations,
            )
        } else {
            ToolState(
                id = u.id,
                title = u.title,
                kind = u.kind,
                status = u.status,
                name = u.name,
                rawInput = u.rawInput,
                rawOutput = u.rawOutput,
                content = u.content.orEmpty(),
                locations = u.locations.orEmpty(),
            )
        }
        val items = if (index >= 0) s.items.toMutableList().also { it[index] = ChatItem.Tool(merged) } else s.items + ChatItem.Tool(merged)
        // 工具状态离开 pending，说明这次权限已经有结论（本机或别处已答复），卡片不该再显示
        val pending = if (merged.status != null && merged.status != "pending") {
            s.pendingPermissions.filterNot { it.toolCall.id == u.id }
        } else {
            s.pendingPermissions
        }
        return s.copy(items = items, pendingPermissions = pending)
    }
}
