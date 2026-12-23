package com.v2ray.ang.core

import android.os.SystemClock
import com.v2ray.ang.handler.MmkvManager
import java.util.UUID

/** Shares the foreground card refresh lifetime with the VPN daemon. */
internal object AetherCardRefreshGuard {
    private const val KEY = "aether_card_refresh_guard"
    private const val GRACE_MS = 5_000L

    fun begin(timeoutMs: Long): String {
        val token = UUID.randomUUID().toString()
        MmkvManager.encodeSettings(KEY, "$token:${SystemClock.elapsedRealtime() + timeoutMs}")
        return token
    }

    fun finish(token: String) {
        MmkvManager.updateSettingsString(KEY) {
            if (it?.substringBefore(':') == token) "$token:${SystemClock.elapsedRealtime() + GRACE_MS}" else it.orEmpty()
        }
    }

    fun active(): Boolean {
        val remaining = (MmkvManager.decodeSettingsString(KEY)?.substringAfter(':')?.toLongOrNull() ?: return false) -
            SystemClock.elapsedRealtime()
        return remaining in 1..180_000L
    }
}
