package com.v2ray.ang.ui.main

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.SystemClock
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.*
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.util.JsonUtil
import kotlinx.coroutines.*
import libv2ray.CoreCallbackHandler
import okhttp3.*
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit.SECONDS

internal fun Context.labNetwork() = getSystemService(ConnectivityManager::class.java)?.let { cm ->
    cm.activeNetwork?.takeIf { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true }
}

internal class UploadProbe(private val options: LabOptions) {
    private val payload = ByteArray(options.kib * 1024).also(java.security.SecureRandom()::nextBytes)
    private val base = OkHttpClient.Builder().retryOnConnectionFailure(false)
        .followRedirects(false).followSslRedirects(false)
        .connectTimeout(options.connect.toLong(), SECONDS)
        .readTimeout(0, SECONDS).writeTimeout(0, SECONDS).build()

    suspend fun measure(profile: ProfileItem, addressOverride: String?, log: (String) -> Unit, onPing: (Long) -> Unit = {}, stage: (String) -> Unit): LabSample {
        stage("Build outbound")
        log("transport=${profile.network?.takeIf { it == "ws" || it == "xhttp" } ?: "other"} " +
            "port=${profile.serverPort?.toIntOrNull()} tls_name_set=${!profile.sni.isNullOrBlank()} " +
            "dial_mode_set=${!profile.dialMode.isNullOrBlank()} ipv6=${':' in (addressOverride ?: profile.server.orEmpty())}")
        val outbound = requireNotNull(CoreOutboundBuilder.convert(profile.copy()))
        val config = JsonObject().apply {
            add("outbounds", JsonArray().apply { val generated = JsonParser.parseString(JsonUtil.toJson(outbound)).asJsonObject
                if (addressOverride != null) generated.getAsJsonObject("settings").addProperty("address", addressOverride)
                val stream = generated.get("streamSettings")?.takeIf { it.isJsonObject }?.asJsonObject
                val address = generated.get("settings")?.takeIf { it.isJsonObject }?.asJsonObject?.get("address")
                val dial = stream?.get("sockopt")?.takeIf { it.isJsonObject }?.asJsonObject?.get("dialMode")
                log("outbound_ready address_matches=${address?.takeIf { it.isJsonPrimitive }?.asString == (addressOverride ?: profile.server)} " +
                    "dial_matches=${dial?.takeIf { it.isJsonPrimitive }?.asString == profile.dialMode}")
                add(generated) })
        }
        stage("Create core")
        val controller = CoreNativeManager.newCoreController(object : CoreCallbackHandler {
            override fun startup() = 0L
            override fun shutdown() = 0L
            override fun onEmitStatus(code: Long, message: String?): Long {
                log("native_status=$code")
                return 0L
            }
        })
        val pool = ConnectionPool(1, 15, SECONDS)
        try {
            stage("Local proxy plan")
            val plan = LocalProxyTestPlan()
            val port = LocalProxyTestPorts().use { ports ->
                val reserved = ports.allocateAuxiliary()
                plan.add("lab", config.toString(), null, reservedProxyPort = reserved) { error("Unexpected port") }
                reserved
            }
            stage("Core startup")
            controller.startLoop(plan.content(), 0)
            stage("Local proxy readiness")
            val address = InetSocketAddress(AppConfig.LOOPBACK, port)
            val deadline = SystemClock.elapsedRealtime() + 3000
            while (true) {
                currentCoroutineContext().ensureActive()
                try {
                    Socket().use { it.connect(address, 150) }
                    break
                } catch (e: IOException) {
                    if (SystemClock.elapsedRealtime() >= deadline) throw e
                    delay(80)
                }
            }
            // Never share a pooled connection across profiles, even when a port is reused.
            val client = base.newBuilder().connectionPool(pool)
                .proxy(Proxy(Proxy.Type.HTTP, address))
                .callTimeout(options.connect.toLong(), SECONDS).build()
            log("listener_ready")
            return LabHttp(options, payload, log)
                .measure(client, onPing, stage)
        } finally {
            pool.evictAll()
            try {
                controller.stopLoop()
                log("core_stopped")
            } catch (e: Exception) {
                log("core_stop_failed=${uploadLabFailure(e)}")
                throw e
            }
        }
    }
}
