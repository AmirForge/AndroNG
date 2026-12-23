package com.v2ray.ang.core

import android.os.SystemClock
import com.v2ray.ang.AppConfig
import com.v2ray.ang.util.HttpUtil
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.Handshake
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import kotlin.coroutines.resume

internal object InstagramDiagnostics {
    private const val SAMPLE_BYTES = 8_192L
    private val page = AetherSocialProbe.Site.INSTAGRAM.url
    private val media = AetherEndpointSpeedTest.INSTAGRAM_ASSET
    private val endpoints = listOf(
        "page" to page,
        "media" to media,
        "youtube_204" to AppConfig.YOUTUBE_REACHABILITY_URL,
        "instagram_icon" to AppConfig.INSTAGRAM_REACHABILITY_URL,
    )

    const val RELAY_CLOSE_OLD = "relay_close_old"
    const val AUTO_HEAL_TRIGGER = "auto_heal_trigger"
    const val HEAL_LADDER = "heal_ladder"

    fun enabled(key: String): Boolean = try {
        com.v2ray.ang.handler.MmkvManager.decodeSettingsBool(key, true)
    } catch (error: Exception) {
        VpnDiagnosticJournal.record("heal_skipped reason=flag_read_failed flag=$key error=${error.javaClass.simpleName}")
        false
    }

    fun previousSuspicious(lastFailure: Long?, now: Long, recovery: Boolean): Boolean =
        recovery || lastFailure != null && now - lastFailure in 0L..120_000L

    fun isRouteFailure(line: String): Boolean =
        listOf("handshake failed", "sslhandshakeexception", "tls alert", "timed out", "timeout", "connection reset", "unexpected eof")
            .any { line.contains(it, ignoreCase = true) }

    enum class NetworkState { OFFLINE, UNVALIDATED, UNKNOWN, VALIDATED;
        fun permits(step: Int): Boolean = this != OFFLINE && (step <= 2 || this == VALIDATED)
        fun permitsRepair(step: Int, direct204: Boolean): Boolean =
            permits(step) && direct204
    }

    internal object StandbyPolicy {
        const val INTERVAL = 2_000L
        const val TIMEOUT = 3_000
        fun fresh(age: Long) = age in 0L..30_000L
        fun confirmed(initialInstagramFailure: Boolean, stillFailing: Boolean) =
            initialInstagramFailure && stillFailing
        fun switchAllowed(firstOk: Boolean, secondOk: Boolean, age: Long, sinceSwitch: Long) =
            !firstOk && !secondOk && fresh(age) && sinceSwitch >= 5_000L
    }

    class FailureWindow {
        private val samples = ArrayDeque<Boolean>()
        fun add(passed: Boolean): Boolean {
            if (samples.size == 5) samples.removeFirst()
            samples.addLast(passed)
            if (samples.count { !it } < 3) return false
            samples.clear()
            return true
        }
        fun reset() = samples.clear()
    }

    // A working listener or either successful independent request vetoes a disruptive restart.
    fun localFault(firstListener: Boolean, secondListener: Boolean, control: Boolean) =
        !firstListener && !secondListener && !control

    // Called after confirming service failures and checking the underlying network.
    fun savedRouteRecoveryNeeded(listenerOpen: Boolean, liveControlPassed: Boolean) =
        listenerOpen && !liveControlPassed

    class HealBudget {
        private var lastFinish: Long? = null
        private val reconnects = ArrayDeque<Long>()

        private var lastXrayAttempt: Long? = null
        private var backoff = 60_000L
        fun canRepairXray(now: Long) = lastXrayAttempt?.let { now - it >= backoff } ?: true
        fun markXrayAttempt(now: Long) {
            backoff = if (lastXrayAttempt?.let { now - it < 600_000L } == true)
                minOf(300_000L, backoff * 2) else 60_000L
            lastXrayAttempt = now
        }

        fun canStart(now: Long): Boolean = lastFinish?.let { now - it >= 60_000L } ?: true
        fun finish(now: Long) { lastFinish = now }
        fun reconnectCount(now: Long): Int {
            while (reconnects.firstOrNull()?.let { now - it >= 3_600_000L } == true) reconnects.removeFirst()
            return reconnects.size
        }
        fun restartWaitMs(now: Long): Long = reconnects.lastOrNull()?.let {
            (300_000L - (now - it)).coerceAtLeast(0L)
        } ?: 0L

        fun tryReconnect(now: Long): Boolean {
            if (reconnectCount(now) >= 3 || restartWaitMs(now) > 0L) return false
            reconnects.addLast(now)
            return true
        }

        fun restoreReconnects(saved: List<Long>, now: Long) {
            reconnects.clear()
            saved.filter { now - it in 0L until 3_600_000L }.sorted().takeLast(3).forEach(reconnects::addLast)
        }

        fun savedReconnects(): List<Long> = reconnects.toList()
    }

    suspend fun measureHealth(
        client: OkHttpClient,
        onInstagramTlsFailure: suspend () -> Unit = {},
        onInstagramFailure: () -> Unit = {},
        onBothFailed: suspend () -> Unit = {},
        log: (String) -> Unit,
    ): Boolean = coroutineScope {
        val youtube = async { probe(client, "youtube_204", AppConfig.YOUTUBE_REACHABILITY_URL, log, health = true) }
        val instagram = async {
            probe(client, "instagram_icon", AppConfig.INSTAGRAM_REACHABILITY_URL, log, health = true).also {
                if (tlsState(it) == PageTls.HANDSHAKE_FAILED) onInstagramTlsFailure()
            }
        }
        val youtubePassed = youtube.await().endsWith("=passed")
        val instagramPassed = instagram.await().endsWith("=passed")
        if (!instagramPassed) onInstagramFailure()
        if (!youtubePassed && !instagramPassed) onBothFailed()
        youtubePassed && instagramPassed
    }

    internal fun bothTrafficProbesFailed(youtubeMs: Long?, instagramMs: Long?): Boolean =
        youtubeMs == -1L && instagramMs == -1L

    enum class PageTls { CONNECTED, HANDSHAKE_FAILED, OTHER_FAILURE }

    internal fun tlsState(result: String): PageTls = when (result.substringAfter('=')) {
        "handshake_failed" -> PageTls.HANDSHAKE_FAILED
        "passed", "redirect", "http_error" -> PageTls.CONNECTED
        else -> PageTls.OTHER_FAILURE
    }

    suspend fun logPageHealth(client: OkHttpClient, log: (String) -> Unit): PageTls {
        // The favicon probe may already have a pooled connection to this host.
        val pageClient = client.newBuilder()
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .retryOnConnectionFailure(false)
            .build()
        return tlsState(probe(pageClient, "page", page, log, headersOnly = true))
    }

    suspend fun measure(client: OkHttpClient, includeDns: Boolean, log: (String) -> Unit): List<String> = coroutineScope {
        val requests = endpoints.map { (name, url) -> async { probe(client, name, url, log) } }.toMutableList()
        if (includeDns) {
            for ((name, url) in endpoints.take(2)) {
                for (type in listOf("A", "AAAA")) {
                    val query = "https://dns.google/resolve".toHttpUrl().newBuilder()
                        .addQueryParameter("name", url.toHttpUrl().host).addQueryParameter("type", type).build()
                    requests.add(async { probe(client, "dns_${name}_$type", query.toString(), log) })
                }
            }
        }
        requests.awaitAll()
    }

    private suspend fun probe(
        client: OkHttpClient, name: String, url: String, log: (String) -> Unit,
        health: Boolean = false, headersOnly: Boolean = false,
    ): String {
        val result = suspendCancellableCoroutine { continuation ->
            val timeline = Timeline()
            val request = Request.Builder().url(url).header("Cache-Control", "no-store")
                .header("Accept-Encoding", "identity").build()
            val call = client.newBuilder().eventListener(timeline).build().newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        log("target=$name outcome=failed error=${e.javaClass.simpleName} ${timeline.summary()}")
                        continuation.resume(if (e is SSLHandshakeException) "handshake_failed" else "failed")
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    val status = response.code
                    val result = try {
                        response.use {
                            when {
                                headersOnly && status in 200..299 -> "passed"
                                headersOnly && status in 300..399 -> "redirect"
                                headersOnly -> "http_error"
                                !health -> inspect(name, it)
                                HttpUtil.acceptsReachabilityResponse(it.request.url.toString(), it) -> "passed"
                                else -> "http_error"
                            }
                        }
                    } catch (error: IOException) {
                        "failed error=${error.javaClass.simpleName}"
                    } catch (_: org.json.JSONException) {
                        "failed error=invalid_dns_response"
                    }
                    if (continuation.isActive) {
                        log("target=$name outcome=$result http=$status protocol=${response.protocol} ${timeline.summary()}")
                        continuation.resume(result.substringBefore(' '))
                    }
                }
            })
        }
        return "$name=$result"
    }

    private fun inspect(name: String, response: Response): String {
        if (response.code in 300..399) {
            val location = response.header("Location")?.let(response.request.url::resolve)
            val kind = when {
                location == null -> "missing"
                "login" in location.encodedPath || "challenge" in location.encodedPath -> "login_or_challenge"
                location.host == response.request.url.host -> "same_host"
                else -> "other_host"
            }
            return "redirect redirect_kind=$kind"
        }
        if (name == "youtube_204" || name == "instagram_icon") {
            return if (HttpUtil.acceptsReachabilityResponse(response.request.url.toString(), response)) "passed"
                else "unexpected_response"
        }
        if (!response.isSuccessful) return "http_error"
        val body = response.body ?: return "empty_body"
        val source = body.source()
        source.request(SAMPLE_BYTES)
        val count = minOf(SAMPLE_BYTES, source.buffer.size)
        if (count == 0L) return "empty_body"
        if (name.startsWith("dns_")) {
            val responseJson = JSONObject(source.readUtf8(count))
            val expectedType = if (name.endsWith("_AAAA")) 28 else 1
            val answers = responseJson.optJSONArray("Answer")
            val addressCount = (0 until (answers?.length() ?: 0)).count {
                answers?.optJSONObject(it)?.optInt("type") == expectedType
            }
            val rcode = responseJson.optInt("Status", -1)
            val outcome = when {
                rcode != 0 -> "dns_error"
                addressCount == 0 -> "no_address"
                else -> "passed"
            }
            return "$outcome rcode=$rcode answers=$addressCount bytes=$count"
        }
        val type = body.contentType()?.type
        val outcome = when {
            name == "media" && type != "image" -> "unexpected_content"
            name == "page" && type != "text" -> "unexpected_content"
            name == "page" && Regex("(?i)<title[^>]*>\\s*(?:log in|sign in|just a moment|access denied)")
                .containsMatchIn(source.readUtf8(count)) -> "login_or_challenge"
            else -> "passed"
        }
        return "$outcome bytes=$count"
    }

    private class Timeline : EventListener() {
        private val started = SystemClock.elapsedRealtime()
        @Volatile private var stage = "queued"
        @Volatile private var dnsStarted = -1L
        @Volatile private var dnsMs = -1L
        @Volatile private var connectMs = -1L
        @Volatile private var tlsStarted = -1L
        @Volatile private var tlsMs = -1L
        @Volatile private var tlsVersion = "na"
        @Volatile private var responseHeadersMs = -1L
        @Volatile private var proxy = "na"

        private fun elapsed() = SystemClock.elapsedRealtime() - started
        override fun dnsStart(call: Call, domainName: String) {
            stage = "dns"
            dnsStarted = elapsed()
        }
        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            dnsMs = elapsed() - dnsStarted
        }
        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            stage = "connect"
            this.proxy = proxy.type().name
        }
        override fun secureConnectStart(call: Call) {
            stage = "tls"
            tlsStarted = elapsed()
        }
        override fun secureConnectEnd(call: Call, handshake: Handshake?) {
            tlsMs = elapsed() - tlsStarted
            tlsVersion = handshake?.tlsVersion?.name ?: "na"
        }
        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
            connectMs = elapsed()
        }
        override fun requestHeadersEnd(call: Call, request: Request) {
            stage = "waiting_headers"
        }
        override fun responseHeadersEnd(call: Call, response: Response) {
            stage = "reading_body"
            responseHeadersMs = elapsed()
        }
        fun summary() = "stage=$stage dns_ms=$dnsMs connect_ready_ms=$connectMs tls_ms=$tlsMs " +
            "tls=$tlsVersion headers_ms=$responseHeadersMs total_ms=${elapsed()} proxy=$proxy"
    }
}
