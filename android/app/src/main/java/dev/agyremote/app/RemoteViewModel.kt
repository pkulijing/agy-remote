package dev.agyremote.app

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.agyremote.app.client.ConnectionConfig
import dev.agyremote.app.client.OkHttpTransport
import dev.agyremote.app.data.KeystoreCipher
import dev.agyremote.app.data.SettingsStore
import dev.agyremote.app.protocol.PermissionOption
import dev.agyremote.app.protocol.PermissionRequest
import dev.agyremote.app.protocol.SessionSummary
import dev.agyremote.app.session.RemoteController
import dev.agyremote.app.session.RemoteUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class RemoteViewModel(app: Application) : AndroidViewModel(app) {
    private val store = SettingsStore(app.getSharedPreferences("agy_remote", Context.MODE_PRIVATE), KeystoreCipher())
    private val controller = RemoteController(OkHttpTransport(), viewModelScope)

    val ui: StateFlow<RemoteUiState> = controller.ui

    private val _config = MutableStateFlow(store.load())
    val config: StateFlow<ConnectionConfig?> = _config.asStateFlow()

    init {
        _config.value?.let(controller::connect)
    }

    val lastCwd: String get() = store.lastCwd

    private val _saveError = MutableStateFlow<String?>(null)

    /** 保存连接信息失败的原因（例如设备的 Keystore 不可用）；保存成功后清空。 */
    val saveError: StateFlow<String?> = _saveError.asStateFlow()

    /** 保存成功并开始连接返回 true；token 无法安全保存时返回 false，不会退而求其次明文落盘。 */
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
        return true
    }

    fun forget() {
        controller.disconnect()
        store.clear()
        _config.value = null
    }

    fun refresh() = controller.refreshSessions()

    fun openSession(s: SessionSummary) = controller.openSession(s)

    fun closeSession() = controller.closeSession()

    fun newSession(cwd: String) {
        store.lastCwd = cwd
        controller.newSession(cwd)
    }

    fun send(text: String) = controller.send(text)

    fun cancel() = controller.cancel()

    fun answer(req: PermissionRequest, option: PermissionOption) = controller.answerPermission(req, option)

    fun clearError() = controller.clearError()

    override fun onCleared() {
        controller.disconnect()
    }
}
