package com.v2ray.ang.handler

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** Holds a request for the physical uplink while the background download uses it. */
internal suspend fun <T> withSubscriptionNetwork(context: Context, block: suspend (Network) -> T): T? {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return null
    manager.activeNetwork?.let { network ->
        val capabilities = manager.getNetworkCapabilities(network)
        if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true) {
            return block(network)
        }
    }
    val pending = CompletableDeferred<Network?>()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            pending.complete(network)
        }

        override fun onUnavailable() {
            pending.complete(null)
        }
    }
    val request = NetworkRequest.Builder()
        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        .build()
    try {
        manager.requestNetwork(request, callback)
    } catch (error: RuntimeException) {
        LogUtil.w(AppConfig.TAG, "Subscription update could not request a direct network", error)
        return null
    }
    return try {
        val network = withTimeoutOrNull(6_000L) { pending.await() } ?: return null
        block(network)
    } finally {
        try {
            manager.unregisterNetworkCallback(callback)
        } catch (error: IllegalArgumentException) {
            LogUtil.w(AppConfig.TAG, "Subscription update could not release its network request", error)
        }
    }
}
