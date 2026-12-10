package dev.agyremote.app.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class SessionSummary(val id: String, val cwd: String?, val title: String?, val updatedAt: String?)

data class PermissionOption(val id: String, val name: String, val kind: String) {
    val isAllow: Boolean get() = kind.startsWith("allow")
}

data class PermissionRequest(
    val rpcId: JsonElement,
    val sessionId: String,
    val toolCall: SessionUpdate.ToolCall,
    val options: List<PermissionOption>,
)

sealed interface ToolContent {
    /** oldText 为空表示新建文件。 */
    data class Diff(val path: String, val oldText: String?, val newText: String) : ToolContent

    data class Text(val text: String) : ToolContent

    data class Other(val raw: JsonObject) : ToolContent
}

sealed interface SessionUpdate {
    data class UserText(val text: String) : SessionUpdate

    data class AgentText(val text: String) : SessionUpdate

    data class AgentThought(val text: String) : SessionUpdate

    /**
     * tool_call 与 tool_call_update 都是这个形状。除 id 外，字段缺失表示「这次没带」，
     * 归并时保留旧值。
     */
    data class ToolCall(
        val id: String,
        val title: String? = null,
        val kind: String? = null,
        val status: String? = null,
        val name: String? = null,
        val rawInput: JsonElement? = null,
        val rawOutput: JsonElement? = null,
        val content: List<ToolContent>? = null,
        val locations: List<String>? = null,
    ) : SessionUpdate

    data class Usage(val used: Long, val size: Long) : SessionUpdate

    data class Title(val title: String) : SessionUpdate

    /** 不认识的更新类型：保留原文，ACP 会演进，不能因此崩溃。 */
    data class Unknown(val type: String, val raw: JsonObject) : SessionUpdate

    /** 已知但界面不需要的更新（例如可用命令列表）。 */
    data object Ignored : SessionUpdate
}

object Acp {
    fun parseUpdate(params: JsonObject): Pair<String, SessionUpdate>? {
        val sessionId = params.str("sessionId") ?: return null
        val update = params["update"] as? JsonObject ?: return null
        val type = update.str("sessionUpdate") ?: return null
        return sessionId to when (type) {
            "agent_message_chunk" -> textOf(update)?.let(SessionUpdate::AgentText)
            "agent_thought_chunk" -> textOf(update)?.let(SessionUpdate::AgentThought)
            "user_message_chunk" -> textOf(update)?.let(SessionUpdate::UserText)
            "tool_call", "tool_call_update" -> parseToolCall(update)
            "usage_update" -> {
                val used = update.long("used")
                val size = update.long("size")
                if (used != null && size != null) SessionUpdate.Usage(used, size) else null
            }
            "session_info_update" -> update.str("title")?.let(SessionUpdate::Title)
            "available_commands_update" -> SessionUpdate.Ignored
            else -> null
        } .let { it ?: SessionUpdate.Unknown(type, update) }
    }

    private fun textOf(update: JsonObject): String? {
        val content = update["content"] as? JsonObject ?: return null
        return if (content.str("type") == "text") content.str("text") else null
    }

    private fun parseToolCall(o: JsonObject): SessionUpdate.ToolCall? {
        val id = o.str("toolCallId") ?: return null
        return SessionUpdate.ToolCall(
            id = id,
            title = o.str("title"),
            kind = o.str("kind"),
            status = o.str("status"),
            name = o.str("name"),
            rawInput = o["rawInput"],
            rawOutput = o["rawOutput"],
            content = (o["content"] as? JsonArray)?.map { parseToolContent(it) },
            locations = (o["locations"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.str("path") },
        )
    }

    private fun parseToolContent(e: JsonElement): ToolContent {
        val o = e as? JsonObject ?: return ToolContent.Other(JsonObject(emptyMap()))
        return when (o.str("type")) {
            "diff" -> {
                val path = o.str("path")
                val newText = o.str("newText")
                if (path != null && newText != null) ToolContent.Diff(path, o.str("oldText"), newText) else ToolContent.Other(o)
            }
            "content" -> {
                val inner = o["content"] as? JsonObject
                val text = inner?.takeIf { it.str("type") == "text" }?.str("text")
                if (text != null) ToolContent.Text(text) else ToolContent.Other(o)
            }
            else -> ToolContent.Other(o)
        }
    }

    fun parsePermissionRequest(req: RpcMessage.Request): PermissionRequest? {
        if (req.method != "session/request_permission") return null
        val sessionId = req.params.str("sessionId") ?: return null
        val toolCallObj = req.params["toolCall"] as? JsonObject ?: return null
        val toolCall = parseToolCall(toolCallObj) ?: return null
        val options = (req.params["options"] as? JsonArray).orEmpty().mapNotNull {
            val o = it as? JsonObject ?: return@mapNotNull null
            PermissionOption(o.str("optionId") ?: return@mapNotNull null, o.str("name").orEmpty(), o.str("kind").orEmpty())
        }
        return PermissionRequest(req.id, sessionId, toolCall, options)
    }

    fun parseSessionList(result: JsonObject): List<SessionSummary> =
        (result["sessions"] as? JsonArray).orEmpty().mapNotNull {
            val o = it as? JsonObject ?: return@mapNotNull null
            SessionSummary(o.str("sessionId") ?: return@mapNotNull null, o.str("cwd"), o.str("title"), o.str("updatedAt"))
        }

    fun stopReason(resp: RpcMessage.Response): String? = stopReasonOf(resp.result)

    fun stopReasonOf(result: JsonElement?): String? = (result as? JsonObject)?.str("stopReason")

    // ---- 请求构造 ----

    val initializeParams: JsonObject = buildJsonObject {
        put("protocolVersion", 1)
        put("clientCapabilities", JsonObject(emptyMap())) // 不声明 fs / terminal：agent 用自己远端的工具
        put("clientInfo", buildJsonObject { put("name", "agy-remote-android"); put("version", "0.1.0") })
    }

    fun sessionLoadParams(sessionId: String, cwd: String): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put("cwd", cwd)
        put("mcpServers", buildJsonArray { })
    }

    fun sessionNewParams(cwd: String): JsonObject = buildJsonObject {
        put("cwd", cwd)
        put("mcpServers", buildJsonArray { })
    }

    fun promptParams(sessionId: String, text: String): JsonObject = buildJsonObject {
        put("sessionId", sessionId)
        put(
            "prompt",
            buildJsonArray {
                add(buildJsonObject { put("type", "text"); put("text", text) })
            },
        )
    }

    fun cancelParams(sessionId: String): JsonObject = buildJsonObject { put("sessionId", sessionId) }

    fun permissionResult(optionId: String): JsonObject = buildJsonObject {
        put("outcome", buildJsonObject { put("outcome", "selected"); put("optionId", optionId) })
    }

    /** 取消一轮时，对挂起的权限请求的答复。 */
    fun permissionCancelled(): JsonObject = buildJsonObject {
        put("outcome", buildJsonObject { put("outcome", "cancelled") })
    }
}
