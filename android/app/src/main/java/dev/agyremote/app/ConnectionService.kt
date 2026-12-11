package dev.agyremote.app

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import androidx.core.app.ServiceCompat
import dev.agyremote.app.client.ConnectionState
import dev.agyremote.app.net.NetworkWatcher
import dev.agyremote.app.session.AppEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * 前台服务：让进程在后台保持存活，连接不被系统回收；同时把权限请求、一轮结束变成通知。
 * 连接本身在 [RemoteHost]，这里只订阅，不持有第二条连接。
 */
@OptIn(FlowPreview::class)
class ConnectionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var notifier: Notifier
    private var networkWatcher: NetworkWatcher? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifier = Notifier(this)
        notifier.createChannels()
        ServiceCompat.startForeground(
            this,
            Notifier.CONNECTION_NOTIFICATION_ID,
            notifier.connectionNotification(RemoteHost.controller.ui.value.connection),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING,
        )

        val controller = RemoteHost.controller
        scope.launch {
            controller.ui.map { it.connection }.distinctUntilChanged().collect { state ->
                getSystemService(android.app.NotificationManager::class.java)
                    .notify(Notifier.CONNECTION_NOTIFICATION_ID, notifier.connectionNotification(state))
            }
        }
        scope.launch {
            controller.events.collect { e ->
                val foreground = RemoteHost.foreground.value
                when (e) {
                    is AppEvent.PermissionAsked -> if (!foreground) notifier.showPermission(e)
                    is AppEvent.PermissionResolved -> notifier.cancelPermission(e.rpcId)
                    is AppEvent.TurnFinished -> if (!foreground) notifier.showTurnFinished(e)
                }
            }
        }
        scope.launch {
            // 回到前台：界面里就能批准，通知撤掉；退到后台：此前一直在前台时到的请求没有发过通知，这里补发
            // 防抖：旋转屏幕时旧 Activity 先 onStop、新的才 onStart，不能把这一瞬间当成「退到后台」
            RemoteHost.foreground.debounce { if (it) 0L else BACKGROUND_DEBOUNCE_MS }.collect { foreground ->
                if (foreground) {
                    notifier.cancelAllPermissions()
                } else {
                    controller.pendingPermissions().forEach {
                        notifier.showPermission(AppEvent.PermissionAsked(it, controller.sessionTitle(it.sessionId)))
                    }
                }
            }
        }
        // 先发起连接再注册网络回调：注册时系统会立刻回调一次当前网络，那时连接应当已处于「正在建立」，
        // 不能被当成网络变化踢掉
        RemoteHost.connectIfNeeded()
        // 网络回调在系统的回调线程上，控制器只能在主线程上用
        networkWatcher = NetworkWatcher(
            this,
            // 「连接是好的或正在建立」：刚启动时握手还没完成，也不该因注册时的那次回调把它踢掉
            isConnected = { controller.ui.value.connection.let { it is ConnectionState.Connected || it is ConnectionState.Connecting } },
            onChanged = { scope.launch { controller.reconnectNow() } },
        ).also { it.start() }
    }

    private companion object {
        const val BACKGROUND_DEBOUNCE_MS = 1_000L
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        networkWatcher?.stop()
        notifier.cancelAllPermissions()
        scope.cancel()
        super.onDestroy()
    }
}
