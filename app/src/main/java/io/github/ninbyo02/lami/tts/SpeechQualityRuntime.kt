package io.github.ninbyo02.lami.tts

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.annotation.Keep
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipFile
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** No disk, recognizer or model initialization is performed by [currentSnapshot]. */
internal object SpeechQualityRuntime {
    const val ACTION_UPDATED = "io.github.ninbyo02.lami.SPEECH_QUALITY_UPDATED"
    @Volatile private var instance: Runtime? = null
    @Volatile var currentSnapshot: SpeechQualitySnapshot = SpeechQualitySnapshot.EMPTY
        private set

    internal class Runtime(val context: Context) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = SpeechQualityStore.production(context)
        val state = MutableStateFlow(SpeechQualityState())
        val active = AtomicInteger()
        val activities = AtomicInteger()
        private val refreshLock = Any()
        @Volatile var nextReplySnapshot = SpeechQualitySnapshot.EMPTY
            private set
        val wake = Channel<Unit>(Channel.CONFLATED)
        private val recordingFailures = AtomicInteger()
        val recorder = SpeechQualityRecorder(store, onSaved = { refresh() }, onFailure = {
            recordingFailures.incrementAndGet()
            state.value = state.value.copy(lastError = "検査記録を保存できませんでした。記録できなかった区間があります。")
        })
        @Volatile var supported = false

        init {
            scope.launch {
                for (ignored in wake) {
                    runCatching {
                        val live = !supported || !state.value.enabled || active.get() > 0 || activities.get() > 0
                        // Cancel native work before any optional bookkeeping.
                        if (live) SpeechQualityJobs.stop(context, cancelUserAudit = !supported || !state.value.enabled)
                        store.directory.mkdirs()
                        val data = "${Process.myPid()}\n${SystemClock.elapsedRealtime()}\n${activities.get()}\n${active.get()}"
                        val file = android.util.AtomicFile(store.directory.resolve("foreground"))
                        val output = file.startWrite()
                        try { output.write(data.toByteArray()); file.finishWrite(output) }
                        catch (failure: Throwable) { file.failWrite(output); throw failure }
                        if (!live) SpeechQualityJobs.schedule(context)
                    }.onFailure {
                        state.value = state.value.copy(lastError = "検査を待機しています。通常の会話は継続します。")
                    }
                }
            }
            scope.launch {
                SettingsPreferences(context).ttsVoiceModelIdFlow.collect { selected ->
                    supported = "supertonic3" in selected && "light5" in selected
                    store.update { it.supportedVoice = supported }
                    refresh(); wake.trySend(Unit)
                }
            }
            scope.launch { delay(2_000); refresh() }
        }

        fun refresh() = synchronized(refreshLock) {
            runCatching {
                val fingerprint = SpeechQualityFingerprint.load(context, store.directory)
                val updated = if (fingerprint != null) store.adoptFingerprint(fingerprint) else store.read()
                val prepared = SpeechQualitySnapshot(updated.fingerprint, updated.rules)
                nextReplySnapshot = prepared
                state.value = if (recordingFailures.get() == 0) updated else updated.copy(
                    lastError = "この起動中に保存できなかった検査記録があります（${recordingFailures.get()}回）。")
                if (active.get() == 0) currentSnapshot = prepared
            }.onFailure { state.value = state.value.copy(lastError = "音声モデルの準備を待っています。") }
        }

        fun priority(): AutoCloseable {
            active.incrementAndGet(); wake.trySend(Unit)
            return AutoCloseable {
                if (active.decrementAndGet() == 0) scope.launch { refresh() }
                wake.trySend(Unit)
            }
        }
    }

    fun initialize(context: Context): Runtime = synchronized(this) {
        instance ?: Runtime(context.applicationContext).also { instance = it }
    }

    fun runtime(context: Context): Runtime = initialize(context)
    fun prioritize(): AutoCloseable? = instance?.priority()

    fun begin(context: Context, modelId: String): SpeechQualityCapture? {
        if (modelId !in listOf(LamiSupertonicNpuBundle.CPU_MODEL_ID, LamiSupertonicNpuBundle.MODEL_ID)) return null
        val runtime = instance ?: return null
        val snapshot = runtime.nextReplySnapshot
        return runtime.recorder.capture(snapshot, runtime.state.value.enabled)
    }

    fun updated(context: Context) {
        context.sendBroadcast(Intent(ACTION_UPDATED).setPackage(context.packageName))
        instance?.scope?.launch { instance?.refresh() }
    }

    fun testRuntime(): Boolean = Build.FINGERPRINT.contains("robolectric", true) || runCatching {
        val thread = Class.forName("android.app.ActivityThread").getDeclaredMethod("currentActivityThread").invoke(null)
        val instrumentation = thread.javaClass.getDeclaredMethod("getInstrumentation").invoke(thread)
        instrumentation.javaClass.name.contains("test", true)
    }.getOrDefault(false)
}

internal class SpeechQualityCapture(
    val snapshot: SpeechQualitySnapshot,
    private val collect: Boolean,
    private val onComplete: (SpeechQualityCapture) -> Unit = {},
    private val onPart: ((Part) -> Unit)? = null,
    private val onFinished: ((Boolean) -> Unit)? = null,
) : ThreadContextElement<SpeechQualityCapture?>, AbstractCoroutineContextElement(Key) {
    internal data class Part(val source: String, val nativeText: String, val steps: Int, val cpu: Boolean,
        val pcm: ChatReplyPcm, val context: String, val ruleId: String?, val speechSpeed: Float? = null, val voiceSeed: Int? = null,
        val ruleIds: List<String>? = null)
    private val decisions = ConcurrentHashMap<String, SpeechQualityDecision>()
    private val parts = mutableListOf<Part>()
    val id: String = speechQualityHash(java.util.UUID.randomUUID().toString())
    private val finished = java.util.concurrent.atomic.AtomicBoolean()
    private var offered = 0
    @Volatile private var complete = false
    @Volatile private var drained = false
    @Volatile private var underruns = -1

    fun decision(text: String, baseline: String): SpeechQualityDecision? {
        val key = text + '\u0000' + baseline
        decisions[key]?.let { return it }
        return snapshot.decision(text, baseline)?.also { if (decisions.size < 64) decisions[key] = it }
    }

    fun cacheKey(text: String, baseline: String): String = decision(text, baseline)?.let { "$text#quality:${it.cacheSuffix}" } ?: text

    @Synchronized fun offer(source: String, baseline: String, steps: Int, cpu: Boolean, pcm: ChatReplyPcm) {
        if (!collect || source.isBlank() || ChatReplyPacing.isComma(source)) return
        val decision = decision(source, baseline)
        val context = "$id:$offered"
        val part = Part(source, decision?.nativeText ?: baseline, decision?.steps ?: steps,
            decision?.cpu ?: cpu, pcm, context, decision?.ids?.singleOrNull(), decision?.speed, decision?.seed, decision?.ids)
        offered++
        if (onPart != null) onPart.invoke(part) else parts += part
    }

    fun markComplete() { complete = true }
    fun playbackDrained(underruns: Int) { drained = true; this.underruns = underruns }
    fun finish() {
        if (!finished.compareAndSet(false, true)) return
        val valid = collect && complete && drained && underruns == 0
        onFinished?.invoke(valid)
        if (valid && onPart == null && parts.isNotEmpty()) onComplete(this)
    }
    @Synchronized fun offeredCount(): Int = offered
    @Synchronized fun selected(): List<Part> = parts.toList()
    override fun updateThreadContext(context: CoroutineContext): SpeechQualityCapture? = current.get().also { current.set(this) }
    override fun restoreThreadContext(context: CoroutineContext, oldState: SpeechQualityCapture?) { current.set(oldState) }

    companion object Key : CoroutineContext.Key<SpeechQualityCapture> {
        private val current = ThreadLocal<SpeechQualityCapture?>()
        fun current(): SpeechQualityCapture? = current.get()
    }
}

internal object SpeechQualityFingerprint {
    fun voiceDirectory(context: Context): File = context.filesDir.resolve("local_models/tts_audition/supertonic3/light5")
        .takeIf(File::isDirectory) ?: context.filesDir.resolve("supertonic3-light5")

    fun load(context: Context, storage: File): String? {
        val directory = voiceDirectory(context)
        val required = listOf("duration_predictor.int8.onnx", "text_encoder.int8.onnx", "vector_estimator.int8.onnx", "vocoder.int8.onnx", "tts.json", "voice.bin")
        if (required.any { !directory.resolve(it).isFile }) return null
        val files = directory.listFiles().orEmpty().filter { it.isFile && (it.name in required || it.name in listOf("unicode_indexer.bin", "manifest.json")) }.sortedBy(File::getName)
        val names = listOf("libsherpa-onnx-c-api.so", "libsherpa-onnx-jni.so", "libonnxruntime.so", "liblami_speech_phonemes.so")
        val native = names.map { File(context.applicationInfo.nativeLibraryDir, it) }.filter(File::isFile)
        val packed = if (native.size < names.size) ZipFile(context.applicationInfo.sourceDir) else null
        try {
            val entries = names.filter { name -> native.none { it.name == name } }.map { name ->
                val entry = Build.SUPPORTED_ABIS.asSequence().mapNotNull { abi -> packed?.getEntry("lib/$abi/$name") }.firstOrNull()
                checkNotNull(entry) { "Missing native speech runtime: $name" }
            }
            val allFiles = files + native
            val version = io.github.ninbyo02.lami.BuildConfig.SPEECH_QUALITY_FRONTEND_SHA
            val asrManifest = context.assets.open("speech_quality/asr/manifest.json").bufferedReader().use { it.readText() }
            val stamp = "${SpeechQualityPolicy.REVISION}:$version:${speechQualityHash(asrManifest)}:" +
                allFiles.joinToString { "${it.name}:${it.length()}:${it.lastModified()}" } + entries.joinToString { "${it.name}:${it.size}:${it.crc}" }
            storage.mkdirs()
            return RandomAccessFile(storage.resolve("model.lock"), "rw").use { lock -> lock.channel.lock().use withLock@ {
                val cache = storage.resolve("model-fingerprint")
                if (cache.isFile) {
                    val lines = cache.readLines()
                    if (lines.size == 2 && lines[0] == stamp && lines[1].matches(Regex("[a-f0-9]{64}"))) return@withLock lines[1]
                }
                val digest = MessageDigest.getInstance("SHA-256"); digest.update("${SpeechQualityPolicy.REVISION}:$version:$asrManifest".toByteArray())
                for (file in allFiles) file.inputStream().use { input ->
                    digest.update(file.name.toByteArray()); val bytes = ByteArray(256 * 1024)
                    while (true) { val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
                }
                for (entry in entries) packed!!.getInputStream(entry).use { input ->
                    digest.update(entry.name.substringAfterLast('/').toByteArray()); val bytes = ByteArray(256 * 1024)
                    while (true) { val count = input.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                cache.writeText("$stamp\n$hash\n"); hash
            } }
        } finally { packed?.close() }
    }
}

/** Initializes only cheap lifecycle hooks; model/DB work is dispatched to IO. */
class SpeechQualityInitProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val app = context?.applicationContext as? Application ?: return false
        if (SpeechQualityRuntime.testRuntime()) return true
        val runtime = SpeechQualityRuntime.initialize(app)
        app.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) { runtime.scope.launch { runtime.refresh() } }
        }, IntentFilter(SpeechQualityRuntime.ACTION_UPDATED), Context.RECEIVER_NOT_EXPORTED)
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) { runtime.activities.incrementAndGet(); runtime.wake.trySend(Unit) }
            override fun onActivityStopped(activity: Activity) { runtime.activities.decrementAndGet(); runtime.wake.trySend(Unit) }
            override fun onActivityResumed(activity: Activity) { runtime.scope.launch { runtime.refresh() } }
            override fun onActivityCreated(activity: Activity, state: Bundle?) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivitySaveInstanceState(activity: Activity, state: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
        return true
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
}
