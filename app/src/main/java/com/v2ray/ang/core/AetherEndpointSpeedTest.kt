package com.v2ray.ang.core

import android.content.Context
import android.os.SystemClock
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.V2rayConfig
import com.v2ray.ang.dto.V2rayConfig.OutboundBean
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.HttpUtil
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.random.Random

internal object AetherEndpointSpeedTest {
    data class InstagramCheck(val attempts: Int, val deadlineMs: Long, val reelUrl: String? = null)
    private const val ORIGIN = "https://speed.cloudflare.com"
    internal const val INSTAGRAM_ASSET = "https://static.cdninstagram.com/rsrc.php/yr/r/rzWiSjZRxk5.webp"
    private const val INSTAGRAM_TIMEOUT_MS = 1_800L
    private const val INSTAGRAM_MAX_BYTES = 16_384L
    private const val REEL_SAMPLE_BYTES = 131_072L
    private const val REEL_TIMEOUT_MS = 3_000L
    private val reelContentRange = Regex("bytes 0-131071/(?:\\d+|\\*)")
    private enum class InstagramResult { PASSED, FAILED, UNUSABLE_MEDIA }
    internal fun testUrl(operation: String, bytes: Long = 0): String = when (operation) {
        "download" -> "$ORIGIN/__down?bytes=$bytes"
        "upload" -> "$ORIGIN/__up?bytes=$bytes"
        else -> AppConfig.YOUTUBE_REACHABILITY_URL
    }

    private val http = OkHttpClient.Builder()
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        // The enclosing coroutine owns the configured deadline, including for large values.
        .connectTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private class TransferTrace {
        @Volatile var status = "not_started"
        @Volatile var bytes = 0L
        @Volatile var httpStatus: Int? = null
    }

    private suspend fun reachabilityDelay(client: OkHttpClient, url: String, timeoutMs: Long): Long? {
        val started = System.nanoTime()
        return withTimeoutOrNull(timeoutMs) {
            client.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build())
                .read { response ->
                    if (HttpUtil.acceptsReachabilityResponse(url, response)) {
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1L)
                    } else null
                }
        }
    }

    private suspend fun routeHealth(client: OkHttpClient, timeoutMs: Long): Long? = coroutineScope {
        val youtube = async { reachabilityDelay(client, AppConfig.YOUTUBE_REACHABILITY_URL, timeoutMs) }
        val instagram = async { reachabilityDelay(client, AppConfig.INSTAGRAM_REACHABILITY_URL, timeoutMs) }
        val youtubeMs = youtube.await()
        val instagramMs = instagram.await()
        LogUtil.i(AppConfig.TAG, "Aether route health: youtube_204_ms=$youtubeMs instagram_icon_ms=$instagramMs")
        if (youtubeMs != null && instagramMs != null) maxOf(youtubeMs, instagramMs) else null
    }

    internal suspend fun candidateHealth(port: Int, timeoutMs: Long): Long? {
        val client = http.newBuilder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(AppConfig.LOOPBACK, port))).build()
        return reachabilityDelay(client, AppConfig.DELAY_TEST_URL, timeoutMs)
    }

    internal suspend fun candidateHealth(context: Context, port: Int, outrole: OutboundBean?): Long? {
        if (outrole == null) return candidateHealth(port, 2_500L)
        val configuration = outroleConfiguration(outrole, port, keepOutroleMask = true) ?: return null
        return AetherCoreManager.withProbeExit(context, AetherExit.PLAIN, "live-route-health", configuration) {
            candidateHealth(it, 2_500L)
        }
    }

    internal suspend fun measureSwitchedRouteDelay(
        context: Context, port: Int, outrole: OutboundBean?, urls: List<String>, timeoutMs: Int, report: (String) -> Unit,
        onRequestsFinished: () -> Unit = {},
        strict: Boolean = false,
    ): Long {
        suspend fun measure(proxyPort: Int): Long {
            val client = http.newBuilder()
                // A reused socket may still belong to the previously selected relay backend.
                .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
                .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(AppConfig.LOOPBACK, proxyPort)))
                .followRedirects(!strict)
                .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .build()
            val measureRequest: suspend (String) -> Long = request@{ raw ->
                val probe = urls.indexOf(raw) + 1
                val url = raw.toHttpUrlOrNull()
                if (url == null) {
                    report("probe_failed attempt=$probe reason=invalid_test_url")
                    return@request -1L
                }
                val started = System.nanoTime()
                val elapsed = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1L) }
                client.newCall(Request.Builder().url(url).header("Cache-Control", "no-store").build())
                    .read(onFailure = { error ->
                        val reason = when (error) {
                            is java.net.SocketTimeoutException -> "timeout"
                            is java.net.ConnectException -> "connect_failed"
                            is java.net.UnknownHostException -> "dns_failed"
                            is javax.net.ssl.SSLException -> "tls_failed"
                            else -> error.javaClass.simpleName
                        }
                        report("probe_failed attempt=$probe target=${url.host} reason=$reason elapsed_ms=${elapsed()}")
                    }) { response ->
                        val passed = if (strict) HttpUtil.acceptsReachabilityResponse(raw, response)
                            else response.code == 204 || (response.code == 200 && !url.encodedPath.endsWith("/generate_204"))
                        val ms = elapsed()
                        report("probe_response attempt=$probe target=${url.host} http=${response.code} accepted=$passed elapsed_ms=$ms")
                        if (passed) ms else -1L
                    } ?: -1L
            }
            val result = if (strict) coroutineScope {
                urls.map { url -> async { measureRequest(url) } }.awaitAll()
                    .takeIf { results -> results.isNotEmpty() && results.all { it > 0L } }?.maxOrNull() ?: -1L
            } else firstSuccessfulConnectionDelay(urls, measureRequest)
            onRequestsFinished()
            return result
        }
        if (outrole == null) return measure(port)
        val config = outroleConfiguration(outrole, port, keepOutroleMask = true)
        if (config == null) {
            report("probe_failed reason=outrole_config_unavailable")
            return -1L
        }
        return AetherCoreManager.withProbeExit(context, AetherExit.PLAIN, "live-route-card-ping", config) {
            report("outrole_proxy_ready")
            measure(it)
        }
            ?: run {
                report("probe_failed reason=outrole_proxy_unavailable")
                -1L
            }
    }

    private suspend fun measure(
        port: Int, settings: AetherSpeedSettings, ping: Boolean, connectionStarted: Long,
        instagram: InstagramCheck? = null,
    ): AetherSpeedSample {
        val client = http.newBuilder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(AppConfig.LOOPBACK, port)))
            .build()
        if (settings.latencyOnly) {
            val pingMs = reachabilityDelay(client, AppConfig.DELAY_TEST_URL, settings.timeoutMs)
            val connectionMs = pingMs?.let {
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - connectionStarted).coerceAtLeast(1L)
            }
            return AetherSpeedSample(pingMs = pingMs, connectionMs = connectionMs)
        }
        if (BuildConfig.DEBUG && settings.calibrationMode != null) {
            val remainingMs = settings.connectTimeoutMs -
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - connectionStarted)
            if (remainingMs <= 0) return AetherSpeedSample()
            val socialMode = settings.calibrationMode == AetherCalibrationMode.SOCIAL
            val delayMs = if (socialMode) routeHealth(client, remainingMs)
                else reachabilityDelay(client, AppConfig.YOUTUBE_REACHABILITY_URL, remainingMs)
            if (delayMs == null) return AetherSpeedSample()
            val connectionMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - connectionStarted).coerceAtLeast(1L)
            val socialPassed = if (socialMode) true else null
            return AetherSpeedSample(connectionMs = connectionMs, socialPassed = socialPassed)
        }
        val responseLatency = AtomicLong()
        val firstDataAt = AtomicLong()
        val downTrace = TransferTrace()
        val upTrace = TransferTrace()
        val connectionRemainingMs = TimeUnit.NANOSECONDS.toMillis(
            TimeUnit.MILLISECONDS.toNanos(settings.connectTimeoutMs) - (System.nanoTime() - connectionStarted),
        )
        val connections = settings.downloadConnections
        val download = if (connections != null && connections > 1) {
            parallelDownload(client, settings, responseLatency, downTrace, firstDataAt, connectionRemainingMs, connections)
        } else {
            val downloadClient = if (connections == 1) {
                client.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build()
            } else client
            download(downloadClient, settings, responseLatency, downTrace, firstDataAt, connectionRemainingMs)
        }
        val downloadLatency = responseLatency.get().takeIf { it > 0 }
        val latency = if (ping && downloadLatency == null) {
            reachabilityDelay(client, testUrl("ping"), settings.timeoutMs)
        } else downloadLatency
        val upload = if (ping || download != null) upload(client, settings, upTrace) else null
        val sample = AetherSpeedSample(latency, download, upload,
            downloadHttpError = downTrace.httpStatus,
            connectionMs = firstDataAt.get().takeIf { it != 0L }
                ?.let { TimeUnit.NANOSECONDS.toMillis(it - connectionStarted).coerceAtLeast(1L) },
            downloadStatus = downTrace.status,
            downloadedBytes = downTrace.bytes,
            uploadStatus = if (settings.uploadKb == 0L) "disabled" else upTrace.status,
            uploadHttpError = upTrace.httpStatus,
            uploadedBytes = upTrace.bytes,
        )
        return if (BuildConfig.DEBUG && instagram != null &&
            (settings.accepts(sample) || settings.acceptsEmergency(sample))
        ) sample.copy(instagramPassed = checkInstagram(client, instagram)) else sample
    }

    private suspend fun checkInstagram(client: OkHttpClient, check: InstagramCheck): Boolean? {
        val reel = check.reelUrl?.let { raw ->
            raw.toHttpUrlOrNull()?.takeIf {
                it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() &&
                    it.fragment == null && (it.host.endsWith(".cdninstagram.com") || it.host.endsWith(".fbcdn.net"))
            } ?: return null
        }
        val timeout = if (reel != null) REEL_TIMEOUT_MS else INSTAGRAM_TIMEOUT_MS
        val request = Request.Builder().url(reel?.toString() ?: INSTAGRAM_ASSET)
            .header("Accept-Encoding", "identity")
            .header("Cache-Control", "no-store")
            .apply { if (reel != null) header("Range", "bytes=0-${REEL_SAMPLE_BYTES - 1}") }
            .build()
        repeat(check.attempts) {
            // Leave the enclosing scan time to collect the speed sample, even if the check times out.
            if (check.deadlineMs - SystemClock.elapsedRealtime() < timeout + 150L) return null
            val result = withTimeoutOrNull(timeout) {
                client.newCall(request).read { response ->
                    val body = response.body
                    if (reel != null) {
                        if (response.code != 206 || body == null || body.contentType()?.type != "video" ||
                            !reelContentRange.matches(response.header("Content-Range").orEmpty())
                        ) {
                            return@read if (response.code in 200..499) InstagramResult.UNUSABLE_MEDIA
                            else InstagramResult.FAILED
                        }
                        return@read if (body.source().request(REEL_SAMPLE_BYTES)) InstagramResult.PASSED
                        else InstagramResult.FAILED
                    }
                    if (response.code != 200 || body == null || body.contentType()?.subtype != "webp") {
                        return@read InstagramResult.FAILED
                    }
                    val source = body.source()
                    if (!source.request(INSTAGRAM_MAX_BYTES + 1) && source.buffer.size > 0L) InstagramResult.PASSED
                    else InstagramResult.FAILED
                }
            }
            if (result == InstagramResult.UNUSABLE_MEDIA) return null
            if (result == InstagramResult.PASSED) return true
        }
        return false
    }

    suspend fun probe(
        context: Context, core: AetherCore, keys: File, settings: AetherSpeedSettings, ping: Boolean,
        outrole: OutboundBean?, instagram: InstagramCheck? = null,
    ): AetherSpeedSample {
        val mask = settings.lab.mask.takeIf { it.isNotBlank() }
        val sample = if (mask != null && outrole != null) {
            probeMaskedOutrole(context, core, keys, settings, ping, outrole, mask, instagram)
        } else if (mask != null) {
            AetherCoreManager.withProbeExit(context, AetherExit(finalMask = mask), "endpoint-speed-mask") { exitPort ->
                probeTunnel(context, core, keys, settings, ping, core.port, exitPort, instagram)
            }
        } else if (outrole == null) {
            probeTunnel(context, core, keys, settings, ping, core.port, instagram = instagram)
        } else {
            val configuration = outroleConfiguration(outrole, core.port)
                ?: return AetherSpeedSample(downloadStatus = "outrole_configuration_unavailable")
            // Only the test requests use this proxy. The temporary Aether core dials its endpoint directly.
            AetherCoreManager.withProbeExit(context, AetherExit.PLAIN, "endpoint-speed-outrole", configuration) { requestPort ->
                probeTunnel(context, core, keys, settings, ping, requestPort, instagram = instagram)
            }
        }
        return sample ?: AetherSpeedSample(tunnelUnavailable = true)
    }

    private suspend fun probeMaskedOutrole(
        context: Context, core: AetherCore, keys: File, settings: AetherSpeedSettings, ping: Boolean,
        outrole: OutboundBean, mask: String, instagram: InstagramCheck?,
    ): AetherSpeedSample? = AetherCoreManager.withLocalTestBatch {
        withContext(Dispatchers.IO) {
            val (requestPort, exitPort) = LocalProxyTestPorts().use { ports ->
                generateSequence(ports::allocateAuxiliary).filter { it != core.port }.take(2).toList()
            }
            val configuration = outroleConfiguration(outrole, core.port, mask, requestPort, exitPort)
                ?: return@withContext AetherSpeedSample(downloadStatus = "outrole_configuration_unavailable")
            CoreNativeManager.initCoreEnv(context)
            val controller = CoreNativeManager.newCoreController(object : CoreCallbackHandler {
                override fun startup() = 0L
                override fun shutdown() = 0L
                override fun onEmitStatus(code: Long, message: String?) = 0L
            })
            try {
                controller.startLoop(configuration, 0)
                probeTunnel(context, core, keys, settings, ping, requestPort, exitPort, instagram)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.w(AppConfig.TAG, "Endpoint speed masked probe failed: ${error.javaClass.simpleName}")
                AetherSpeedSample(downloadStatus = "masked_outrole_unavailable")
            } finally {
                withContext(NonCancellable) { controller.stopLoop() }
            }
        }
    }

    internal fun outroleConfiguration(
        outrole: OutboundBean, tunnelPort: Int, mask: String? = null, requestPort: Int = 0, exitPort: Int = 0,
        keepOutroleMask: Boolean = false,
    ): String? {
        val tunnelTag = "aether-probe-tunnel"
        val exit = outrole.copy(
            tag = AppConfig.TAG_EXIT_NODE,
            streamSettings = outrole.streamSettings?.let {
                it.copy(sockopt = it.sockopt?.copy(), tlsSettings = it.tlsSettings?.copy())
            },
        )
        exit.ensureSockopt().dialerProxy = tunnelTag
        val tunnel = OutboundBean(tag = tunnelTag, protocol = "socks", mux = null,
            settings = OutboundBean.OutSettingsBean(address = AppConfig.LOOPBACK, port = tunnelPort))
        val underlay = mask?.let {
            CoreOutboundBuilder.toOutboundAetherExit(AetherExit(finalMask = it))?.apply { tag = "aether-probe-underlay" }
                ?: return null
        }
        val inbounds = arrayListOf<V2rayConfig.InboundBean>()
        val rules = arrayListOf<V2rayConfig.RoutingBean.RulesBean>()
        if (underlay != null) {
            for ((port, outboundTag) in listOf(requestPort to exit.tag, exitPort to underlay.tag)) {
                val inboundTag = "aether-probe-$port"
                inbounds += V2rayConfig.InboundBean(inboundTag, port, "mixed", AppConfig.LOOPBACK,
                    V2rayConfig.InboundBean.InSettingsBean(udp = true))
                rules += V2rayConfig.RoutingBean.RulesBean(inboundTag = listOf(inboundTag), outboundTag = outboundTag)
            }
        }
        val config = V2rayConfig(
            log = V2rayConfig.LogBean(loglevel = "warning"),
            stats = if (underlay == null) null else JsonObject(),
            inbounds = inbounds,
            outbounds = arrayListOf(exit, tunnel).apply { underlay?.let(::add) },
            routing = V2rayConfig.RoutingBean(domainStrategy = "AsIs", rules = rules),
        )
        val content = (EchOutbound.serialize(config) as? EchOutbound.Result.Done)?.content ?: return null
        if (keepOutroleMask) return content
        val json = JsonParser.parseString(content).asJsonObject
        for (outbound in json.getAsJsonArray("outbounds")) {
            if (outbound.asJsonObject.get("tag")?.asString == underlay?.tag) continue
            val streamSettings = outbound.asJsonObject.get("streamSettings") as? JsonObject ?: continue
            streamSettings.keySet().removeAll { it.equals("finalmask", ignoreCase = true) }
        }
        return json.toString()
    }

    private suspend fun probeTunnel(
        context: Context, core: AetherCore, keys: File, settings: AetherSpeedSettings, ping: Boolean, requestPort: Int,
        exitPort: Int? = null, instagram: InstagramCheck? = null,
    ): AetherSpeedSample? {
        val started = System.nanoTime()
        val deadline = started + TimeUnit.MILLISECONDS.toNanos(settings.connectTimeoutMs)
        return AetherCoreManager.withLocalTestProcess(
            context, core, exitPort = exitPort, probePort = core.port, keysDir = keys, skipMasqueHttp2DataCheck = true,
        ) { output ->
            if (!AetherDelayTester.awaitListening(core.port, output, deadline) { it.contains("tunnel ended") }) {
                return@withLocalTestProcess null
            }
            measure(requestPort, settings, ping, connectionStarted = started, instagram = instagram)
        }
    }

    private fun downloadRequest(bytes: Long): Request = Request.Builder()
        .url(testUrl("download", bytes))
        .header("Accept-Encoding", "identity")
        .header("Cache-Control", "no-store")
        .build()

    private suspend fun parallelDownload(
        client: OkHttpClient, settings: AetherSpeedSettings,
        responseLatency: AtomicLong, trace: TransferTrace,
        firstDataAt: AtomicLong, connectionRemainingMs: Long,
        connections: Int,
    ): Double? = coroutineScope {
        val count = connections.coerceIn(2, 8).toLong()
        val total = settings.downloadBytes
        if (total < count) {
            return@coroutineScope download(client, settings, responseLatency, trace, firstDataAt, connectionRemainingMs)
        }
        val dispatcher = Dispatcher().apply { maxRequestsPerHost = count.toInt() }
        val results = List(count.toInt()) { index ->
            async {
                val pool = ConnectionPool(0, 1, TimeUnit.SECONDS)
                val connection = client.newBuilder().dispatcher(dispatcher).connectionPool(pool)
                    .protocols(listOf(Protocol.HTTP_1_1)).build()
                val part = TransferTrace()
                val latency = AtomicLong()
                val firstByte = AtomicLong()
                val bytes = total / count + if (index.toLong() < total % count) 1 else 0
                try {
                    download(connection, settings, latency, part, firstByte, connectionRemainingMs, bytes)
                    ParallelDownloadPart(part, latency.get(), firstByte.get(), System.nanoTime())
                } finally {
                    pool.evictAll()
                }
            }
        }.awaitAll()
        val first = results.filter { it.firstByte > 0 }.minByOrNull { it.firstByte }
        trace.bytes = results.sumOf { it.trace.bytes }
        trace.httpStatus = results.firstNotNullOfOrNull { it.trace.httpStatus }
        trace.status = when {
            trace.bytes == total -> "complete"
            trace.bytes > 0 -> "partial_parallel_download"
            else -> results.first().trace.status
        }
        LogUtil.i(AppConfig.TAG, "Aether download test: connections=$count bytes=${trace.bytes}/$total status=${trace.status}")
        if (first == null) return@coroutineScope null
        firstDataAt.set(first.firstByte)
        responseLatency.set(first.latency)
        if (trace.bytes < minOf(32_000L, total / 2)) return@coroutineScope null
        val end = results.filter { it.trace.bytes > 0 }.maxOf { it.finishedAt }
        rate(trace.bytes, end - first.firstByte)
    }

    private data class ParallelDownloadPart(val trace: TransferTrace, val latency: Long, val firstByte: Long, val finishedAt: Long)

    private suspend fun download(
        client: OkHttpClient, settings: AetherSpeedSettings,
        responseLatency: AtomicLong, trace: TransferTrace,
        firstDataAt: AtomicLong, connectionRemainingMs: Long,
        limit: Long = settings.downloadBytes,
    ): Double? = coroutineScope {
        val firstByte = CompletableDeferred<Long>()
        val requestStarted = System.nanoTime()
        val requestDeadline = requestStarted + TimeUnit.MILLISECONDS.toNanos(settings.timeoutMs)
        val optionalFirstByteBudget = settings.firstByteTimeoutMs.takeIf { it > 0 } ?: settings.timeoutMs
        val firstByteBudget = minOf(settings.timeoutMs, optionalFirstByteBudget, connectionRemainingMs)
        if (firstByteBudget <= 0) {
            trace.status = "connection_budget_exhausted"
            return@coroutineScope null
        }
        val transfer = async {
            client.newCall(downloadRequest(limit)).read(onIo = { trace.status = "io_error" }) { response ->
                if (!response.isSuccessful) {
                    trace.httpStatus = response.code
                    trace.status = "http_error"
                    return@read null
                }
                responseLatency.set((response.receivedResponseAtMillis - response.sentRequestAtMillis).coerceAtLeast(1L))
                val body = response.body
                val type = body?.contentType()
                if (body == null || type?.type != "application" || type.subtype != "octet-stream") {
                    trace.status = "unexpected_response_body"
                    return@read null
                }
                val stream = body.byteStream()
                if (stream.read() < 0) {
                    trace.status = "empty_download"
                    return@read null
                }
                val started = System.nanoTime()
                trace.bytes = 1
                firstByte.complete(started)
                val chunk = ByteArray(8_192)
                while (trace.bytes < limit) {
                    val count = stream.read(chunk, 0, minOf(chunk.size.toLong(), limit - trace.bytes).toInt())
                    if (count < 0) {
                        trace.status = "truncated_download"
                        return@read null
                    }
                    trace.bytes += count
                }
                trace.status = "complete"
                rate(limit, System.nanoTime() - started)
            }
        }
        try {
            val began = withTimeoutOrNull(firstByteBudget) {
                select<Long?> { firstByte.onAwait { it }; transfer.onAwait { null } }
            }
            if (began == null || began - requestStarted > TimeUnit.MILLISECONDS.toNanos(firstByteBudget)) {
                if (trace.status == "not_started" || trace.status == "complete") trace.status = "first_byte_timeout"
                return@coroutineScope null
            }
            firstDataAt.set(began)
            val remaining = TimeUnit.NANOSECONDS.toMillis(requestDeadline - System.nanoTime())
            val finished = if (transfer.isCompleted) transfer.await() to true
                else withTimeoutOrNull(remaining) { transfer.await() to true }
            if (finished != null) finished.first else {
                transfer.cancel()
                val bytes = trace.bytes
                if (bytes < minOf(32_000L, limit / 2)) {
                    trace.status = "download_timeout"
                    null
                } else {
                    trace.status = "partial_at_download_timeout"
                    rate(bytes, requestDeadline - began)
                }
            }
        } finally {
            transfer.cancel()
        }
    }

    private suspend fun upload(client: OkHttpClient, settings: AetherSpeedSettings, trace: TransferTrace): Double? {
        val bytes = settings.uploadBytes
        if (bytes == 0L) return null
        val started = AtomicLong()
        val uploadUrl = testUrl("upload", bytes)
        val request = Request.Builder().url(uploadUrl).post(object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = bytes
            override fun writeTo(sink: BufferedSink) {
                val chunk = ByteArray(minOf(bytes, 8_192L).toInt())
                var remaining = bytes
                started.set(System.nanoTime())
                while (remaining > 0) {
                    Random.nextBytes(chunk)
                    val count = minOf(chunk.size.toLong(), remaining).toInt()
                    sink.write(chunk, 0, count)
                    remaining -= count
                    trace.bytes = bytes - remaining
                }
            }
        }).build()
        val result = withTimeoutOrNull(settings.timeoutMs) {
            client.newCall(request).read(onIo = { trace.status = "io_error" }) { response ->
                val began = started.get()
                if (response.isSuccessful && began != 0L) {
                    trace.status = "complete"
                    rate(bytes, System.nanoTime() - began)
                } else {
                    if (!response.isSuccessful) trace.httpStatus = response.code
                    trace.status = if (response.isSuccessful) "request_body_not_sent" else "http_error"
                    null
                }
            }
        }
        if (result == null && (trace.status == "not_started" || trace.status == "complete")) {
            trace.status = "upload_timeout"
        }
        return result
    }

    private fun rate(bytes: Long, nanos: Long): Double = bytes * 8_000.0 / nanos.coerceAtLeast(1_000_000L)

    private suspend fun <T> Call.read(
        onIo: () -> Unit = {}, onFailure: (IOException) -> Unit = {}, sample: (Response) -> T?,
    ): T? = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) {
                    onIo()
                    onFailure(e)
                }
                continuation.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val value = try {
                    response.use(sample)
                } catch (_: IOException) {
                    if (continuation.isActive) onIo()
                    null
                }
                continuation.resume(value)
            }
        })
    }
}
