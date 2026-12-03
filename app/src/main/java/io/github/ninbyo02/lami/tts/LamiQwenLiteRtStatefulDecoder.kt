package io.github.ninbyo02.lami.tts

import android.os.Build
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

/**
 * Isolated static-eight FP32 GPU waveform decoder with resident state.
 *
 * The dedicated owner thread creates, runs, resets and destroys the LiteRT
 * context. Caller interruption is restored after the in-flight native operation
 * finishes; cancellation cannot leave an unobserved dispatch racing close/reset.
 */
internal class LamiQwenLiteRtStatefulDecoder(
    model: File,
    runtimeDirectory: File,
    ropeCos: File,
    ropeSin: File,
    cacheDirectory: File? = null,
    diagnosticCacheLogging: Boolean = false,
) : Closeable {
    data class CacheSnapshot(val directory: String, val key: String, val files: Int,
        val totalBytes: Long, val compiledProgramBytes: Long)
    private data class PreparedCache(val directory: File, val key: String)
    private var preparedCache: PreparedCache? = null
    private var cacheBeforeOpen: CacheSnapshot? = null
    private var cacheAfterOpen: CacheSnapshot? = null
    @Volatile var cacheFallbackReason: String? = null
        private set
    @Volatile var cacheObservationFailure: String? = null
        private set
    val programCacheEvidence: String
        get() = (if (preparedCache == null) "program_cache=disabled" else
            "program_cache=requested; cache_hit=unobserved; before=" + cacheBeforeOpen +
                "; after_open=" + cacheAfterOpen) +
            "; cache_fallback_reason=" + cacheFallbackReason +
            "; cache_observation_failure=" + cacheObservationFailure

    /** File presence is availability evidence, not proof that the delegate used it. */
    @Synchronized
    fun cacheSnapshot(): CacheSnapshot? = observeCache()

    private fun observeCache(): CacheSnapshot? {
        val cache = preparedCache ?: return null
        return try {
            snapshot(cache)
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            cacheObservationFailure = cacheFailure("snapshot", failure)
            null
        }
    }

    @Volatile private var ownerThread: Thread? = null
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "qwen-stateful-waveform-gpu").also { ownerThread = it }
    }
    // Accessed only by the owner thread.
    private var handle = 0L
    // Public operations serialize submission, allowing at most one queued call.
    private var closed = false
    val hardwareEvidence: String

    init {
        hardwareEvidence = try {
            val verificationStarted = System.nanoTime()
            require(runtimeDirectory.resolve("libLiteRt.so").isFile) { "Missing pinned LiteRT GPU runtime" }
            verify(model, MODEL_BYTES, MODEL_SHA256)
            val cosine = table(ropeCos, COS_SHA256)
            val sine = table(ropeSin, SIN_SHA256)
            if (cacheDirectory != null) {
                // Model/runtime integrity failures remain fatal. Only optional
                // cache metadata and filesystem work may disable the cache.
                verifyCacheRuntime(runtimeDirectory)
                preparedCache = try {
                    prepareCache(cacheDirectory).also { cacheBeforeOpen = snapshot(it) }
                } catch (failure: Exception) {
                    if (failure is CancellationException) throw failure
                    cacheFallbackReason = cacheFailure("prepare", failure)
                    null
                }
            }
            val verificationMs = (System.nanoTime() - verificationStarted) / 1_000_000
            onOwner {
                System.loadLibrary("lami_qwen_litert_stateful_decoder")
                val modelPath = model.canonicalPath.encodeToByteArray()
                val runtimePath = runtimeDirectory.canonicalPath.encodeToByteArray()
                val openUncachedGpu = {
                    openNative(modelPath, runtimePath, cosine, sine, diagnosticCacheLogging)
                }
                val cache = preparedCache
                handle = if (cache == null) {
                    openUncachedGpu()
                } else {
                    try {
                        openCachedNative(modelPath, runtimePath, cosine, sine,
                            cache.directory.path.encodeToByteArray(), cache.key.encodeToByteArray(),
                            diagnosticCacheLogging)
                    } catch (failure: IllegalStateException) {
                        // These exact errors originate before native model
                        // creation. All GPU/model/delegation errors propagate.
                        if (failure is CancellationException || failure.message !in CACHE_OPEN_ERRORS) throw failure
                        preparedCache = null
                        cacheFallbackReason = cacheFailure("native_open", failure)
                        openUncachedGpu()
                    }
                }
                check(handle != 0L) { "Stateful waveform decoder failed to open" }
                try {
                    cacheAfterOpen = observeCache()
                    hardwareEvidenceNative(handle) + "; model_sha256=" + MODEL_SHA256 +
                        "; artifact_verify_ms=" + verificationMs +
                        "; cache_fallback_reason=" + cacheFallbackReason +
                        "; cache_observation_failure=" + cacheObservationFailure +
                        "; dedicated owner thread; exact pinned FP32 rotary tables"
                } catch (error: Throwable) {
                    closeNative(handle)
                    handle = 0L
                    throw error
                }
            }
        } catch (error: Throwable) {
            executor.shutdown()
            throw error
        }
    }

    /** Selects immutable all-zero K/V, convolution-history and overlap states. */
    @Synchronized
    fun reset() {
        check(!closed) { "Stateful waveform decoder is closed" }
        onOwner { resetNative(openHandle()) }
    }

    /**
     * Codes are book-major [16, realFrames]. Only the final chunk may contain
     * fewer than eight frames; it is right-padded with valid codes and its PCM
     * suffix is discarded. Native state then requires reset before reuse.
     */
    @Synchronized
    fun append(codes: LongArray, finalChunk: Boolean = false): FloatArray {
        check(!closed) { "Stateful waveform decoder is closed" }
        require(codes.size % CODEBOOKS == 0)
        val frames = codes.size / CODEBOOKS
        require(frames in 1..FRAMES && (finalChunk || frames == FRAMES)) {
            "Expected eight frames or a final one-to-eight-frame chunk"
        }
        val snapshot = codes.copyOf()
        return onOwner {
            appendNative(openHandle(), snapshot, frames, finalChunk).also { pcm ->
                check(pcm.size == frames * SAMPLES_PER_FRAME && pcm.all { it.isFinite() && it in -1f..1f }) {
                    "Invalid stateful waveform output"
                }
            }
        }
    }

    @Synchronized
    fun finish(): FloatArray {
        check(!closed) { "Stateful waveform decoder is closed" }
        onOwner { finishNative(openHandle()) }
        return FloatArray(0)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        try {
            onOwner {
                if (handle != 0L) {
                    try { closeNative(handle) } finally { handle = 0L }
                }
            }
        } finally {
            closed = true
            executor.shutdown()
        }
    }

    private fun openHandle(): Long = handle.also {
        check(Thread.currentThread() === ownerThread && it != 0L) { "Invalid stateful waveform owner or handle" }
    }

    private fun <T> onOwner(action: () -> T): T {
        if (Thread.currentThread() === ownerThread) return action()
        val future = executor.submit<T> { action() }
        var interrupted = false
        try {
            while (true) {
                try {
                    return future.get()
                } catch (_: InterruptedException) {
                    // A GPU invocation cannot safely be aborted. Drain it
                    // before permitting another append, reset or close.
                    interrupted = true
                } catch (error: ExecutionException) {
                    throw (error.cause ?: error)
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    private external fun openNative(model: ByteArray, runtime: ByteArray, cosine: FloatArray, sine: FloatArray,
        diagnosticLogging: Boolean): Long
    private external fun openCachedNative(model: ByteArray, runtime: ByteArray, cosine: FloatArray, sine: FloatArray,
        cacheDirectory: ByteArray, cacheKey: ByteArray, diagnosticLogging: Boolean): Long
    private external fun hardwareEvidenceNative(handle: Long): String
    private external fun resetNative(handle: Long)
    private external fun finishNative(handle: Long)
    private external fun appendNative(handle: Long, codes: LongArray, frames: Int, finalChunk: Boolean): FloatArray
    private external fun closeNative(handle: Long)

    private companion object {
        const val CODEBOOKS = 16
        const val FRAMES = 8
        const val SAMPLES_PER_FRAME = 1920
        const val MODEL_BYTES = 456295128L
        const val MODEL_SHA256 = "5c6c1c84805902b6c33f97259f9c8479fc3a79fb38117e1131223cf594d252dc"
        const val COS_SHA256 = "00b9bab732d907ca6a87b99d2ed514ca29e60de748071f2950a175df8de456d8"
        const val SIN_SHA256 = "a50ce779fe749ebb5e5f3972efdb1e4758cdb634ceaca229dc43fc4528a9ae13"

        private const val RUNTIME_SHA256 = "e5b7e3413a8b428b1a1b669f368cf613058868bc7b63e10d0b9c2e6ba55c97d8"
        private const val ACCELERATOR_SHA256 = "c200369269a3994b646a8d0ac56ff29127c6ce742abcfd345a7d478eab3b6c6d"
        private const val COMPILED_SUFFIX = "_mldrift_compiled_cache.bin"

        private val CACHE_OPEN_ERRORS = setOf(
            "Cache key without directory",
            "Invalid stateful GPU cache directory or key",
            "Cannot open stateful GPU cache lock",
            "Stateful GPU program cache is already in use",
        )

        private fun cacheFailure(stage: String, failure: Exception): String =
            "$stage:${failure.javaClass.simpleName}:" +
                failure.message.orEmpty().replace('\n', ' ').replace('\r', ' ').take(240)

        private fun verifyCacheRuntime(runtime: File) {
            verify(runtime.resolve("libLiteRt.so"), 5629696L, RUNTIME_SHA256)
            verify(runtime.resolve("libLiteRtClGlAccelerator.so"), 3253032L, ACCELERATOR_SHA256)
        }

        private fun prepareCache(rootDirectory: File): PreparedCache {
            val identity = buildList {
                add("qwen-waveform-stateful8-opencl-fp32-compiled-programs-v1")
                add(MODEL_SHA256)
                add(COS_SHA256)
                add(SIN_SHA256)
                add(RUNTIME_SHA256)
                add(ACCELERATOR_SHA256)
                add("precision=2;cache_only_compiled_programs=true;serialize_external_tensors=false")
                add(Build.FINGERPRINT)
                add(Build.SOC_MODEL)
                add(Build.HARDWARE)
                add(Build.VERSION.SDK_INT.toString())
                add(Build.VERSION.SECURITY_PATCH)
                addAll(Build.SUPPORTED_ABIS)
                for (partition in Build.getFingerprintedPartitions().sortedBy { it.name }) {
                    add("${partition.name}=${partition.fingerprint}")
                }
            }.joinToString("\n").encodeToByteArray()
            val key = MessageDigest.getInstance("SHA-256").digest(identity)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val root = rootDirectory.absoluteFile
            require(root.canonicalFile == root && (root.mkdirs() || root.isDirectory)) {
                "Expected a canonical app-private waveform cache root"
            }
            // A new model/runtime/device identity gets its own namespace.
            val directory = root.resolve(key)
            require(directory.canonicalFile == directory && (directory.mkdirs() || directory.isDirectory)) {
                "Cannot create app-private waveform program cache"
            }
            require(directory.path.none { it == '\n' || it == '\r' || it == '"' || it == '\\' })
            return PreparedCache(directory, key)
        }

        private fun snapshot(cache: PreparedCache): CacheSnapshot {
            val files = checkNotNull(cache.directory.listFiles()) { "Cannot inspect waveform program cache" }
                .filter { it.name != ".lock" }
            files.forEach {
                require(it.canonicalFile == it && it.isFile) { "Unexpected waveform program cache entry" }
            }
            return CacheSnapshot(cache.directory.path, cache.key, files.size, files.sumOf { it.length() },
                files.filter { it.name.endsWith(COMPILED_SUFFIX) }.sumOf { it.length() })
        }

        fun digest(file: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().buffered().use { stream ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }

        fun verify(file: File, bytes: Long, expected: String) {
            require(file.isFile && file.length() == bytes && digest(file) == expected) {
                "Pinned stateful waveform artifact mismatch: ${file.name}"
            }
        }

        fun table(file: File, expected: String): FloatArray {
            verify(file, 128L * 64 * 4, expected)
            val bytes = file.readBytes()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xff) }
            require(hash == expected)
            return FloatArray(128 * 64).also {
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it)
                require(it.all(Float::isFinite))
            }
        }
    }
}
