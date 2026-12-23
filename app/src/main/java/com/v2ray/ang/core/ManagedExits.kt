package com.v2ray.ang.core

import android.content.Context
import android.net.Network
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.ControlPanelRepository
import com.v2ray.ang.handler.ManagedSubscriptionUpdate
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.JsonUtil
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

internal object ManagedExits {
    
    private const val CACHE = "managed_exits_v1_"
    
    data class Node(val id: String, val name: String, val tunnel: Boolean, val profile: ProfileItem)
    data class Plan(val network: Network, val nodes: List<Node>, val pinned: Boolean = false)

    fun pinnedNode(guid: String): String? =
        if (BuildConfig.DEBUG && guid.isNotBlank())
            MmkvManager.decodeSettingsString("debug_managed_exit:$guid")?.takeIf { it.isNotBlank() }
        else null

    fun pin(guid: String, node: String?): Boolean {
        if (!BuildConfig.DEBUG || guid.isBlank()) return false
        if (node != null && cachedNodes()?.none { it.id == node } != false) return false
        return MmkvManager.encodeSettings("debug_managed_exit:$guid", node.orEmpty())
    }

    /** A manual selection is strict, including when a node is removed by the panel. */
    fun testPlan(context: Context, guid: String, profile: ProfileItem): Plan? {
        val pinned = pinnedNode(guid).takeIf {
            profile.configType == EConfigType.AETHER && ManagedSubscriptionUpdate.handles(profile.subscriptionId)
        }
        val plan = plan(context, profile)
        if (pinned == null) return plan
        val available = checkNotNull(plan) { "Selected exit node unavailable" }
        val node = available.nodes.firstOrNull { it.id == pinned }
            ?: throw IllegalStateException("Selected exit node unavailable")
        return available.copy(nodes = listOf(node), pinned = true)
    }

    private fun decode(text: String, purpose: String = "enabled"): List<Node>? {
        val body = JSONObject(text)
        if (!body.optBoolean(purpose)) return null
        val nodes = body.getJSONArray("nodes")
        return List(nodes.length()) { index ->
            val item = nodes.getJSONObject(index)
            val profile = requireNotNull(JsonUtil.fromJson(item.getJSONObject("profile").toString(), ProfileItem::class.java))
            require(AetherExit.takesAsNode(profile))
            Node(item.getString("id"), item.optString("name", profile.remarks), item.getBoolean("tunnel"), profile)
        }
    }

    suspend fun refresh(context: Context, network: Network) {
        try {
            val body = JSONObject().put("action", "plan")
            val raw = ControlPanelRepository(context.applicationContext, network).exitRequest(body)
            decode(raw)
            decode(raw, "warpRegistration")
            if (AetherRouteRefresh.directNetwork(context)?.let { it != network } == true) return
            MmkvManager.encodeSettings(CACHE, raw)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the last validated plan when the panel cannot be reached.
        }
    }

    /** Null denotes direct registration; an empty list denotes an enabled plan with no exits. */
    fun registrationExits(): List<AetherExit>? =
        MmkvManager.decodeSettingsString(CACHE)?.let { decode(it, "warpRegistration") }
            ?.sortedBy { it.tunnel }
            ?.map { AetherExit(embeddedNode = it.profile) }

    fun configured(profile: ProfileItem): Boolean =
        ManagedSubscriptionUpdate.handles(profile.subscriptionId) && runCatching {
            MmkvManager.decodeSettingsString(CACHE)?.let { JSONObject(it).optBoolean("enabled") } == true
        }.getOrDefault(false)

    fun plan(context: Context, profile: ProfileItem): Plan? {
        if (profile.configType != EConfigType.AETHER || !ManagedSubscriptionUpdate.handles(profile.subscriptionId)) return null
        val network = AetherRouteRefresh.directNetwork(context) ?: return null
        return cachedNodes()?.let { Plan(network, it.sortedBy { node -> node.tunnel }) }
    }

    fun connectionPlan(context: Context, guid: String, profile: ProfileItem): Plan? {
        val plan = testPlan(context, guid, profile) ?: return null
        if (plan.pinned) return plan
        val selected = MmkvManager.decodeSettingsString("managed_exit_selection")
        val applies = MmkvManager.decodeSettingsString("managed_exit_selection_guid") == guid &&
            MmkvManager.decodeSettingsString("managed_exit_selection_network") == plan.network.networkHandle.toString()
        MmkvManager.encodeSettings("managed_exit_selection_guid", "")
        if (!applies) return plan
        val ordered = plan.nodes.sortedWith(compareBy<Node> { it.tunnel }.thenBy { if (it.id == selected) 0 else 1 })
        return plan.copy(nodes = when {
            selected == "direct" -> emptyList()
            ordered.any { it.id == selected && it.tunnel } -> ordered.filter { it.tunnel }
            else -> ordered
        })
    }

    fun cachedNodes(): List<Node>? = MmkvManager.decodeSettingsString(CACHE)?.let {
        runCatching { decode(it) }.getOrNull()
    }

    suspend fun select(context: Context, guid: String, profile: ProfileItem) {
        MmkvManager.encodeSettings("managed_exit_selection_guid", "")
        if (pinnedNode(guid) != null) return
        val plan = plan(context, profile) ?: return
        val base = AetherExit.of(profile)
        val ordinary = plan.nodes.filterNot { it.tunnel }
        suspend fun test(nodes: List<Node>): String? {
            if (nodes.isEmpty()) return null
            val configurations = nodes.associate { node ->
                node.id to CoreConfigManager.getV2rayConfig4Speedtest(context, guid,
                    base.copy(node = null, nodeContent = null, hops = null, embeddedNode = node.profile))
            }
            val delays = java.util.concurrent.ConcurrentHashMap<String, Long>()
            LocalProxyBatchTester(context).run(nodes.map { it.id }, configurations = configurations, timeoutMs = 10_000L) { event ->
                if (event is com.v2ray.ang.dto.RealPingEvent.Result && event.delayMillis > 0) delays[event.guid] = event.delayMillis
            }
            return delays.minByOrNull { it.value }?.key
        }
        val winner = try {
            test(ordinary) ?: test(plan.nodes.filter { it.tunnel })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            android.util.Log.w("ManagedExits", "Local selection failed: " + error.javaClass.simpleName)
            return
        }
        MmkvManager.encodeSettings("managed_exit_selection", winner ?: "direct")
        MmkvManager.encodeSettings("managed_exit_selection_guid", guid)
        MmkvManager.encodeSettings("managed_exit_selection_network", plan.network.networkHandle.toString())
    }

    private const val ACTIVE = "managed_exit_active_v1"

    fun markActive(session: Session?) {
        val value = session?.let {
            JSONObject().put("guid", it.guid).put("node", it.node?.id ?: "direct").toString()
        }.orEmpty()
        MmkvManager.encodeSettings(ACTIVE, value)
    }

    fun activeNode(guid: String): String? = runCatching {
        val active = JSONObject(MmkvManager.decodeSettingsString(ACTIVE).orEmpty())
        active.getString("node").takeIf { active.getString("guid") == guid }
    }.getOrNull()

    class Session(val guid: String, val plan: Plan) {
        private var position = 0
        @Volatile var node = plan.nodes.firstOrNull()
            private set
        @Synchronized fun advance() {
            position += 1
            node = plan.nodes.getOrNull(position)
        }
    }
}
