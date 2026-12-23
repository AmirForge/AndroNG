package com.v2ray.ang.core

import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.handler.SpeedtestManager.RemoteEndpointInfo
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

internal suspend fun firstSuccessfulConnectionDelay(
    urls: List<String>,
    measure: suspend (String) -> Long,
): Long = coroutineScope {
    val results = Channel<Long>(urls.size)
    val probes = urls.map { url -> launch { results.send(measure(url)) } }
    try {
        repeat(probes.size) {
            val delay = results.receive()
            if (delay >= 0L) return@coroutineScope delay.coerceAtLeast(1L)
        }
        -1L
    } finally {
        probes.forEach { it.cancel() }
    }
}

/** Publishes the measured IP promptly, then resolves its country from the bundled database. */
internal suspend fun measureConnectionResults(
    measureDelay: suspend () -> ConnectionTestResult,
    measureEndpoint: suspend () -> RemoteEndpointInfo?,
    countryForIp: suspend (String) -> String? = { null },
    requireTargetDelay: Boolean = false,
    publish: suspend (ConnectionTestResult) -> Unit,
) = coroutineScope {
    val delay = async {
        val measured = measureDelay()
        if (measured.delayMillis == 0L) measured.copy(delayMillis = 1L) else measured
    }
    val endpoint = async { measureEndpoint()?.takeIf { it.ipAddress != null } }

    if (requireTargetDelay) {
        val measured = delay.await()
        if (measured.delayMillis >= 0) publish(measured)
        val address = endpoint.await()
        if (measured.delayMillis < 0 || address != null) {
            val country = address?.ipAddress?.let { countryForIp(it) ?: address.country }
            publish(measured.copy(ipAddress = address?.ipAddress, country = country))
        }
        return@coroutineScope
    }

    val result = select<Pair<ConnectionTestResult, String?>?> {
        delay.onAwait { result ->
            if (result.delayMillis >= 0) publish(result)
            val address = endpoint.await()
            if (result.delayMillis < 0 || address != null) {
                val measured = result.delayMillis.takeIf { it >= 0 } ?: address?.delayMillis?.takeIf { it >= 0L }?.coerceAtLeast(1L) ?: result.delayMillis
                result.copy(delayMillis = measured, country = null, ipAddress = address?.ipAddress) to address?.country
            } else null
        }
        endpoint.onAwait { address ->
            val measured = address?.delayMillis?.takeIf { it >= 0L }
            if (address != null && measured != null) {
                delay.cancel()
                ConnectionTestResult(measured.coerceAtLeast(1L), ipAddress = address.ipAddress) to address.country
            } else {
                if (address != null) {
                    publish(ConnectionTestResult(-1L, ipAddress = address.ipAddress, delayPending = true))
                }
                delay.await().copy(country = null, ipAddress = address?.ipAddress) to address?.country
            }
        }
    }
    if (result != null) {
        val (measurement, providerCountry) = result
        publish(measurement)
        val country = measurement.ipAddress?.let { countryForIp(it) ?: providerCountry }
        if (country != null) publish(measurement.copy(country = country))
    }
}


