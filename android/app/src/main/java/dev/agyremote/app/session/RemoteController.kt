package dev.agyremote.app.session

import dev.agyremote.app.client.BridgeClient
import dev.agyremote.app.client.ConnectionConfig
import dev.agyremote.app.client.ConnectionResetException
import dev.agyremote.app.client.ConnectionState
import dev.agyremote.app.client.NotConnectedException
import dev.agyremote.app.client.RpcException
import dev.agyremote.app.client.Transport
import dev.agyremote.app.protocol.Acp
import dev.agyremote.app.protocol.PermissionOption
import dev.agyremote.app.protocol.PermissionRequest
import dev.agyremote.app.protocol.RpcMessage
import dev.agyremote.app.protocol.SessionSummary
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class RemoteUiState(
    val connection: ConnectionState = ConnectionState.Disconnected,
    val sessions: List<SessionSummary> = emptyList(),
    val sessionsLoading: Boolean = false,
    val selected: SessionSummary? = null,
    val loadingHistory: Boolean = false,

    /** 这个会话只能续接、看不到历史（例如桌面端创建的会话，session/load 报 Session not found）。 */
    val historyUnavailable: Boolean = false,
    val chat: SessionState = SessionState(),
    val error: String? = null,
)

class RequestTimeoutException(method: String) : IOException("请求超时：$method")

/**
 * 把连接（[BridgeClient]）、协议事件与界面状态串起来：初始化、会话列表、打开会话、发提示词、
 * 批准权限、取消，以及桥接要求重新同步时重建当前会话。不依赖 Android，可以脱离设备测试。
 *
 * 一次 [connect] 对应一个连接级作用域：[disconnect]（或重新 connect）会取消它名下所有还在飞的协程，
 * 所以旧连接上的请求完成或失败时，不会再写回新状态。
 */
class RemoteController(
    private val transport: Transport,
    private val scope: CoroutineScope,
) {
    companion object {
        /** 控制类请求（初始化、列表、加载会话）的超时。丢了响应也不能让后续连接永远卡在初始化锁上。 */
        const val RPC_TIMEOUT_MS = 30_000L
    }

    private val _ui = MutableStateFlow(RemoteUiState())
    val ui: StateFlow<RemoteUiState> = _ui.asStateFlow()

    private var client: BridgeClient? = null
    private var connScope: CoroutineScope? = null
    private val initLock = Mutex()
    private val reloadLock = Mutex()
    private var initializedEpoch: String? = null
    private var openGeneration = 0
    private var listRequests = 0

    /** agent 重启后，当前会话还没在新进程里重建；重建成功前一直为 true，重连时会补做。 */
    private var needsReload = false

    fun connect(config: ConnectionConfig) {
        disconnect()
        val s = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        connScope = s
        val c = BridgeClient(config, transport, s)
        client = c
        // UNDISPATCHED：先订阅再连接，保证不会漏掉握手之后的第一批事件
        s.launch(start = CoroutineStart.UNDISPATCHED) {
            c.state.collect { st ->
                _ui.update { it.copy(connection = st) }
                if (st is ConnectionState.Connected) s.launch { onConnected(c, st.epoch) }
            }
        }
        s.launch(start = CoroutineStart.UNDISPATCHED) { c.incoming.collect(::onIncoming) }
        s.launch(start = CoroutineStart.UNDISPATCHED) { c.resyncs.collect { onResyncFrame(s, c, it.epoch) } }
        c.connect()
    }

    fun disconnect() {
        connScope?.cancel()
        connScope = null
        client?.disconnect()
        client = null
        initializedEpoch = null
        needsReload = false
        _ui.value = RemoteUiState()
    }

    fun refreshSessions() {
        val c = client ?: return
        connScope?.launch { guarded { loadSessions(c) } }
    }

    fun openSession(s: SessionSummary) {
        val c = client ?: return
        val generation = ++openGeneration
        needsReload = false
        _ui.update { it.copy(selected = s, chat = SessionState(), loadingHistory = true, historyUnavailable = false, error = null) }
        connScope?.launch { guarded(generation) { loadHistory(c, s, generation) } }
    }

    /** 返回会话列表（手机单栏布局的「返回」）。 */
    fun closeSession() {
        openGeneration++
        needsReload = false
        _ui.update { it.copy(selected = null, chat = SessionState(), loadingHistory = false, historyUnavailable = false) }
    }

    fun newSession(cwd: String) {
        val c = client ?: return
        val generation = openGeneration
        connScope?.launch {
            guarded(generation) {
                val result = rpc(c, "session/new", Acp.sessionNewParams(cwd)) as? JsonObject
                val id = (result?.get("sessionId") as? JsonPrimitive)?.content ?: error("session/new returned no sessionId")
                // 等待期间用户又打开了别的会话（或返回了列表）：不能抢走他的选择
                if (generation != openGeneration) return@guarded
                openGeneration++ // 之后才到的旧会话的完成/失败回调不能再写进这个新会话
                needsReload = false
                _ui.update {
                    it.copy(selected = SessionSummary(id, cwd, null, null), chat = SessionState(), loadingHistory = false, historyUnavailable = false)
                }
            }
        }
    }

    fun send(text: String) {
        val state = _ui.value
        if (text.isBlank()) return
        val c = client
        val s = connScope
        if (c == null || s == null || state.connection !is ConnectionState.Connected) {
            setError("未连接到桥接服务")
            return
        }
        val session = state.selected ?: return
        if (state.chat.busy) return
        if (state.loadingHistory || needsReload) {
            setError("正在恢复会话，请稍候")
            // 上一次重建失败、连接却还在：不会有别的流程来重试了，这里顺手补做
            if (!state.loadingHistory) {
                val epoch = state.connection.epoch
                s.launch { guarded { ensureInitialized(c, epoch); reloadSelected(c) } }
            }
            return
        }
        val generation = openGeneration
        _ui.update { it.copy(chat = SessionReducer.onPromptStarted(it.chat, text), error = null) }
        s.launch {
            try {
                val result = c.request("session/prompt", Acp.promptParams(session.id, text)) // 一轮可能很久，不设超时
                val reason = Acp.stopReasonOf(result) ?: "end_turn"
                ifStillShowing(c, session.id, generation) { _ui.update { it.copy(chat = SessionReducer.onPromptFinished(it.chat, reason)) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: ConnectionResetException) {
                ifStillShowing(c, session.id, generation) {
                    _ui.update { it.copy(chat = it.chat.copy(busy = false), error = "这一轮被中断了（agent 已重启或连接被重置）") }
                }
            } catch (e: Exception) {
                ifStillShowing(c, session.id, generation) { _ui.update { it.copy(chat = it.chat.copy(busy = false), error = describe(e)) } }
            }
        }
    }

    fun cancel() {
        val session = _ui.value.selected ?: return
        val c = client ?: return
        try {
            c.notify("session/cancel", Acp.cancelParams(session.id))
            // ACP：取消一轮时，挂起的权限请求要以 cancelled 作答，agent 才不会一直等
            // 逐张回复并立刻移除：中途断线时，已答复的卡片不会还挂在界面上
            for (p in _ui.value.chat.pendingPermissions) {
                c.respond(p.rpcId, Acp.permissionCancelled())
                _ui.update { it.copy(chat = SessionReducer.onPermissionAnswered(it.chat, p.rpcId)) }
            }
            _ui.update { it.copy(chat = SessionReducer.onPermissionsCancelled(it.chat)) }
        } catch (e: Exception) {
            setError(describe(e))
        }
    }

    fun answerPermission(req: PermissionRequest, option: PermissionOption) {
        val c = client ?: return
        try {
            c.respond(req.rpcId, Acp.permissionResult(option.id))
            _ui.update { it.copy(chat = SessionReducer.onPermissionAnswered(it.chat, req.rpcId)) }
        } catch (e: Exception) {
            setError(describe(e))
        }
    }

    fun clearError() = _ui.update { it.copy(error = null) }

    // ---- 内部 ----

    private suspend fun onConnected(c: BridgeClient, epoch: String) = guarded {
        ensureInitialized(c, epoch)
        loadSessions(c)
        if (needsReload) reloadSelected(c) // 上一次重新同步没做完就又断线了：补做
    }

    /** 同步部分：立刻让界面反映「旧 agent 的对话已经失效」，之后的重建在协程里做。 */
    private fun onResyncFrame(s: CoroutineScope, c: BridgeClient, epoch: String) {
        if (_ui.value.selected != null) {
            needsReload = true
            openGeneration++
            _ui.update { it.copy(chat = SessionState(), loadingHistory = true, historyUnavailable = false) }
        }
        val generation = openGeneration
        s.launch { onResync(c, epoch, generation) }
    }

    private suspend fun onResync(c: BridgeClient, epoch: String, generation: Int) = guarded {
        // agent 重启了：先重新初始化，再重建正在看的会话
        var started = false
        try {
            ensureInitialized(c, epoch)
            loadSessions(c)
            started = true
        } finally {
            // 还没轮到重建就失败了：onResyncFrame 打开的加载态没人会关，这里关掉；needsReload 保留，之后重连或发送时补做
            if (!started && generation == openGeneration) _ui.update { it.copy(loadingHistory = false) }
        }
        reloadSelected(c)
    }

    /**
     * 握手后的补做与 resync 都可能要求重建当前会话，两条路径同时到达时只做一次：
     * 串行执行，后到的发现 [needsReload] 已被前一次清掉就直接返回。
     */
    private suspend fun reloadSelected(c: BridgeClient) = reloadLock.withLock {
        val selected = _ui.value.selected
        if (selected == null) {
            needsReload = false
            return@withLock
        }
        if (!needsReload) return@withLock
        val generation = ++openGeneration
        _ui.update { it.copy(chat = SessionState(), loadingHistory = true, historyUnavailable = false) }
        loadHistory(c, selected, generation)
        if (generation == openGeneration) needsReload = false
    }

    /** 同一个 agent 进程（epoch）只初始化一次；握手与重新同步可能并发触发，用锁串行。 */
    private suspend fun ensureInitialized(c: BridgeClient, epoch: String) = initLock.withLock {
        if (initializedEpoch != epoch) {
            rpc(c, "initialize", Acp.initializeParams)
            initializedEpoch = epoch
        }
    }

    private suspend fun loadSessions(c: BridgeClient) {
        val ticket = ++listRequests
        _ui.update { it.copy(sessionsLoading = true) }
        try {
            val result = rpc(c, "session/list", JsonObject(emptyMap())) as? JsonObject
            val sessions = result?.let(Acp::parseSessionList).orEmpty().sortedByDescending { it.updatedAt }
            if (ticket == listRequests) _ui.update { it.copy(sessions = sessions) }
        } finally {
            if (ticket == listRequests) _ui.update { it.copy(sessionsLoading = false) }
        }
    }

    private suspend fun loadHistory(c: BridgeClient, s: SessionSummary, generation: Int) {
        try {
            val params = Acp.sessionLoadParams(s.id, s.cwd ?: "/")
            try {
                rpc(c, "session/load", params)
            } catch (e: RpcException) {
                // 桌面端创建的会话会出现在列表里，但 session/load 找不到它；session/resume 可以接上，只是没有历史。
                if (!e.isSessionNotFound()) throw e
                rpc(c, "session/resume", params)
                if (generation == openGeneration) _ui.update { it.copy(historyUnavailable = true) }
            }
        } finally {
            if (generation == openGeneration) _ui.update { it.copy(loadingHistory = false) }
        }
    }

    private fun RpcException.isSessionNotFound() = message.orEmpty().contains("not found", ignoreCase = true)

    /** 控制类请求带超时：响应丢了就报错，不能一直占着初始化锁。 */
    private suspend fun rpc(c: BridgeClient, method: String, params: JsonObject): JsonElement =
        withTimeoutOrNull(RPC_TIMEOUT_MS) { c.request(method, params) } ?: throw RequestTimeoutException(method)

    private inline fun ifStillShowing(c: BridgeClient, sessionId: String, generation: Int, block: () -> Unit) {
        if (client === c && generation == openGeneration && _ui.value.selected?.id == sessionId) block()
    }

    private fun onIncoming(m: RpcMessage) {
        val selectedId = _ui.value.selected?.id ?: return
        when (m) {
            is RpcMessage.Notification -> {
                if (m.method != "session/update") return
                val (sessionId, update) = Acp.parseUpdate(m.params) ?: return
                if (sessionId == selectedId) _ui.update { it.copy(chat = SessionReducer.onUpdate(it.chat, update)) }
            }
            is RpcMessage.Request -> {
                val req = Acp.parsePermissionRequest(m) ?: return
                if (req.sessionId == selectedId) _ui.update { it.copy(chat = SessionReducer.onPermissionRequest(it.chat, req)) }
            }
            is RpcMessage.Response -> Unit
        }
    }

    /**
     * [generation] 不为空时，只有它仍是最新一次打开会话的代际才报错：
     * 已经被用户切走的会话，它的失败不该显示在新会话上。
     */
    private suspend fun guarded(generation: Int? = null, block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ConnectionResetException) {
            // 断开或重新同步打断了请求，由对应的流程接手，不是错误
        } catch (e: Exception) {
            if (generation == null || generation == openGeneration) setError(describe(e))
        }
    }

    private fun describe(e: Exception): String = when (e) {
        is NotConnectedException -> "未连接到桥接服务"
        else -> e.message ?: e.toString()
    }

    private fun setError(message: String) = _ui.update { it.copy(error = message) }
}
