package com.v2ray.ang.core

internal object AetherTcpBuffer {
    // Match the native parser's limits for both TCP buffers.
    val customKiB = 16..65_536

    fun isValidInput(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.isEmpty() || trimmed.toIntOrNull()?.let { it == 0 || it in customKiB } == true
    }

    fun bytes(kib: Int?): Int? = kib?.takeIf { it in customKiB }?.times(1024)
}
