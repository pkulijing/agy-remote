package dev.agyremote.app.client

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

class OkHttpTransport(private val client: OkHttpClient = defaultClient()) : Transport {
    override fun open(url: String, listener: Transport.Listener): Transport.Connection {
        val ws = client.newWebSocket(
            Request.Builder().url(url).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen()

                override fun onMessage(webSocket: WebSocket, text: String) = listener.onMessage(text)

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    // 服务端发起的关闭：回应握手，同时立刻把关闭码交给上层（4401/4001 要据此判断是否重试）
                    webSocket.close(code, reason)
                    listener.onClosed(code, reason)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(code, reason)

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = listener.onFailure(t)
            },
        )
        return object : Transport.Connection {
            override fun send(text: String): Boolean = ws.send(text)

            override fun close(code: Int, reason: String) {
                ws.close(code, reason)
            }

            override fun cancel() = ws.cancel()
        }
    }

    companion object {
        /** 定期 ping：手机切网后半开的连接要靠它尽快发现并触发重连。 */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }
}
