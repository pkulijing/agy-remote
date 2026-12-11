package dev.agyremote.app

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import dev.agyremote.app.client.ConnectionConfig
import dev.agyremote.app.client.ConnectionState
import dev.agyremote.app.client.OkHttpTransport
import dev.agyremote.app.data.KeystoreCipher
import dev.agyremote.app.data.SettingsStore
import dev.agyremote.app.session.RemoteController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 进程级的连接持有者：连接和会话状态不再随 Activity 生灭，前台服务与界面共用同一个 [RemoteController]
 * （桥接只允许一个客户端，两个连接会互相顶替）。由 [AgyApp] 在进程启动时初始化。
 */
object RemoteHost {
    private lateinit var app: Application
    private lateinit var store: SettingsStore

    lateinit var controller: RemoteController
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _config = MutableStateFlow<ConnectionConfig?>(null)
    val config: StateFlow<ConnectionConfig?> = _config.asStateFlow()

    private val _saveError = MutableStateFlow<String?>(null)

    /** 保存连接信息失败的原因（例如设备的 Keystore 不可用）；保存成功后清空。 */
    val saveError: StateFlow<String?> = _saveError.asStateFlow()

    private var startedActivities = 0
    private val _foreground = MutableStateFlow(false)

    /** 有 Activity 处于可见状态。通知只在 false 时才弹。 */
    val foreground: StateFlow<Boolean> = _foreground.asStateFlow()

    val lastCwd: String get() = store.lastCwd

    fun saveLastCwd(cwd: String) {
        store.lastCwd = cwd
    }

    fun init(application: Application) {
        if (::controller.isInitialized) return
        app = application
        store = SettingsStore(app.getSharedPreferences("agy_remote", Context.MODE_PRIVATE), KeystoreCipher())
        controller = RemoteController(OkHttpTransport(), scope)
        // 这里只读配置、不连接：进程可能只是被通知上的按钮拉起来，没有前台服务守着的连接不该存在。
        // 连接由 app 可见时的 [resumeIfNeeded] 和前台服务启动时的 [connectIfNeeded] 发起。
        _config.value = store.load()
    }

    /** 前台服务（含被系统重启的）起来后调用：保证连接在。 */
    fun connectIfNeeded() {
        val config = _config.value ?: return
        if (controller.ui.value.connection is ConnectionState.Disconnected) controller.connect(config)
    }

    /** token 无法安全保存时返回 false，不会退而求其次明文落盘。 */
    fun saveAndConnect(config: ConnectionConfig): Boolean {
        try {
            store.save(config)
        } catch (e: Exception) {
            _saveError.value = "无法安全保存 token：${e.message ?: e.javaClass.simpleName}"
            return false
        }
        _saveError.value = null
        _config.value = config
        controller.connect(config)
        ensureServiceRunning()
        return true
    }

    fun forget() {
        controller.disconnect()
        store.clear()
        _config.value = null
        app.stopService(Intent(app, ConnectionService::class.java))
    }

    /** 手动断开：停止连接与前台服务，但保留已保存的配置，下次打开 app 会重新连接。 */
    fun disconnect() {
        controller.disconnect()
        app.stopService(Intent(app, ConnectionService::class.java))
    }

    fun activityStarted() {
        startedActivities++
        _foreground.value = true
    }

    fun activityStopped() {
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
        _foreground.value = startedActivities > 0
    }

    /** app 可见时调用：手动断开后再打开 app 要重新连上，并保证前台服务在运行。 */
    fun resumeIfNeeded() {
        connectIfNeeded()
        ensureServiceRunning()
    }

    /** 已配置连接就保证前台服务在运行。只能在 app 可见时调用（后台启动前台服务会被系统拒绝）。 */
    fun ensureServiceRunning() {
        if (_config.value == null) return
        ContextCompat.startForegroundService(app, Intent(app, ConnectionService::class.java))
    }
}
