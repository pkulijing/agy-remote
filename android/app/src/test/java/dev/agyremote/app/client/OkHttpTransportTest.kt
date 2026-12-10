package dev.agyremote.app.client

import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** 收到对端的关闭后必须回 close()，关闭握手才算完成，否则 MockWebServer 收尾会一直等。 */
private open class ClosingListener : WebSocketListener() {
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(code, reason)
    }
}

/** 用真实的 OkHttp WebSocket 连一个假桥接，验证传输层与 BridgeClient 的装配。 */
class OkHttpTransportTest {
    private lateinit var server: MockWebServer
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @BeforeTest
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @AfterTest
    fun tearDown() {
        scope.cancel()
        server.close()
    }

    private fun config() = ConnectionConfig("localhost", server.port, "tok")

    private fun client() = BridgeClient(config(), OkHttpTransport(), scope, Backoff(100, 200))

    /** 假桥接：收到 hello 回 welcome；其余帧交给 onFrame。 */
    private fun fakeBridge(
        epoch: String = "e1",
        received: LinkedBlockingQueue<String> = LinkedBlockingQueue(),
        onFrame: (WebSocket, String) -> Unit = { _, _ -> },
    ) = MockResponse.Builder().webSocketUpgrade(
        object : ClosingListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                received.put(text)
                val obj = Json.parseToJsonElement(text).jsonObject
                if (obj.containsKey("hello")) {
                    webSocket.send("""{"welcome":{"epoch":"$epoch","head":0}}""")
                } else {
                    onFrame(webSocket, text)
                }
            }
        },
    ).build()

    @Test
    fun handshakeAndRequestResponseOverRealWebSocket() = runBlocking {
        val received = LinkedBlockingQueue<String>()
        server.enqueue(
            fakeBridge(received = received) { ws, text ->
                val id = Json.parseToJsonElement(text).jsonObject["id"] as JsonPrimitive
                ws.send("""{"seq":1,"msg":{"jsonrpc":"2.0","id":${id.content},"result":{"sessions":[]}}}""")
            },
        )
        val c = client()
        c.connect()
        withTimeout(5_000) { c.state.first { it is ConnectionState.Connected } }
        val hello = Json.parseToJsonElement(received.poll(5, TimeUnit.SECONDS)!!).jsonObject["hello"]!!.jsonObject
        assertEquals("tok", (hello["token"] as JsonPrimitive).content)

        val result = withTimeout(5_000) { c.request("session/list", buildJsonObject { }) }
        assertEquals(true, result.jsonObject.containsKey("sessions"))
        c.disconnect()
    }

    @Test
    fun unauthorizedCloseFromServerIsTerminal() = runBlocking {
        server.enqueue(
            MockResponse.Builder().webSocketUpgrade(
                object : ClosingListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        webSocket.close(4401, "unauthorized")
                    }
                },
            ).build(),
        )
        val c = client()
        c.connect()
        val st = withTimeout(5_000) { c.state.first { it is ConnectionState.Failed } }
        assertEquals(ConnectionState.Failed(FailReason.Unauthorized), st)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun reconnectsAfterServerDropAndSendsSinceAndEpoch() = runBlocking {
        // 第一次连接：握手后推一条事件，然后服务端直接丢掉连接
        server.enqueue(
            MockResponse.Builder().webSocketUpgrade(
                object : ClosingListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        webSocket.send("""{"welcome":{"epoch":"e1","head":0}}""")
                        webSocket.send("""{"seq":1,"msg":{"jsonrpc":"2.0","method":"session/update","params":{}}}""")
                        webSocket.send("""{"seq":2,"msg":{"jsonrpc":"2.0","method":"session/update","params":{}}}""")
                        Thread.sleep(100)
                        webSocket.cancel()
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = Unit
                },
            ).build(),
        )
        val secondHello = LinkedBlockingQueue<String>()
        server.enqueue(fakeBridge(received = secondHello))

        val c = client()
        c.connect()
        val hello = secondHello.poll(10, TimeUnit.SECONDS)
        assertNotNull(hello, "客户端应在断线后重连")
        val h = Json.parseToJsonElement(hello).jsonObject["hello"]!!.jsonObject
        assertEquals("2", (h["since"] as JsonPrimitive).content)
        assertEquals("e1", (h["epoch"] as JsonPrimitive).content)
        withTimeout(5_000) { c.state.first { it is ConnectionState.Connected } }
        assertIs<ConnectionState.Connected>(c.state.value)
        c.disconnect()
    }
}
