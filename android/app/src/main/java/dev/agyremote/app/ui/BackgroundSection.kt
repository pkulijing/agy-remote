package dev.agyremote.app.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/** 后台保活的前提：能弹通知、不被电池优化冻结网络。 */
data class BackgroundStatus(
    val notificationsEnabled: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val onOpenNotificationSettings: () -> Unit,
    val onRequestIgnoreBatteryOptimizations: () -> Unit,
)

@Composable
fun rememberBackgroundStatus(): BackgroundStatus {
    val context = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    val owner = LocalLifecycleOwner.current
    // 从系统设置页回来后重新读取状态
    DisposableEffect(owner) {
        val observer = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return remember(tick) {
        BackgroundStatus(
            notificationsEnabled = notificationsEnabled(context),
            ignoringBatteryOptimizations = context.getSystemService(PowerManager::class.java)
                .isIgnoringBatteryOptimizations(context.packageName),
            onOpenNotificationSettings = {
                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            },
            onRequestIgnoreBatteryOptimizations = {
                context.startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            },
        )
    }
}

private fun notificationsEnabled(context: Context): Boolean {
    if (Build.VERSION.SDK_INT >= 33 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
        return false
    }
    return NotificationManagerCompat.from(context).areNotificationsEnabled()
}

@Composable
fun BackgroundSection(status: BackgroundStatus) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("background_section")) {
        Text("后台与通知", style = MaterialTheme.typography.titleSmall)
        if (status.notificationsEnabled) {
            Text("通知已开启：app 在后台时，权限请求和任务结束会弹通知。", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                "通知未开启：app 在后台时收不到权限请求，agent 会一直等你。",
                color = MaterialTheme.colorScheme.error,
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = status.onOpenNotificationSettings) { Text("打开通知设置") }
        }
        if (status.ignoringBatteryOptimizations) {
            Text("已加入电池优化白名单。", style = MaterialTheme.typography.bodySmall)
        } else {
            Text(
                "未加入电池优化白名单：息屏一段时间后系统可能冻结网络，连接会断。",
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedButton(onClick = status.onRequestIgnoreBatteryOptimizations) { Text("加入白名单") }
        }
    }
}
