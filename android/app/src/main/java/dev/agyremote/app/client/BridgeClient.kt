package dev.agyremote.app.client

import dev.agyremote.app.protocol.BridgeFrame
import dev.agyremote.app.protocol.ClientFrames
import dev.agyremote.app.protocol.Rpc
import dev.agyremote.app.protocol.RpcMessage
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

data class ConnectionConfig(val host: String, val port: Int, val token: String) {
    val url: String
        get() {
            val h = host.trim().removePrefix("[").removeSuffix("]")
            return "ws://${if (':' in h) "[$h]" else h}:$port"
        }
}

enum class FailReason { Unauthorized, Superseded, HostNotAllowed }

sealed interface ConnectionState {
    data object Disconnected : ConnectionState

    data object Connecting : ConnectionState

    data class Connected(val epoch: String, val head: Long) : ConnectionState

    data class Reconnecting(val attempt: Int, val retryInMs: Long) : ConnectionState

    /** 终态：不会自动重试，需要用户处理（改 token、或在别的设备上被顶替）。 */
    data class Failed(val reason: FailReason) : ConnectionState
}

class Backoff(private val initialMs: Long = 1_000, private val maxMs: Long = 30_000) {
    private var next = initialMs

    fun next(): Long = next.also { next = min(next * 2, maxMs) }

    fun reset() {
        next = initialMs
    }
}

class NotConnectedException : IOException("not connected")

class ConnectionResetException(message: String) : IOException(message)

class RpcException(val error: JsonObject) :
    Exception((error["message"] as? JsonPrimitive)?.content ?: "rpc error")

/**
 * 与桥接服务的一条长连接：握手、按序号续传、断线重连、请求与响应的对应。
 *
 * 断线重连时，已发出但还没收到响应的请求保持挂起——agent 在断线期间产生的响应会在重连后
 * 随补发的事件到达。只有桥接要求重新同步（agent 重启、事件已被挤掉）时才会让它们失败。
 */
class BridgeClient(
    private val config: ConnectionConfig,
    private val transport: Transport,
    private val scope: CoroutineScope,
    private val backoff: Backoff = Backoff(),
) {
    companion object {
        const val HANDSHAKE_TIMEOUT_MS = 10_000L
        const val CLOSE_UNAUTHORIZED = 4401
        const val CLOSE_SUPERSEDED = 4001
    }

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _incoming = MutableSharedFlow<RpcMessage>(extraBufferCapacity = 4096)

    /** agent 发来的通知与请求（响应已经按 id 交给 [request] 的调用方，不在这里）。 */
    val incoming: SharedFlow<RpcMessage> = _incoming.asSharedFlow()

    private val _resyncs = MutableSharedFlow<BridgeFrame.ResyncRequired>(extraBufferCapacity = 16)

    /** 桥接要求重新同步：上层应对当前会话重新 session/load。 */
    val resyncs: SharedFlow<BridgeFrame.ResyncRequired> = _resyncs.asSharedFlow()

    private val pending = ConcurrentHashMap<Long, CompletableDeferred<JsonElement>>()
    private val nextId = AtomicLong(1)

    @Volatile private var conn: Transport.Connection? = null
    private var job: Job? = null

    // 以下两个游标只在连接循环协程里读写
    private var lastSeq: Long = 0
    private var lastEpoch: String? = null

    private sealed interface Ev {
        data object Open : Ev

        data class Msg(val text: String) : Ev

        data class Closed(val code: Int) : Ev

        data object Failure : Ev
    }

    @Synchronized
    fun connect() {
        if (job?.isActive == true) return
        if (!HostPolicy.isAllowed(config.host)) {
            _state.value = ConnectionState.Failed(FailReason.HostNotAllowed)
            return
        }
        job = scope.launch { run() }
    }

    @Synchronized
    fun disconnect() {
        job?.cancel()
        job = null
        conn?.cancel() // 不走关闭握手：连接可能还没建立起来，close 会等到建连超时
        conn = null
        _state.value = ConnectionState.Disconnected
        failPending("disconnected")
    }

    suspend fun request(method: String, params: JsonObject): JsonElement {
        val c = conn
        if (c == null || _state.value !is ConnectionState.Connected) throw NotConnectedException()
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonElement>()
        pending[id] = deferred
        try {
            if (!c.send(Rpc.request(id, method, params).toString())) throw NotConnectedException()
            return deferred.await()
        } finally {
            pending.remove(id)
        }
    }

    fun notify(method: String, params: JsonObject) {
        sendRaw(Rpc.notification(method, params).toString())
    }

    /** 回复 agent 发来的请求（如权限请求）；id 原样带回，保持字符串或数字类型。 */
    fun respond(id: JsonElement, result: JsonElement) {
        sendRaw(Rpc.response(id, result).toString())
    }

    private fun sendRaw(text: String) {
        val c = conn
        // hello/welcome 握手完成之前不能发任何别的帧：桥接把首帧不是 hello 的连接当作认证失败（4401），
        // 客户端会据此进入不再重试的终态。
        if (c == null || _state.value !is ConnectionState.Connected || !c.send(text)) throw NotConnectedException()
    }

    private suspend fun run() {
        var failures = 0
        while (true) {
            _state.value = ConnectionState.Connecting
            val events = Channel<Ev>(Channel.UNLIMITED)
            val c = try {
                transport.open(
                config.url,
                object : Transport.Listener {
                    override fun onOpen() {
                        events.trySend(Ev.Open)
                    }

                    override fun onMessage(text: String) {
                        events.trySend(Ev.Msg(text))
                    }

                    override fun onClosed(code: Int, reason: String) {
                        events.trySend(Ev.Closed(code))
                    }

                    override fun onFailure(cause: Throwable) {
                        events.trySend(Ev.Failure)
                    }
                },
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 地址能通过 HostPolicy 但传输层不接受（例如非法主机名）：当作终态，不能让协程崩掉整个 app
                _state.value = ConnectionState.Failed(FailReason.HostNotAllowed)
                failPending("connection failed: invalid address")
                return
            }
            conn = c

            var welcomed = false
            var terminal: FailReason? = null
            try {
                loop@ while (true) {
                    val ev = if (welcomed) {
                        events.receive()
                    } else {
                        withTimeoutOrNull(HANDSHAKE_TIMEOUT_MS) { events.receive() } ?: break@loop
                    }
                    when (ev) {
                        Ev.Open -> c.send(ClientFrames.hello(config.token, lastEpoch?.let { lastSeq }, lastEpoch))
                        is Ev.Msg -> if (handleFrame(ev.text)) {
                            welcomed = true
                            failures = 0
                            backoff.reset()
                        }
                        is Ev.Closed -> {
                            terminal = when (ev.code) {
                                CLOSE_UNAUTHORIZED -> FailReason.Unauthorized
                                CLOSE_SUPERSEDED -> FailReason.Superseded
                                else -> null
                            }
                            break@loop
                        }
                        Ev.Failure -> break@loop
                    }
                }
            } finally {
                // 被取消（disconnect、所属 scope 结束）时也要丢掉 socket，否则正在建立的连接会一直泄漏到建连超时
                c.cancel()
                if (conn === c) conn = null
                events.close()
            }

            if (terminal != null) {
                _state.value = ConnectionState.Failed(terminal)
                failPending("connection failed: $terminal")
                return
            }
            failures++
            val wait = backoff.next()
            _state.value = ConnectionState.Reconnecting(failures, wait)
            delay(wait)
        }
    }

    /** 返回 true 表示这是握手成功的 welcome 帧。 */
    private suspend fun handleFrame(text: String): Boolean {
        val frame = try {
            BridgeFrame.parse(text)
        } catch (e: Exception) {
            return false
        }
        when (frame) {
            is BridgeFrame.Welcome -> {
                if (lastEpoch == null) {
                    // 全新客户端：从 welcome 的 head 往后，之后断线重连才有正确的 since
                    lastEpoch = frame.epoch
                    lastSeq = frame.head
                }
                // epoch 不一致时桥接紧接着会发 resync_required，游标在那里重置
                _state.value = ConnectionState.Connected(frame.epoch, frame.head)
                return true
            }
            is BridgeFrame.Event -> {
                if (frame.seq <= lastSeq) return false // 补发与实时重叠时的重复事件
                lastSeq = frame.seq
                dispatch(frame.msg)
            }
            is BridgeFrame.ResyncRequired -> {
                lastEpoch = frame.epoch
                lastSeq = frame.head
                failPending("resync required: ${frame.reason}")
                _resyncs.emit(frame)
            }
            is BridgeFrame.Unknown -> Unit
        }
        return false
    }

    private suspend fun dispatch(msg: JsonObject) {
        val m = try {
            RpcMessage.classify(msg)
        } catch (e: IllegalArgumentException) {
            return
        }
        if (m is RpcMessage.Response) {
            val id = (m.id as? JsonPrimitive)?.longOrNull ?: return
            val waiter = pending.remove(id) ?: return // 属于上一次运行的响应，没人在等
            if (m.error != null) waiter.completeExceptionally(RpcException(m.error)) else waiter.complete(m.result ?: JsonNull)
        } else {
            _incoming.emit(m)
        }
    }

    private fun failPending(reason: String) {
        val e = ConnectionResetException(reason)
        for (id in pending.keys.toList()) pending.remove(id)?.completeExceptionally(e)
    }
}
