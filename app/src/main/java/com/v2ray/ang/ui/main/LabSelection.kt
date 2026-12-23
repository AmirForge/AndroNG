package com.v2ray.ang.ui.main

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.provider.Settings
import com.google.gson.Gson
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.*
import com.v2ray.ang.dto.RealPingEvent
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServersCache
import com.v2ray.ang.handler.*
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

internal data class LabPlan(val enabled: Boolean, val hours: Int, val options: LabOptions) {
    companion object {
        fun from(values: Map<String,String>): LabPlan {
            fun number(key: String, default: Int, max: Int, min: Int = 1) =
                values["configLab$key"]?.toIntOrNull()?.takeIf { it in min..max } ?: default
            fun url(key: String, fallback: String) = values["configLab$key"]?.toHttpUrlOrNull()
                ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null }
                ?.toString() ?: fallback
            return LabPlan(values["configLabEnabled"] != "false", number("Hours",12,168),
                LabOptions(number("KiB",128,16384),number("Connect",5,120),number("Start",3,120),
                    number("Timeout",8,300),number("Repeats",1,5),
                    url("PingUrl","https://speed.cloudflare.com/__down?bytes=0"),
                    url("UploadUrl","https://speed.cloudflare.com/__up"),number("Status",200,299,200)))
        }

        fun read(group: String): LabPlan {
            val parent = proParentGroupId(group)
            return from((ManagedConnectionPolicy.read(parent) ?: ManagedConnectionPolicy.read(""))?.settings.orEmpty())
        }
    }
}

internal data class UploadPick(val key: String, val ip: String, val speed: Double, val successes: Int)
internal data class UploadRanking(val at: Long, val picks: List<UploadPick>)

internal object LabSelection : UploadPolicy {
    private val gson = Gson()
    private val app get() = AngApplication.application
    override fun supports(group: String) = HighestUpload.isPanelAll(group)
    override fun automaticUploadsEnabled() = UploadSchedule.enabled()
    override fun setAutomaticUploads(context: Context, enabled: Boolean) = UploadSchedule.setAutomatic(context, enabled)
    override fun reconcileAutomaticUploads(context: Context) = UploadSchedule.reconcile(context)

    override suspend fun queuePanelTest(context: Context, selectedGroup: String): Int = withContext(Dispatchers.IO) {
        val groups = MmkvManager.decodeSubscriptions().filter {
            it.subscription.enabled && supports(it.guid) &&
                MmkvManager.readServerGroup(it.guid).any { entry -> entry.profile.isSpoofTlsProfile() }
        }
        val parent = proParentGroupId(selectedGroup)
        val matching = groups.filter { proParentGroupId(it.guid) == parent }
        val targets = matching.ifEmpty { groups }
        targets.count { UploadSchedule.onceFromPanel(context, it.guid) }
    }


    fun identity(p: ProfileItem): String {
        val stable = p.copy(server = null, addedTime = 0L, remarks = "", description = null)
        return digest(gson.toJson(stable))
    }

    fun digest(text: String): String = java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

    fun netKey(network: Network): String {
        val boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, -1)
        return "$boot-${network.networkHandle}"
    }

    fun physical(): Network? {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return null
        val active = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(active) ?: return null
        if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return active
        AetherRouteRefresh.directNetwork(app)?.let { return it }
        val handle = MmkvManager.decodeSettingsLong("lab_physical_handle", 0)
        if (handle == 0L) return null
        val n = Network.fromNetworkHandle(handle)
        return n.takeIf { cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true }
    }

    fun key(group: String, network: Network) = "lab_rank_v1:$group:${netKey(network)}"
    fun ranking(group: String, network: Network): UploadRanking? =
        MmkvManager.decodeSettingsString(key(group,network))?.let {
            runCatching { gson.fromJson(it, UploadRanking::class.java) }.getOrNull()
        }

    fun publish(group: String, network: Network, picks: List<UploadPick>) {
        val ordered = picks.filter { it.speed.isFinite() && it.speed > 0 }
            .sortedWith(compareByDescending<UploadPick> { it.speed }.thenByDescending { it.successes })
            .distinctBy { it.key to it.ip }
        if (ordered.isEmpty()) return
        check(MmkvManager.encodeSettings(key(group,network), gson.toJson(UploadRanking(System.currentTimeMillis(),ordered))))
        MmkvManager.encodeSettings("chosen:" + key(group,network),"")
        com.v2ray.ang.helper.MessageHelper.sendMsg2UI(app, AppConfig.MSG_SERVERS_CHANGED, group)
    }

    fun match(entries: List<ServersCache>, picks: List<UploadPick>): List<ServersCache> {
        val current = entries.filter { it.profile.isSpoofTlsProfile() }.associateBy { identity(it.profile) }
        return picks.mapNotNull { pick ->
            current[pick.key]?.let { it.copy(profile = it.profile.copy(server = pick.ip)) }
        }
    }

    private fun ranked(group: String, entries: List<ServersCache>, network: Network): List<ServersCache> {
        val rank = ranking(group,network) ?: return emptyList()
        return match(entries,rank.picks)
    }

    override fun preview(group: String, entries: List<ServersCache>): ServersCache? {
        if (!supports(group)) return null
        return ranked(group,entries,physical() ?: return null).firstOrNull()
    }

    override fun resolve(guid: String, original: ProfileItem): ProfileItem {
        val group = original.subscriptionId
        if (!supports(group)) return original
        val network = physical() ?: return original
        if (guid == MmkvManager.SPOOF_POLICY_PREFIX + group) {
            val options = ranked(group,MmkvManager.readServerGroup(group),network)
            val chosen = MmkvManager.decodeSettingsString("chosen:" + key(group,network))
            return (options.firstOrNull { it.guid + "|" + it.profile.server == chosen }
                ?: options.firstOrNull())?.profile ?: original
        }
        val best = ranking(group,network)?.picks?.firstOrNull() ?: return original
        return if (identity(original) == best.key) original.copy(server = best.ip) else original
    }

    override suspend fun prepare(context: Context, group: String): Boolean =
        withSubscriptionNetwork(context) { network ->
            if (DecoyCompatibility.check(context) == DecoyCompatibility.Result.Unsupported) return@withSubscriptionNetwork false
            MmkvManager.encodeSettings("lab_physical_handle",network.networkHandle)
            val list = ranked(group, MmkvManager.readServerGroup(group),network)
            if (list.isEmpty()) return@withSubscriptionNetwork true // Existing Least Ping until the first completed run.
            val selected = "chosen:" + key(group,network)
            val guid = MmkvManager.SPOOF_POLICY_PREFIX + group
            val timeout = LabPlan.read(group).options.connect * 1000L
            for (route in list) {
                currentCoroutineContext().ensureActive()
                if (physical() != network) return@withSubscriptionNetwork false
                check(MmkvManager.encodeSettings(selected, route.guid + "|" + route.profile.server))
                var alive = false
                try {
                    withTimeoutOrNull(timeout + 1000) {
                    LocalProxyBatchTester(context).run(listOf(guid), firstSuccess = true, timeoutMs = timeout) {
                        if (it is RealPingEvent.Result && it.delayMillis > 0) alive = true
                    }
                }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    LabTrace().event("preflight failed=${uploadLabFailure(e)}")
                }
                if (alive && physical() == network) return@withSubscriptionNetwork true
            }
            MmkvManager.encodeSettings(selected, "")
            false
        } ?: false
}
