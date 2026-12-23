package com.v2ray.ang.util

import com.v2ray.ang.AppConfig
import com.v2ray.ang.AppConfig.LOOPBACK
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.UrlContentRequest
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.IDN
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

object HttpUtil {
    private const val CONNECTION_TEST_ADDRESS_MAX_BYTES = 8_192L

    /** Measures the first usable response through the active local proxy. */
    internal suspend fun measureLocalProxyDelay(request: UrlContentRequest, strict: Boolean = false): Long {
        val url = request.url?.toHttpUrlOrNull() ?: return -1L
        require(request.httpPort in 1..65535)
        val client = connectionTestClient(request, followRedirects = !strict)
        val call = client.newCall(Request.Builder().url(url).get().build())
        val started = System.nanoTime()
        return call.awaitConnectionTestResponse(-1L) { response ->
            val isConnectivityProbe = url.encodedPath.endsWith("/generate_204")
            val passed = if (strict) acceptsReachabilityResponse(url.toString(), response)
                else response.code == 204 || (!isConnectivityProbe && response.code == 200)
            if (passed) {
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1L)
            } else {
                -1L
            }
        }
    }

    internal fun acceptsReachabilityResponse(url: String, response: Response): Boolean = when (url) {
        AppConfig.YOUTUBE_REACHABILITY_URL, AppConfig.DELAY_TEST_URL,
        AppConfig.DELAY_TEST_URL_CLOUDFLARE -> response.code == 204
        AppConfig.INSTAGRAM_REACHABILITY_URL ->
            response.code == 200 && response.body?.let {
                it.contentType()?.type == "image" && it.source().request(1L)
            } == true
        else -> false
    }

    internal data class ConnectionTestAddressResponse(val content: String, val delayMillis: Long)

    internal suspend fun getConnectionTestAddress(
        request: UrlContentRequest,
        followRedirects: Boolean = true,
    ): ConnectionTestAddressResponse? {
        val url = request.url?.toHttpUrlOrNull() ?: return null
        require(request.httpPort in 1..65535)
        val client = connectionTestClient(request, followRedirects)
        val call = client.newCall(Request.Builder().url(url).get().build())
        val started = System.nanoTime()
        return call.awaitConnectionTestResponse<ConnectionTestAddressResponse?>(null) { response ->
            val delayMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started).coerceAtLeast(1L)
            val source = response.body?.source()
            if (response.isSuccessful && source != null && !source.request(CONNECTION_TEST_ADDRESS_MAX_BYTES + 1)) {
                ConnectionTestAddressResponse(source.readUtf8(), delayMillis)
            } else {
                null
            }
        }
    }

    internal fun connectionTestClient(
        request: UrlContentRequest,
        followRedirects: Boolean,
    ): OkHttpClient = buildOkHttpClient(
        request.timeout, request.httpPort, request.proxyUsername, request.proxyPassword,
        followRedirects = followRedirects, callTimeoutMs = request.timeout,
    )

    private suspend fun <T> Call.awaitConnectionTestResponse(fallback: T, read: (Response) -> T): T {
        val requestCall = this
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { requestCall.cancel() }
            requestCall.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(fallback)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use(read)
                    } catch (_: IOException) {
                        fallback
                    }
                    continuation.resume(result)
                }
            })
        }
    }

    /**
     * Converts the domain part of a URL string to its IDN (Punycode, ASCII Compatible Encoding) format.
     *
     * For example, a URL like "https://例子.中国/path" will be converted to "https://xn--fsqu00a.xn--fiqs8s/path".
     *
     * @param str The URL string to convert (can contain non-ASCII characters in the domain).
     * @return The URL string with the domain part converted to ASCII-compatible (Punycode) format.
     */
    fun toIdnUrl(str: String): String {
        val url = URL(str)
        val host = url.host
        val asciiHost = IDN.toASCII(url.host, IDN.ALLOW_UNASSIGNED)
        if (host != asciiHost) {
            return str.replace(host, asciiHost)
        } else {
            return str
        }
    }

    /**
     * Converts a Unicode domain name to its IDN (Punycode, ASCII Compatible Encoding) format.
     * If the input is an IP address or already an ASCII domain, returns the original string.
     *
     * @param domain The domain string to convert (can include non-ASCII internationalized characters).
     * @return The domain in ASCII-compatible (Punycode) format, or the original string if input is an IP or already ASCII.
     */
    fun toIdnDomain(domain: String): String {
        // Return as is if it's a pure IP address (IPv4 or IPv6)
        if (Utils.isPureIpAddress(domain)) {
            return domain
        }

        // Return as is if already ASCII (English domain or already punycode)
        if (domain.all { it.code < 128 }) {
            return domain
        }

        // Otherwise, convert to ASCII using IDN
        return IDN.toASCII(domain, IDN.ALLOW_UNASSIGNED)
    }

    /**
     * Resolves a hostname to an IP address, returns original input if it's already an IP
     *
     * @param host The hostname or IP address to resolve
     * @param ipv6Preferred Whether to prefer IPv6 addresses, defaults to false
     * @return The resolved IP address or the original input (if it's already an IP or resolution fails)
     */
    fun resolveHostToIP(host: String, ipv6Preferred: Boolean = false): List<String>? {
        try {
            // If it's already an IP address, return it as a list
            if (Utils.isPureIpAddress(host)) {
                return null
            }

            // Get all IP addresses
            val addresses = InetAddress.getAllByName(host)
            if (addresses.isEmpty()) {
                return null
            }

            // Sort addresses based on preference
            val sortedAddresses = if (ipv6Preferred) {
                addresses.sortedWith(compareByDescending { it is Inet6Address })
            } else {
                addresses.sortedWith(compareBy { it is Inet6Address })
            }

            val ipList = sortedAddresses.mapNotNull { it.hostAddress }

            LogUtil.i(AppConfig.TAG, "Resolved IPs for $host: ${ipList.joinToString()}")

            return ipList
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to resolve host to IP", e)
            return null
        }
    }


    /**
     * Retrieves the content of a URL as a string.
     *
     * @param url The URL to fetch content from.
     * @param timeout The timeout value in milliseconds.
     * @param httpPort The HTTP port to use.
     * @return The content of the URL as a string.
     */
    fun getUrlContent(request: UrlContentRequest, callTimeoutMs: Int = 0): String? {
        val url = request.url ?: return null
        val client = buildOkHttpClient(
            request.timeout, request.httpPort, request.proxyUsername, request.proxyPassword,
            followRedirects = true, callTimeoutMs = callTimeoutMs,
        )
        try {
            val httpRequest = Request.Builder().url(url).get().header("Connection", "close").build()
            client.newCall(httpRequest).execute().use { response ->
                if (!response.isSuccessful) {
                    LogUtil.w(AppConfig.TAG, "Failed to get URL content, code=${response.code}")
                    return null
                }
                return response.body?.string()
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to get URL content", privateDownloadError(e))
        }
        return null
    }

    /**
     * Retrieves the content of a URL as a string with a custom User-Agent header.
     *
     * @param url The URL to fetch content from.
     * @param timeout The timeout value in milliseconds.
     * @param httpPort The HTTP port to use.
     * @param onResponseHeaders Receives the headers of the successful response that produced the returned content.
     * @return The content of the URL as a string.
     * @throws IOException If an I/O error occurs.
     */
    @Throws(IOException::class)
    fun getUrlContentWithUserAgent(
        request: UrlContentRequest,
        onResponseHeaders: ((Headers) -> Unit)? = null,
        directNetwork: android.net.Network? = null,
    ): String {
        var currentUrl = request.url
        var redirects = 0
        var forwardCustomHeaders = true
        val maxRedirects = 3

        while (redirects++ < maxRedirects) {
            if (currentUrl == null) continue
            val baseClient = buildOkHttpClient(request.timeout, request.httpPort, request.proxyUsername, request.proxyPassword, followRedirects = false)
            val client = directNetwork?.let { onDirectNetwork(baseClient, it) } ?: baseClient
            val finalUserAgent = if (request.userAgent.isNullOrBlank()) {
                "v2rayNG/${BuildConfig.VERSION_NAME}"
            } else {
                request.userAgent
            }
            val requestBuilder = Request.Builder()
                .url(currentUrl)
                .get()
                .header("User-agent", finalUserAgent)
                .header("Connection", "close")

            applyEmbeddedBasicAuthHeader(currentUrl, requestBuilder)


            val headersMap = if (forwardCustomHeaders) JsonUtil.parseHeadersToMap(request.requestHeaders) else emptyMap()
            for ((key, value) in headersMap) {
                try {
                    requestBuilder.header(key, value)
                } catch (_: IllegalArgumentException) {
                }
            }


            client.newCall(requestBuilder.build()).execute().use { response ->
                when {
                    response.isRedirect -> {
                        val location = response.header("Location")
                        if (location.isNullOrEmpty()) {
                            throw IOException("Redirect location not found")
                        }
                        val nextUrl = resolveLocation(currentUrl, location)
                            ?: throw IOException("Failed to resolve redirect location")
                        if (!subscriptionRedirectAllowed(currentUrl, nextUrl)) throw IOException("Unsafe subscription redirect")
                        forwardCustomHeaders = forwardCustomHeaders && sameOrigin(currentUrl, nextUrl)
                        currentUrl = nextUrl
                        continue
                    }

                    response.isSuccessful -> {
                        onResponseHeaders?.invoke(response.headers)
                        return response.body?.string() ?: ""
                    }

                    else -> {
                        throw IOException("Request failed with status code ${response.code}")
                    }
                }
            }
        }
        throw IOException("Too many redirects")
    }

    /** An HTTPS subscription cannot silently lose transport protection on a redirect. */
    internal fun subscriptionRedirectAllowed(current: String, next: String): Boolean {
        val before = current.toHttpUrlOrNull() ?: return false
        val after = next.toHttpUrlOrNull() ?: return false
        return !before.isHttps || after.isHttps
    }

    internal fun sameOrigin(first: String, second: String): Boolean {
        val a = first.toHttpUrlOrNull() ?: return false
        val b = second.toHttpUrlOrNull() ?: return false
        return a.scheme == b.scheme && a.host == b.host && a.port == b.port
    }

    /** Network exception messages and causes can contain credential-bearing URLs or headers. */
    internal fun privateDownloadError(error: Exception): IOException =
        IOException("Download failed (${error.javaClass.simpleName})")

    private fun applyEmbeddedBasicAuthHeader(rawUrl: String, requestBuilder: Request.Builder) {
        val parsed = runCatching { URL(rawUrl) }.getOrNull() ?: return
        parsed.userInfo?.let { userInfo ->
            val colon = userInfo.indexOf(':')
            val user = runCatching {
                Utils.decodeURIComponent(if (colon >= 0) userInfo.substring(0, colon) else userInfo)
            }.getOrDefault(if (colon >= 0) userInfo.substring(0, colon) else userInfo)
            val pass = runCatching {
                Utils.decodeURIComponent(if (colon >= 0) userInfo.substring(colon + 1) else "")
            }.getOrDefault(if (colon >= 0) userInfo.substring(colon + 1) else "")
            requestBuilder.header("Authorization", Credentials.basic(user, pass))
        }
    }

    internal suspend fun checkHealUplink(network: android.net.Network): Boolean {
        val base = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(2500, TimeUnit.MILLISECONDS).build()
        val request = Request.Builder().url(AppConfig.DELAY_TEST_URL_CLOUDFLARE).build()
        return onDirectNetwork(base, network).newCall(request).awaitConnectionTestResponse(false) {
            it.code == 204
        }
    }

    internal fun onDirectNetwork(base: OkHttpClient, network: android.net.Network): OkHttpClient =
        base.newBuilder()
            .proxy(Proxy.NO_PROXY)
            .socketFactory(network.socketFactory)
            .dns(object : okhttp3.Dns {
                override fun lookup(hostname: String) = network.getAllByName(hostname).toList()
            })
            .connectionPool(okhttp3.ConnectionPool())
            .build()

    private fun buildOkHttpClient(
        timeout: Int,
        httpPort: Int,
        proxyUsername: String?,
        proxyPassword: String?,
        followRedirects: Boolean,
        callTimeoutMs: Int = 0,
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(timeout.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(callTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)

        if (httpPort != 0) {
            builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(LOOPBACK, httpPort)))
            if (!proxyUsername.isNullOrBlank() && !proxyPassword.isNullOrBlank()) {
                // Authenticate the proxy challenge, not the origin request (which would expose credentials inside TLS).
                builder.proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) {
                        null
                    } else {
                        response.request.newBuilder()
                            .header("Proxy-Authorization", Credentials.basic(proxyUsername, proxyPassword))
                            .build()
                    }
                }
            }
        }

        return builder.build()
    }

    private fun resolveLocation(baseUrl: String, raw: String): String? {
        return try {
            val locUri = URI(raw)
            val baseUri = URI(baseUrl)
            val resolved = if (locUri.isAbsolute) locUri else baseUri.resolve(locUri)
            resolved.toURL().toString()
        } catch (_: Exception) {
            try {
                URL(raw).toString()
            } catch (_: MalformedURLException) {
                try {
                    URL(URL(baseUrl), raw).toString()
                } catch (_: MalformedURLException) {
                    null
                }
            }
        }
    }

    fun downloadToFile(
        request: UrlContentRequest,
        targetFile: File
    ): Boolean {
        val url = request.url ?: return false
        val client = buildOkHttpClient(request.timeout, request.httpPort, request.proxyUsername, request.proxyPassword, followRedirects = true)
        val requestBuilder = Request.Builder()
            .url(url)
            .get()
            .header("Connection", "close")

        return try {
            client.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    LogUtil.w(AppConfig.TAG, "Failed to download file, code=${response.code}")
                    return false
                }
                val body = response.body ?: return false
                body.byteStream().use { input ->
                    targetFile.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
                true
            }
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "Failed to download file", privateDownloadError(e))
            false
        }
    }
}
