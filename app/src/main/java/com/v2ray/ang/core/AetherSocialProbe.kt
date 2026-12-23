package com.v2ray.ang.core

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

internal object AetherSocialProbe {
    enum class Site(val url: String, val domain: String) {
        INSTAGRAM("https://www.instagram.com/reels/", "instagram.com"),
        YOUTUBE("https://www.youtube.com/shorts/", "youtube.com"),
    }

    data class Result(val instagram: Boolean, val youtube: Boolean)

    suspend fun checkScan(
        proxy: OkHttpClient,
        timeoutMs: Long,
        includeYouTube: Boolean = true,
        read: suspend (Call, (Response) -> Boolean?) -> Boolean?,
    ): Result = coroutineScope {
        val instagram = async { checkSite(proxy, Site.INSTAGRAM, read, timeoutMs, minimumBytes = 8_192L) }
        val youtube = if (includeYouTube) {
            async { checkSite(proxy, Site.YOUTUBE, read, timeoutMs, minimumBytes = 8_192L) }
        } else null
        Result(instagram.await(), youtube?.await() == true)
    }

    suspend fun check(
        proxy: OkHttpClient,
        read: suspend (Call, (Response) -> Boolean?) -> Boolean?,
    ): Boolean {
        for (site in Site.entries) {
            var passed = false
            for (attempt in 1..2) {
                if (checkSite(proxy, site, read)) {
                    passed = true
                    break
                }
            }
            if (!passed) return false
        }
        return true
    }

    private suspend fun checkSite(
        client: OkHttpClient,
        site: Site,
        read: suspend (Call, (Response) -> Boolean?) -> Boolean?,
        timeoutMs: Long = 5_000L,
        minimumBytes: Long = 1L,
    ): Boolean = withTimeoutOrNull(timeoutMs) {
        var request = Request.Builder().url(site.url)
            .header("Accept-Encoding", "identity")
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
            .build()
        repeat(4) {
            var redirect: Request? = null
            val result = read(client.newCall(request)) { response ->
                if (response.code in setOf(301, 302, 303, 307, 308)) {
                    val next = response.header("Location")?.let(request.url::resolve)
                    if (next != null && next.isHttps && next.port == 443 &&
                        next.username.isEmpty() && next.password.isEmpty() &&
                        (next.host == site.domain || next.host.endsWith(".${site.domain}")) &&
                        !blockedPath.containsMatchIn(next.encodedPath) && next.host != "consent.youtube.com"
                    ) redirect = request.newBuilder().url(next).build()
                    false
                } else {
                    val body = response.body ?: return@read false
                    response.code == 200 && body.contentType()?.let {
                        it.type == "text" && it.subtype == "html"
                    } == true && response.header("Content-Encoding", "identity").equals("identity", true) &&
                        body.source().let { source ->
                            val sampleBytes = if (minimumBytes == 1L) 65_536L else minimumBytes
                            source.request(sampleBytes)
                            val count = minOf(source.buffer.size, sampleBytes)
                            count >= minimumBytes && !blockedTitle.containsMatchIn(source.readUtf8(count))
                        }
                }
            }
            request = redirect ?: return@withTimeoutOrNull result == true
        }
        false
    } == true

    private val blockedPath = Regex("/(?:accounts/login|login|challenge)(?:/|$)", RegexOption.IGNORE_CASE)
    private val blockedTitle =
        Regex("<title[^>]*>\\s*(?:log in|sign in|just a moment|access denied|before you continue)", RegexOption.IGNORE_CASE)
}
