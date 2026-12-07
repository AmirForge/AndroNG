package com.v2ray.ang.core

import com.v2ray.ang.enums.AetherScanMode
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import org.json.JSONObject
import java.util.UUID

internal data class ManagedRadarCommand(val id: Long, val mode: AetherScanMode, val global: Boolean) {
    suspend fun runPending(group: String, run: suspend () -> Boolean) {
        val key = "managed_radar_completed:${if (global) "*" else group}"
        val owner = UUID.randomUUID().toString()
        var claimed = false
        val saved = MmkvManager.updateSettingsString(key) { stored ->
            val state = ScanState.read(stored)
            claimed = id > state.completed && state.expiresAt <= System.currentTimeMillis()
            if (claimed) "${state.completed}:${System.currentTimeMillis() + LEASE_MS}:$owner" else stored.orEmpty()
        }
        if (!saved || !claimed) return
        LogUtil.i("AndroNGPanelRadar", "command=$id mode=$mode global=$global started")
        var completed = false
        try {
            completed = run()
        } finally {
            LogUtil.i("AndroNGPanelRadar", "command=$id saved_result=$completed")
            MmkvManager.updateSettingsString(key) { stored ->
                val state = ScanState.read(stored)
                if (state.owner == owner) (if (completed) maxOf(state.completed, id) else state.completed).toString()
                else stored.orEmpty()
            }
        }
    }

    private data class ScanState(val completed: Long, val expiresAt: Long, val owner: String?) {
        companion object {
            fun read(stored: String?): ScanState {
                val parts = stored.orEmpty().split(':', limit = 3)
                return ScanState(parts[0].toLongOrNull() ?: 0, parts.getOrNull(1)?.toLongOrNull() ?: 0, parts.getOrNull(2))
            }
        }
    }

    companion object {
        private const val LEASE_MS = 60_000L
        fun decode(data: JSONObject): ManagedRadarCommand? {
            val id = data.optLong("scanId").takeIf { it > 0 } ?: return null
            val mode = when (data.optString("scanMode")) {
                "turbo" -> AetherScanMode.TURBO
                "verified" -> AetherScanMode.IRONCLAD
                else -> return null
            }
            val global = when (data.optString("scanScope")) {
                "global" -> true
                "subscription" -> false
                else -> return null
            }
            return ManagedRadarCommand(id, mode, global)
        }
    }
}
