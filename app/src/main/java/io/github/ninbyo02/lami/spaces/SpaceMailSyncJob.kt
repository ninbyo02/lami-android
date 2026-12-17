package io.github.ninbyo02.lami.spaces

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

abstract class SpaceConnectionSyncJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active: Job? = null

    protected abstract suspend fun updateConnections(deletedSpaces: List<String>)

    override fun onStartJob(params: JobParameters): Boolean {
        if (active?.isActive == true) return false
        val work = scope.launch(start = CoroutineStart.LAZY) {
            try {
                updateConnections(SpaceStore.get(applicationContext).pendingDeletions())
            } catch (_: IOException) {
                // The regular job interval and a new space visit can retry the local store.
            } finally {
                if (isActive) {
                    active = null
                    jobFinished(params, false)
                }
            }
        }
        active = work
        work.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        active?.cancel()
        active = null
        return true
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    internal companion object {
        fun schedule(context: Context, jobId: Int, service: Class<out JobService>, linked: Boolean) {
            val jobs = context.getSystemService(JobScheduler::class.java)
            if (linked == (jobs.getPendingJob(jobId) != null)) return
            if (linked) {
                jobs.schedule(JobInfo.Builder(jobId, ComponentName(context, service))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPeriodic(JobInfo.getMinPeriodMillis())
                    .setPersisted(true)
                    .build())
            } else {
                jobs.cancel(jobId)
            }
        }
    }
}

abstract class SpaceMailSyncJob internal constructor(private val provider: SpaceMailProvider) : SpaceConnectionSyncJob() {
    override suspend fun updateConnections(deletedSpaces: List<String>) {
        val repository = SpaceMailRepository.get(applicationContext, provider)
        deletedSpaces.forEach { repository.disconnect(it) }
        repository.refreshConnected()
    }

    internal companion object {
        fun schedule(context: Context, provider: SpaceMailProvider, linked: Boolean) {
            val (jobId, service) = when (provider) {
                SpaceMailProvider.GMAIL -> 27_433 to SpaceGmailSyncJob::class.java
                SpaceMailProvider.HOTMAIL -> 27_434 to SpaceHotmailSyncJob::class.java
            }
            SpaceConnectionSyncJob.schedule(context, jobId, service, linked)
        }
    }
}

class SpaceGmailSyncJob : SpaceMailSyncJob(SpaceMailProvider.GMAIL)

class SpaceHotmailSyncJob : SpaceMailSyncJob(SpaceMailProvider.HOTMAIL)

class SpaceDriveSyncJob : SpaceConnectionSyncJob() {
    override suspend fun updateConnections(deletedSpaces: List<String>) {
        val repository = SpaceDriveRepository.get(applicationContext)
        deletedSpaces.forEach { repository.disconnect(it) }
        repository.refreshConnected()
    }

    internal companion object {
        fun schedule(context: Context, linked: Boolean) =
            SpaceConnectionSyncJob.schedule(context, 27_435, SpaceDriveSyncJob::class.java, linked)
    }
}

class SpaceTasksSyncJob : SpaceConnectionSyncJob() {
    override suspend fun updateConnections(deletedSpaces: List<String>) {
        val repository = SpaceTasksRepository.get(applicationContext)
        deletedSpaces.forEach { repository.disconnect(it) }
        repository.refreshConnected()
    }

    internal companion object {
        fun schedule(context: Context, linked: Boolean) =
            SpaceConnectionSyncJob.schedule(context, 27_436, SpaceTasksSyncJob::class.java, linked)
    }
}
