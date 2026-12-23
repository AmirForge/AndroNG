package com.v2ray.ang.ui.main

import java.io.IOException
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

internal data class LabOptions(val kib: Int, val connect: Int, val first: Int, val upload: Int, val repeats: Int, val pingUrl: String, val uploadUrl: String, val pingStatus: Int)
internal data class LabSample(val ping: Long, val start: Long, val elapsed: Long, val rate: Double, val recovery: String = "")

private suspend fun Call.status(drain: Boolean = false): Int = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) {
            try {
                val code = response.use {
                    if (drain) it.body?.byteStream()?.let { stream ->
                        val buffer = ByteArray(4096)
                        while (stream.read(buffer) != -1) Unit
                    }
                    it.code
                }
                continuation.resume(code)
            } catch (e: IOException) {
                continuation.resumeWithException(e)
            }
        }
    })
}

internal fun uploadLabFailure(error: Throwable): String =
    generateSequence(error) { it.cause }.take(8).joinToString(" -> ") { cause ->
        val reason = listOf("connection reset", "broken pipe", "socket closed", "timeout",
            "timed out", "connection refused", "unexpected end", "certificate", "trust anchor",
            "handshake_failure", "unrecognized_name", "peer not authenticated",
            "network is unreachable", "no route to host", "connection aborted", "connection closed",
            "failed to connect", "unable to resolve", "stream was reset", "proxy authentication",
            "econnreset", "econnrefused", "etimedout", "epipe", "eof")
            .firstOrNull { cause.message.orEmpty().contains(it, ignoreCase = true) }
        cause.javaClass.simpleName + (reason?.let { ": $it" } ?: "")
    }

internal class LabFailure(message: String) : IOException(message)

internal class LabHttp(
    private val options: LabOptions,
    private val payload: ByteArray,
    private val log: (String) -> Unit,
) {
    private fun now() = System.nanoTime() / 1_000_000L

    private fun transient(e: IOException): Boolean {
        val chain = generateSequence<Throwable>(e) { it.cause }.take(8)
        if (chain.any { it is java.security.cert.CertificateException ||
                it is javax.net.ssl.SSLPeerUnverifiedException }) return false
        return chain.any { it is java.io.EOFException || it is java.net.SocketException ||
            it.message?.contains("unexpected end of stream", true) == true }
    }

    suspend fun measure(client: OkHttpClient, onPing: (Long) -> Unit, stage: (String) -> Unit): LabSample {
        val ping = Request.Builder().url(options.pingUrl).header("Cache-Control", "no-store").build()
        val post = Request.Builder().url(options.uploadUrl)
            .post(payload.toRequestBody("application/octet-stream".toMediaType())).build()
        val allowReplay = post.url.toString() == "https://speed.cloudflare.com/__up"
        var recovery = ""
        var lastConnection: Connection? = null
        val origin = now()
        fun trace(message: String) = log("+${now() - origin}ms $message")
        for (attempt in 1..2) {
            currentCoroutineContext().ensureActive()
            val started = CompletableDeferred<Long>()
            val finished = CompletableDeferred<Long>()
            fun event(call: Call, text: String) {
                val kind = if (call.request().method == "GET") "ping" else "upload"
                trace("attempt=$attempt request=$kind $text")
            }
            val events = object : EventListener() {
                override fun callStart(call: Call) = event(call, "start")
                override fun connectStart(call: Call, inetSocketAddress: java.net.InetSocketAddress, proxy: java.net.Proxy) =
                    event(call, "connect_start")
                override fun connectFailed(call: Call, inetSocketAddress: java.net.InetSocketAddress,
                    proxy: java.net.Proxy, protocol: Protocol?, ioe: IOException) =
                    event(call, "connect_failed=${uploadLabFailure(ioe)}")
                override fun secureConnectEnd(call: Call, handshake: Handshake?) =
                    event(call, "tls_end version=${handshake?.tlsVersion?.javaName}")
                override fun requestHeadersEnd(call: Call, request: Request) = event(call, "headers_sent")
                override fun requestFailed(call: Call, ioe: IOException) = event(call, "write_failed=${uploadLabFailure(ioe)}")
                override fun responseFailed(call: Call, ioe: IOException) = event(call, "read_failed=${uploadLabFailure(ioe)}")
                override fun callEnd(call: Call) = event(call, "end")
                override fun connectionAcquired(call: Call, connection: Connection) {
                    event(call, "connected ${connection.protocol()} reused=${connection === lastConnection}")
                    lastConnection = connection
                }
                override fun secureConnectStart(call: Call) = event(call, "TLS start")
                override fun requestBodyStart(call: Call) {
                    started.complete(now())
                    event(call, "body start")
                }
                override fun requestBodyEnd(call: Call, byteCount: Long) {
                    finished.complete(byteCount)
                    event(call, "body end bytes=$byteCount")
                }
                override fun responseHeadersEnd(call: Call, response: Response) = event(call, "HTTP ${response.code}")
                override fun callFailed(call: Call, ioe: IOException) = event(call, uploadLabFailure(ioe))
            }
            val http = client.newBuilder().eventListener(events).callTimeout(0, SECONDS).build()
            stage(if (attempt == 1) "Ping" else "Reconnecting")
            val connected = now()
            var last = ""
            val ok = withTimeoutOrNull(options.connect * 1000L) {
                while (true) {
                    try {
                        val code = http.newCall(ping).status(drain = true)
                        if (code == options.pingStatus) break
                        if (code !in listOf(502, 503, 504)) throw LabFailure("HTTP $code")
                        last = "HTTP $code"
                    } catch (e: IOException) {
                        if (!transient(e)) throw e
                        last = uploadLabFailure(e)
                    }
                    trace("attempt=$attempt ping_retry_ms=300 cause=$last")
                    delay(300)
                }
                true
            }
            if (ok == null) throw LabFailure("Ping timeout $last")
            val pingMs = (now() - connected).coerceAtLeast(1)
            trace("attempt=$attempt ping_ok_ms=$pingMs")
            onPing(pingMs)
            stage("Upload start")
            val before = now()
            try {
                return coroutineScope {
                    val result = async {
                        val code = http.newCall(post).status()
                        if (code !in 200..299) throw LabFailure("HTTP $code")
                        if (!finished.isCompleted || finished.await() != payload.size.toLong())
                            throw LabFailure("Incomplete upload")
                        now()
                    }
                    val sent = withTimeoutOrNull(options.first * 1000L) { started.await() }
                        ?: throw LabFailure("Upload start timeout")
                    stage("Upload")
                    val end = withTimeoutOrNull(options.upload * 1000L) { result.await() }
                        ?: throw LabFailure("Upload timeout")
                    val ms = (end - sent).coerceAtLeast(1)
                    LabSample(pingMs, sent - before, ms, payload.size * 0.008 / ms, recovery)
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                val phase = when {
                    finished.isCompleted -> "Waiting for response"
                    started.isCompleted -> "Sending data"
                    else -> "Before sending"
                }
                val detail = if (e is LabFailure) e.message.orEmpty() else uploadLabFailure(e)
                val issue = "$phase: $detail"
                trace(issue)
                if (attempt == 2 || !transient(e) || (started.isCompleted && !allowReplay))
                    throw LabFailure(listOf(recovery, issue).filter { it.isNotBlank() }.joinToString(" / "))
                trace("upload_retry_ms=200")
                recovery = issue
                client.connectionPool.evictAll()
                delay(200)
            }
        }
        error("No completed attempt")
    }
}
