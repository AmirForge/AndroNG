package com.v2ray.ang.ui.main

import android.net.Network
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.net.UnknownHostException

internal suspend fun resolveManualRoutes(
    network: Network, names: List<String>, publish: suspend (String) -> Unit,
) = withContext(Dispatchers.IO) {
    val routes = mutableListOf<Pair<String, String>>()
    for (name in names) {
        ensureActive()
        val addresses = try {
            network.getAllByName(name).mapNotNull { it.hostAddress }.distinct()
        } catch (_: UnknownHostException) {
            emptyList()
        }
        addresses.forEach { routes.add(name to it) }
        publish(if (addresses.isEmpty()) "$name · DNS failed" else "$name · ${addresses.joinToString()}")
    }
    routes
}
