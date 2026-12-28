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
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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
import kotlinx.coroutines.flow.update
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
            state.update { it.copy(lastError = "検査記録を保存できませんでした。記録できなかった区間があります。") }
        }, isCurrent = { state.value.recordingGeneration == it })
        @Volatile var supported = false

        init {
            scope.launch {
                for (ignored in wake) {
                    runCatching {
                        val qualityState = state.value
                        val live = !supported || !qualityState.enabled || active.get() > 0 || activities.get() > 0
                        // An unreadable store pauses the checker without clearing a saved audit request.
                        if (live) SpeechQualityJobs.stop(
                            context,
                            cancelUserAudit = !qualityState.readFailed && (!supported || !qualityState.enabled),
                        )
                        store.directory.mkdirs()
                        val data = "${Process.myPid()}\n${SystemClock.elapsedRealtime()}\n${activities.get()}\n${active.get()}"
                        val file = android.util.AtomicFile(store.directory.resolve("foreground"))
                        val output = file.startWrite()
                        try { output.write(data.toByteArray()); file.finishWrite(output) }
                        catch (failure: Throwable) { file.failWrite(output); throw failure }
                        if (!live) SpeechQualityJobs.schedule(context)
                    }.onFailure {
                        state.update { it.copy(lastError = "検査を待機しています。通常の会話は継続します。") }
                    }
                }
            }
            scope.launch {
                SettingsPreferences(context).ttsVoiceModelIdFlow.collect { selected ->
                    supported = selected.isSupertonicLight5Voice()
                    store.updateIfReadable { it.supportedVoice = supported }
                    refresh(); wake.trySend(Unit)
                }
            }
            scope.launch { delay(2_000); refresh() }
        }

        fun refresh() = synchronized(refreshLock) {
            runCatching {
                val fingerprint = SpeechQualityFingerprint.load(context, store.directory)
                val updated = if (fingerprint != null) store.adoptFingerprint(fingerprint) else store.readWithRetention()
                val prepared = SpeechQualitySnapshot(updated.fingerprint, updated.rules)
                nextReplySnapshot = prepared
                state.value = if (recordingFailures.get() == 0) updated else updated.copy(
                    lastError = "この起動中に保存できなかった検査記録があります（${recordingFailures.get()}回）。")
                if (active.get() == 0) currentSnapshot = prepared
            }.onFailure { failure ->
                if (failure is SpeechQualityStateReadException) {
                    nextReplySnapshot = SpeechQualitySnapshot.EMPTY
                    if (active.get() == 0) currentSnapshot = SpeechQualitySnapshot.EMPTY
                    state.value = failure.disabledState()
                } else {
                    state.value = state.value.copy(lastError = "音声モデルの準備を待っています。")
                }
            }
        }

        fun setCollectionEnabled(enabled: Boolean) = synchronized(refreshLock) {
            state.value = store.setCollectionEnabled(enabled)
            if (!enabled) SpeechQualityJobs.stop(context)
            wake.trySend(Unit)
        }

        fun clearPending() = synchronized(refreshLock) {
            SpeechQualityJobs.stop(context)
            state.value = store.clearPending()
        }

        // Closeable keeps this app-owned lease off D8's AutoCloseable dispatcher.
        fun priority(): Closeable {
            active.incrementAndGet()
            wake.trySend(Unit)
            val released = AtomicBoolean()
            return Closeable {
                if (released.compareAndSet(false, true)) {
                    if (active.decrementAndGet() == 0) scope.launch { refresh() }
                    wake.trySend(Unit)
                }
            }
        }

        fun begin(modelId: String): SpeechQualityCapture? {
            if (!modelId.isSupertonicLight5Voice()) return null
            return recorder.capture(nextReplySnapshot, state.value.recordingGeneration)
        }
    }

    fun initialize(context: Context): Runtime = synchronized(this) {
        instance ?: Runtime(context.applicationContext).also { instance = it }
    }

    fun runtime(context: Context): Runtime = initialize(context)
    fun prioritize(): Closeable? = instance?.priority()

    fun chatPronunciationSnapshot(): SpeechQualitySnapshot? = currentSnapshot.takeIf { instance?.supported == true }

    fun begin(context: Context, modelId: String): SpeechQualityCapture? = instance?.begin(modelId)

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
    private val collectionAllowed: () -> Boolean = { true },
    private val onFinished: ((Boolean) -> Unit)? = null,
) : ThreadContextElement<SpeechQualityCapture?>, AbstractCoroutineContextElement(Key) {
    internal data class Part(val source: String, val nativeText: String, val steps: Int, val cpu: Boolean,
        val pcm: ChatReplyPcm?, val context: String, val ruleId: String?, val speechSpeed: Float? = null, val voiceSeed: Int? = null,
        val ruleIds: List<String>? = null, val comparisonProfile: SpeechQualityProfile? = null,
        val generalizedRuleIds: List<String>? = null, val originalContext: String? = null)
    private val decisions = ConcurrentHashMap<String, SpeechQualityDecision>()
    private val parts = mutableListOf<Part>()
    private val originals = ConcurrentHashMap<String, java.util.concurrent.ConcurrentLinkedQueue<String>>()
    val id: String = speechQualityHash(java.util.UUID.randomUUID().toString())
    private val finished = java.util.concurrent.atomic.AtomicBoolean()
    private var offered = 0
    @Volatile private var complete = false
    @Volatile private var drained = false
    @Volatile private var underruns = -1
    val collecting: Boolean get() = collect && collectionAllowed()

    fun decision(text: String, baseline: String): SpeechQualityDecision? {
        val key = text + '\u0000' + baseline
        decisions[key]?.let { return it }
        return snapshot.decision(text, baseline)?.also { if (decisions.size < 64) decisions[key] = it }
    }

    fun cacheKey(text: String, baseline: String): String = decision(text, baseline)?.let { "$text#quality:${it.cacheSuffix}" } ?: text

    fun rememberSource(original: String, phrases: List<String>) {
        if (!collecting || original.length > 512 || originals.size >= 64) return
        for (phrase in phrases) if (phrase.isNotBlank() && !ChatReplyPacing.isComma(phrase))
            originals.getOrPut(phrase) { java.util.concurrent.ConcurrentLinkedQueue() }.apply { if (size < 8) add(original) }
    }

    @Synchronized fun offer(source: String, baseline: String, steps: Int, cpu: Boolean, pcm: ChatReplyPcm?,
        comparisonProfile: SpeechQualityProfile? = null) {
        if (!collecting || source.isBlank() || ChatReplyPacing.isComma(source)) return
        val decision = decision(source, baseline)
        val context = "$id:$offered"
        val part = Part(source, decision?.nativeText ?: baseline, decision?.steps ?: steps,
            decision?.cpu ?: cpu, pcm, context, decision?.ids?.singleOrNull(), decision?.speed, decision?.seed, decision?.ids,
            comparisonProfile.takeIf { decision?.generalized == true }, decision?.ids?.takeIf { decision.generalized }, originals[source]?.poll())
        offered++
        if (onPart != null) onPart.invoke(part) else parts += part
    }

    fun markComplete() { complete = true }
    fun playbackDrained(underruns: Int) { drained = true; this.underruns = underruns }
    fun finish() {
        if (!finished.compareAndSet(false, true)) return
        val valid = collecting && complete && drained && underruns == 0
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

/** A long streaming phrase loses its PCM, not its pending text or its missing-audio count. */
internal class SpeechQualityStreamSamples(
    private val limit: Int = SpeechQualityPolicy.MAX_CLIP_FRAMES,
    private val capture: SpeechQualityCapture? = SpeechQualityCapture.current(),
) {
    private val parts = mutableListOf<FloatArray>()
    private var frames = 0
    private var overflow = false
    fun add(samples: FloatArray) {
        if (overflow) return
        if (capture?.collecting == false || samples.size > limit - frames) { parts.clear(); overflow = true; return }
        parts += samples.copyOf(); frames += samples.size
    }
    fun finish(): ChatReplyPcm? =
        if (overflow || frames == 0 || capture?.collecting == false) null else ChatReplyPcm.recorded(parts)
}

internal object SpeechQualityFingerprint {
    fun voiceDirectory(context: Context): File = context.filesDir.resolve("local_models/tts_audition/supertonic3/light5")
        .takeIf(File::isDirectory) ?: context.filesDir.resolve("supertonic3-light5")

    // This compatibility edge is restricted to one audited generation source revision.
    // Evaluator-only changes keep its epoch; future synthesis changes cannot inherit it.
    private const val LEGACY_FRONTEND = "4a269624276941ce40fc21357c221d734ce82fc8b010f866112d8f19c1457610"
    private const val COMPATIBLE_GENERATION = "8554f479c61d7a267d6133d160d1e19ff135e7d43bac4ddb7f108c624d729acf"

    fun load(context: Context, storage: File): String? {
        val signature = signature(context, storage, legacy = false) ?: return null
        val store = SpeechQualityStore(storage)
        val previous = store.readRequired()
        val legacy = if (previous.generationSignature.isBlank() && previous.fingerprint.isNotBlank() &&
            io.github.ninbyo02.lami.BuildConfig.SPEECH_QUALITY_FRONTEND_SHA == COMPATIBLE_GENERATION)
            signature(context, storage, legacy = true) else null
        val evaluator = evaluatorSignature(context, storage)
        if (previous.generationSignature == signature && previous.evaluationSignature == evaluator && previous.fingerprint.isNotBlank())
            return previous.fingerprint
        return store.adoptGeneration(signature, legacy, evaluator)
    }

    private fun evaluatorSignature(context: Context, storage: File): String {
        val name = "liblami_speech_phonemes.so"
        val native = File(context.applicationInfo.nativeLibraryDir, name)
        val packed = if (native.isFile) null else ZipFile(context.applicationInfo.sourceDir)
        try {
            val entry = if (native.isFile) null else Build.SUPPORTED_ABIS.asSequence()
                .mapNotNull { packed!!.getEntry("lib/$it/$name") }.firstOrNull()
            val version = io.github.ninbyo02.lami.BuildConfig.SPEECH_QUALITY_EVALUATOR_SHA
            val stamp = "$version:" + if (native.isFile) "${native.length()}:${native.lastModified()}" else "${entry?.size}:${entry?.crc}"
            return RandomAccessFile(storage.resolve("evaluation.lock"), "rw").use { lock -> lock.channel.lock().use withEvaluationLock@ {
                val cache = storage.resolve("evaluation-fingerprint")
                if (cache.isFile) {
                    val rows = cache.readLines()
                    if (rows.size == 2 && rows[0] == stamp && rows[1].matches(Regex("[a-f0-9]{64}"))) return@withEvaluationLock rows[1]
                }
                val digest = MessageDigest.getInstance("SHA-256"); digest.update(version.toByteArray())
                val input = if (native.isFile) native.inputStream() else packed!!.getInputStream(checkNotNull(entry))
                input.use { stream -> val bytes = ByteArray(256 * 1024)
                    while (true) { val count = stream.read(bytes); if (count < 0) break; digest.update(bytes, 0, count) }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                cache.writeText("$stamp\n$hash\n"); hash
            } }
        } finally { packed?.close() }
    }

    private fun signature(context: Context, storage: File, legacy: Boolean): String? {
        val directory = voiceDirectory(context)
        val required = listOf("duration_predictor.int8.onnx", "text_encoder.int8.onnx", "vector_estimator.int8.onnx", "vocoder.int8.onnx", "tts.json", "voice.bin")
        if (required.any { !directory.resolve(it).isFile }) return null
        val files = directory.listFiles().orEmpty().filter { it.isFile && (it.name in required || it.name in listOf("unicode_indexer.bin", "manifest.json")) }.sortedBy(File::getName)
        val names = listOf("libsherpa-onnx-c-api.so", "libsherpa-onnx-jni.so", "libonnxruntime.so") +
            if (legacy) listOf("liblami_speech_phonemes.so") else emptyList()
        val native = names.map { File(context.applicationInfo.nativeLibraryDir, it) }.filter(File::isFile)
        val packed = if (native.size < names.size) ZipFile(context.applicationInfo.sourceDir) else null
        try {
            val entries = names.filter { name -> native.none { it.name == name } }.map { name ->
                val entry = Build.SUPPORTED_ABIS.asSequence().mapNotNull { abi -> packed?.getEntry("lib/$abi/$name") }.firstOrNull()
                checkNotNull(entry) { "Missing native speech runtime: $name" }
            }
            val allFiles = files + native
            val version = if (legacy) LEGACY_FRONTEND else io.github.ninbyo02.lami.BuildConfig.SPEECH_QUALITY_FRONTEND_SHA
            val asrManifest = if (legacy) context.assets.open("speech_quality/asr/manifest.json").bufferedReader().use { it.readText() } else ""
            val prefix = if (legacy) "1:$version:$asrManifest" else "render-v1:$version"
            val stamp = "$prefix:" +
                allFiles.joinToString { "${it.name}:${it.length()}:${it.lastModified()}" } + entries.joinToString { "${it.name}:${it.size}:${it.crc}" }
            storage.mkdirs()
            return RandomAccessFile(storage.resolve("model.lock"), "rw").use { lock -> lock.channel.lock().use withLock@ {
                val cache = storage.resolve(if (legacy) "legacy-fingerprint" else "render-fingerprint")
                if (cache.isFile) {
                    val lines = cache.readLines()
                    if (lines.size == 2 && lines[0] == stamp && lines[1].matches(Regex("[a-f0-9]{64}"))) return@withLock lines[1]
                }
                val digest = MessageDigest.getInstance("SHA-256"); digest.update(prefix.toByteArray())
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
        runtime.scope.launch {
            runCatching { SpeechQualityJobs.scheduleRetention(app) }
                .onFailure { android.util.Log.w("LamiSpeechQuality", "retention_schedule_deferred", it) }
        }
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
