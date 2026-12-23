package com.v2meda.spooftester

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.util.Base64
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import go.Seq
import libv2ray.CoreCallbackHandler
import libv2ray.CoreController
import libv2ray.Libv2ray
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.IDN
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class TesterActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val stopped = AtomicBoolean()
    private val request = AtomicReference<HttpURLConnection?>()
    private lateinit var link: EditText
    private lateinit var candidates: EditText
    private lateinit var output: TextView
    private lateinit var start: Button
    private lateinit var stop: Button

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        link = EditText(this).apply {
            hint = "vless:// or andro://"
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
        }
        candidates = EditText(this).apply {
            hint = "SNI per line uses the profile IP\nUse IP,SNI to test a different IP"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            minLines = 4
            maxLines = 7
            isSaveEnabled = false
        }
        output = TextView(this).apply { setTextIsSelectable(true) }
        val strict = CheckBox(this).apply { text = "Require strict Decoy222" }
        start = Button(this).apply { text = "Start test" }
        stop = Button(this).apply { text = "Stop"; isEnabled = false }
        listOf(link, candidates, strict, start, stop, output).forEach(content::addView)
        setContentView(ScrollView(this).apply { addView(content) })
        start.setOnClickListener {
            val profile = link.text.toString()
            val list = candidates.text.toString()
            val requireStrict = strict.isChecked
            stopped.set(false)
            output.text = ""
            start.isEnabled = false
            stop.isEnabled = true
            worker.execute {
                try {
                    scan(readProfile(profile, requireStrict), list)
                } catch (_: IllegalArgumentException) {
                    line("Use a VLESS WS TLS port 443 link with Decoy222 and a valid SNI list.")
                } catch (_: Exception) {
                    line("Could not read the link or run the core.")
                } finally {
                    if (stopped.get()) line("Stopped.")
                    runOnUiThread {
                        if (!isDestroyed) {
                            start.isEnabled = true
                            stop.isEnabled = false
                        }
                    }
                }
            }
        }
        stop.setOnClickListener { cancelTest() }
    }

    override fun onDestroy() {
        cancelTest()
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun cancelTest() {
        stopped.set(true)
        request.get()?.let { connection -> Thread { connection.disconnect() }.start() }
    }

    private fun line(text: String) = runOnUiThread {
        if (!isDestroyed) output.append("$text\n")
    }

    private data class Profile(
        val id: String, val address: String, val tls: String, val host: String, val path: String,
        val fingerprint: String?, val alpn: String?, val dial: String,
    )

    private data class Candidate(val address: String, val sni: String)

    private fun readProfile(raw: String, requireStrict: Boolean): Profile {
        val link = raw.trim().replace("\\_", "_")
        val vless = if (link.startsWith("andro://")) {
            val data = Base64.decode(link.removePrefix("andro://"), Base64.URL_SAFE or Base64.NO_WRAP)
            require(data.size > 45 && data[0] == 1.toByte())
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(data.copyOfRange(1, 17), "AES"),
                GCMParameterSpec(128, data.copyOfRange(17, 29)))
            val decoded = cipher.doFinal(data, 29, data.size - 29).toString(Charsets.UTF_8)
            require(decoded.startsWith("profile:vless://"))
            decoded.removePrefix("profile:")
        } else link
        val uri = URI.create(vless)
        val params = uri.rawQuery.orEmpty().split('&').filter { '=' in it }.associate {
            URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
        }
        require(uri.scheme == "vless" && uri.port == 443 && params["type"] == "ws" && params["security"] == "tls")
        require(params["encryption"].let { it == null || it == "none" } && params["flow"].isNullOrEmpty())
        val address = requireNotNull(uri.host).removeSurrounding("[", "]")
        val tls = params["sni"] ?: params["host"] ?: address
        val dial = params["dialMode"].orEmpty().split('.')
        require(dial.firstOrNull() == "Decoy222")
        val mode = dial.drop(1).dropWhile { it == "strict" }
        val index = mode.indexOfFirst { it in listOf("auto", "md5") || it.toIntOrNull() in 1..255 }
        require(index in 0..1 && mode.size > index + 1)
        val prefix = if (requireStrict || dial.getOrNull(1) == "strict") "Decoy222.strict." else "Decoy222."
        return Profile(UUID.fromString(uri.userInfo).toString(), address, tls, params["host"] ?: tls,
            params["path"] ?: "/", params["fp"], params["alpn"], prefix + mode.take(index + 1).joinToString("."))
    }

    private fun readCandidates(profile: Profile, text: String): List<Candidate> {
        val rows = text.lineSequence().map(String::trim).filter { it.isNotEmpty() && !it.startsWith("#") }.map { row ->
            val parts = row.split(',').map(String::trim)
            require(parts.size in 1..2)
            val address = if (parts.size == 2) {
                val value = parts[0].removeSurrounding("[", "]")
                require(android.net.InetAddresses.isNumericAddress(value))
                value
            } else profile.address
            val sni = IDN.toASCII(parts.last().trimEnd('.'), IDN.USE_STD3_ASCII_RULES).lowercase()
            require(sni.length <= 253 && '.' in sni)
            Candidate(address, sni)
        }.distinct().toList()
        require(rows.isNotEmpty())
        return rows
    }

    private fun json(vararg entries: Pair<String, Any>): JSONObject = JSONObject().apply {
        entries.forEach { (key, value) -> put(key, value) }
    }

    private fun config(profile: Profile, candidate: Candidate, port: Int): String {
        val tls = json("serverName" to profile.tls)
        profile.fingerprint?.let { tls.put("fingerprint", it) }
        profile.alpn?.let { tls.put("alpn", JSONArray(it.split(',').map(String::trim))) }
        val stream = json("network" to "ws", "security" to "tls", "tlsSettings" to tls,
            "wsSettings" to json("host" to profile.host, "path" to profile.path),
            "sockopt" to json("dialMode" to "${profile.dial}.${candidate.sni}"))
        val user = json("id" to profile.id, "encryption" to "none")
        val server = json("address" to candidate.address, "port" to 443, "users" to JSONArray().put(user))
        val outbound = json("protocol" to "vless", "settings" to json("vnext" to JSONArray().put(server)),
            "streamSettings" to stream)
        outbound.put("tag", "test-out")
        val inbound = json("listen" to "127.0.0.1", "port" to port, "protocol" to "mixed",
            "tag" to "test-in", "settings" to json("udp" to false))
        val rule = json("type" to "field", "inboundTag" to JSONArray().put("test-in"), "outboundTag" to "test-out")
        return json("log" to json("loglevel" to "warning"),
            "inbounds" to JSONArray().put(inbound),
            "routing" to json("rules" to JSONArray().put(rule)),
            "outbounds" to JSONArray().put(outbound)).toString()
    }

    private fun scan(profile: Profile, list: String) {
        val routes = readCandidates(profile, list)
        Seq.setContext(applicationContext)
        Libv2ray.initCoreEnv(filesDir.absolutePath, "")
        val controller = Libv2ray.newCoreController(object : CoreCallbackHandler {
            override fun startup() = 0L
            override fun shutdown() = 0L
            override fun onEmitStatus(code: Long, message: String?) = 0L
        })
        val working = mutableListOf<Candidate>()
        val strict = profile.dial.startsWith("Decoy222.strict.")
        line("Testing ${routes.size} routes · Decoy222${if (strict) " strict" else " (fallback allowed)"}")
        line("Destination: ${routes.map { it.address }.distinct().size} distinct address(es)")
        if (routes.all { it.address == profile.address }) {
            line("Domain-only rows use ${profile.address}. Use IP,SNI to change the destination.")
        }
        for (candidate in routes) {
            if (stopped.get()) return
            val (probe, failure) = onRoute(controller, profile, candidate, ::probeRoute)
            if (probe?.first == true) working.add(candidate)
            if (!stopped.get()) line("${candidate.address}  ${candidate.sni}  ${probe?.second ?: failure}")
        }
        if (stopped.get()) return
        line("Upload test · ${working.size}/${routes.size} connected · 2 MiB each")
        val data = ByteArray(2 * 1024 * 1024).also(SecureRandom()::nextBytes)
        val results = mutableListOf<Pair<Candidate, Double>>()
        for (candidate in working) {
            if (stopped.get()) return
            val (rate, failure) = onRoute(controller, profile, candidate) { port ->
                http(port, "https://speed.cloudflare.com/__up", 12_000) { connection ->
                    connection.requestMethod = "POST"
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(data.size)
                    connection.setRequestProperty("Content-Type", "application/octet-stream")
                    val startAt = SystemClock.elapsedRealtime()
                    connection.outputStream.use { it.write(data) }
                    if (connection.responseCode in 200..299) {
                        data.size * 8.0 / (SystemClock.elapsedRealtime() - startAt).coerceAtLeast(1) / 1000
                    } else error("HTTP ${connection.responseCode}")
                }
            }
            if (rate != null) {
                results.add(candidate to rate)
                line("${candidate.address}  ${candidate.sni}  ${"%.2f".format(rate)} Mbps")
            } else if (!stopped.get()) line("${candidate.address}  ${candidate.sni}  UPLOAD FAIL · $failure")
        }
        line("Ranking")
        results.sortedByDescending { it.second }.forEachIndexed { index, (candidate, rate) ->
            line("${index + 1}. ${candidate.sni}  ${candidate.address}  ${"%.2f".format(rate)} Mbps")
        }
    }

    private fun probeRoute(port: Int): Pair<Boolean, String> {
        val outcomes = mutableListOf<String>()
        val targets = listOf("https://www.gstatic.com/generate_204", "https://cp.cloudflare.com/generate_204")
        for (target in targets) {
            if (stopped.get()) break
            val result = try {
                val code = http(port, target, 4_000) { it.responseCode }
                if (code == 204) return true to "PASS · HTTP 204"
                "HTTP $code"
            } catch (error: Exception) {
                error.javaClass.simpleName
            }
            outcomes.add("${URI.create(target).host}: $result")
        }
        return false to ("FAIL · " + outcomes.joinToString(" / "))
    }

    private fun <T> onRoute(controller: CoreController, profile: Profile, candidate: Candidate, test: (Int) -> T): Pair<T?, String?> {
        var stage = "core startup"
        return try {
            val port = ServerSocket().use {
                it.bind(InetSocketAddress("127.0.0.1", 0))
                it.localPort
            }
            controller.startLoop(config(profile, candidate, port), 0)
            stage = "local proxy"
            val address = InetSocketAddress("127.0.0.1", port)
            val deadline = SystemClock.elapsedRealtime() + 1_000
            while (!stopped.get()) {
                try {
                    Socket(Proxy.NO_PROXY).use { it.connect(address, 150) }
                    break
                } catch (error: java.io.IOException) {
                    if (SystemClock.elapsedRealtime() >= deadline) throw error
                    Thread.sleep(50)
                }
            }
            stage = "request"
            if (stopped.get()) null to "stopped" else test(port) to null
        } catch (error: Exception) {
            val detail = if (stage == "core startup") {
                error.message?.lineSequence()?.firstOrNull()
                    ?.replace(Regex("(?i)[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"), "[ID]")
                    ?.replace(Regex("(?i)(?:vless|andro)://\\S+"), "[link]")
                    ?.take(460)?.takeIf(String::isNotBlank)
            } else error.message?.takeIf { it.matches(Regex("HTTP [0-9]{3}")) }
            val reason = detail ?: error.javaClass.simpleName
            null to "FAIL · $stage · $reason"
        } finally {
            runCatching { controller.stopLoop() }
        }
    }

    private fun <T> http(port: Int, url: String, timeout: Int, block: (HttpURLConnection) -> T): T {
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", port))
        val connection = URL(url).openConnection(proxy) as HttpURLConnection
        request.set(connection)
        try {
            check(!stopped.get())
            connection.connectTimeout = 4_000
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Connection", "close")
            return block(connection)
        } finally {
            request.compareAndSet(connection, null)
            connection.disconnect()
        }
    }
}
