package com.v2ray.ang.service

import kotlin.math.ceil

/** One bucket per direction, shared by every packet, regardless of app or connection. */
internal class VpnTrafficPacer(megabitsPerSecond: Int, nowNanos: Long) {
    private val bytesPerNano = megabitsPerSecond / 8_000.0
    private var updatedAt = nowNanos
    private var available = 0.0

    fun waitNanos(packetBytes: Int, nowNanos: Long): Long {
        if (bytesPerNano == 0.0) return 0
        val burstBytes = maxOf(packetBytes.toDouble(), bytesPerNano * 5_000_000)
        available = minOf(burstBytes, available + (nowNanos - updatedAt).coerceAtLeast(0) * bytesPerNano)
        updatedAt = nowNanos
        if (available < packetBytes) return ceil((packetBytes - available) / bytesPerNano).toLong()
        available -= packetBytes
        return 0
    }
}
