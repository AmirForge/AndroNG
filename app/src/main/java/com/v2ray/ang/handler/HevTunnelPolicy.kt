package com.v2ray.ang.handler

import android.os.Build
import com.v2ray.ang.BuildConfig

internal object HevTunnelPolicy {
    const val MODE = "hev_tunnel_mode"
    const val AUTO = "auto"
    const val ON = "on"
    const val OFF = "off"
    private const val PENDING = "hev_start_pending"
    private const val FALLBACK = "hev_start_fallback"
    private val revision = Build.FINGERPRINT + "|" + BuildConfig.VERSION_CODE + "|" + BuildConfig.VERSION_NAME

    fun defaultMode(): String =
        if (MmkvManager.decodeSettingsBool(com.v2ray.ang.AppConfig.PREF_USE_HEV_TUNNEL, true)) AUTO else OFF

    fun usesHev(mode: String = MmkvManager.decodeSettingsString(MODE) ?: defaultMode()): Boolean =
        when (mode) {
            ON -> true
            OFF -> false
            else -> MmkvManager.decodeSettingsString(FALLBACK) != revision
        }

    fun recoverInterruptedStart() {
        if (MmkvManager.decodeSettingsString(PENDING) == revision) recordFailure()
    }

    fun begin(): Boolean {
        if ((MmkvManager.decodeSettingsString(MODE) ?: defaultMode()) != AUTO || !usesHev()) return false
        return MmkvManager.encodeSettings(PENDING, revision)
    }

    fun finish() {
        MmkvManager.encodeSettings(PENDING, "")
    }

    fun recordFailure() {
        if (MmkvManager.encodeSettings(FALLBACK, revision)) finish()
    }
}
