package dev.agyremote.app.ui

import dev.agyremote.app.protocol.ToolContent
import dev.agyremote.app.session.ToolState
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** 工具调用在界面上的文案与数据抽取，纯函数，便于测试。 */
object ToolPresentation {
    fun kindLabel(kind: String?): String = when (kind) {
        "read" -> "读取"
        "edit" -> "编辑"
        "execute" -> "执行"
        "delete" -> "删除"
        "move" -> "移动"
        "search" -> "搜索"
        "fetch" -> "获取"
        "think" -> "思考"
        else -> "工具"
    }

    fun statusLabel(status: String?): String = when (status) {
        "pending" -> "等待批准"
        "in_progress" -> "运行中"
        "completed" -> "完成"
        "failed" -> "失败"
        else -> status.orEmpty()
    }

    fun command(call: ToolState): String? =
        ((call.rawInput as? JsonObject)?.get("CommandLine") as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** 命令输出：成功时是 {"output": "..."}，被拒绝或出错时可能是一段纯字符串。 */
    fun output(call: ToolState): String? = when (val raw = call.rawOutput) {
        is JsonObject -> (raw["output"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        is JsonPrimitive -> raw.takeIf { it.isString }?.content
        else -> null
    }

    fun diffs(call: ToolState): List<ToolContent.Diff> = call.content.filterIsInstance<ToolContent.Diff>()

    /** 工作目录的简短显示：家目录显示为 ~，其余取最后两级，/tmp/x 只取 x。 */
    fun shortPath(path: String?): String {
        if (path.isNullOrEmpty()) return ""
        val parts = path.split('/').filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "/"
            parts.size == 2 && parts[0] == "tmp" -> parts[1]
            parts.size == 2 && parts[0] == "Users" -> "~"
            else -> parts.takeLast(2).joinToString("/")
        }
    }
}
