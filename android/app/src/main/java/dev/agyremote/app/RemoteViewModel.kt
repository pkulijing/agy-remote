package dev.agyremote.app

import androidx.lifecycle.ViewModel
import dev.agyremote.app.client.ConnectionConfig
import dev.agyremote.app.protocol.PermissionOption
import dev.agyremote.app.protocol.PermissionRequest
import dev.agyremote.app.protocol.SessionSummary
import dev.agyremote.app.session.RemoteUiState
import kotlinx.coroutines.flow.StateFlow

/** 界面用的外观：连接和状态都在进程级的 [RemoteHost] 里，Activity 重建、切后台都不影响。 */
class RemoteViewModel : ViewModel() {
    private val controller get() = RemoteHost.controller

    val ui: StateFlow<RemoteUiState> get() = controller.ui
    val config: StateFlow<ConnectionConfig?> get() = RemoteHost.config
    val saveError: StateFlow<String?> get() = RemoteHost.saveError
    val lastCwd: String get() = RemoteHost.lastCwd

    fun saveAndConnect(config: ConnectionConfig): Boolean = RemoteHost.saveAndConnect(config)

    fun forget() = RemoteHost.forget()

    fun refresh() = controller.refreshSessions()

    fun openSession(s: SessionSummary) = controller.openSession(s)

    fun openSessionById(id: String) = controller.openSessionById(id)

    fun closeSession() = controller.closeSession()

    fun newSession(cwd: String) {
        RemoteHost.saveLastCwd(cwd)
        controller.newSession(cwd)
    }

    fun send(text: String) = controller.send(text)

    fun cancel() = controller.cancel()

    fun answer(req: PermissionRequest, option: PermissionOption) = controller.answerPermission(req, option)

    fun clearError() = controller.clearError()
}
