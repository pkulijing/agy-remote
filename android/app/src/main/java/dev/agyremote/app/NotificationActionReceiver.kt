package dev.agyremote.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat

/** 通知上的按钮：答复权限请求、断开连接。进程被杀时连接也没了，没有什么可答复的。 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Notifier.ACTION_ANSWER -> {
                val sessionId = intent.getStringExtra(Notifier.EXTRA_SESSION_ID) ?: return
                val rpcKey = intent.getStringExtra(Notifier.EXTRA_RPC_KEY) ?: return
                val allow = intent.getBooleanExtra(Notifier.EXTRA_ALLOW, false)
                val controller = RemoteHost.controller
                val answered = controller.answerFromNotification(sessionId, rpcKey, allow)
                // 答复发出去了、或请求早已作废（别处答复、一轮结束）才撤通知；
                // 断线时没发出去，请求还在，通知要留着让用户再点
                if (answered || !controller.hasPending(sessionId, rpcKey)) {
                    NotificationManagerCompat.from(context).cancel(Notifier.notificationId("perm", rpcKey))
                }
            }
            Notifier.ACTION_DISCONNECT -> RemoteHost.disconnect()
        }
    }
}
