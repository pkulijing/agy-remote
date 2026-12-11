package dev.agyremote.app.client

import dev.agyremote.app.FakeConnection
import dev.agyremote.app.FakeTransport
import dev.agyremote.app.protocol.RpcMessage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

@OptIn(ExperimentalCoroutinesApi::class)
class BridgeClientTest {
    private val config = ConnectionConfig("100.100.34.127", 8765, "tok")

    private fun welcome(epoch: String = "e1", head: Long = 0) = """{"welcome":{"epoch":"$epoch","head":$head}}"""

    private fun event(seq: Long, msg: String) = """{"seq":$seq,"msg":$msg}"""

    private fun TestScope.newClient(
        transport: FakeTransport,
        cfg: ConnectionConfig = config,
        backoff: Backoff = Backoff(1000, 8000),
    ) = BridgeClient(cfg, transport, backgroundScope, backoff)

    /** 连上并完成握手，返回这条连接。 */
    private fun TestScope.handshake(client: BridgeClient, transport: FakeTransport, epoch: String = "e1", head: Long = 0): FakeConnection {
        client.connect()
        runCurrent()
        val c = transport.connections.last()
        c.open()
        runCurrent()
        c.receive(welcome(epoch, head))
        runCurrent()
        return c
    }

    @Test
    fun sendsHelloWithTokenAndBecomesConnectedOnWelcome() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t, "e1", 0)
        assertEquals("ws://100.100.34.127:8765", c.url)
        assertEquals("tok", (c.hello()["token"] as JsonPrimitive).content)
        assertEquals(null, c.hello()["since"])
        assertEquals(ConnectionState.Connected("e1", 0), client.state.value)
    }

    @Test
    fun forwardsAgentMessagesAndDropsDuplicateSeq() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val got = mutableListOf<RpcMessage>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { client.incoming.toList(got) }
        runCurrent()
        val c = handshake(client, t)
        c.receive(event(1, """{"jsonrpc":"2.0","method":"session/update","params":{"x":1}}"""))
        c.receive(event(2, """{"jsonrpc":"2.0","method":"session/update","params":{"x":2}}"""))
        c.receive(event(2, """{"jsonrpc":"2.0","method":"session/update","params":{"x":2}}""")) // 重复
        runCurrent()
        assertEquals(2, got.size)
        assertIs<RpcMessage.Notification>(got[0])
    }

    @Test
    fun requestIsCorrelatedWithItsResponseById() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        val deferred = async(StandardTestDispatcher(testScheduler)) {
            client.request("session/list", buildJsonObject { })
        }
        runCurrent()
        val sent = Json.parseToJsonElement(c.sent.last()).jsonObject
        assertEquals("session/list", (sent["method"] as JsonPrimitive).content)
        val id = (sent["id"] as JsonPrimitive).content
        c.receive(event(1, """{"jsonrpc":"2.0","id":$id,"result":{"sessions":[]}}"""))
        runCurrent()
        val result = deferred.await().jsonObject
        assertTrue(result.containsKey("sessions"))
    }

    @Test
    fun errorResponseThrowsRpcException() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        val deferred = async(StandardTestDispatcher(testScheduler)) { runCatching { client.request("x", buildJsonObject { }) } }
        runCurrent()
        val id = (Json.parseToJsonElement(c.sent.last()).jsonObject["id"] as JsonPrimitive).content
        c.receive(event(1, """{"jsonrpc":"2.0","id":$id,"error":{"code":-32000,"message":"Authentication required"}}"""))
        runCurrent()
        val e = deferred.await().exceptionOrNull()
        assertIs<RpcException>(e)
        assertEquals("Authentication required", e.message)
    }

    @Test
    fun dropReconnectsWithSinceAndEpochAndPendingRequestSurvives() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c1 = handshake(client, t, "e1", 0)
        c1.receive(event(1, """{"jsonrpc":"2.0","method":"session/update","params":{}}"""))
        val deferred = async(StandardTestDispatcher(testScheduler)) { client.request("session/prompt", buildJsonObject { }) }
        runCurrent()
        val id = (Json.parseToJsonElement(c1.sent.last()).jsonObject["id"] as JsonPrimitive).content

        c1.fail()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1000), client.state.value)
        advanceTimeBy(1000)
        runCurrent()
        assertEquals(2, t.connections.size)
        val c2 = t.connections.last()
        c2.open()
        runCurrent()
        assertEquals("1", (c2.hello()["since"] as JsonPrimitive).content)
        assertEquals("e1", (c2.hello()["epoch"] as JsonPrimitive).content)
        c2.receive(welcome("e1", 3))
        // 断线期间 agent 已经回了 prompt 的响应，重连后补发过来
        c2.receive(event(2, """{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}"""))
        runCurrent()
        assertEquals("end_turn", (deferred.await().jsonObject["stopReason"] as JsonPrimitive).content)
    }

    @Test
    fun freshClientResumesFromWelcomeHeadNotFromZero() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c1 = handshake(client, t, "e1", 20)
        c1.fail()
        runCurrent()
        advanceTimeBy(1000)
        runCurrent()
        val c2 = t.connections.last()
        c2.open()
        runCurrent()
        assertEquals("20", (c2.hello()["since"] as JsonPrimitive).content)
    }

    @Test
    fun backoffGrowsAndResetsAfterSuccessfulHandshake() = runTest {
        val t = FakeTransport()
        val client = newClient(t, backoff = Backoff(1000, 8000))
        client.connect()
        runCurrent()
        val delays = mutableListOf<Long>()
        repeat(5) {
            t.connections.last().fail()
            runCurrent()
            val st = client.state.value
            assertIs<ConnectionState.Reconnecting>(st)
            delays += st.retryInMs
            advanceTimeBy(st.retryInMs)
            runCurrent()
        }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 8000L), delays)

        // 握手成功后重置
        val c = t.connections.last()
        c.open()
        runCurrent()
        c.receive(welcome())
        runCurrent()
        c.fail()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1000), client.state.value)
    }

    @Test
    fun resyncRequiredResetsCursorFailsPendingAndNotifies() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val reasons = mutableListOf<String>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { client.resyncs.collect { reasons += it.reason } }
        runCurrent()
        val c = handshake(client, t, "e1", 0)
        val deferred = async(StandardTestDispatcher(testScheduler)) { runCatching { client.request("session/prompt", buildJsonObject { }) } }
        runCurrent()

        c.receive("""{"resync_required":{"reason":"agent_restarted","epoch":"e2","head":0}}""")
        runCurrent()
        assertEquals(listOf("agent_restarted"), reasons)
        assertTrue(deferred.await().exceptionOrNull() is ConnectionResetException)

        // 之后重连用新的 epoch
        c.fail()
        runCurrent()
        advanceTimeBy(1000)
        runCurrent()
        val c2 = t.connections.last()
        c2.open()
        runCurrent()
        assertEquals("e2", (c2.hello()["epoch"] as JsonPrimitive).content)
        assertEquals("0", (c2.hello()["since"] as JsonPrimitive).content)
    }

    @Test
    fun unauthorizedCloseIsTerminalAndNeverRetries() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        client.connect()
        runCurrent()
        t.connections.last().apply { open(); serverClose(4401) }
        runCurrent()
        assertEquals(ConnectionState.Failed(FailReason.Unauthorized), client.state.value)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, t.connections.size)
    }

    @Test
    fun supersededCloseIsTerminalSoTwoClientsDoNotFightForTheSlot() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        c.serverClose(4001)
        runCurrent()
        assertEquals(ConnectionState.Failed(FailReason.Superseded), client.state.value)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, t.connections.size)
    }

    @Test
    fun serverShuttingDownIsRetried() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        c.serverClose(1001)
        runCurrent()
        assertIs<ConnectionState.Reconnecting>(client.state.value)
    }

    @Test
    fun handshakeThatNeverCompletesIsRetried() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        client.connect()
        runCurrent()
        t.connections.last().open() // 连上了但服务端一直不回 welcome
        runCurrent()
        advanceTimeBy(BridgeClient.HANDSHAKE_TIMEOUT_MS + 1)
        runCurrent()
        assertIs<ConnectionState.Reconnecting>(client.state.value)
    }

    @Test
    fun disconnectStopsReconnectingAndFailsPendingRequests() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        val deferred = async(StandardTestDispatcher(testScheduler)) { runCatching { client.request("x", buildJsonObject { }) } }
        runCurrent()
        client.disconnect()
        runCurrent()
        assertEquals(ConnectionState.Disconnected, client.state.value)
        assertTrue(c.closed)
        assertTrue(deferred.await().exceptionOrNull() is ConnectionResetException)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, t.connections.size)
    }

    @Test
    fun requestWhileNotConnectedFailsFast() = runTest {
        val client = newClient(FakeTransport())
        assertFailsWith<NotConnectedException> { client.request("x", buildJsonObject { }) }
    }

    @Test
    fun respondsToAgentRequestKeepingStringIdIntact() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val got = mutableListOf<RpcMessage>()
        backgroundScope.launch(StandardTestDispatcher(testScheduler)) { client.incoming.toList(got) }
        runCurrent()
        val c = handshake(client, t)
        c.receive(event(1, """{"jsonrpc":"2.0","id":"1","method":"session/request_permission","params":{}}"""))
        runCurrent()
        val req = got.single() as RpcMessage.Request
        client.respond(req.id, buildJsonObject { put("outcome", "x") })
        val sent = Json.parseToJsonElement(c.sent.last()).jsonObject
        assertEquals(JsonPrimitive("1"), sent["id"])
        assertTrue(sent.containsKey("result"))
    }

    @Test
    fun refusesHostsOutsideThePolicyWithoutOpeningAnySocket() = runTest {
        val t = FakeTransport()
        val client = newClient(t, cfg = ConnectionConfig("example.com", 8765, "tok"))
        client.connect()
        runCurrent()
        assertEquals(ConnectionState.Failed(FailReason.HostNotAllowed), client.state.value)
        assertEquals(0, t.connections.size)
    }

    @Test
    fun notifyAndRespondBeforeTheHandshakeCompletesAreRejectedAndNothingIsSent() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        client.connect()
        runCurrent()
        val c = t.connections.last()
        c.open()
        runCurrent() // 已发 hello，还没收到 welcome
        assertFailsWith<NotConnectedException> { client.notify("session/cancel", buildJsonObject { }) }
        assertFailsWith<NotConnectedException> { client.respond(JsonPrimitive("1"), buildJsonObject { }) }
        // hello 之前或握手未完成时发出其他帧，会被桥接当成认证失败（4401）而永久断开
        assertEquals(1, c.sent.size)
    }

    @Test
    fun disconnectWhileConnectingDropsTheSocketBeforeReturning() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        client.connect()
        runCurrent()
        client.disconnect()
        // 不再 runCurrent：调用返回时 socket 就已经被丢掉，不能依赖协程被取消后 finally 里的清理
        assertTrue(t.connections.last().cancelled)
    }

    @Test
    fun cancellingTheOwningScopeAlsoDropsTheSocket() = runTest {
        val t = FakeTransport()
        val job = Job()
        val client = BridgeClient(config, t, CoroutineScope(StandardTestDispatcher(testScheduler) + job), Backoff(1000, 8000))
        client.connect()
        runCurrent()
        job.cancel()
        runCurrent()
        assertTrue(t.connections.last().cancelled)
    }

    @Test
    fun ipv6LoopbackIsBracketedInTheUrl() {
        assertEquals("ws://[::1]:8765", ConnectionConfig("::1", 8765, "t").url)
        assertEquals("ws://localhost:18766", ConnectionConfig("localhost", 18766, "t").url)
    }

    @Test
    fun transportRefusingTheUrlFailsTheConnectionInsteadOfCrashing() = runTest {
        val t = object : Transport {
            override fun open(url: String, listener: Transport.Listener): Transport.Connection =
                throw IllegalArgumentException("Invalid URL host")
        }
        val client = BridgeClient(config, t, backgroundScope, Backoff(1000, 8000))
        client.connect()
        runCurrent()
        assertEquals(ConnectionState.Failed(FailReason.HostNotAllowed), client.state.value)
    }

    @Test
    fun reconnectNowSkipsTheBackoffWait() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        c.fail()
        runCurrent()
        assertEquals(ConnectionState.Reconnecting(1, 1000), client.state.value)

        client.reconnectNow()
        runCurrent() // 不推进虚拟时间
        assertEquals(2, t.connections.size)
        assertEquals(ConnectionState.Connecting, client.state.value)
    }

    @Test
    fun reconnectNowDropsALiveConnectionAndReconnectsAtOnce() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        client.reconnectNow() // 切网后旧 socket 多半已半开，不等 ping 超时
        runCurrent()
        assertTrue(c.cancelled)
        assertEquals(2, t.connections.size)
        // 新连接按已有游标续传
        val c2 = t.connections.last()
        c2.open()
        runCurrent()
        assertEquals("e1", (c2.hello()["epoch"] as JsonPrimitive).content)
    }

    @Test
    fun reconnectNowDoesNothingWhenNotStarted() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        client.reconnectNow()
        runCurrent()
        assertEquals(0, t.connections.size)
    }

    @Test
    fun aStaleReconnectRequestDoesNotShortenALaterBackoff() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        client.reconnectNow() // 连接中的这次踢走旧连接
        runCurrent()
        t.connections.last().fail()
        runCurrent()
        assertEquals(2, t.connections.size, "之后真正的失败仍要走退避")
        advanceTimeBy(999)
        runCurrent()
        assertEquals(2, t.connections.size)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(3, t.connections.size)
    }

    @Test
    fun reconnectNowInTheGapBetweenALostConnectionAndTheBackoffStillSkipsTheWait() = runTest {
        val t = FakeTransport()
        val client = newClient(t)
        val c = handshake(client, t)
        c.fail() // 连接循环还没来得及处理这次失败（状态仍是 Connected）
        client.reconnectNow()
        runCurrent()
        assertEquals(2, t.connections.size, "过渡窗口里的唤醒不能丢，否则要白等整个退避")
    }
}
