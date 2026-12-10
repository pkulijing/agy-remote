package dev.agyremote.app

import dev.agyremote.app.client.Transport
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class FakeConnection(val url: String, val listener: Transport.Listener) : Transport.Connection {
    val sent = mutableListOf<String>()
    var closed = false
    var cancelled = false

    /** 每发出一帧就回调，脚本化的假桥接用它来即时回应。 */
    var onSend: ((String) -> Unit)? = null

    override fun send(text: String): Boolean {
        if (closed) return false
        sent += text
        onSend?.invoke(text)
        return true
    }

    override fun close(code: Int, reason: String) {
        closed = true
    }

    override fun cancel() {
        closed = true
        cancelled = true
    }

    fun open() = listener.onOpen()

    fun receive(text: String) = listener.onMessage(text)

    fun serverClose(code: Int) {
        closed = true
        listener.onClosed(code, "")
    }

    fun fail() {
        closed = true
        listener.onFailure(java.io.IOException("boom"))
    }

    fun hello(): JsonObject = Json.parseToJsonElement(sent.first()).jsonObject["hello"]!!.jsonObject
}

class FakeTransport : Transport {
    val connections = mutableListOf<FakeConnection>()

    /** 新连接建立时的钩子，用来在握手前挂上 onSend。 */
    var onNewConnection: ((FakeConnection) -> Unit)? = null

    override fun open(url: String, listener: Transport.Listener): Transport.Connection =
        FakeConnection(url, listener).also {
            connections += it
            onNewConnection?.invoke(it)
        }
}
