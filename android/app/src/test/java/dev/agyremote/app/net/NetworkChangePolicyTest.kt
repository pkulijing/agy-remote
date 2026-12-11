package dev.agyremote.app.net

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NetworkChangePolicyTest {
    @Test
    fun theFirstCallbackIsIgnoredWhenTheConnectionIsAlreadyUp() {
        // 注册回调时系统会立刻回调一次当前网络，此时连接是刚建好的，不需要重连
        assertFalse(NetworkChangePolicy().onAvailable(connected = true))
    }

    @Test
    fun theFirstCallbackAfterStartingOfflineMeansTheNetworkCameBack() {
        // 断网时启动：注册时没有回调，之后第一次联网的回调就是「网络恢复」，不能被当成注册时的那次吞掉
        assertTrue(NetworkChangePolicy().onAvailable(connected = false))
    }

    @Test
    fun everyLaterAvailableCallbackMeansTheNetworkChanged() {
        val p = NetworkChangePolicy()
        p.onAvailable(connected = true)
        assertTrue(p.onAvailable(connected = true))
        assertTrue(p.onAvailable(connected = false))
    }
}
