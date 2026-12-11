package dev.agyremote.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network

/** 监听默认网络：换了网络就通知上层立刻重连。判定逻辑在 [NetworkChangePolicy]。 */
class NetworkWatcher(context: Context, private val isConnected: () -> Boolean, private val onChanged: () -> Unit) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private val policy = NetworkChangePolicy()
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            if (policy.onAvailable(isConnected())) onChanged()
        }
    }

    fun start() = cm.registerDefaultNetworkCallback(callback)

    fun stop() = cm.unregisterNetworkCallback(callback)
}
