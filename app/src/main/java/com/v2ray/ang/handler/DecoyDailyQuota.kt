package com.v2ray.ang.handler

import android.content.Context
import com.v2ray.ang.AppConfig
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

data class DecoyDailyUsage(val day: Long, val used: Long, val limit: Long) {
    val reached get() = limit > 0 && used >= limit
}

internal object DecoyDailyQuota {
    private const val DAY_MS = 86_400_000L
    private const val PREFIX = "decoy_daily_quota_v1"
    private const val MAX_BYTES = 1_000_000_000_000_000L

    private fun day() = System.currentTimeMillis() / DAY_MS

    fun scope(groupId: String): String? {
        val parent = proParentGroupId(groupId)
        if (parent == AppConfig.ANDROMEDA_SUBSCRIPTION_ID) return parent
        return parent.takeIf { proGroupNumber(it) > 0 && ProSubscriptionStore.tokenFor(it) != null }
    }

    fun storageKey(scope: String, token: String? = ProSubscriptionStore.tokenFor(scope)): String {
        if (token == null) return "$PREFIX:$scope"
        val code = token.substringBefore('.')
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(code.toByteArray(Charsets.UTF_8))
        return "$PREFIX:" + digest.joinToString("") { "%02x".format(it) }
    }

    fun cached(scope: String): DecoyDailyUsage? = cachedStatus(storageKey(scope))

    private fun cachedStatus(key: String): DecoyDailyUsage? {
        val data = parse(MmkvManager.decodeSettingsString("$key:status")) ?: return null
        return DecoyDailyUsage(data.optLong("day", -1), data.optLong("usedBytes"), data.optLong("limitBytes"))
            .takeIf { it.day == day() }
    }

    // Only the daemon writes device counters. The cumulative value survives restarts and retries.
    @Synchronized fun add(key: String, bytes: Long) {
        if (bytes <= 0) return
        val today = day()
        val value = (counter(key, today) + bytes).coerceAtMost(MAX_BYTES)
        MmkvManager.encodeSettings("$key:bytes:${today % 2}", "$today:$value")
    }

    fun reachedLocally(scope: String): Boolean {
        val key = storageKey(scope)
        val status = cachedStatus(key) ?: return false
        val local = counter(key, status.day)
        return status.limit > 0 && maxOf(local, status.used) >= status.limit
    }

    private fun counter(key: String, day: Long): Long = readCounter("$key:bytes:${day % 2}", day)

    private fun readCounter(key: String, day: Long): Long {
        val record = MmkvManager.decodeSettingsString(key).orEmpty()
        if (record.substringBefore(':').toLongOrNull() != day) return 0
        return record.substringAfter(':').toLongOrNull() ?: 0
    }

    suspend fun refresh(context: Context, scope: String, reportKey: String? = null): DecoyDailyUsage? {
        try {
            val today = day()
            val token = ProSubscriptionStore.tokenFor(scope)
            if (scope != AppConfig.ANDROMEDA_SUBSCRIPTION_ID && token == null) return null
            val key = storageKey(scope, token)
            if (reportKey != null && reportKey != key) return null
            val report = reportKey != null
            val old = if (report) counter(key, today - 1) else 0
            val bytes = if (report) counter(key, today) else 0
            val acknowledged = if (report) readCounter("$key:ack:${today % 2}", today) else 0
            val oldAck = if (report) readCounter("$key:ack:${(today - 1) % 2}", today - 1) else 0
            val panel = ControlPanelRepository(context)
            val data = if (old > oldAck) {
                panel.decoyDailyQuota(token, today - 1, old)?.also {
                    saveAck(key, today - 1, old)
                }
            } else null
            val pending = bytes.takeIf { it > acknowledged }
            val current = if (pending != null || data == null) panel.decoyDailyQuota(token, today, pending)
                else data
            if (current != null && pending != null) saveAck(key, today, bytes)
            if (current == null || current.optLong("day", -1) != day() ||
                !current.has("limitBytes") || !current.has("usedBytes")) return null
            val previous = cachedStatus(key)
            if (previous == null || current.optLong("usedBytes") >= previous.used) {
                MmkvManager.encodeSettings("$key:status", current.toString())
            }
            return DecoyDailyUsage(current.getLong("day"), current.getLong("usedBytes"), current.getLong("limitBytes"))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            com.v2ray.ang.util.LogUtil.w(AppConfig.TAG, "Decoy quota sync failed: ${error.javaClass.simpleName}")
            return null
        }
    }

    @Synchronized private fun saveAck(key: String, day: Long, bytes: Long) {
        val record = "$key:ack:${day % 2}"
        if (bytes > readCounter(record, day)) MmkvManager.encodeSettings(record, "$day:$bytes")
    }

    private fun parse(raw: String?): JSONObject? = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
}
