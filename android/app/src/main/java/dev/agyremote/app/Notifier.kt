package dev.agyremote.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.agyremote.app.client.ConnectionState
import dev.agyremote.app.session.AppEvent
import kotlinx.serialization.json.JsonElement

/** 通知的渠道、内容与动作。是否弹出由 [ConnectionService] 按 app 是否在前台决定。 */
class Notifier(private val context: Context) {
    private val manager = NotificationManagerCompat.from(context)
    private val postedApprovals = mutableMapOf<String, Int>() // rpcKey → 通知 id

    fun createChannels() {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_CONNECTION, "连接状态", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_APPROVAL, "权限请求", NotificationManager.IMPORTANCE_HIGH))
        nm.createNotificationChannel(NotificationChannel(CH_RESULT, "任务结束", NotificationManager.IMPORTANCE_DEFAULT))
    }

    fun connectionNotification(state: ConnectionState): android.app.Notification {
        val text = when (state) {
            is ConnectionState.Connected -> "已连接"
            ConnectionState.Connecting -> "正在连接…"
            is ConnectionState.Reconnecting -> "连接已断开，正在重连（第 ${state.attempt} 次）"
            is ConnectionState.Failed -> "连接失败，需要在 app 里处理"
            ConnectionState.Disconnected -> "未连接"
        }
        val stop = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, NotificationActionReceiver::class.java).setAction(ACTION_DISCONNECT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CH_CONNECTION)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("Agy Remote")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(null))
            .addAction(0, "断开", stop)
            .build()
    }

    fun showPermission(e: AppEvent.PermissionAsked) {
        val req = e.request
        val key = req.rpcId.toString()
        val id = notificationId("perm", key)
        postedApprovals[key] = id
        fun action(allow: Boolean, label: String): NotificationCompat.Action {
            val intent = Intent(context, NotificationActionReceiver::class.java)
                .setAction(ACTION_ANSWER)
                .putExtra(EXTRA_SESSION_ID, req.sessionId)
                .putExtra(EXTRA_RPC_KEY, key)
                .putExtra(EXTRA_ALLOW, allow)
            // requestCode 带上 allow：同一条通知的两个按钮不能共用一个 PendingIntent
            val pi = PendingIntent.getBroadcast(
                context,
                id * 2 + if (allow) 1 else 0,
                intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            return NotificationCompat.Action.Builder(0, label, pi).build()
        }
        val title = req.toolCall.title ?: req.toolCall.kind ?: "工具调用"
        val n = NotificationCompat.Builder(context, CH_APPROVAL)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle("需要批准：$title")
            .setContentText(e.sessionTitle ?: "会话 ${req.sessionId.take(8)}")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(openApp(req.sessionId))
            .addAction(action(true, "允许"))
            .addAction(action(false, "拒绝"))
            .build()
        notify(id, n)
    }

    fun cancelPermission(rpcId: JsonElement) {
        postedApprovals.remove(rpcId.toString())?.let { manager.cancel(it) }
    }

    fun cancelAllPermissions() {
        postedApprovals.values.forEach { manager.cancel(it) }
        postedApprovals.clear()
    }

    fun showTurnFinished(e: AppEvent.TurnFinished) {
        val text = when {
            e.failed -> "出错了"
            e.stopReason == "cancelled" -> "已取消"
            else -> "已完成"
        }
        val n = NotificationCompat.Builder(context, CH_RESULT)
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentTitle(e.sessionTitle ?: "会话 ${e.sessionId.take(8)}")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openApp(e.sessionId))
            .build()
        notify(notificationId("done", e.sessionId), n)
    }

    private fun notify(id: Int, n: android.app.Notification) {
        // 没有通知权限时 notify 会静默失败；界面里的设置页会提示这一点
        if (manager.areNotificationsEnabled()) {
            @Suppress("MissingPermission")
            manager.notify(id, n)
        }
    }

    private fun openApp(sessionId: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (sessionId != null) intent.putExtra(EXTRA_SESSION_ID, sessionId)
        return PendingIntent.getActivity(
            context,
            (sessionId ?: "").hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    companion object {
        const val CH_CONNECTION = "connection"
        const val CH_APPROVAL = "approval"
        const val CH_RESULT = "result"
        const val ACTION_ANSWER = "dev.agyremote.app.ANSWER"
        const val ACTION_DISCONNECT = "dev.agyremote.app.DISCONNECT"
        const val EXTRA_SESSION_ID = "session_id"
        const val EXTRA_RPC_KEY = "rpc_key"
        const val EXTRA_ALLOW = "allow"
        const val CONNECTION_NOTIFICATION_ID = 1

        /** 通知 id 要稳定（同一个请求能被撤销），并避开常驻通知的 id。 */
        fun notificationId(kind: String, key: String): Int = (kind + key).hashCode().let { if (it == CONNECTION_NOTIFICATION_ID) it + 1 else it }
    }
}
