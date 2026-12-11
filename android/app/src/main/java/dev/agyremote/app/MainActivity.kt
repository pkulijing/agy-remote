package dev.agyremote.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import dev.agyremote.app.ui.AgyRemoteApp

class MainActivity : ComponentActivity() {
    private val viewModel: RemoteViewModel by viewModels()

    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        askForNotificationPermissionOnce()
        // 只在全新创建时处理；旋转等重建会带着原来的 intent，再处理一次会把用户从别的会话拉回来
        if (savedInstanceState == null) handleIntent(intent)
        setContent { AgyRemoteApp(viewModel) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        RemoteHost.activityStarted()
        RemoteHost.resumeIfNeeded()
    }

    override fun onStop() {
        RemoteHost.activityStopped()
        super.onStop()
    }

    private fun handleIntent(intent: Intent?) {
        // 点通知进来：直接打开对应会话
        intent?.getStringExtra(Notifier.EXTRA_SESSION_ID)?.let(viewModel::openSessionById)
    }

    /** Android 13+ 需要运行时授权才能弹通知。只在第一次启动时主动问；之后由设置页提示并引导。 */
    private fun askForNotificationPermissionOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val prefs = getSharedPreferences("agy_remote_ui", MODE_PRIVATE)
        if (granted || prefs.getBoolean("asked_notifications", false)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
