package com.v2ray.ang.ui.main

import android.app.job.*
import android.content.ComponentName
import android.content.Context
import android.net.*
import android.os.PersistableBundle
import android.app.Notification
import android.app.NotificationManager
import android.app.NotificationChannel
import com.google.gson.Gson
import com.v2ray.ang.R
import com.v2ray.ang.core.*
import com.v2ray.ang.handler.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

internal object UploadSchedule {
    private fun id(group: String) = 0x34000000 or (group.hashCode() and 0xffffff)
    fun onceFromPanel(context: Context, group: String): Boolean =
        enqueueOnce(context, group, null, fromPanel = true)

    fun once(context: Context, group: String, options: LabOptions?): Boolean =
        enqueueOnce(context, group, options, fromPanel = false)

    private fun enqueueOnce(context: Context, group: String, options: LabOptions?, fromPanel: Boolean): Boolean {
        require(HighestUpload.isPanelAll(group))
        val jobs = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val jobId = id(group) xor 0x01000000
        if (options == null && !fromPanel) {
            jobs.cancel(jobId)
            MmkvManager.encodeSettings("lab_status:$group","Stopped")
            return true
        }
        val request = JobInfo.Builder(jobId,ComponentName(context,UploadJob::class.java))
            .setRequiredNetwork(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build())
            .setExtras(PersistableBundle().apply {
                putString("group",group)
                if (options != null) putString("options",Gson().toJson(options))
                putBoolean("fromPanel",fromPanel)
                putString("session",java.util.UUID.randomUUID().toString())
            }).build()
        MmkvManager.encodeSettings("lab_status:$group","Queued")
        return jobs.schedule(request) == JobScheduler.RESULT_SUCCESS
    }

    private const val AUTO_KEY = "lab_auto_global"

    fun enabled(): Boolean =
        MmkvManager.decodeSettingsString(AUTO_KEY)?.toBooleanStrictOrNull() ?: true

    fun allowed(group: String): Boolean =
        enabled() && HighestUpload.isPanelAll(group) &&
            MmkvManager.decodeSubscription(group)?.enabled == true

    @Synchronized
    fun setAutomatic(context: Context, on: Boolean): Boolean {
        if (!MmkvManager.encodeSettings(AUTO_KEY, on.toString())) return false
        return reconcile(context)
    }

    @Synchronized
    fun reconcile(context: Context): Boolean {
        val jobs = requireNotNull(context.getSystemService(JobScheduler::class.java))
        val desired = if (enabled()) MmkvManager.decodeSubscriptions()
            .filter { it.subscription.enabled && HighestUpload.isPanelAll(it.guid) }
            .map { it.guid }
            .toSet()
        else emptySet()
        val component = ComponentName(context, UploadJob::class.java)
        val existing = jobs.allPendingJobs.filter { it.service == component && it.isPeriodic }
        val existingGroups = existing.associateBy { it.extras.getString("group") }
        existing.filter { it.extras.getString("group") !in desired }.forEach { job ->
            jobs.cancel(job.id)
        }
        var success = true
        for (group in desired) {
            if (group in existingGroups) continue
            val request = JobInfo.Builder(id(group),component)
                .setRequiredNetwork(NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN).build())
                .setExtras(PersistableBundle().apply { putString("group",group) })
                .setPeriodic(TimeUnit.MINUTES.toMillis(15)).setPersisted(true).build()
            if (jobs.schedule(request) != JobScheduler.RESULT_SUCCESS) success = false
        }
        return success
    }
}

internal data class SavedTrial(val id: String, val sample: LabSample?, val error: String)

// Only this isolated process binds to a physical network. The app and VPN daemon keep their own routing.
class UploadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val running = mutableMapOf<Int,Job>()
    private val gate = Mutex()

    override fun onStartJob(params: JobParameters): Boolean {
        val group = params.extras.getString("group") ?: return false
        val network = params.network ?: return false
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val retry = try {
                withContext(Dispatchers.IO) { gate.withLock { runGroup(group,network,params.jobId,params.extras) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                MmkvManager.encodeSettings("lab_status:$group","Retry pending: ${uploadLabFailure(e)}")
                LabTrace().event("scheduled failure=${uploadLabFailure(e)}")
                true
            } catch (e: LinkageError) {
                LabTrace().event("scheduled core=${uploadLabFailure(e)}")
                false
            }
            if (running.remove(params.jobId) != null) jobFinished(params,retry)
        }
        running[params.jobId] = task
        task.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running.remove(params.jobId)?.cancel()
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun runGroup(group: String, network: Network, jobId: Int, extras: PersistableBundle): Boolean {
        val manual = extras.getString("options")?.let { Gson().fromJson(it,LabOptions::class.java) }
        val oneShot = manual != null || extras.getBoolean("fromPanel")
        fun allowed() = oneShot || UploadSchedule.allowed(group)
        if (!HighestUpload.isPanelAll(group)) return false
        if (MmkvManager.decodeSubscription(group)?.enabled != true) {
            if (!oneShot) getSystemService(JobScheduler::class.java)?.cancel(jobId)
            return false
        }
        if (!allowed()) return false
        if (DecoyCompatibility.check(this) == DecoyCompatibility.Result.Unsupported) return false
        val cm = requireNotNull(getSystemService(ConnectivityManager::class.java))
        fun valid() = cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) == true
        if (!valid()) return true
        val plan = if (manual != null) LabPlan(true,12,manual) else {
            val parent = proParentGroupId(group)
            val token = if (proGroupNumber(parent) > 0) ProSubscriptionStore.tokenFor(parent) ?: return false else null
            val remote = ControlPanelRepository(this,network).syncConnectionPolicy(token,null) ?: return true
            val previous = ManagedConnectionPolicy.read(parent)
            val policy = ManagedConnectionPolicy.receive(remote,previous,System.currentTimeMillis()) ?: return false
            if (policy != previous) policy.save(parent)
            LabPlan.from(policy.settings)
        }
        if (!plan.enabled) {
            MmkvManager.encodeSettings("lab_status:$group","Disabled by panel")
            return false
        }
        val key = LabSelection.key(group,network)
        val last = maxOf(MmkvManager.decodeSettingsLong("last:$key",0),LabSelection.ranking(group,network)?.at ?: 0)
        if (!oneShot && System.currentTimeMillis() - last in 0 until TimeUnit.HOURS.toMillis(plan.hours.toLong())) return false
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel("lab_upload","Highest Upload",NotificationManager.IMPORTANCE_LOW))
        if (!manager.areNotificationsEnabled() || manager.getNotificationChannel("lab_upload").importance == NotificationManager.IMPORTANCE_NONE) {
            MmkvManager.encodeSettings("lab_status:$group","Enable notifications to run background tests")
            return false
        }
        val notification = Notification.Builder(this,"lab_upload").setSmallIcon(R.drawable.ic_stat_name)
            .setContentTitle("Highest Upload").setContentText("Testing upload speed using your internet connection")
            .setOngoing(true).setOnlyAlertOnce(true)
        manager.notify(jobId,notification.build())
        val old = cm.boundNetworkForProcess
        try {
            if (!cm.bindProcessToNetwork(network)) return true
            MmkvManager.encodeSettings("lab_physical_handle",network.networkHandle)
            val profiles = MmkvManager.readServerGroup(group).map { it.profile }
                .filter { it.subscriptionId == group && it.isSpoofTlsProfile() }.map(ManagedConnectionPolicy::effectiveProfile)
            if (profiles.isEmpty()) return false
            val trace = LabTrace()
            val opts = plan.options
            val candidates = HighestUpload.group(profiles,trace::event) { network.getAllByName(it) }.filter { it.error.isEmpty() }
            val gson = Gson()
            val checkpoint = if (!oneShot) "pending:$key" else "once:$key"
            val signature = LabSelection.digest(gson.toJson(opts) + extras.getString("session").orEmpty())
            val checkpointTime = MmkvManager.decodeSettingsLong("since:$checkpoint",0)
            val saved = if (System.currentTimeMillis() - checkpointTime in 0 until TimeUnit.HOURS.toMillis(plan.hours.toLong()))
                MmkvManager.decodeSettingsString(checkpoint) else null
            if (saved.isNullOrEmpty()) MmkvManager.encodeSettings("since:$checkpoint",System.currentTimeMillis())
            val trials = saved?.takeIf { it.isNotEmpty() }?.let { runCatching { gson.fromJson(it,Array<SavedTrial>::class.java).associateBy { t -> t.id }.toMutableMap() }.getOrNull() }
                ?: mutableMapOf()
            CoreNativeManager.initCoreEnv(this)
            val probe = UploadProbe(opts)
            val picks = mutableListOf<UploadPick>()
            val total = candidates.size * opts.repeats
            trace.event("scheduled tests=$total kib=${opts.kib} repeats=${opts.repeats}")
            for ((i,candidate) in candidates.withIndex()) {
                val p = candidate.profile
                val fingerprint = LabSelection.identity(p)
                val samples = mutableListOf<LabSample>()
                repeat(opts.repeats) { round ->
                    currentCoroutineContext().ensureActive()
                    if (!allowed()) return false
                    if (!valid()) return true
                    val trialId = "$signature:$fingerprint:${p.server}:$round"
                    val log = trace.route(i+1,round+1)
                    val trial = trials[trialId] ?: try {
                        val sample = probe.measure(p.copy(),null,log) { log("stage=$it") }
                        log("success mbps=${sample.rate} ping_ms=${sample.ping}")
                        SavedTrial(trialId,sample,"")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val error = if (e is LabFailure) e.message.orEmpty() else uploadLabFailure(e)
                        log("failed=$error")
                        SavedTrial(trialId,null,error)
                    }
                    currentCoroutineContext().ensureActive()
                    if (!valid()) return true
                    if (trialId !in trials) {
                        trials[trialId] = trial
                        check(MmkvManager.encodeSettings(checkpoint,gson.toJson(trials.values.toList())))
                    }
                    trial.sample?.let { samples.add(it) }
                    MmkvManager.encodeSettings("lab_status:$group","Test ${i*opts.repeats + round + 1} / $total")
                    if (round == 0 && i % 5 == 0) manager.notify(jobId,notification.setProgress(total,i*opts.repeats,false).build())
                }
                if (samples.isNotEmpty()) picks.add(UploadPick(fingerprint,requireNotNull(p.server),
                    LabRow("",samples,opts.repeats,"").rate,samples.size))
            }
            currentCoroutineContext().ensureActive()
            if (!allowed()) return false
            if (!valid()) return true
            LabSelection.publish(group,network,picks)
            val best = picks.maxByOrNull { it.speed }
            val status = if (best == null) "No successful uploads" else "Best: %.3f Mbps (%d routes)".format(java.util.Locale.US,best.speed,picks.size)
            MmkvManager.encodeSettings("lab_status:$group",status)
            MmkvManager.encodeSettings("last:$key",System.currentTimeMillis())
            MmkvManager.encodeSettings(checkpoint,"")
            trace.event("scheduled completed successful=${picks.size}")
            return false
        } finally {
            cm.bindProcessToNetwork(old)
            manager.cancel(jobId)
        }
    }
}
