package com.v2meda.scanner

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.core.AetherSocialProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

class ScannerActivity : ComponentActivity() {
    private val model: ScannerViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            DisposableEffect(state.running) {
                if (state.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
            }
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(
                        Modifier.safeDrawingPadding().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        val operator = state.operator ?: stringResource(R.string.operator_unknown)
                        Text(state.asn?.let { stringResource(R.string.network_id, operator, it) }
                            ?: stringResource(R.string.network), style = MaterialTheme.typography.titleLarge)
                        Button(onClick = if (state.running) model::stop else model::scan) {
                            Text(stringResource(if (state.running) R.string.stop else R.string.scan))
                        }
                        if (state.running) CircularProgressIndicator()
                        Text(state.message ?: stringResource(R.string.notice), textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

class ScannerViewModel(application: Application) : AndroidViewModel(application) {
    data class State(val asn: Long? = null, val operator: String? = null, val running: Boolean = false, val message: String? = null)

    private val context = application
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val mutable = MutableStateFlow(State())
    val state = mutable.asStateFlow()
    private var scanJob: Job? = null
    private var lookup = viewModelScope.launch {
        withContext(Dispatchers.IO) {
            val network = directNetwork() ?: return@withContext
            try {
                val identity = identity(onNetwork(network))
                mutable.value = mutable.value.copy(asn = identity.asn, operator = identity.operator)
            } catch (_: IOException) {
                mutable.value = mutable.value.copy(message = context.getString(R.string.offline))
            }
        }
    }

    fun scan() {
        if (state.value.running) return
        val network = directNetwork()
        if (network == null) {
            mutable.value = state.value.copy(message = context.getString(R.string.vpn))
            return
        }
        lookup.cancel()
        mutable.value = state.value.copy(running = true, message = context.getString(R.string.running))
        scanJob = viewModelScope.launch {
            val message = try {
                withContext(Dispatchers.IO) { runScan(network) }
            } catch (cancelled: CancellationException) {
                mutable.value = state.value.copy(running = false, message = context.getString(R.string.stopped))
                throw cancelled
            } catch (_: Exception) {
                context.getString(R.string.offline)
            }
            mutable.value = state.value.copy(running = false, message = message)
        }
    }

    fun stop() {
        scanJob?.cancel()
    }

    private fun directNetwork(): Network? = connectivity.activeNetwork?.takeIf { network ->
        connectivity.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
    }

    private fun onNetwork(network: Network) = OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
        .socketFactory(network.socketFactory)
        .dns(object : Dns {
            override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
        })
        .followRedirects(false)
        .callTimeout(5, TimeUnit.SECONDS).build()

    private data class Configuration(val snis: List<String>, val count: Int)
    private data class Identity(val asn: Long, val operator: String?, val ticket: String)
    private data class Route(val address: String, val port: Int)

    private fun readJson(client: OkHttpClient, url: String): JSONObject {
        val request = Request.Builder().url(url).build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("Scanner configuration unavailable")
            try {
                val source = response.body?.source() ?: throw IOException("Missing configuration")
                if (source.request(8193L)) throw IOException("Oversized configuration")
                JSONObject(source.readUtf8())
            } catch (invalid: org.json.JSONException) {
                throw IOException("Malformed configuration", invalid)
            }
        }
    }

    private fun identity(client: OkHttpClient): Identity {
        val json = readJson(client, "$identityOrigin/api/endpoint-scanner/identity")
        return Identity(json.optLong("asn").takeIf { it > 0 } ?: throw IOException("Missing ASN"),
            json.optString("isp").ifBlank { null },
            json.optString("ticket").ifBlank { throw IOException("Missing scanner ticket") })
    }

    private fun configuration(client: OkHttpClient): Configuration {
        val json = readJson(client, "$panelOrigin/api/endpoint-scanner/settings")
        val list = json.getJSONArray("snis")
        return Configuration((0 until minOf(list.length(), 12)).map(list::getString), json.getInt("count").coerceIn(1, 30))
    }

    private suspend fun runScan(network: Network): String {
        val client = onNetwork(network)
        var identity = identity(client)
        val scanAsn = identity.asn
        mutable.value = mutable.value.copy(asn = scanAsn, operator = identity.operator)
        val config = configuration(client)
        if (config.snis.isEmpty()) return context.getString(R.string.empty)
        val idFile = File(context.noBackupFilesDir, "scanner-id")
        val id = if (idFile.exists()) idFile.readText() else UUID.randomUUID().toString().also(idFile::writeText)
        var sent = 0
        var found = 0
        var unavailable = 0
        for ((index, sni) in config.snis.withIndex()) {
            if (directNetwork() != network) break
            val verified = mutableSetOf<Route>()
            val attempted = mutableSetOf<Route>()
            var emptyRounds = 0
            fun progress() {
                mutable.value = state.value.copy(message = context.getString(R.string.sni_route_progress,
                    index + 1, config.snis.size, verified.size, config.count, sent))
            }
            progress()
            while (verified.size < config.count && directNetwork() == network) {
                coroutineContext.ensureActive()
                val before = verified.size
                val candidates = discover(sni, SystemClock.elapsedRealtime() + 60_000)
                val fresh = candidates.filter { it !in verified && attempted.add(it) }
                if (fresh.isEmpty()) attempted.clear()
                for (batch in fresh.chunked(3)) {
                    if (verified.size >= config.count || directNetwork() != network) break
                    val results = coroutineScope {
                        batch.map { route ->
                            async(Dispatchers.IO) { verify(sni, route)?.let { route to it } }
                        }.awaitAll().filterNotNull()
                    }
                    if (directNetwork() != network) break
                    for ((route, elapsed) in results.take(config.count - verified.size)) {
                        verified += route
                        found++
                        val body = JSONObject().put("id", id).put("event", UUID.randomUUID().toString())
                            .put("asn", scanAsn).put("endpoint", route.address)
                            .put("port", route.port).put("sni", sni).put("ok", true).put("elapsed", elapsed)
                        for (retry in 0..2) {
                            if (directNetwork() != network) break
                            val status = upload(client, body.put("ticket", identity.ticket))
                            if (status == 204) {
                                sent++
                                break
                            }
                            if (status == 403 && retry == 0) {
                                try {
                                    val refreshed = identity(client)
                                    if (refreshed.asn == scanAsn) identity = refreshed
                                } catch (_: IOException) {
                                    // The next upload attempt can still use the current ticket.
                                }
                            }
                            if (retry < 2) delay(1_000L * (retry + 1))
                        }
                        progress()
                    }
                }
                emptyRounds = if (verified.size == before) emptyRounds + 1 else 0
                if (verified.isEmpty() && emptyRounds >= 4) {
                    unavailable++
                    break
                }
            }
        }
        return when {
            directNetwork() != network -> context.getString(R.string.network_changed, sent)
            found == 0 -> context.getString(R.string.no_routes)
            sent < found -> context.getString(R.string.partial, found, sent)
            unavailable > 0 -> context.getString(R.string.skipped_snis, sent, config.count * config.snis.size, unavailable)
            else -> context.getString(R.string.sent, sent, config.count * config.snis.size)
        }
    }

    private fun upload(client: OkHttpClient, body: JSONObject): Int = try {
        val request = Request.Builder().url("$panelOrigin/api/endpoint-scanner/report")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(request).execute().use { it.code }
    } catch (_: IOException) {
        0
    }

    private fun launchCore(sni: String, port: Int, route: Route? = null): Process {
        val peer = route?.let { if (':' in it.address) "[${it.address}]:${it.port}" else "${it.address}:${it.port}" }
        val command = listOf(File(context.applicationInfo.nativeLibraryDir, "libaether.so").absolutePath,
            "--bind", "127.0.0.1:$port", "--protocol", "masque", "--h2", "--ip", "both",
            "--scan", if (route == null) "verified" else "turbo", "--masque-sni", sni, "--no-quick-reconnect", "--log-level", "info")
        val work = File(context.filesDir, "aether").apply { mkdirs() }
        return ProcessBuilder(command + (peer?.let { listOf("--peer", it) } ?: emptyList()))
            .directory(work).redirectErrorStream(true).apply {
                environment()["HOME"] = work.absolutePath
                environment()["AETHER_CONFIG"] = File(work, "aether.toml").absolutePath
                environment()["AETHER_MASQUE_CONFIG"] = File(work, "aether-masque.toml").absolutePath
                environment()["SSL_CERT_DIR"] = listOf("/apex/com.android.conscrypt/cacerts", "/system/etc/security/cacerts")
                    .filter { File(it).isDirectory }.joinToString(":")
            }.start()
    }

    private suspend fun discover(sni: String, deadline: Long): List<Route> {
        val port = ServerSocket(0).use { it.localPort }
        val process = launchCore(sni, port)
        val found = java.util.concurrent.ConcurrentLinkedQueue<Route>()
        val selected = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = drain(process) { line ->
            val match = candidate.find(line) ?: return@drain
            val addressPort = match.groupValues[1]
            val address = addressPort.substringBeforeLast(':').removeSurrounding("[", "]")
            val endpointPort = addressPort.substringAfterLast(':').toIntOrNull() ?: return@drain
            found += Route(address, endpointPort)
            if (!line.contains("candidate ok")) selected.set(true)
        }
        try {
            while (!selected.get() && process.isAlive && SystemClock.elapsedRealtime() < deadline) {
                coroutineContext.ensureActive()
                process.waitFor(100, TimeUnit.MILLISECONDS)
            }
        } finally {
            process.destroyForcibly()
            process.waitFor(500, TimeUnit.MILLISECONDS)
            reader.join(500)
        }
        return found.distinct().shuffled()
    }

    private suspend fun verify(sni: String, route: Route): Long? {
        val port = ServerSocket(0).use { it.localPort }
        val started = SystemClock.elapsedRealtime()
        val process = launchCore(sni, port, route)
        val ready = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = drain(process) { if (it.contains("socks5 server listening")) ready.set(true) }
        try {
            while (!ready.get() && process.isAlive && SystemClock.elapsedRealtime() < started + 8_000) {
                coroutineContext.ensureActive()
                process.waitFor(75, TimeUnit.MILLISECONDS)
            }
            val budget = started + 8_000 - SystemClock.elapsedRealtime()
            if (!ready.get() || budget < 1) return null
            val probe = OkHttpClient.Builder().proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
                .followRedirects(false).build()
            return try {
                val request = Request.Builder().url("https://cp.cloudflare.com/generate_204").build()
                val control = withTimeoutOrNull(budget) { read(probe.newCall(request)) { it.code == 204 } }
                val elapsed = (SystemClock.elapsedRealtime() - started).coerceAtLeast(1)
                elapsed.takeIf { control == true && AetherSocialProbe.check(probe, ::read) }
            } catch (_: IOException) {
                null
            } finally {
                probe.connectionPool.evictAll()
                probe.dispatcher.executorService.shutdown()
            }
        } finally {
            process.destroyForcibly()
            process.waitFor(500, TimeUnit.MILLISECONDS)
            reader.join(500)
        }
    }

    private suspend fun read(call: Call, inspect: (Response) -> Boolean?): Boolean? =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
                override fun onResponse(call: Call, response: Response) {
                    continuation.resume(try { response.use(inspect) } catch (_: IOException) { null })
                }
            })
        }

    private fun drain(process: Process, consume: (String) -> Unit): Thread = thread(isDaemon = true) {
        try { process.inputStream.bufferedReader().useLines { lines -> lines.forEach(consume) } }
        catch (_: IOException) { /* Process stopped. */ }
    }

    private companion object {
        const val panelOrigin = "https://controlpanel.my-andromeda.ir:2087"
        const val identityOrigin = "https://v2meda-control.andro-meda.workers.dev"
        val candidate = Regex("(?:candidate ok|selected MASQUE gateway|using cloudflare edge) (\\S+)")
    }
}
