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
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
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
    private const val INSTAGRAM_ASSET = "https://static.cdninstagram.com/rsrc.php/yr/r/rzWiSjZRxk5.webp"
    private const val INSTAGRAM_TIMEOUT_MS = 1_800L
    private const val INSTAGRAM_MAX_BYTES = 16_384L
    private const val REEL_SAMPLE_BYTES = 131_072L
    private const val REEL_TIMEOUT_MS = 3_000L
    private val reelContentRange = Regex("bytes 0-131071/(?:\\d+|\\*)")
    private enum class InstagramResult { PASSED, FAILED, UNUSABLE_MEDIA }
    internal fun testUrl(operation: String, bytes: Long = 0): String = when (operation) {
        "download" -> "$ORIGIN/__down?bytes=$bytes"
        "upload" -> "$ORIGIN/__up?bytes=$bytes"
        else -> AppConfig.DELAY_TEST_URL_CLOUDFLARE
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

    suspend fun confirmDownload(port: Int, sizeKb: Int): Boolean {
        val settings = AetherSpeedSettings(downloadKb = sizeKb.toLong(), uploadKb = 0)
        val sample = measure(port, settings, ping = false, connectionStarted = System.nanoTime())
        return sample.downloadedBytes == settings.downloadBytes && sample.downloadMbps != null
    }

    private suspend fun measure(
        port: Int, settings: AetherSpeedSettings, ping: Boolean, connectionStarted: Long,
        instagram: InstagramCheck? = null,
    ): AetherSpeedSample {
        val client = http.newBuilder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress(AppConfig.LOOPBACK, port)))
            .build()
        val responseLatency = AtomicLong()
        val firstDataAt = AtomicLong()
        val downTrace = TransferTrace()
        val upTrace = TransferTrace()
        val connectionRemainingMs = TimeUnit.NANOSECONDS.toMillis(
            TimeUnit.MILLISECONDS.toNanos(settings.connectTimeoutMs) - (System.nanoTime() - connectionStarted),
        )
        val download = download(client, settings, responseLatency, downTrace, firstDataAt, connectionRemainingMs)
        val downloadLatency = responseLatency.get().takeIf { it > 0 }
        val latency = if (ping && downloadLatency == null) withTimeoutOrNull(settings.timeoutMs) {
            val pingUrl = testUrl("ping")
            val request = Request.Builder().url(pingUrl).build()
            val started = System.nanoTime()
            client.newCall(request).read { response ->
                if (response.isSuccessful) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
                    .coerceAtLeast(1L) else null
            }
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

    private fun downloadRequest(settings: AetherSpeedSettings): Request = Request.Builder()
        .url(testUrl("download", settings.downloadBytes))
        .header("Accept-Encoding", "identity")
        .header("Cache-Control", "no-store")
        .build()

    private suspend fun download(
        client: OkHttpClient, settings: AetherSpeedSettings,
        responseLatency: AtomicLong, trace: TransferTrace,
        firstDataAt: AtomicLong, connectionRemainingMs: Long,
    ): Double? = coroutineScope {
        val limit = settings.downloadBytes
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
            client.newCall(downloadRequest(settings)).read(onIo = { trace.status = "io_error" }) { response ->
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

    private suspend fun <T> Call.read(onIo: () -> Unit = {}, sample: (Response) -> T?): T? = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) onIo()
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
