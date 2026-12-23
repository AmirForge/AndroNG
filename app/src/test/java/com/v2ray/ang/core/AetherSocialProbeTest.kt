package com.v2ray.ang.core

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AetherSocialProbeTest {
    @Test
    fun skipsTheYouTubeRequestWhenDisabled() = runBlocking {
        val hosts = mutableListOf<String>()
        AetherSocialProbe.checkScan(OkHttpClient(), 2_500L, includeYouTube = false) { call, _ ->
            hosts += call.request().url.host
            false
        }
        assertEquals(listOf("www.instagram.com"), hosts)
    }

    @Test
    fun recordsBothSitesEvenWhenInstagramFails() = runBlocking {
        val result = AetherSocialProbe.checkScan(OkHttpClient(), 2_500L) { call, inspect ->
            val request = call.request()
            val response = Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(if (request.url.host.endsWith("instagram.com")) 403 else 200)
                .message("test response")
                .body(("<html>" + "x".repeat(8192)).toResponseBody("text/html".toMediaType()))
                .build()
            response.use(inspect)
        }
        assertEquals(AetherSocialProbe.Result(instagram = false, youtube = true), result)
    }
}
