package io.github.ninbyo02.lami.ui.screens.settings

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.PersistableBundle
import io.github.ninbyo02.lami.models.ModelCenterCatalog
import io.github.ninbyo02.lami.models.ModelDownloadProgress
import io.github.ninbyo02.lami.models.ModelPackage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID

internal data class ModelDownloadRequest(
    val token: String, val model: ModelPackage, val withProjector: Boolean, val unmeteredOnly: Boolean,
) {
    init {
        require(runCatching { UUID.fromString(token).toString() == token }.getOrDefault(false))
        require(model in ModelCenterCatalog.packages)
        require(!withProjector || model.projector != null)
    }
    fun extras() = PersistableBundle().apply {
        putString("token", token)
        putString("model", model.id)
        putBoolean("projector", withProjector)
        putBoolean("unmetered", unmeteredOnly)
    }
    companion object {
        fun decode(extras: PersistableBundle): ModelDownloadRequest? = runCatching {
            val model = ModelCenterCatalog.packages.single { it.id == extras.getString("model") }
            require(extras.containsKey("projector") && extras.containsKey("unmetered"))
            ModelDownloadRequest(requireNotNull(extras.getString("token")), model,
                extras.getBoolean("projector"), extras.getBoolean("unmetered"))
        }.getOrNull()
    }
}

/** Synchronized because transfer progress originates on IO and job lifecycle on main. */
internal class ModelDownloadSession {
    private val mutableState = MutableStateFlow(ModelCenterState())
    val state = mutableState.asStateFlow()
    private var token: String? = null
    private var started = false
    private var lastCancelledToken: String? = null

    @Synchronized fun reserve(id: String, modelId: String, withProjector: Boolean? = null, unmeteredOnly: Boolean? = null): Boolean {
        if (token != null || id == lastCancelledToken) return false
        token = id
        started = false
        mutableState.value = ModelCenterState(running = true, activeModelId = modelId,
            message = "通信条件を満たすまで待機しています。", activeWithProjector = withProjector, activeUnmeteredOnly = unmeteredOnly)
        return true
    }

    @Synchronized fun activate(id: String, modelId: String, withProjector: Boolean? = null, unmeteredOnly: Boolean? = null): Boolean {
        if (token == null && !reserve(id, modelId, withProjector, unmeteredOnly)) return false
        if (token != id || started || mutableState.value.stopping) return false
        started = true
        mutableState.value = mutableState.value.copy(message = null)
        return true
    }

    @Synchronized fun progress(id: String, progress: ModelDownloadProgress) {
        if (token == id && started && !mutableState.value.stopping) {
            mutableState.value = mutableState.value.copy(progress = progress, message = null)
        }
    }

    @Synchronized fun requestStop(): String? {
        val id = token ?: return null
        lastCancelledToken = id
        mutableState.value = mutableState.value.copy(stopping = true, message = "停止しています…")
        return id
    }

    @Synchronized fun finishQueued(id: String, result: ModelCenterState) {
        if (token == id && !started) finish(id, result)
    }

    @Synchronized fun finish(id: String, result: ModelCenterState) {
        if (token != id) return
        token = null
        started = false
        mutableState.value = result.copy(running = false, activeModelId = null, stopping = false, activeWithProjector = null, activeUnmeteredOnly = null)
    }

    @Synchronized fun reconcile(pending: ModelDownloadRequest?) {
        if (pending != null && token == null) reserve(pending.token, pending.model.id, pending.withProjector, pending.unmeteredOnly)
        else if (pending == null && !started) token?.let {
            finish(it, ModelCenterState(message = "転送は停止しました。未完了なら同じモデルを選択して再開できます。"))
        }
    }
}

internal object ModelDownloadJobs {
    const val JOB_ID = 27_451
    val session = ModelDownloadSession()

    fun refresh(context: Context) {
        runCatching {
            val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java))
            scheduler.getPendingJob(JOB_ID)?.extras?.let(ModelDownloadRequest::decode)
        }.onSuccess(session::reconcile)
    }

    fun schedule(context: Context, model: ModelPackage, withProjector: Boolean, unmeteredOnly: Boolean) {
        refresh(context)
        val request = runCatching { ModelDownloadRequest(UUID.randomUUID().toString(), model, withProjector, unmeteredOnly) }.getOrNull()
            ?: return
        if (!session.reserve(request.token, model.id, request.withProjector, request.unmeteredOnly)) return
        try {
            val network = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).apply {
                if (unmeteredOnly) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            }.build()
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, ModelDownloadJobService::class.java))
                .setUserInitiated(true)
                .setRequiredNetwork(network)
                .setEstimatedNetworkBytes(model.files(withProjector).sumOf { it.bytes }, 0L)
                .setExtras(request.extras())
                .build()
            check(context.getSystemService(JobScheduler::class.java)?.schedule(info) == JobScheduler.RESULT_SUCCESS)
        } catch (_: Exception) {
            session.finish(request.token, ModelCenterState(message = "転送を開始できませんでした。アプリを開いた状態で再試行してください。", failed = true))
        }
    }

    fun cancel(context: Context) {
        val token = session.requestStop() ?: return
        try {
            context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
            session.finishQueued(token, ModelCenterState(message = "転送を停止しました。同じモデルから再開できます。"))
        } catch (_: Exception) {
            session.finishQueued(token, ModelCenterState(message = "転送を停止できませんでした。", failed = true))
        }
    }
}

class ModelDownloadJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active: JobParameters? = null
    private var worker: Job? = null
    private var notificationUpdates: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId != ModelDownloadJobs.JOB_ID || active != null) return false
        val request = ModelDownloadRequest.decode(params.extras) ?: return false
        val session = ModelDownloadJobs.session
        if (!session.activate(request.token, request.model.id, request.withProjector, request.unmeteredOnly)) return false
        val network = params.network
        if (network == null) {
            session.finish(request.token, ModelCenterState(message = "通信が利用できません。再開してください。", failed = true))
            return false
        }
        val manager = getSystemService(NotificationManager::class.java) ?: run {
            session.finish(request.token, ModelCenterState(message = "転送通知を開始できませんでした。", failed = true))
            return false
        }
        try {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "モデルのダウンロード", NotificationManager.IMPORTANCE_LOW))
            setNotification(params, NOTIFICATION_ID, notification(request, null), JOB_END_NOTIFICATION_POLICY_REMOVE)
        } catch (_: Exception) {
            session.finish(request.token, ModelCenterState(message = "転送通知を開始できませんでした。", failed = true))
            return false
        }
        active = params
        notificationUpdates = scope.launch {
            var last: String? = null
            session.state.collect { state ->
                if (active !== params) return@collect
                val progress = state.progress
                val key = progress?.let { it.phase + ":" + (100.0 * it.received / it.total).toInt() } ?: state.message.orEmpty()
                if (key != last) {
                    last = key
                    runCatching { manager.notify(NOTIFICATION_ID, notification(request, progress)) }
                }
            }
        }
        worker = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var result = ModelCenterState(message = "登録しました。「GenieXモデル」の選択から利用できます。")
            try {
                ModelTransferEngine.run(applicationContext, request, network) { session.progress(request.token, it) }
            } catch (cancelled: CancellationException) {
                result = ModelCenterState(message = "転送を停止しました。登録状態を確認し、未完了なら同じモデルを選択して再開できます。")
                throw cancelled
            } catch (failure: Exception) {
                result = ModelCenterState(message = when (failure) {
                    is IllegalStateException, is IllegalArgumentException -> failure.message?.take(160) ?: "登録に失敗しました"
                    else -> "取得または検証に失敗しました。通信と空き容量を確認して再開してください。"
                }, failed = true)
            } finally {
                notificationUpdates?.cancel()
                notificationUpdates = null
                session.finish(request.token, result)
                if (active === params) {
                    active = null
                    jobFinished(params, false)
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        if (active === params || (active != null && active?.extras?.getString("token") == params.extras.getString("token"))) {
            active = null
            ModelDownloadJobs.session.requestStop()
            notificationUpdates?.cancel()
            worker?.cancel()
        }
        // Do not silently restart a user-initiated job: the verified partial remains for explicit resume.
        return false
    }

    override fun onDestroy() {
        active = null
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(request: ModelDownloadRequest, progress: ModelDownloadProgress?): Notification {
        val launch = packageManager.getLaunchIntentForPackage(packageName)
        val pending = launch?.let {
            PendingIntent.getActivity(this, NOTIFICATION_ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(request.model.title)
            .setContentText(progress?.phase ?: "モデル取得を準備中")
            .setProgress(100, progress?.let { (100.0 * it.received / it.total).toInt().coerceIn(0, 100) } ?: 0, progress == null)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .apply { pending?.let(::setContentIntent) }
            .build()
    }

    private companion object {
        const val CHANNEL = "lami_model_download"
        const val NOTIFICATION_ID = 27_451
    }
}
