package com.v2ray.ang.ui.main

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.core.ManagedConnectionPolicy
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.handler.MmkvManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex

internal data class LabGroup(val id: String, val name: String, val profiles: List<ProfileItem>, val plan: LabPlan, val auto: Boolean)
internal data class LabState(
    val groups: List<LabGroup> = emptyList(), val selected: Int = 0,
    val busy: Boolean = false, val loading: Boolean = true,
    val highest: Boolean = false, val message: String = "Loading…", val rows: List<LabRow> = emptyList(),
    val progress: Int = 0, val total: Int = 0,
)

internal class UploadLabModel(private val app: Application) : AndroidViewModel(app) {
    private val data = MutableStateFlow(LabState())
    val state = data.asStateFlow()
    private var scan: Job? = null
    private companion object { val gate = Mutex() }

    init { reload() }

    fun reload() {
        if (data.value.busy) return
        val old = data.value.run { groups.getOrNull(selected)?.id }
        data.value = LabState()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val groups = MmkvManager.decodeSubscriptions().mapNotNull { sub ->
                    val profiles = MmkvManager.decodeServerList(sub.guid).distinct().mapNotNull { id ->
                        val profile = MmkvManager.decodeServerConfig(id) ?: return@mapNotNull null
                        profile.takeIf { it.configType == EConfigType.VLESS && it.security == "tls" &&
                            it.network in listOf("xhttp", "ws") }
                    }
                    if (profiles.isEmpty()) null else LabGroup(sub.guid, sub.subscription.remarks, profiles, LabPlan.read(sub.guid), UploadSchedule.allowed(sub.guid))
                }
                data.value = LabState(groups, groups.indexOfFirst { it.id == old }.coerceAtLeast(0),
                    loading = false, message = if (groups.isEmpty()) "No VLESS XHTTP/WS TLS profiles. Update list and reload." else "")
            } catch (e: Exception) {
                data.value = LabState(loading = false, message = "Subscription read failed: " + e.javaClass.simpleName)
            }
        }
    }

    fun select(index: Int) {
        if (!data.value.busy) data.update { LabState(it.groups, index, loading = false, message = "") }
    }

    val backgroundStatus = flow {
        while (currentCoroutineContext().isActive) {
            val id = state.value.run { groups.getOrNull(selected)?.id }
            emit(if (id != null && HighestUpload.isPanelAll(id)) MmkvManager.decodeSettingsString("lab_status:$id").orEmpty() else "")
            delay(1500)
        }
    }.flowOn(Dispatchers.IO).stateIn(viewModelScope, SharingStarted.WhileSubscribed(), "")

    fun background(id: String, options: LabOptions?) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching { UploadSchedule.once(app,id,options) }.getOrDefault(false)
            data.update { it.copy(message = if (!ok) "Could not queue upload" else if (options == null) "Stopped" else "Background test queued") }
        }
    }

    fun schedule(on: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = runCatching { UploadSchedule.setAutomatic(app,on) }.getOrDefault(false)
            val actual = UploadSchedule.enabled()
            data.update { state -> state.copy(groups = state.groups.map { it.copy(auto = UploadSchedule.allowed(it.id)) },
                message = if (!ok) "Schedule unavailable" else if (actual) "Scheduled" else "Schedule off") }
        }
    }

    fun stop() { scan?.cancel() }

    fun start(options: LabOptions, routes: List<Pair<String, String>>? = null, highest: Boolean = false) {
        if (data.value.busy) return
        val group = data.value.run { groups.getOrNull(selected) } ?: return
        if (highest && (routes != null || !HighestUpload.isPanelAll(group.id))) return
        val network = app.labNetwork()
        val trace = LabTrace()
        val mode = if (highest) "highest" else if (routes == null) "saved" else "manual"
        trace.event("begin mode=$mode profiles=${group.profiles.size} repeats=${options.repeats} " +
            "bytes=${options.kib * 1024} connect_s=${options.connect} start_s=${options.first} " +
            "upload_s=${options.upload} expected_ping=${options.pingStatus}")
        if (network == null || !gate.tryLock()) {
            trace.event(if (network == null) "blocked=no_direct_network" else "blocked=session_busy")
            data.update { it.copy(message = "Disconnect VPN, check network and close other lab sessions.") }
            return
        }
        val base = group.profiles.singleOrNull()
        val saved = if (routes == null) group.profiles.map(ManagedConnectionPolicy::effectiveProfile)
        else if (base == null) emptyList() else {
            val effective = ManagedConnectionPolicy.effectiveProfile(base.copy())
            if (effective.network != "xhttp" || effective.dialMode.orEmpty().contains("Decoy222", ignoreCase = true)) emptyList()
            else routes.map { (name, ip) -> effective.copy(remarks = "$name · $ip") }
        }
        if (saved.isEmpty()) {
            trace.event("blocked=no_eligible_profiles")
            gate.unlock()
            data.update { it.copy(message = "Manual routes require one standard XHTTP TLS profile and resolved IPs.",
                rows = emptyList(), progress = 0, total = 0) }
            return
        }
        val count = if (highest) 0 else saved.size * options.repeats
        data.update { it.copy(busy = true, rows = emptyList(), highest = highest, message = if (highest) "Resolving subscription..." else "Starting...", progress = 0, total = count) }
        scan = viewModelScope.launch(Dispatchers.IO) {
            try {
                val candidates = if (highest) HighestUpload.group(saved.filter { it.subscriptionId == group.id }, trace::event) { host ->
                    check(app.labNetwork() == network)
                    network.getAllByName(host)
                } else saved.map { UploadCandidate(it) }
                ensureActive()
                check(app.labNetwork() == network)
                val profiles = candidates.map { it.profile }
                data.update { it.copy(total = profiles.size * options.repeats) }
                trace.event("planned routes=${profiles.size} eligible=${candidates.count { it.error.isEmpty() }} core_init")
                if (candidates.any { it.error.isEmpty() }) CoreNativeManager.initCoreEnv(app)
                val probe = UploadProbe(options)
                trace.event("probe_ready")
                val rows = mutableListOf<LabRow>()
                val failures = List(profiles.size) { mutableListOf<String>() }
                val samples = List(profiles.size) { mutableListOf<LabSample>() }
                repeat(options.repeats) { round ->
                    for ((index, profile) in profiles.withIndex()) {
                        ensureActive()
                        check(app.labNetwork() == network)
                        val name = "#${index + 1} ${profile.remarks}"
                        val log = trace.route(index + 1, round + 1)
                        log("begin")
                        var stage = "Profile"
                        var passedPing: Long? = null
                        val issue = if (candidates[index].error.isNotEmpty()) candidates[index].error else try {
                            val sample = probe.measure(profile.copy(), routes?.get(index)?.second, log, onPing = { ping ->
                                passedPing = ping
                                data.update { it.copy(message = "$name\nConnected - ping $ping ms") }
                            }) { phase ->
                                log("stage=$phase")
                                stage = phase
                                val ping = passedPing
                                val status = if (ping == null) phase else "Ping OK ($ping ms) - $phase"
                                data.update { it.copy(message = "$name\n$status") }
                            }
                            check(app.labNetwork() == network)
                            log("success ping_ms=${sample.ping} start_ms=${sample.start} upload_ms=${sample.elapsed} " +
                                "mbps=${sample.rate} recovered=${sample.recovery.isNotEmpty()}")
                            samples[index].add(sample)
                            ""
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            val detail = if (e is LabFailure) e.message.orEmpty() else uploadLabFailure(e)
                            log("failure stage=$stage ping_ms=${passedPing ?: -1} cause=$detail")
                            passedPing?.let { "Ping OK ($it ms) - $stage failed: $detail" } ?: "$stage failed: $detail"
                        }
                        ensureActive()
                        check(app.labNetwork() == network)
                        if (candidates[index].error.isNotEmpty()) log("skipped=dns_or_profile")
                        if (issue.isNotBlank()) failures[index].add("Run ${round + 1}: $issue")
                        val row = LabRow(name, samples[index].toList(), round + 1, failures[index].joinToString("\n"))
                        if (round == 0) rows.add(row) else rows[index] = row
                        data.update { it.copy(rows = if (highest) rows.sortedWith(HighestUpload.order) else rows.sortedByDescending { r -> r.quality }, progress = it.progress + 1) }
                    }
                }
                if (highest) {
                    val picks = rows.mapIndexedNotNull { i, row ->
                        val profile = profiles[i]
                        if (row.rate <= 0) null else UploadPick(LabSelection.identity(profile),requireNotNull(profile.server),
                            row.rate,row.samples.size)
                    }
                    MmkvManager.encodeSettings("lab_physical_handle",network.networkHandle)
                    LabSelection.publish(group.id,network,picks)
                }
                val best = data.value.rows.firstOrNull { it.rate > 0 }
                trace.event("finished successful_routes=${rows.count { it.rate > 0 }} best_route=${best?.let { rows.indexOf(it) + 1 } ?: 0} " +
                    "best_median_mbps=${best?.rate ?: 0.0}")
                data.update { state ->
                    val winner = state.rows.firstOrNull { it.rate > 0 }
                    state.copy(message = when {
                        winner == null -> "No successful uploads"
                        highest -> "Best upload: ${winner.name}"
                        else -> "Finished"
                    })
                }
            } catch (e: CancellationException) {
                trace.event("cancelled")
                data.update { it.copy(message = "Stopped") }
                throw e
            } catch (e: Exception) {
                trace.event("aborted network_changed=${app.labNetwork() != network} cause=${uploadLabFailure(e)}")
                data.update { it.copy(message = if (app.labNetwork() != network) "Network changed. Restart test."
                    else "Core unavailable: " + e.javaClass.simpleName) }
            } catch (e: LinkageError) {
                trace.event("native_failure=${uploadLabFailure(e)}")
                data.update { it.copy(message = "Native core unavailable for this device") }
            }
        }.also { job ->
            job.invokeOnCompletion {
                gate.unlock()
                data.update { it.copy(busy = false) }
            }
        }
    }
}


