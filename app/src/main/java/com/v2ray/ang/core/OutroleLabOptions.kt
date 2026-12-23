package com.v2ray.ang.core

import com.v2ray.ang.BuildConfig
import com.v2ray.ang.R
import com.v2ray.ang.handler.MmkvManager

internal enum class OutroleLabOption(
    val title: Int,
    val environmentKey: String? = null,
) {
    IMMEDIATE_ACK(R.string.outrole_lab_immediate_ack, environmentKey = "AETHER_OUTROLE_IMMEDIATE_ACK"),
    DIRECT_H2(R.string.outrole_lab_direct_h2),
    SKIP_OUTER_MASK(R.string.outrole_lab_skip_outer_mask),
    SOCKS_NODELAY(R.string.outrole_lab_socks_nodelay, environmentKey = "AETHER_OUTROLE_SOCKS_NODELAY"),
    ;

    private val key: String get() = "debug_outrole_lab_${name.lowercase(java.util.Locale.ROOT)}"

    fun enabled(): Boolean = BuildConfig.DEBUG && MmkvManager.decodeSettingsBool(key, false)

    fun store(enabled: Boolean) = MmkvManager.encodeSettings(key, enabled)
}
