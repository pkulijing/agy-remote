package dev.agyremote.app.session

import dev.agyremote.app.protocol.PermissionRequest
import kotlinx.serialization.json.JsonElement

/** 需要在界面之外让用户知道的事件（通知）。是否真的弹出由前台服务按 app 是否在前台决定。 */
sealed interface AppEvent {
    /** agent 请求权限。任何会话的请求都会发，不只是当前打开的。 */
    data class PermissionAsked(val request: PermissionRequest, val sessionTitle: String?) : AppEvent

    /** 这个权限请求已经有结论（在 app 里或通知上答复、别处答复、一轮结束或 agent 重启），对应通知该撤掉。 */
    data class PermissionResolved(val rpcId: JsonElement) : AppEvent

    /** 一轮结束。[failed] 为 true 表示请求出错而不是正常的 stopReason。 */
    data class TurnFinished(
        val sessionId: String,
        val sessionTitle: String?,
        val stopReason: String?,
        val failed: Boolean,
    ) : AppEvent
}
