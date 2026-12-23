package com.v2ray.ang.handler

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.core.AetherCoreManager
import com.v2ray.ang.core.AetherNetworkMemory
import com.v2ray.ang.core.AetherExit
import com.v2ray.ang.core.CoreOutboundBuilder
import com.v2ray.ang.fmt.VlessFmt
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.Utils
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ControlPanelContent(
    val banner: ControlPanelBanner? = null,
    val update: ControlPanelUpdate? = null,
    val tutorialsUrl: String? = null,
)

data class ControlPanelBanner(val title: String, val text: String, val url: String?, val image: Bitmap)

data class ControlPanelUpdate(val versionCode: Int, val title: String, val text: String, val url: String)

data class SubscriptionUsageReport(
    val startDate: String,
    val hourStart: Long,
    val collectedAt: Long,
    val usedBytes: Long,
    val remainingBytes: Long?,
    val daily: List<Long?>,
    val hourly: List<Long?>,
)

internal class ControlPanelRepository(
    private val context: Context,
    private val directNetwork: android.net.Network? = null,
) {
    private val downloadClient by lazy { directNetwork?.let { HttpUtil.onDirectNetwork(client, it) } ?: client }
    private val subscriptionClient by lazy { directNetwork?.let { HttpUtil.onDirectNetwork(proClient, it) } ?: proClient }
    private val downloadFreeClient by lazy { directNetwork?.let { HttpUtil.onDirectNetwork(freeClient, it) } ?: freeClient }
    private val origin = BuildConfig.CONTROL_PANEL_URL.toHttpUrlOrNull()
    private val registration by lazy { AtomicFile(File(context.noBackupFilesDir, "control-panel-install")) }

    val configured: Boolean get() = origin != null

    internal suspend fun exitRequest(body: JSONObject): String {
        val url = origin?.resolve(ContentProof.EXITS) ?: throw IOException("Panel unavailable")
        val request = Request.Builder().url(url).tag(String::class.java, body.toString())
            .post("{}".toRequestBody(jsonType)).build()
        val (status, data) = requestPayload(request, 4_194_304L, subscriptionClient)
        if (status != 200) throw IOException("Exit policy unavailable")
        return data
    }

    internal suspend fun refreshManagedExits() {
        val network = directNetwork ?: com.v2ray.ang.core.AetherRouteRefresh.directNetwork(context) ?: return
        com.v2ray.ang.core.ManagedExits.refresh(context, network)
    }

    suspend fun refreshEndpointSniDirectory(): Boolean {
        val url = (origin ?: return false).newBuilder().addPathSegments("api/endpoint-defaults")
            .addQueryParameter("directory", "1").build()
        val (code, body) = requestPayload(Request.Builder().url(url).build(), 1024 * 1024, downloadClient)
        if (code != 200) return false
        val directory = JSONObject(body)
        return AetherNetworkMemory.cacheSniDirectory(directory.getJSONArray("networks"), directory.optJSONArray("globalSnis"))
    }

    suspend fun refreshEndpointDefaults(asn: Long) {
        if (directNetwork == null) return
        val url = (origin ?: return).newBuilder().addPathSegments("api/endpoint-defaults")
            .addQueryParameter("asn", asn.toString()).build()
        val (status, body) = requestPayload(Request.Builder().url(url).build(), 8192, downloadClient)
        if (status != 200) return
        val payload = JSONObject(body)
        if (payload.optLong("asn") != asn) return
        AetherNetworkMemory.cachePanelSniDefaults(asn, payload.optStringOrNull("sni"), payload.optJSONArray("snis"))
        AetherNetworkMemory.cachePanelRoutes(asn, payload.getJSONArray("routes"))
    }

    suspend fun reportEndpoint(route: JSONObject, token: String?) {
        if (directNetwork == null) return
        route.put("id", installationID()).put("event", UUID.randomUUID().toString())
        if (token != null) route.put("token", token)
        val url = (origin ?: return).newBuilder().addPathSegments("api/endpoint-report").build()
        val request = Request.Builder().url(url).post(route.toString().toRequestBody(jsonType)).build()
        val (status, _) = requestPayload(request, 2048, downloadClient)
        if (status != 204) throw IOException("Endpoint report HTTP $status")
    }

    fun registerInstallation() = synchronized(registrationLock) {
        val server = origin ?: return@synchronized
        val url = server.resolve("/api/install") ?: return@synchronized
        val stored = try {
            registration.readFully().decodeToString().lineSequence().toList()
        } catch (_: FileNotFoundException) {
            emptyList()
        }
        val id = stored.firstOrNull()?.let { runCatching { UUID.fromString(it).toString() }.getOrNull() }
            ?: UUID.randomUUID().toString().also { writeRegistration(it, null) }
        val androidId = android.provider.Settings.Secure.getString(context.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
        val stableId = androidId?.takeIf(String::isNotBlank)?.let {
            val hash = java.security.MessageDigest.getInstance("SHA-256")
                .digest("androng-install-v2:$it".toByteArray())
            hash[6] = ((hash[6].toInt() and 0x0f) or 0x40).toByte()
            hash[8] = ((hash[8].toInt() and 0x3f) or 0x80).toByte()
            val buffer = java.nio.ByteBuffer.wrap(hash)
            UUID(buffer.long, buffer.long).toString()
        } ?: id
        val marker = "$server|$stableId"
        if (stored.getOrNull(1) == marker) return@synchronized

        val body = JSONObject().put("id", stableId).toString().toRequestBody(jsonType)
        client.newCall(Request.Builder().url(url).post(body).build()).execute().use { response ->
            if (response.code == 204) writeRegistration(id, marker)
        }
    }

    /** Obtaining an ID does not register an installation; registration remains first-connect only. */
    private fun installationID(): String = synchronized(registrationLock) {
        val stored = try { registration.readFully().decodeToString().lineSequence().toList() }
        catch (_: FileNotFoundException) { emptyList() }
        stored.firstOrNull()?.let { runCatching { UUID.fromString(it).toString() }.getOrNull() }
            ?: UUID.randomUUID().toString().also { writeRegistration(it, null) }
    }

    suspend fun loadPro(code: String? = null, token: String? = null): ProPayload =
        if (directNetwork == null) onSubscriptionNetwork { it.loadPro(code, token) }
        else loadProWithClient(code, token, subscriptionClient)

    data class PublishedDns(val links: List<String>, val resolvers: List<String>)

    suspend fun loadFreeDns(): List<String> = loadPublishedDns().links

    suspend fun loadPublishedDns(): PublishedDns {
        if (directNetwork == null) return onSubscriptionNetwork { it.loadPublishedDns() }
        val server = origin ?: throw IOException("Control panel unavailable")
        val url = server.resolve(ContentProof.PATH) ?: throw IOException("Control panel unavailable")
        val (status, body) = requestPayload(Request.Builder().url(url).build(), 4_000_000, subscriptionClient)
        if (status != 200) {
            com.v2ray.ang.util.LogUtil.w(com.v2ray.ang.AppConfig.TAG, "DNS Bridge panel response: HTTP " + status)
            throw IOException("DNS configuration unavailable")
        }
        val data = JSONObject(body)
        val links = data.optStringOrNull("dnsFreeConfig").orEmpty().lineSequence()
            .map(String::trim).filter(String::isNotEmpty).distinct().take(64).toList()
        val text = data.optStringOrNull("dnsResolverText").orEmpty()
        if (text.toByteArray(Charsets.UTF_8).size > 1024 * 1024) {
            throw IOException("Resolver list exceeds size limit")
        }
        val resolvers = com.v2ray.ang.core.soar.SoarImport.resolvers(text)
        return PublishedDns(links, resolvers)
    }

    suspend fun loadSubscriptionStatus(token: String): com.v2ray.ang.dto.entities.SubscriptionUsageInfo? {
        val url = origin?.resolve("/api/pro/status") ?: return null
        val body = JSONObject().put("id", installationID()).put("token", token)
        val (status, payload) = requestPayload(Request.Builder().url(url)
            .post(body.toString().toRequestBody(jsonType)).build(), 8192, proClient)
        if (status != 200) return null
        val data = JSONObject(payload)
        if (data.optBoolean("expired")) return com.v2ray.ang.dto.entities.SubscriptionUsageInfo(expire = 1L)
        return SubscriptionInfoParser.parse(data.optStringOrNull("usage"), null, null, null)
    }

    suspend fun decoyDailyQuota(token: String?, day: Long, bytes: Long?): JSONObject? {
        if (directNetwork == null) return onSubscriptionNetwork { it.decoyDailyQuota(token, day, bytes) }
        val body = JSONObject().put("id", installationID())
        if (bytes != null) body.put("day", day).put("bytes", bytes)
        if (token == null) return JSONObject(exitRequest(body.put("action", "decoyQuota")))
        body.put("token", token)
        val url = origin?.resolve("/api/decoy-quota") ?: return null
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(jsonType)).build()
        val (status, payload) = requestPayload(request, 4096, subscriptionClient)
        return if (status == 200) JSONObject(payload) else null
    }

    suspend fun syncConnectionPolicy(token: String?, receipt: JSONObject?): JSONObject? {
        val url = origin?.resolve("/api/connection-policy") ?: return null
        val body = JSONObject()
        if (token != null) {
            body.put("id", installationID()).put("token", token)
            if (receipt != null) body.put("receipt", receipt)
        }
        val (status, payload) = requestPayload(Request.Builder().url(url)
            .post(body.toString().toRequestBody(jsonType)).build(), 128 * 1024, downloadClient)
        return if (status == 200) JSONObject(payload) else null
    }

    private suspend fun loadProWithClient(code: String?, token: String?, requestClient: OkHttpClient): ProPayload {
        val server = origin ?: throw IOException("Control panel unavailable")
        val body = JSONObject().put("id", installationID())
        body.put("exitApi", 1)
        if (code != null) body.put("code", code) else body.put("token", token)
        val url = server.resolve(if (code != null) "/api/pro/redeem" else "/api/pro/content")!!
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(jsonType)).build()
        val response = if (code != null) requestPayload(request, 900_000, requestClient)
        else retryProRefresh { requestPayload(request, 900_000, requestClient) }
        val data = runCatching { JSONObject(response.second) }.getOrElse { throw IOException("Invalid panel response") }
        if (response.first !in 200..299) throw ProRequestException(data.optString("error"), data.optLong("retryAfter"))
        val content = data.optString("content").takeIf { it.isNotBlank() && it.length <= MAX_FREE_CONTENT }
            ?: throw IOException("Subscription unavailable")
        val customArray = data.optJSONArray("customSubscriptions") ?: org.json.JSONArray()
        if (customArray.length() > MAX_CUSTOM_SUBSCRIPTIONS) throw IOException("Subscription unavailable")
        val customSubscriptions = buildList {
            var total = 0
            for (index in 0 until customArray.length()) {
                val item = customArray.optJSONObject(index) ?: throw IOException("Subscription unavailable")
                val id = item.optString("id")
                val name = item.optString("name").trim()
                val customContent = item.optString("content")
                if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}")) || name.isBlank() || name.length > 80 ||
                    customContent.isBlank() || customContent.length > MAX_CUSTOM_CONTENT) {
                    throw IOException("Subscription unavailable")
                }
                total += customContent.length
                if (total > MAX_CUSTOM_TOTAL) throw IOException("Subscription unavailable")
                add(ProCustomSubscription(id, name, customContent))
            }
        }
        val credential = data.optString("token").takeIf { it.isNotBlank() && it.length <= 512 }
            ?: throw IOException("Subscription unavailable")
        return ProPayload(content, credential, data.optLong("retryAfter"), data.optJSONObject("connectionPolicy"), customSubscriptions)
    }

    suspend fun loadUsage(token: String): SubscriptionUsageReport {
        val url = origin?.resolve("/api/pro/usage") ?: throw IOException("Control panel unavailable")
        val body = JSONObject().put("id", installationID()).put("token", token)
        val request = Request.Builder().url(url).post(body.toString().toRequestBody(jsonType)).build()
        val (status, response) = requestPayload(request, 8192, proClient)
        if (status !in 200..299) throw IOException("Usage unavailable")
        val report = JSONObject(response)
        fun bars(key: String, count: Int): List<Long?> {
            val values = report.getJSONArray(key)
            if (values.length() != count) throw IOException("Invalid usage report")
            return List(count) { i -> if (values.isNull(i)) null else values.getLong(i).takeIf { it >= 0 } }
        }
        return SubscriptionUsageReport(
            report.getString("startDate"), report.getLong("hourStart"), report.getLong("collectedAt"),
            report.getLong("usedBytes"),
            if (report.isNull("remainingBytes")) null else report.getLong("remainingBytes"),
            bars("daily", 30), bars("hourly", 24),
        )
    }

    internal suspend fun requestPayload(request: Request, limit: Long, requestClient: OkHttpClient = client): Pair<Int, String> = suspendCancellableCoroutine { continuation ->
        val call = requestClient.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        val source = it.body?.source() ?: throw IOException("Empty response")
                        if (source.request(limit + 1)) throw IOException("Response too large")
                        it.code to source.readUtf8()
                    }
                    continuation.resume(result)
                } catch (error: Exception) { continuation.resumeWithException(error) }
            }
        })
    }

    private fun writeRegistration(id: String, registeredAt: String?) {
        val file = registration.startWrite()
        try {
            file.write((id + "\n" + registeredAt.orEmpty()).encodeToByteArray())
            registration.finishWrite(file)
        } catch (error: IOException) {
            registration.failWrite(file)
            throw error
        }
    }

    fun loadContent(): ControlPanelContent? {
        val server = origin ?: return null
        val payload = loadPayload(server)
        val banner = payload.optJSONObject("banner")?.let { data ->
            val path = data.optString("imagePath")
            val imageUrl = server.resolve(path)?.takeIf { it.host == server.host && it.port == server.port &&
                it.scheme == server.scheme && it.encodedPath == "/api/banner-image" }
            val image = imageUrl?.let { runCatching { fetch(it, 384 * 1024)?.let(::decodeImage) }.getOrNull() }
            image?.let {
                ControlPanelBanner(data.optString("title"), data.optString("text"), safeLink(data.optStringOrNull("url")), it)
            }
        }
        val update = payload.optJSONObject("update")?.let { data ->
            val versionCode = data.optInt("versionCode")
            val link = safeLink(data.optStringOrNull("url"))
            if (versionCode > BuildConfig.VERSION_CODE && link != null) {
                ControlPanelUpdate(versionCode, data.optString("title"), data.optString("text"), link)
            } else null
        }
        return ControlPanelContent(banner, update, safeLink(payload.optStringOrNull("tutorialsUrl")))
    }

    suspend fun loadFreeConfigurationCancellable(): String? {
        if (directNetwork == null) return onSubscriptionNetwork { it.loadFreeConfigurationCancellable() }
        val server = origin ?: return null
        val payload = requestPayload(Request.Builder().url(server.resolve(ContentProof.PATH)!!).build(), 4_000_000, subscriptionClient)
        if (payload.first !in 200..299) throw IOException("Control panel unavailable")
        val content = JSONObject(payload.second).optStringOrNull("freeConfig")?.takeIf { it.isNotBlank() } ?: return null
        val pending = ArrayDeque<String>().apply { add(content) }
        val visited = mutableSetOf<String>()
        val profiles = mutableListOf<String>()
        var size = 0
        while (pending.isNotEmpty()) {
            val text = pending.removeFirst().trim()
            if (text.length > MAX_FREE_CONTENT) throw IOException("Content too large")
            val decoded = if ("://" !in text && !text.startsWith('{') && !text.startsWith('[')) Utils.decode(text).ifBlank { text } else text
            for (line in decoded.lineSequence().map(String::trim).filter(String::isNotEmpty)) {
                val url = line.toHttpUrlOrNull()
                if (url != null) {
                    if (visited.add(url.toString())) {
                        if (visited.size > 16) throw IOException("Too many sources")
                        val result = requestPayload(Request.Builder().url(url).build(), MAX_FREE_CONTENT.toLong(), downloadFreeClient)
                        if (result.first !in 200..299) throw IOException("Source unavailable")
                        pending.add(result.second)
                    }
                } else {
                    size += line.length + 1
                    if (size > MAX_FREE_CONTENT) throw IOException("Content too large")
                    profiles += line
                }
            }
        }
        return profiles.joinToString("\n").takeIf(String::isNotBlank)
    }

    private suspend fun <T> onSubscriptionNetwork(block: suspend (ControlPanelRepository) -> T): T {
        withSubscriptionNetwork(context) { network ->
            Result.success(block(ControlPanelRepository(context, network)))
        }?.let { return it.getOrThrow() }
        throw IOException("Direct subscription network unavailable")
    }

    suspend fun subscriptionRefreshGeneration(): Long {
        val url = origin?.resolve("/api/subscription-refresh") ?: return 0L
        val (status, body) = requestPayload(Request.Builder().url(url).build(), 2048, downloadClient)
        return if (status == 200) JSONObject(body).optLong("generation") else 0L
    }

    suspend fun loadGlobalSubscriptions(): List<ProCustomSubscription> {
        if (directNetwork == null) return onSubscriptionNetwork { it.loadGlobalSubscriptions() }
        val server = origin ?: throw IOException("Control panel unavailable")
        val payload = requestPayload(Request.Builder().url(server.resolve(ContentProof.PATH)!!).build(), 4_000_000, subscriptionClient)
        if (payload.first !in 200..299) throw IOException("Control panel unavailable")
        val feeds = JSONObject(payload.second).optJSONArray("globalSubscriptions") ?: return emptyList()
        if (feeds.length() > 4096) throw IOException("Invalid public subscriptions")
        var total = 0
        return buildList {
            for (index in 0 until feeds.length()) {
                val item = feeds.optJSONObject(index) ?: throw IOException("Invalid public subscription")
                val id = item.optString("id")
                val name = item.optString("name").trim()
                val content = item.optString("content")
                if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}")) || name.isBlank() || name.length > 80 ||
                    content.isBlank() || content.length > MAX_CUSTOM_CONTENT) throw IOException("Invalid public subscription")
                total += content.length
                if (total > MAX_CUSTOM_TOTAL) throw IOException("Public subscriptions too large")
                add(ProCustomSubscription(id, name, content))
            }
        }
    }

    fun loadFreeConfiguration(): String? {
        val server = origin ?: return null
        val content = loadPayload(server).optStringOrNull("freeConfig")
            ?.takeIf { it.length <= MAX_FREE_CONTENT && it.isNotBlank() } ?: return null
        return resolveFreeConfiguration(content, { url ->
            try {
                fetch(url, MAX_FREE_CONTENT.toLong(), freeClient)?.decodeToString()
            } catch (_: IOException) {
                throw IOException("Could not download managed free configurations")
            }
        }, Utils::decode)
    }

    private fun loadPayload(server: HttpUrl): JSONObject {
        val url = server.newBuilder().encodedPath(ContentProof.PATH).build()
        val data = fetch(url, 4_000_000, proClient) ?: throw IOException("Could not read control panel content")
        return JSONObject(data.decodeToString())
    }

    private fun fetch(url: HttpUrl, limit: Long, requestClient: OkHttpClient = client): ByteArray? =
        requestClient.newCall(Request.Builder().url(url).get().build()).execute().use { response ->
            val body = response.body ?: return null
            if (!response.isSuccessful || body.contentLength() > limit) return null
            val source = body.source()
            if (source.request(limit + 1)) return null
            source.readByteArray()
        }

    private fun decodeImage(data: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)
        val largest = maxOf(options.outWidth, options.outHeight)
        if (options.outWidth <= 0 || options.outHeight <= 0 || largest > 12_000) return null
        options.inSampleSize = 1
        while (largest / options.inSampleSize > 1280) options.inSampleSize *= 2
        options.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(data, 0, data.size, options)
    }

    private fun JSONObject.optStringOrNull(name: String): String? =
        if (isNull(name)) null else optString(name)

    private fun safeLink(value: String?): String? =
        value?.toHttpUrlOrNull()?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }?.toString()

    internal companion object {
        private val registrationLock = Any()
        private const val MAX_FREE_CONTENT = 262_144
        private const val MAX_CUSTOM_CONTENT = 262_144
        private const val MAX_CUSTOM_TOTAL = 512 * 1024
        private const val MAX_CUSTOM_SUBSCRIPTIONS = 16

        internal suspend fun <T> retryProRefresh(request: suspend () -> T): T = try {
            request()
        } catch (error: IOException) {
            if (error !is SocketException && error !is SocketTimeoutException && error !is EOFException &&
                error !is UnknownHostException) throw error
            kotlinx.coroutines.delay(350)
            request()
        }

        /** Resolves subscription sources in memory, keeping their URLs out of stored subscription records. */
        internal fun resolveFreeConfiguration(
            content: String,
            download: (HttpUrl) -> String?,
            decode: (String) -> String,
        ): String? {
            val pending = ArrayDeque<String>()
            val visited = mutableSetOf<String>()
            val profiles = mutableListOf<String>()
            var size = 0
            pending.add(content)
            while (pending.isNotEmpty()) {
                val text = pending.removeFirst().trim()
                if (text.length > MAX_FREE_CONTENT) throw IOException("Managed configuration content is too large")
                val decoded = if ("://" !in text && !text.startsWith('{') && !text.startsWith('[')) {
                    decode(text).ifBlank { text }
                } else text
                for (line in decoded.lineSequence().map(String::trim).filter(String::isNotEmpty)) {
                    val url = line.toHttpUrlOrNull()
                    if (url != null) {
                        if (visited.add(url.toString())) {
                            pending.add(download(url) ?: throw IOException("Managed configuration source is unavailable"))
                        }
                    } else {
                        size += line.length + 1
                        if (size > MAX_FREE_CONTENT) throw IOException("Managed configuration content is too large")
                        profiles += line
                    }
                }
            }
            return profiles.joinToString("\n").takeIf(String::isNotBlank)
        }
        val jsonType = "application/json; charset=utf-8".toMediaType()
        val client = OkHttpClient.Builder()
            .addInterceptor(ContentProof)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(8, TimeUnit.SECONDS)
            .build()
        private val proClient = client.newBuilder().callTimeout(25, TimeUnit.SECONDS).build()
        internal fun managedFreeClient(base: OkHttpClient = client): OkHttpClient =
            base.newBuilder().followRedirects(true).followSslRedirects(false).build()
        private val freeClient = managedFreeClient()
    }
}

internal data class ProPayload(
    val content: String,
    val token: String,
    val retryAfter: Long,
    val connectionPolicy: JSONObject? = null,
    val customSubscriptions: List<ProCustomSubscription> = emptyList(),
)
internal data class ProCustomSubscription(val id: String, val name: String, val content: String)
internal class ProRequestException(val reason: String, val retryAfter: Long) : IOException("Subscription request failed")
