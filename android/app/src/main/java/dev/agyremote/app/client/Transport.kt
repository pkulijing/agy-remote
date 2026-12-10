package dev.agyremote.app.client

/** WebSocket 传输的最小抽象：让重连、补发逻辑可以脱离 OkHttp 做确定性测试。 */
interface Transport {
    fun open(url: String, listener: Listener): Connection

    interface Connection {
        /** 连接未打开或已关闭时返回 false。 */
        fun send(text: String): Boolean

        fun close(code: Int, reason: String)

        /** 立即丢弃连接，不走关闭握手。 */
        fun cancel()
    }

    /** 回调可能来自任意线程。 */
    interface Listener {
        fun onOpen()

        fun onMessage(text: String)

        fun onClosed(code: Int, reason: String)

        fun onFailure(cause: Throwable)
    }
}
