package io.github.ninbyo02.lami.tts

import android.app.ActivityManager
import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import io.github.ninbyo02.lami.BuildConfig
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object SpeechQualityJobs {
    const val PERIODIC = 27_431
    const val MANUAL = 27_432
    const val RETENTION_NAMESPACE = "speech-quality-retention"
    const val RETENTION = 1

    fun scheduleRetention(
        context: Context,
        scheduler: JobScheduler = context.getSystemService(JobScheduler::class.java).forNamespace(RETENTION_NAMESPACE),
    ) {
        if (scheduler.getPendingJob(RETENTION) != null) return
        scheduler.schedule(JobInfo.Builder(RETENTION, ComponentName(context, SpeechQualityJobService::class.java))
            .setPeriodic(24 * 60 * 60_000L).setPersisted(true).build())
    }

    fun schedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java)
        if (SpeechQualityStore.production(context).shouldResumeUserAudit() && scheduler.getPendingJob(MANUAL) == null)
            scheduleManual(context, null, true)
        val previous = scheduler.getPendingJob(PERIODIC)
        if (previous != null && previous.isPeriodic && previous.isPersisted && previous.isRequireCharging &&
            !previous.isRequireDeviceIdle && previous.isRequireBatteryNotLow && previous.isRequireStorageNotLow) return
        // System idle may never arrive while a charging device keeps its screen on. Our lifecycle
        // marker and onStopJob still give conversation priority; power/thermal/memory guards apply.
        scheduler.schedule(JobInfo.Builder(PERIODIC, ComponentName(context, SpeechQualityJobService::class.java))
            .setRequiresCharging(true).setRequiresBatteryNotLow(true)
            .setRequiresStorageNotLow(true).setPeriodic(15 * 60_000L).setPersisted(true).build())
    }

    fun manual(context: Context, diagnostic: String? = null, forceUserReadings: Boolean = false,
        importUserReadings: Boolean = diagnostic == null) {
        if (importUserReadings) {
            store(context, diagnostic).requestUserAudit(force = forceUserReadings)
        }
        scheduleManual(context, diagnostic, importUserReadings)
    }

    private fun scheduleManual(context: Context, diagnostic: String?, importUserReadings: Boolean) {
        val extras = PersistableBundle().apply {
            putBoolean("manual", true)
            putBoolean("importUserReadings", importUserReadings)
            putString("runToken", java.util.UUID.randomUUID().toString())
            if (diagnostic != null) putString("diagnostic", diagnostic)
        }
        val expedited = try { enqueueManual(context, extras, context.getSystemService(JobScheduler::class.java)::schedule) }
        catch (failure: Exception) {
            android.util.Log.w("LamiSpeechQuality", "schedule_deferred", failure)
            store(context, diagnostic).updateIfReadable { it.lastError = "検査を予約できませんでした。保存した読みと途中までの結果は保持しています。" }
            SpeechQualityRuntime.updated(context)
            return
        }
        if (!expedited) store(context, diagnostic).updateIfReadable {
            it.lastError = "Androidの優先実行枠を待っています。途中までの検査結果は保存し、実行可能になったら再開します。"
        }
    }

    internal fun continueManual(context: Context, diagnostic: String?, importUserReadings: Boolean) {
        // Do not create another request nonce: a full recheck must reset its targets only once.
        if (store(context, diagnostic).let { it.shouldResumeUserAudit() || it.hasPendingTransfers() })
            scheduleManual(context, diagnostic, importUserReadings)
    }

    internal fun store(context: Context, diagnostic: String?): SpeechQualityStore {
        if (diagnostic == null) return SpeechQualityStore.production(context)
        check(BuildConfig.DEBUG)
        val directory = context.filesDir.resolve(diagnostic).canonicalFile
        check(directory.path.startsWith(context.filesDir.canonicalPath + "/diagnostics/speech-quality-test-"))
        return SpeechQualityStore(directory)
    }

    /** A user-requested check and its retries must not sit in Android's ordinary batching queue. */
    internal fun enqueueManual(context: Context, extras: PersistableBundle, enqueue: (JobInfo) -> Int): Boolean {
        fun build(expedited: Boolean) = JobInfo.Builder(MANUAL, ComponentName(context, SpeechQualityJobService::class.java))
            .setExtras(extras).setBackoffCriteria(30_000, JobInfo.BACKOFF_POLICY_LINEAR)
            .setExpedited(expedited).build()
        if (enqueue(build(true)) == JobScheduler.RESULT_SUCCESS) return true
        // Expedited quota is finite. Keep the request and checkpoints when Android declines it.
        check(enqueue(build(false)) == JobScheduler.RESULT_SUCCESS) { "検査を予約できませんでした。途中までの結果は保持しています。" }
        return false
    }

    fun stop(context: Context, cancelUserAudit: Boolean = true) {
        SpeechQualityStore.production(context).updateIfReadable { state ->
            if (cancelUserAudit) {
                state.userAuditRequested = false; state.forceUserAudit = false
                state.lastUserAuditRequest = state.userAuditRequestId
            }
            pauseState(state)
        }
        val scheduler = context.getSystemService(JobScheduler::class.java)
        scheduler.cancel(PERIODIC); scheduler.cancel(MANUAL)
    }

    internal suspend fun recoverInterruptedAudit(store: SpeechQualityStore): SpeechQualityState {
        val caller = currentCoroutineContext()
        val saved = store.readRequired()
        caller.ensureActive()
        if (saved.runningUntil == 0L && saved.tasks.all { it.owner.isNullOrEmpty() } &&
            saved.userChecks.none { it.status == "checking" }) return saved

        // Only the serial audit worker claims tasks. An earlier worker has exited or
        // its process was killed. Keep checkpoints and the backoff of unclaimed tasks.
        return store.update { state ->
            caller.ensureActive()
            pauseState(state) { !it.owner.isNullOrEmpty() }
            state
        }
    }

    internal fun pauseState(state: SpeechQualityState) {
        pauseState(state) { it.userRuleId != null || it.transferRuleId != null }
    }

    private fun pauseState(state: SpeechQualityState, release: (SpeechQualityTask) -> Boolean) {
        state.runningUntil = 0
        for (index in state.tasks.indices) {
            val task = state.tasks[index]
            if (release(task)) state.tasks[index] = task.copy(owner = "", leaseUntil = 0)
        }
        for (i in state.userChecks.indices) if (state.userChecks[i].status == "checking")
            state.userChecks[i] = state.userChecks[i].copy(status = "pending")
    }

    internal data class PlaybackCheck(val owner: String, val count: Int)

    /** Reserve old work briefly so the existing auditor can inspect fresh PCM first.
     * This changes scheduling only; recordings retain their original identity and provenance.
     */
    internal fun beginPlaybackCheck(store: SpeechQualityStore, now: Long = System.currentTimeMillis()): PlaybackCheck? = store.update { state ->
        if (!state.enabled) return@update null
        fun fresh(task: SpeechQualityTask) = task.leaseUntil <= now && SpeechQualityMeasurement.isLive(task, state.fingerprint)
        val count = state.tasks.count(::fresh)
        if (count == 0) return@update null
        val owner = "playback-check:${java.util.UUID.randomUUID()}"
        // Keep FIFO order within fresh recordings and within the remaining work.
        state.tasks.sortBy { if (fresh(it)) 0 else 1 }
        for (index in state.tasks.indices) {
            val task = state.tasks[index]
            if (task.confirmed && task.fingerprint == state.fingerprint && task.leaseUntil <= now && !fresh(task))
                state.tasks[index] = task.copy(owner = owner, leaseUntil = now + 120_000)
        }
        PlaybackCheck(owner, minOf(count, 6))
    }

    internal fun finishPlaybackCheck(store: SpeechQualityStore, check: PlaybackCheck) = store.update { state ->
        for (index in state.tasks.indices) if (state.tasks[index].owner == check.owner)
            state.tasks[index] = state.tasks[index].copy(owner = "", leaseUntil = 0)
    }

    internal fun progressBaseline(state: SpeechQualityState): Map<String, Int> {
        // A fresh full recheck deliberately clears old per-word counters in the auditor.
        // Comparing the new partial pass with the old completed pass would hide its progress.
        if (state.userAuditRequested && state.forceUserAudit && state.userAuditRequestId != state.lastUserAuditRequest) return emptyMap()
        return state.userChecks.associate { it.signature to (it.progress?.rendered ?: 0) } + state.rules.mapNotNull { rule ->
            rule.transfer?.let { "transfer:${rule.id}" to it.baseline.size + it.checked.size }
        }.toMap()
    }

    fun liveWork(context: Context, manual: Boolean): Boolean {
        val file = SpeechQualityStore.production(context).directory.resolve("foreground")
        if (!file.isFile) return false
        return runCatching {
            val lines = file.readLines()
            val pid = lines[0].toInt()
            val stamp = lines[1].toLong()
            if (stamp > SystemClock.elapsedRealtime()) return@runCatching false
            val process = File("/proc/$pid/cmdline")
            if (!process.exists()) return@runCatching false
            val owner = process.readText().substringBefore('\u0000')
            if (owner != context.packageName) return@runCatching false
            lines[3].toInt() > 0 || !manual && lines[2].toInt() > 0
        }.getOrDefault(true)
    }
}

/** The audit owns its native sessions in a separate, network-denied process. */
class SpeechQualityJobService : JobService() {
    private class Audit(val key: String) {
        @Volatile var stopped = false
        lateinit var job: Job
    }

    private val worker = Executors.newSingleThreadExecutor { task ->
        Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); task.run() }, "SpeechQualityAudit")
            .apply { isDaemon = true }
    }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + worker)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var retentionJob: Job? = null
    // JobService callbacks and ownership changes run on the main thread.
    private var activeAudit: Audit? = null

    override fun onStartJob(parameters: JobParameters): Boolean {
        if (parameters.jobNamespace == SpeechQualityJobs.RETENTION_NAMESPACE && parameters.jobId == SpeechQualityJobs.RETENTION) {
            retentionJob = scope.launch(Dispatchers.IO) {
                val retry = try {
                    SpeechQualityStore.production(this@SpeechQualityJobService).readWithRetention()
                    false
                } catch (failure: Exception) {
                    android.util.Log.w("LamiSpeechQuality", "retention_deferred", failure)
                    true
                }
                withContext(Dispatchers.Main.immediate) { jobFinished(parameters, retry) }
            }
            return true
        }
        return startAudit(parameters)
    }

    internal fun startAudit(
        parameters: JobParameters,
        runPass: suspend (SpeechQualityStore, JobParameters, () -> Boolean) -> Boolean = ::runAuditPass,
        continueManual: (String?, Boolean) -> Unit = { diagnostic, importUserReadings ->
            SpeechQualityJobs.continueManual(this, diagnostic, importUserReadings)
        },
    ): Boolean {
        if (activeAudit != null) return false
        val manual = parameters.extras.getBoolean("manual")
        val diagnostic = parameters.extras.getString("diagnostic")
        val audit = Audit(jobKey(parameters))
        activeAudit = audit
        audit.job = scope.launch {
            var auditStore: SpeechQualityStore? = null
            var failed = false
            var madeProgress = false
            try {
                val store = SpeechQualityJobs.store(this@SpeechQualityJobService, diagnostic)
                auditStore = store
                madeProgress = runPass(store, parameters) { !audit.stopped && isActive }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failed = true
                android.util.Log.w("LamiSpeechQuality", "job_deferred", failure)
            } finally {
                var again = failed && !manual
                var continueNow = false
                try {
                    // A stopped audit leaves its checkpoints for the next worker to recover.
                    if (!audit.stopped) {
                        val store = auditStore
                        again = again || store?.shouldResumeUserAudit() == true ||
                            manual && store?.hasPendingTransfers() == true
                        store?.update { state ->
                            state.runningUntil = 0
                            if (failed) state.lastError = "検査を中断しました。次の待機時に再開します。"
                        }
                        continueNow = manual && again && madeProgress
                    }
                } catch (failure: Exception) {
                    again = true
                    android.util.Log.w("LamiSpeechQuality", "job_cleanup_deferred", failure)
                } finally {
                    withContext(NonCancellable) {
                        val finished = withContext(Dispatchers.Main.immediate) finish@{
                            if (activeAudit !== audit) return@finish false
                            activeAudit = null
                            try {
                                SpeechQualityRuntime.updated(this@SpeechQualityJobService)
                            } catch (failure: Exception) {
                                android.util.Log.w("LamiSpeechQuality", "job_notification_deferred", failure)
                            }
                            jobFinished(parameters, again && !continueNow)
                            true
                        }
                        // A continuation reads the store. Keep it on the worker and let it
                        // enqueue even if finishing the current job unbinds the service.
                        if (finished && continueNow) try {
                            continueManual(diagnostic, diagnostic == null || parameters.extras.getBoolean("importUserReadings"))
                        } catch (failure: Exception) {
                            android.util.Log.w("LamiSpeechQuality", "job_continuation_deferred", failure)
                        }
                    }
                }
            }
        }
        return true
    }

    private suspend fun runAuditPass(
        store: SpeechQualityStore,
        parameters: JobParameters,
        isRunning: () -> Boolean,
    ): Boolean {
        val manual = parameters.extras.getBoolean("manual")
        val diagnostic = parameters.extras.getString("diagnostic")
        if (!isRunning()) return false
        val saved = SpeechQualityJobs.recoverInterruptedAudit(store)
        if (!isRunning()) return false
        if (manual && parameters.extras.getBoolean("importUserReadings") && !saved.userAuditRequested && !store.hasPendingTransfers()) return false
        fun allowed(): Boolean {
            if (!isRunning()) return false
            if (diagnostic != null) return true
            if (SpeechQualityJobs.liveWork(this, manual)) return false
            val power = getSystemService(PowerManager::class.java)
            if (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || power.isPowerSaveMode) return false
            val memory = ActivityManager.MemoryInfo()
            getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
            return !memory.lowMemory && memory.availMem >= 900L * 1024 * 1024
        }
        if (!allowed()) return false
        val fingerprint = SpeechQualityFingerprint.load(this, store.directory) ?: return false
        store.adoptFingerprint(fingerprint)
        store.update { state ->
            if (!state.enabled || !isRunning()) return@update
            state.runningUntil = System.currentTimeMillis() + 180_000
            state.lastRun = System.currentTimeMillis(); state.lastError = ""
        }
        SpeechQualityRuntime.updated(this)
        val before = SpeechQualityJobs.progressBaseline(store.read())
        if (store.read().enabled && (diagnostic != null || store.read().supportedVoice)) {
            val started = SystemClock.elapsedRealtime()
            val day = java.time.LocalDate.now().toEpochDay()
            val initial = store.read()
            val previousTrials = if (initial.dailyDay == day) initial.dailyCount else 0
            if (!manual && diagnostic == null) {
                val check = SpeechQualityJobs.beginPlaybackCheck(store)
                if (check != null) try {
                    SpeechQualityAuditor(this, store, ::allowed)
                        .run(maxTasks = check.count, millis = 25_000, seed = false,
                            dailyLimit = SpeechQualityPolicy.DAILY_TRIALS, importUserReadings = false, includeEvidence = false)
                } finally { SpeechQualityJobs.finishPlaybackCheck(store, check) }
            }
            val used = if (!manual && diagnostic == null) (store.read().dailyCount - previousTrials).coerceAtLeast(0) else 0
            val remaining = (if (diagnostic != null) 16 else 12) - used
            val millis = (if (diagnostic != null) 120_000L else 60_000L) - (SystemClock.elapsedRealtime() - started)
            if (remaining > 0 && millis > 0) SpeechQualityAuditor(this, store, ::allowed)
                .run(maxTasks = remaining, millis = millis, seed = diagnostic == null,
                    dailyLimit = if (manual) Int.MAX_VALUE else SpeechQualityPolicy.DAILY_TRIALS,
                    importUserReadings = diagnostic == null || parameters.extras.getBoolean("importUserReadings"))
        }
        return SpeechQualityJobs.progressBaseline(store.read()).any { (id, count) -> count > (before[id] ?: 0) }
    }

    override fun onStopJob(parameters: JobParameters): Boolean {
        if (parameters.jobNamespace == SpeechQualityJobs.RETENTION_NAMESPACE && parameters.jobId == SpeechQualityJobs.RETENTION) {
            retentionJob?.cancel()
            return true
        }
        val audit = activeAudit?.takeIf { it.key == jobKey(parameters) } ?: return false
        audit.stopped = true
        activeAudit = null
        audit.job.cancel()
        if (Application.getProcessName()?.endsWith(":speech_quality") == true) {
            // JobService sends the stop acknowledgement after this callback returns.
            // Then terminate synchronous native work before accepting another job.
            mainHandler.postAtFrontOfQueue { Process.killProcess(Process.myPid()) }
        }
        // A system interruption can leave pending work even if the store is locked.
        // The next invocation checks the saved request and recovers abandoned claims.
        return parameters.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP
    }

    override fun onDestroy() {
        activeAudit?.stopped = true
        activeAudit = null
        scope.cancel()
        worker.close()
        super.onDestroy()
    }

    private fun jobKey(parameters: JobParameters) = "${parameters.jobId}:${parameters.extras.getString("runToken").orEmpty()}"
}
