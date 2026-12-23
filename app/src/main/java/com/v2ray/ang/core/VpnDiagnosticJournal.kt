package com.v2ray.ang.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build

import android.os.Process
import android.os.SystemClock
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Bounded, cross-process diagnostic history for VPN events that can outlive logcat rotation. */
internal object VpnDiagnosticJournal {
    private const val KEY = "debug_vpn_diagnostics_v1"
    private const val MAX_CHARS = 256 * 1024
    internal const val TAG = "AndroNGDiag"
    private val pending = LinkedBlockingQueue<String>(512)
    private val draining = AtomicBoolean()

    fun record(event: String) = write(event, operational = false)

    fun recordOperational(event: String) = write(event, operational = true)

    private fun write(event: String, operational: Boolean) {
        if (!BuildConfig.DEBUG && !operational) return
        val elapsed = runCatching { SystemClock.elapsedRealtime() }.getOrElse { System.nanoTime() / 1_000_000L }
        val pid = runCatching { Process.myPid() }.getOrDefault(0)
        val line = "wall_ms=${System.currentTimeMillis()} elapsed_ms=$elapsed " +
            "pid=$pid " + event.replace('\n', ' ').replace('\r', ' ').take(1024)
        if (!pending.offer(line)) return
        drain()
    }

    private fun drain() {
        if (!draining.compareAndSet(false, true)) return
        thread(name = "vpn-diagnostic-journal", isDaemon = true) {
            try {
                val batch = mutableListOf<String>()
                do {
                    pending.drainTo(batch)
                    if (batch.isNotEmpty()) {
                        val addition = batch.joinToString("\n", postfix = "\n")
                        val saved = MmkvManager.updateSettingsString(KEY) { previous ->
                            val merged = previous.orEmpty() + addition
                            val limit = if (BuildConfig.DEBUG) MAX_CHARS else 32 * 1024
                            if (merged.length <= limit) merged else merged.takeLast(limit).substringAfter('\n', "")
                        }
                        if (!saved) LogUtil.w(TAG, "VPN diagnostic journal write failed")
                        batch.clear()
                    }
                } while (pending.isNotEmpty())
            } catch (error: Exception) {
                LogUtil.w(TAG, "VPN diagnostic journal unavailable, error=${error.javaClass.simpleName}")
            } finally {
                draining.set(false)
                if (pending.isNotEmpty()) drain()
            }
        }
    }

    fun snapshot(context: Context): List<String> {
        val journal = MmkvManager.decodeSettingsString(KEY).orEmpty().lineSequence().filter { it.isNotBlank() }
            .map { "I/$TAG: $it" }.toList().asReversed()
        if (!BuildConfig.DEBUG || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return journal
        val exits = runCatching {
            context.getSystemService(ActivityManager::class.java)
                ?.getHistoricalProcessExitReasons(context.packageName, 0, 12).orEmpty()
                .filter { it.processName == "${context.packageName}:daemon" }
                .take(3)
                .map { "I/$TAG: wall_ms=${it.timestamp} pid=${it.pid} daemon_exit reason_code=${it.reason} status=${it.status}" }
        }.getOrDefault(emptyList())
        return exits + journal
    }

    fun clear() {
        MmkvManager.updateSettingsString(KEY) { "" }
    }
}
