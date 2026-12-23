package com.v2ray.ang.core

import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.entities.ProfileEntry
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

internal object OutroleLabProbe {
    const val PORT = 25895
    val sizesMiB = listOf(4, 5, 16, 32)
    val timeouts = listOf(15, 30, 45)
    data class Sample(val elapsedMs: Long, val bytes: Long)
    data class Download(val bytes: Long, val elapsedMs: Long, val firstByteMs: Long?, val status: String, val samples: List<Sample>)
    data class Trial(val connections: Int, val downloads: List<Download>, val elapsedMs: Long, val trace: List<String>) {
        val bytes: Long get() = downloads.sumOf { it.bytes }
        val mbps: Double get() = bytes * 0.008 / elapsedMs.coerceAtLeast(1L)
    }
    data class Result(
        val trials: List<Trial>, val stoppedOnProfileChange: Boolean, val requestedBytes: Long,
        val rxKiB: Int?, val txKiB: Int?,
    )

    fun validUrl(value: String): Boolean = value.isBlank() || validFileUrl(value) != null

    private fun validFileUrl(value: String) = value.trim().toHttpUrlOrNull()?.takeIf {
        it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
    }

    suspend fun run(sizeMiB: Int, timeout: Int, url: String, progress: (Int, Int) -> Unit): Result? = withContext(Dispatchers.IO) {
        if (!BuildConfig.DEBUG || sizeMiB !in sizesMiB || timeout !in timeouts || !SettingsManager.isLocalProxyKept()) {
            return@withContext null
        }
        val guid = MmkvManager.getSelectServer() ?: return@withContext null
        val profile = MmkvManager.decodeServerConfig(guid)?.let(ManagedConnectionPolicy::effectiveProfile) ?: return@withContext null
        if (profile.configType != EConfigType.AETHER) return@withContext null
        val (exit, unresolved) = CoreConfigContextBuilder.resolveAetherOutrole(ProfileEntry(guid, profile), SettingsManager::findProfileEntryViaRemarks)
        if (unresolved != null || exit?.profile?.serverPort?.toIntOrNull() != PORT) return@withContext null
        val proxyPort = SettingsManager.getHttpPort()
        if (proxyPort !in SettingsManager.getLocalProxyPorts()) return@withContext null

        val limit = sizeMiB.toLong() * 1_048_576L
        val custom = if (url.isBlank()) null else validFileUrl(url) ?: return@withContext null
        val trials = mutableListOf<Trial>()
        fun result(changed: Boolean) = Result(
            trials.toList(), changed, limit,
            profile.aetherTcpReceiveBufferKiB ?: AppConfig.DEFAULT_AETHER_TCP_RECEIVE_BUFFER_KIB,
            profile.aetherTcpSendBufferKiB ?: AppConfig.DEFAULT_AETHER_TCP_SEND_BUFFER_KIB,
        )
        val sequence = listOf(1, 4, 4, 1)
        for ((index, count) in sequence.withIndex()) {
            if (MmkvManager.getSelectServer() != guid) return@withContext result(true)
            progress(index + 1, sequence.size)
            val startedAt = System.currentTimeMillis()
            val started = System.nanoTime()
            val downloads = kotlinx.coroutines.coroutineScope {
                List(count) {
                    val bytes = limit / count
                    async {
                        measure(proxyPort, bytes, timeout, custom?.toString() ?: AetherEndpointSpeedTest.testUrl("download", bytes),
                            custom != null, trialStarted = started)
                    }
                }.awaitAll()
            }
            val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            kotlinx.coroutines.delay(2200)
            trials += Trial(count, downloads, elapsed, traceSince(startedAt))
            if (MmkvManager.getSelectServer() != guid) return@withContext result(true)
        }
        result(false)
    }

    private suspend fun measure(port: Int, limit: Long, timeout: Int, url: String, customFile: Boolean, trialStarted: Long): Download =
        suspendCancellableCoroutine { continuation ->
            val username = SettingsManager.getSocksUsername()
            val password = SettingsManager.getSocksPassword()
            val client = OkHttpClient.Builder()
                .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(AppConfig.LOOPBACK, port)))
                .protocols(listOf(Protocol.HTTP_1_1))
                .callTimeout(timeout.toLong(), TimeUnit.SECONDS)
                .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .apply {
                    if (username != null && password != null) proxyAuthenticator { _, response ->
                        if (response.request.header("Proxy-Authorization") != null) null
                        else response.request.newBuilder().header("Proxy-Authorization", Credentials.basic(username, password)).build()
                    }
                }.build()
            fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - trialStarted)
            val request = Request.Builder().url(url)
                .header("Accept-Encoding", "identity").header("Cache-Control", "no-store")
                .build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(Download(0, elapsed(), null, ioStatus(e), emptyList()))
                }

                override fun onResponse(call: Call, response: Response) {
                    val samples = mutableListOf<Sample>()
                    var count = 0L
                    var first: Long? = null
                    var lastReport = 0L
                    val status = try {
                        response.use {
                            val body = it.body
                            val type = body?.contentType()
                            when {
                                !it.isSuccessful -> "http_${it.code}"
                                body == null || type?.subtype == "html" ||
                                    (!customFile && (type?.type != "application" || type.subtype != "octet-stream")) -> "unexpected_body"
                                else -> {
                                    val input = body.byteStream()
                                    val buffer = ByteArray(32 * 1024)
                                    while (count < limit) {
                                        val read = input.read(buffer, 0, minOf(buffer.size.toLong(), limit - count).toInt())
                                        if (read < 0) break
                                        if (read == 0) continue
                                        count += read
                                        val now = elapsed()
                                        if (first == null) first = now
                                        if (now - lastReport >= 1000) {
                                            lastReport = now
                                            val sample = Sample(now, count)
                                            samples += sample
                                        }
                                    }
                                    val expected = body.contentLength().takeIf { it > 0 }?.coerceAtMost(limit) ?: limit
                                    when {
                                        count == limit -> "complete"
                                        customFile && count > 0 && count == expected -> "file_complete_below_limit"
                                        customFile && count > 0 && body.contentLength() < 0 -> "eof_below_limit"
                                        else -> "incomplete"
                                    }
                                }
                            }
                        }
                    } catch (e: IOException) {
                        ioStatus(e)
                    }
                    val end = elapsed()
                    if (count > 0) samples += Sample(end, count)
                    continuation.resume(Download(count, end, first, status, samples.toList()))
                }
            })
        }

    private fun ioStatus(error: IOException) = if (error is java.io.InterruptedIOException) "timeout" else "io_error"

    private fun traceSince(startedAt: Long): List<String> = try {
        val process = ProcessBuilder("logcat", "-d", "-v", "epoch", "-s", "${AetherRouteRefresh.DIAGNOSTIC_LOG_TAG}:I")
            .redirectErrorStream(true).start()
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.mapNotNull { line ->
                    val epoch = line.trimStart().substringBefore(' ').toDoubleOrNull() ?: return@mapNotNull null
                    if (epoch * 1000 < startedAt) return@mapNotNull null
                    val marker = listOf("[download-timeline]", "[outrole-download]", "[download-path]", "[outer-tcp]")
                        .firstOrNull { it in line } ?: return@mapNotNull null
                    "+${(epoch * 1000).toLong() - startedAt}ms ${line.substring(line.indexOf(marker))}"
                }.toList().takeLast(120)
            }
        } finally {
            process.destroy()
        }
    } catch (_: IOException) {
        emptyList()
    }
}
