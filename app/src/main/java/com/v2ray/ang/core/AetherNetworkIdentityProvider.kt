package com.v2ray.ang.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.LogUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class AetherNetworkIdentity(val asn: Long, val isp: String?)

/** Queries the ISP of an explicitly selected physical uplink. The public IP is discarded. */
internal object AetherNetworkIdentityProvider {
    private const val RESPONSE_LIMIT = 8_192L

    private val client by lazy {
        OkHttpClient.Builder()
            .callTimeout(3, TimeUnit.SECONDS)
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val workerRequest by lazy {
        // The panel CDN forwards through a reverse proxy and exposes the proxy IP to Cloudflare.
        lookupRequest("https://v2meda-control.andro-meda.workers.dev/api/network-identity")
    }
    private val fallbackRequest by lazy { lookupRequest(AppConfig.IP_API_URL) }

    private fun lookupRequest(url: String) = Request.Builder().url(url)
        .header("Accept", "application/json")
        .header("User-Agent", "AndroNG")
        .build()

    /** Observes framework-selected internet uplinks, regardless of the app-facing VPN default. */
    fun observe(context: Context): Flow<Network?> = callbackFlow<Network?> {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        if (manager == null) {
            trySend(null)
            close()
            return@callbackFlow
        }

        var current = AetherRouteRefresh.directNetwork(context)
        trySend(current)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                current = network
                trySend(network)
            }

            override fun onLost(network: Network) {
                if (current == network) {
                    current = null
                    trySend(null)
                }
            }
        }
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            manager.requestNetwork(request, callback)
        } catch (error: RuntimeException) {
            LogUtil.w(AppConfig.TAG, "Aether ISP lookup could not observe the direct uplink", error)
            close()
            return@callbackFlow
        }
        awaitClose {
            try {
                manager.unregisterNetworkCallback(callback)
            } catch (error: IllegalArgumentException) {
                LogUtil.w(AppConfig.TAG, "Aether ISP lookup could not release its uplink callback", error)
            }
        }
    }.distinctUntilChanged()

    suspend fun identify(network: Network): AetherNetworkIdentity? {
        val directClient = HttpUtil.onDirectNetwork(client, network)
        return lookup(directClient, workerRequest) ?: lookup(directClient, fallbackRequest)
    }

    private suspend fun lookup(client: OkHttpClient, request: Request): AetherNetworkIdentity? = try {
        requestIdentity(client, request)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        LogUtil.w(AppConfig.TAG, "Aether ISP lookup failed on the direct uplink", HttpUtil.privateDownloadError(error))
        null
    }

    private suspend fun requestIdentity(client: OkHttpClient, request: Request): AetherNetworkIdentity? =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    try {
                        val identity = response.use {
                            if (!it.isSuccessful) throw IOException("ISP lookup HTTP ${it.code}")
                            val source = it.body?.source() ?: throw IOException("Missing ISP lookup response")
                            if (source.request(RESPONSE_LIMIT + 1)) throw IOException("ISP lookup response too large")
                            parse(source.readUtf8())
                        }
                        continuation.resume(identity)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                    }
                }
            })
        }

    internal fun parse(payload: String): AetherNetworkIdentity? {
        val data = JsonParser.parseString(payload).takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val asn = data.get("asn")?.takeIf { it.isJsonPrimitive }?.asString?.toLongOrNull()
            ?.takeIf { it in 1..4_294_967_295L } ?: return null
        val isp = sequenceOf("isp", "asn_organization", "organization")
            .mapNotNull { data.get(it)?.takeIf { field -> field.isJsonPrimitive && field.asJsonPrimitive.isString }?.asString }
            .map { name -> name.filterNot { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }.trim().take(120) }
            .firstOrNull { it.isNotBlank() }
        return AetherNetworkIdentity(asn, isp)
    }
}
