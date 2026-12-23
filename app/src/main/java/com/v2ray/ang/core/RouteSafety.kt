package com.v2ray.ang.core

internal object RouteSafety {
    fun interval(now: Long, upload: Long, download: Long): Long = when {
        upload > 0 && now - upload in 0..5_000L && upload - download > 2_000 -> 2_000L
        maxOf(upload, download) > 0 && now - maxOf(upload, download) in 0..10_000L -> 5_000L
        else -> 20_000L
    }

    class TlsTrend {
        private var previous = 0L
        private var rises = 0
        fun reset() { previous = 0L; rises = 0 }
        fun observe(ms: Long): Boolean {
            rises = if (previous > 0 && ms >= previous + 250L) rises + 1 else 0
            previous = ms
            return rises >= 2 && ms >= 1_500L
        }
    }

    class Flow {
        @Volatile private var firstWrite = 0L
        @Volatile private var lastWrite = 0L
        @Volatile private var lastRead = 0L
        fun sent(now: Long) {
            if (firstWrite <= lastRead) firstWrite = now
            lastWrite = now
        }
        fun received(now: Long) { lastRead = now }
        fun unanswered(now: Long) = stalled(now) && lastRead == 0L
        fun stalled(now: Long): Boolean =
            firstWrite > lastRead && now - firstWrite >= 3_000L && now - lastWrite in 0L..8_000L
    }

    private val failures = linkedMapOf<String, Pair<Int, Long>>()

    @Synchronized fun available(key: String, now: Long) = (failures[key]?.second ?: 0L) <= now

    @Synchronized fun record(key: String, success: Boolean, now: Long) {
        val last = failures.remove(key)
        if (success) return
        val level = if (last == null || now - last.second > 3_600_000L) 1 else minOf(3, last.first + 1)
        failures[key] = level to now + when (level) {
            1 -> 120_000L
            2 -> 600_000L
            else -> 1_800_000L
        }
        if (failures.size > 128) failures.remove(failures.keys.first())
    }
}
