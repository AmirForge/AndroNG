package com.v2ray.ang.core

import android.content.Context
import android.net.Network
import android.os.SystemClock
import android.provider.Settings
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest

/** Shares a short-lived network identification between the app and daemon processes. */
internal object AetherNetworkMemory {
    private const val KEY = "aether_direct_network_identity_v1"
    private const val MAX_AGE_MS = 60 * 60 * 1_000L

    fun cached(context: Context, network: Network): AetherNetworkIdentity? {
        val key = networkKey(context, network) ?: return null
        val fields = MmkvManager.decodeSettingsString(KEY)?.split('\t', limit = 4) ?: return null
        if (fields.size != 4 || fields[0] != key) return null
        val then = fields[1].toLongOrNull() ?: return null
        if (SystemClock.elapsedRealtime() - then !in 0L..MAX_AGE_MS) return null
        val asn = fields[2].toLongOrNull()?.takeIf { it in 1..4_294_967_295L } ?: return null
        return AetherNetworkIdentity(asn, fields[3].ifBlank { null })
    }

    suspend fun identify(context: Context, network: Network): AetherNetworkIdentity? {
        cached(context, network)?.let { return it }
        val identity = AetherNetworkIdentityProvider.identify(network) ?: return null
        val key = networkKey(context, network) ?: return identity
        val operator = identity.isp.orEmpty().filterNot { Character.isISOControl(it) }.take(100)
        MmkvManager.encodeSettings(KEY, "$key\t${SystemClock.elapsedRealtime()}\t${identity.asn}\t$operator")
        return identity
    }

    fun observe(context: Context): Flow<Pair<Network?, AetherNetworkIdentity?>> = channelFlow {
        AetherNetworkIdentityProvider.observe(context).collectLatest { network ->
            if (network == null) {
                send(null to null)
            } else {
                val known = cached(context, network)
                send(network to known)
                if (known == null) identify(context, network)?.let { send(network to it) }
            }
        }
    }

    private fun networkKey(context: Context, network: Network): String? {
        val boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
        return "$boot:${network.networkHandle}".takeIf { boot >= 0 }
    }
}
