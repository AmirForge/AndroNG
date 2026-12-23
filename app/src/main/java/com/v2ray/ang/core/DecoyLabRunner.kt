package com.v2ray.ang.core

import android.content.Context
import android.os.SystemClock
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.util.JsonUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import libv2ray.CoreCallbackHandler
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.IDN
import java.net.InetSocketAddress
import java.net.Proxy
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

internal object DecoyLabRunner {
    enum class Status { CORE_FAILED, CONNECTION_FAILED, UPLOAD_FAILED, COMPLETE }

    data class Candidate(val name: String, val address: String)

    data class Sample(
        val name: String, val address: String, val status: Status,
        val delayMs: Long? = null, val uploadMbps: Double? = null, val detail: String? = null,
    )

    fun supports(profile: ProfileItem): Boolean = profile.configType == EConfigType.VLESS &&
        profile.network == "ws" && profile.security == "tls" && profile.serverPort == "443"

    fun candidates(raw: String): List<Candidate> = raw.lineSequence().map { it.trim().removeSuffix("\\").trimEnd() }
        .filter { it.isNotEmpty() }.map { input ->
            val name = IDN.toASCII(input.substringBefore(':').trim().trimEnd('.'), IDN.USE_STD3_ASCII_RULES).lowercase()
            require(name.length <= 253 && '.' in name && name.split('.').all { it.isNotEmpty() })
            val octets = input.substringAfter(':', "").trim().split('.')
            require(octets.size == 4 && octets.all { octet ->
                octet.matches(Regex("[0-9]{1,3}")) && octet.toInt() <= 255
            })
            Candidate(name, octets.joinToString(".") { it.toInt().toString() })
        }.distinct().toList().also { require(it.isNotEmpty()) }

    suspend fun run(
        context: Context, profile: ProfileItem, candidates: List<Candidate>, uploadKiB: Int,
        onProgress: (String) -> Unit, onResult: (Sample) -> Unit,
    ) = withContext(Dispatchers.IO) {
        require(supports(profile) && uploadKiB in 1..16_384)
        val network = AetherRouteRefresh.directNetwork(context) ?: error("No direct network")
        CoreNativeManager.initCoreEnv(context)
        val reference = requireNotNull(CoreOutboundBuilder.convert(profile))
        val tlsName = reference.streamSettings?.tlsSettings?.serverName ?: profile.server
        val payload = ByteArray(uploadKiB * 1024).also(SecureRandom()::nextBytes)
        val controller = CoreNativeManager.newCoreController(object : CoreCallbackHandler {
            override fun startup() = 0L
            override fun shutdown() = 0L
            override fun onEmitStatus(code: Long, message: String?) = 0L
        })
        val client = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false).build()
        try {
            for ((name, address) in candidates) {
                currentCoroutineContext().ensureActive()
                check(AetherRouteRefresh.directNetwork(context) == network)
                onProgress(name)
                var stage = Status.CORE_FAILED
                var delayMs: Long? = null
                var uploadPhase = ""
                val sample = try {
                    val trial = profile.copy(server = address, sni = tlsName, dialMode = "Decoy222.auto.$name")
                    val outbound = requireNotNull(CoreOutboundBuilder.convert(trial))
                    val plan = LocalProxyTestPlan()
                    val port = LocalProxyTestPorts().use { ports ->
                        val reserved = ports.allocateAuxiliary()
                        val config = JsonObject().apply {
                            add("outbounds", JsonArray().apply { add(JsonParser.parseString(JsonUtil.toJson(outbound))) })
                        }
                        plan.add(name, config.toString(), null, reservedProxyPort = reserved) { error("Unexpected auxiliary port") }
                        reserved
                    }
                    controller.startLoop(plan.content(), 0)
                    stage = Status.CONNECTION_FAILED
                    val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(AppConfig.LOOPBACK, port))
                    val transport = client.newBuilder().proxy(proxy).callTimeout(6, TimeUnit.SECONDS).build()
                    val start = SystemClock.elapsedRealtime()
                    transport.newCall(Request.Builder().url(AppConfig.DELAY_TEST_URL_CLOUDFLARE)
                        .header("Connection", "close").build()).execute().use { response ->
                        if (response.code != 204) error("HTTP ${response.code}")
                    }
                    delayMs = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
                    currentCoroutineContext().ensureActive()
                    stage = Status.UPLOAD_FAILED
                    // Bound the whole upload while allowing slow writes to make progress.
                    val uploadBudget = (12L + (uploadKiB + 63L) / 64L).coerceIn(20L, 90L)
                    uploadPhase = "TLS/CONNECT"
                    val uploader = transport.newBuilder().callTimeout(uploadBudget, TimeUnit.SECONDS)
                        .writeTimeout(0, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS)
                        .eventListener(object : EventListener() {
                            override fun requestBodyStart(call: Call) { uploadPhase = "POST body" }
                            override fun requestBodyEnd(call: Call, byteCount: Long) { uploadPhase = "HTTP response" }
                        }).build()
                    val request = Request.Builder().url("https://speed.cloudflare.com/__up?bytes=${payload.size}")
                        .header("Connection", "close")
                        .post(payload.toRequestBody("application/octet-stream".toMediaType())).build()
                    val uploadStart = SystemClock.elapsedRealtime()
                    uploader.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) error("HTTP ${response.code}")
                    }
                    val elapsed = (SystemClock.elapsedRealtime() - uploadStart).coerceAtLeast(1)
                    Sample(name, address, Status.COMPLETE, delayMs, payload.size * 8.0 / elapsed / 1000)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val detail = error.message?.takeIf { it.matches(Regex("HTTP [0-9]{3}")) }
                        ?: error.javaClass.simpleName
                    Sample(name, address, stage, delayMs, detail = listOf(uploadPhase, detail)
                        .filter(String::isNotEmpty).joinToString(" · "))
                } finally {
                    runCatching { controller.stopLoop() }
                }
                currentCoroutineContext().ensureActive()
                check(AetherRouteRefresh.directNetwork(context) == network)
                onResult(sample)
            }
        } finally {
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }
}
