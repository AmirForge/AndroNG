package com.v2ray.ang.ui.main

import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.handler.proCustomIdForGroup
import com.v2ray.ang.handler.proGroupNumber
import com.v2ray.ang.handler.publicGlobalIdForGroup
import java.net.InetAddress
import java.net.UnknownHostException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

// A group lives for one foreground experiment on one network.
internal data class UploadCandidate(val profile: ProfileItem, val error: String = "")

internal object HighestUpload {
    fun isPanelAll(id: String): Boolean =
        publicGlobalIdForGroup(id) == "shared-decoy222" ||
            (proGroupNumber(id) > 0 && proCustomIdForGroup(id) == "shared-decoy222")

    private val hostname = Regex("""(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}""")
    private val decoy = Regex("""decoy222\.(?:strict\.)?auto\.(.+)""")

    fun domain(profile: ProfileItem): String? {
        if (!isPanelAll(profile.subscriptionId)) return null
        val mode = profile.dialMode.orEmpty().trim().lowercase()
        val name = decoy.matchEntire(mode)?.groupValues?.get(1) ?: return null
        val host = name.removeSuffix(".")
        return host.takeIf { it.length <= 253 && hostname.matches(it) }
    }

    suspend fun group(profiles: List<ProfileItem>, log: (String) -> Unit = {}, lookup: (String) -> Array<InetAddress>): List<UploadCandidate> {
        val answers = mutableMapOf<String, List<String>>()
        return buildList {
            for ((index, profile) in profiles.withIndex()) {
                val prefix = "dns profile=${index + 1} first_route=${size + 1}"
                currentCoroutineContext().ensureActive()
                val host = domain(profile)
                if (host == null) {
                    log("$prefix skipped=missing_panel_route")
                    add(UploadCandidate(profile, "Skipped: missing panel route"))
                    continue
                }
                val cached = host in answers
                val since = System.nanoTime()
                log("$prefix start cached=$cached")
                val ips = answers.getOrPut(host) {
                    try {
                        val resolved = lookup(host)
                        log("$prefix answers=${resolved.size}")
                        resolved.filterNot { it.isAnyLocalAddress || it.isLoopbackAddress ||
                            it.isLinkLocalAddress || it.isSiteLocalAddress || it.isMulticastAddress ||
                            (it.address.size == 16 && (it.address[0].toInt() and 254) == 252) }
                            .mapNotNull { it.hostAddress }.distinct()
                    } catch (e: UnknownHostException) {
                        log("$prefix failure=${uploadLabFailure(e)}")
                        emptyList()
                    }
                }
                log("$prefix dns_ms=${(System.nanoTime() - since) / 1_000_000} eligible=${ips.size} " +
                    "ipv6=${ips.count { ':' in it }}")
                if (ips.isEmpty()) add(UploadCandidate(profile, "DNS: no public address for $host"))
                for (ip in ips) {
                    add(UploadCandidate(profile.copy(server = ip, remarks = "${profile.remarks} · $host · $ip")))
                }
            }
        }
    }

    val order = compareByDescending<LabRow> { it.rate }.thenByDescending { it.samples.size }
}

