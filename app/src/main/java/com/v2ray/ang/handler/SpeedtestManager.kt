package com.v2ray.ang.handler

import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.IPAPIInfo
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException

object SpeedtestManager {
    private const val REMOTE_IP_TIMEOUT_MS = 3_000
    private const val IP_LOOKUP_HEAD_START_MS = 450L
    private const val PUBLIC_IP_URL = "https://api64.ipify.org?format=json"
    private const val PUBLIC_IPV4_URL = "https://api.ipify.org?format=json"

    data class RemoteEndpointInfo(
        val country: String?,
        val ipAddress: String?,
        val delayMillis: Long? = null,
    )

    /**
     * Measures the time taken to establish a TCP connection to a given URL and port.
     *
     * @param url The URL to connect to.
     * @param port The port to connect to.
     * @return The connection time in milliseconds, or -1 if the connection failed.
     */
    fun socketConnectTime(url: String, port: Int, timeoutMs: Int = 1500, localPort: Int? = null): Long {
        var socket: Socket? = null
        val start = System.currentTimeMillis()

        try {
            socket = Socket()
            if (localPort != null) {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(localPort))
            }
            socket.connect(InetSocketAddress(url, port), timeoutMs)

            return System.currentTimeMillis() - start
        } catch (e: UnknownHostException) {
            LogUtil.e(AppConfig.TAG, "Unknown host: $url", e)
        } catch (e: IOException) {
            LogUtil.e(AppConfig.TAG, "socketConnectTime IOException: ${e.message}")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to establish socket connection to $url:$port", e)
        } finally {
            socket?.let { s ->
                try {
                    if (!s.isClosed) {
                        s.close()
                    }
                } catch (closeEx: IOException) {
                }
            }
        }
        return -1
    }

    suspend fun getRemoteIPInfo(
        timeoutMs: Int = REMOTE_IP_TIMEOUT_MS,
    ): RemoteEndpointInfo? {
        if (!SettingsManager.isLocalProxyKept()) return null
        val configuredUrl = MmkvManager.decodeSettingsString(AppConfig.PREF_IP_API_URL)

        val proxyUsername = SettingsManager.getSocksUsername()
        val proxyPassword = SettingsManager.getSocksPassword()
        val httpPort = SettingsManager.getHttpPort()
        if (httpPort !in 1..65535) return null
        val request = UrlContentRequest(
            url = null,
            timeout = timeoutMs,
            httpPort = httpPort,
            proxyUsername = proxyUsername,
            proxyPassword = proxyPassword
        )
        return lookupExitIp(configuredUrl, BuildConfig.CONTROL_PANEL_URL, timeoutMs) { url, followRedirects ->
            readRemoteIPInfo(request.copy(url = url), followRedirects)?.also { result ->
                if (BuildConfig.DEBUG && result.ipAddress != null) {
                    val source = when (url) {
                        PUBLIC_IP_URL -> "ipify"
                        PUBLIC_IPV4_URL -> "ipify-v4"
                        else -> "custom"
                    }
                    LogUtil.i(AppConfig.TAG, "Connection test: IP source=$source responseMs=${result.delayMillis}")
                }
            }
        }
    }

    internal suspend fun lookupExitIp(
        configuredUrl: String?,
        panelOrigin: String,
        timeoutMs: Int,
        lookup: suspend (url: String, followRedirects: Boolean) -> RemoteEndpointInfo?,
    ): RemoteEndpointInfo? = withTimeoutOrNull(timeoutMs.toLong()) {
        val panelUrl = panelOrigin.takeIf { it.isNotBlank() }?.let { "$it/api/connection-ip" }
        // Existing installs stored ip.sb as the default. Only an explicit alternative takes precedence.
        val customUrl = configuredUrl?.trim()?.takeIf {
            it.isNotEmpty() && it != AppConfig.IP_API_URL && it != panelUrl &&
                it != PUBLIC_IP_URL && it != PUBLIC_IPV4_URL
        }
        val builtInLookup: suspend () -> RemoteEndpointInfo? = {
            // The management endpoint can use a different exit than ordinary traffic.
            withTimeoutOrNull(timeoutMs * 3L / 4) {
                lookup(PUBLIC_IP_URL, false)?.takeIf { it.ipAddress != null }
            } ?: lookup(PUBLIC_IPV4_URL, false)?.takeIf { it.ipAddress != null }
        }
        if (customUrl == null) builtInLookup()
        else raceExitIpLookups(
            IP_LOOKUP_HEAD_START_MS,
            lookupWorker = { lookup(customUrl, true) },
            lookupFallback = builtInLookup,
        )?.first
    }

    /** Give our Worker a head start, then keep both routes eligible until one returns an IP. */
    internal suspend fun raceExitIpLookups(
        workerHeadStartMs: Long,
        lookupWorker: suspend () -> RemoteEndpointInfo?,
        lookupFallback: suspend () -> RemoteEndpointInfo?,
    ): Pair<RemoteEndpointInfo, Boolean>? = coroutineScope {
        val worker = async { lookupWorker()?.takeIf { it.ipAddress != null } }
        val fallback = async {
            if (withTimeoutOrNull(workerHeadStartMs) { worker.await() } != null) {
                null
            } else {
                lookupFallback()?.takeIf { it.ipAddress != null }
            }
        }
        try {
            select {
                worker.onAwait { result -> result?.let { it to true } ?: fallback.await()?.let { it to false } }
                fallback.onAwait { result -> result?.let { it to false } ?: worker.await()?.let { it to true } }
            }
        } finally {
            worker.cancel()
            fallback.cancel()
        }
    }

    private suspend fun readRemoteIPInfo(
        request: UrlContentRequest,
        followRedirects: Boolean = true,
    ): RemoteEndpointInfo? {
        val response = HttpUtil.getConnectionTestAddress(request, followRedirects) ?: return null
        val ipInfo = JsonUtil.fromJsonSafe(response.content, IPAPIInfo::class.java) ?: return null

        val ip = listOf(
            ipInfo.ip,
            ipInfo.clientIp,
            ipInfo.ip_addr,
            ipInfo.query
        ).firstOrNull { it != null && Utils.isPureIpAddress(it) }

        val country = listOf(
            ipInfo.country_code,
            ipInfo.country,
            ipInfo.countryCode,
            ipInfo.location?.country_code
        ).firstOrNull { !it.isNullOrBlank() }

        return RemoteEndpointInfo(
            country = country,
            ipAddress = ip,
            delayMillis = response.delayMillis.takeIf { ip != null },
        )
    }
}
