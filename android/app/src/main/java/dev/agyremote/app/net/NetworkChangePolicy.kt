package dev.agyremote.app.net

/**
 * 默认网络回调的判定：注册时系统会立刻回调一次当前网络，之后每次 onAvailable 都意味着网络换了
 * （WiFi 与移动网络互切、重新联网），旧 socket 多半已经半开，应当立刻重连而不是等退避或 ping 超时。
 */
class NetworkChangePolicy {
    private var seenFirst = false

    /**
     * 返回 true 表示应当立刻重连。[connected] 是回调时连接是否已经建好：
     * 断网时启动，注册时没有回调，之后第一次联网的回调就是「网络恢复」，不能被当成注册时的那次吞掉。
     */
    @Synchronized
    fun onAvailable(connected: Boolean): Boolean {
        val changed = seenFirst || !connected
        seenFirst = true
        return changed
    }
}
