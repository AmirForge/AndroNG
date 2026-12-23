package com.v2ray.ang.handler

import com.v2ray.ang.core.AetherRouteRefresh.Companion.matchesEndpointFamily
import com.v2ray.ang.core.AetherScanResult
import com.v2ray.ang.core.AetherScanner
import com.v2ray.ang.dto.AetherEndpoint
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.AetherIpVersion
import com.v2ray.ang.enums.AetherProtocol
import com.v2ray.ang.enums.AetherTransport
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isGroupType

internal object ProfileReplacement {

    fun keepLatestAetherEndpoint(draft: ProfileItem, stored: ProfileItem): ProfileItem {
        if (draft.configType != EConfigType.AETHER || stored.configType != EConfigType.AETHER) return draft
        val withoutEndpoint = draft.copy(server = null, serverPort = null, aetherWiwOuter = null, aetherWiwInner = null)
        val retained = retainAetherEndpoint(withoutEndpoint, listOf(stored.copy(remarks = draft.remarks)))
        if (!hasEndpointInput(retained)) return draft
        retained.aetherUserMasqueSni = draft.aetherUserMasqueSni
        retained.aetherUserMasqueSniRevision = draft.aetherUserMasqueSniRevision
        retained.aetherTcpReceiveBufferKiB = draft.aetherTcpReceiveBufferKiB
        retained.aetherTcpSendBufferKiB = draft.aetherTcpSendBufferKiB
        retained.aetherDownloadConnections = draft.aetherDownloadConnections
        val count = AetherScanner.endpointCount(retained)
        if (count > 1 && AetherIpVersion.fromString(stored.aetherIpVersion) == AetherIpVersion.fromString(draft.aetherIpVersion)) {
            stored.aetherEndpoints?.takeIf { it.isNotEmpty() }?.let { retained.aetherEndpoints = it.take(count) }
        }
        return retained
    }

    fun retainAetherEndpoint(incoming: ProfileItem, previous: Collection<ProfileItem>): ProfileItem {
        if (incoming.configType != EConfigType.AETHER || !incoming.aetherCommand.isNullOrBlank() ||
            incoming.remarks.isBlank()
        ) return incoming

        val protocol = AetherProtocol.fromString(incoming.aetherProtocol)
        val family = AetherIpVersion.fromString(incoming.aetherIpVersion)
        val transport = AetherTransport.fromString(incoming.aetherTransport)
        val matching = previous.asSequence().filter { old ->
            old.configType == EConfigType.AETHER && old.subscriptionId == incoming.subscriptionId &&
                isSameText(old.remarks, incoming.remarks) && old.aetherCommand.isNullOrBlank() &&
                AetherProtocol.fromString(old.aetherProtocol) == protocol &&
                (!protocol.overMasque || AetherTransport.fromString(old.aetherTransport) == transport) &&
                old.aetherOutrole == incoming.aetherOutrole &&
                old.aetherEmbeddedExitNode?.duplicateIdentity() == incoming.aetherEmbeddedExitNode?.duplicateIdentity() &&
                old.aetherEmbeddedOutrole?.duplicateIdentity() == incoming.aetherEmbeddedOutrole?.duplicateIdentity() &&
                old.aetherExitNode == incoming.aetherExitNode
        }
        val user = matching.firstOrNull { !it.aetherUserMasqueSni.isNullOrBlank() }
        val withUserSni = if (protocol.overMasque && incoming.aetherUserMasqueSni == null && user != null) {
            incoming.copy(aetherUserMasqueSni = user.aetherUserMasqueSni, aetherUserMasqueSniRevision = user.aetherUserMasqueSniRevision)
        } else incoming
        val receiveBuffer = withUserSni.aetherTcpReceiveBufferKiB
            ?: matching.firstNotNullOfOrNull { it.aetherTcpReceiveBufferKiB }
        val sendBuffer = withUserSni.aetherTcpSendBufferKiB
            ?: matching.firstNotNullOfOrNull { it.aetherTcpSendBufferKiB }
        val downloadConnections = withUserSni.aetherDownloadConnections
            ?: matching.firstNotNullOfOrNull { it.aetherDownloadConnections }
        val retained = if (receiveBuffer != withUserSni.aetherTcpReceiveBufferKiB ||
            sendBuffer != withUserSni.aetherTcpSendBufferKiB || downloadConnections != withUserSni.aetherDownloadConnections
        ) {
            withUserSni.copy(
                aetherTcpReceiveBufferKiB = receiveBuffer,
                aetherTcpSendBufferKiB = sendBuffer,
                aetherDownloadConnections = downloadConnections,
            )
        } else withUserSni
        if (hasEndpointInput(retained)) return retained
        val donor = matching.mapNotNull { old ->
            val outer = if (protocol.twoHops) AetherEndpoint.parse(old.aetherWiwOuter)
                else AetherEndpoint.of(old.server, old.serverPort)
            if (outer == null) return@mapNotNull null
            val inner = if (protocol.twoHops) AetherEndpoint.parse(old.aetherWiwInner) else null
            if (protocol.distinctHops && (inner == null || inner.host == outer.host)) return@mapNotNull null
            AetherScanResult(outer, inner, transport = transport.takeIf { protocol.overMasque },
                masqueSni = old.aetherTestedMasqueSni, masqueSniRevision = old.aetherTestedMasqueSniRevision,
                sharedMasqueSni = old.aetherSharedMasqueSni)
        }.firstOrNull { it.matchesEndpointFamily(family) } ?: return retained

        return retained.copy().also { AetherScanner.applyScan(it, donor) }
    }

    private fun hasEndpointInput(profile: ProfileItem): Boolean =
        !profile.server.isNullOrBlank() || !profile.aetherWiwOuter.isNullOrBlank() || !profile.aetherWiwInner.isNullOrBlank()

    /**
     * Finds the profile that should become selected after publishing a replacement batch.
     * The first profile becomes selected when the store has no current selection.
     */
    fun findSelectedReplacement(
        profiles: Map<String, ProfileItem>,
        currentSelection: String?,
        selectedProfile: ProfileItem?,
    ): String? {
        if (profiles.isEmpty()) return null
        if (currentSelection.isNullOrBlank()) return profiles.keys.first()
        if (selectedProfile == null) return null

        val selectedExit = selectedProfile.aetherEmbeddedOutrole
        if (selectedExit != null) {
            profiles.entries.firstOrNull { (_, candidate) ->
                val exit = candidate.aetherEmbeddedOutrole ?: return@firstOrNull false
                candidate.aetherProtocol == selectedProfile.aetherProtocol &&
                    candidate.aetherTransport == selectedProfile.aetherTransport &&
                    exit.configType == selectedExit.configType &&
                    isSameText(exit.server, selectedExit.server) &&
                    isSameText(exit.serverPort, selectedExit.serverPort) &&
                    isSameText(exit.password, selectedExit.password)
            }?.key?.let { return it }
        }

        if (selectedProfile.remarks.isNotBlank()) {
            profiles.entries.firstOrNull { (_, candidate) ->
                isSameText(candidate.remarks, selectedProfile.remarks) &&
                        isSameText(candidate.server, selectedProfile.server) &&
                        isSameText(candidate.serverPort, selectedProfile.serverPort) &&
                        isSameText(candidate.password, selectedProfile.password)
            }?.key?.let { return it }

            profiles.entries.firstOrNull { (_, candidate) ->
                isSameText(candidate.remarks, selectedProfile.remarks)
            }?.key?.let { return it }
        }

        profiles.entries.firstOrNull { (_, candidate) ->
            isSameText(candidate.server, selectedProfile.server) &&
                    isSameText(candidate.serverPort, selectedProfile.serverPort) &&
                    isSameText(candidate.password, selectedProfile.password)
        }?.key?.let { return it }

        profiles.entries.firstOrNull { (_, candidate) ->
            isSameText(candidate.server, selectedProfile.server) &&
                    isSameText(candidate.serverPort, selectedProfile.serverPort)
        }?.key?.let { return it }

        profiles.entries.firstOrNull { (_, candidate) ->
            isSameText(candidate.server, selectedProfile.server)
        }?.key?.let { return it }

        return profiles.keys.firstOrNull()
    }

    /**
     * Finds replaced payloads that are safe to remove.
     *
     * A null cross-group reference set means that at least one raw group index could not
     * be read. In that case deletion fails closed.
     */
    fun findRemovablePayloads(
        replacedServers: Collection<String>,
        replacementServers: Set<String>,
        protectedServer: String?,
        serversReferencedByOtherGroups: Set<String>?,
    ): Set<String> {
        if (serversReferencedByOtherGroups == null) return emptySet()

        return replacedServers.filterTo(linkedSetOf()) { guid ->
            guid != protectedServer &&
                    guid !in replacementServers &&
                    guid !in serversReferencedByOtherGroups
        }
    }

    /**
     * Finds the replaced group profiles that stay in the replaced group index.
     *
     * Groups are kept so that groups created by hand survive a subscription update. A group
     * that the batch imports again (same type and remarks) is dropped: share links such as
     * v2rayn:// create it with a new GUID on every update, so keeping it would add a copy.
     */
    fun findKeptGroups(
        replacedProfiles: Map<String, ProfileItem?>,
        profiles: Collection<ProfileItem>,
    ): List<String> {
        val importedGroups = profiles
            .filter { it.configType.isGroupType() }
            .mapTo(hashSetOf()) { it.configType to it.remarks }

        return replacedProfiles.filter { (_, profile) ->
            profile != null &&
                    profile.configType.isGroupType() &&
                    (profile.configType to profile.remarks) !in importedGroups
        }.keys.toList()
    }

    private fun isSameText(left: String?, right: String?): Boolean {
        if (left.isNullOrBlank() || right.isNullOrBlank()) return false
        return left.trim().equals(right.trim(), ignoreCase = true)
    }
}
