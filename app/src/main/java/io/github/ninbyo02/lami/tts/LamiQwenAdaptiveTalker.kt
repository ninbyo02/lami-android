package io.github.ninbyo02.lami.tts

import android.util.Log
import org.json.JSONObject

/** Native owned KV, audited slot updates, and lossless 64 -> 128 -> 256 growth. */
internal class LamiQwenAdaptiveTalker private constructor(
    paths: List<String>, cosine: List<FloatArray>, sine: List<FloatArray>,
    injected: NativeApi? = null,
) : LamiQwenCodeStage {
    internal interface NativeApi {
        fun open(path: ByteArray, threads: Int, cacheMode: Int): Long
        fun capacity(handle: Long): Int
        fun reset(handle: Long)
        fun step(handle: Long, input: FloatArray, cos: FloatArray, sin: FloatArray, position: Int): FloatArray
        fun savePrefix(handle: Long, length: Int)
        fun restorePrefix(handle: Long)
        fun growFrom(destination: Long, source: Long)
        fun close(handle: Long)
    }
    internal data class PrefillReuse(val frames: Int, val hidden: FloatArray)
    private val api = injected ?: object : NativeApi {
        override fun open(path: ByteArray, threads: Int, cacheMode: Int) = openNative(path, threads, cacheMode)
        override fun capacity(handle: Long) = capacityNative(handle)
        override fun reset(handle: Long) = resetNative(handle)
        override fun step(handle: Long, input: FloatArray, cos: FloatArray, sin: FloatArray, position: Int) =
            stepNative(handle, input, cos, sin, position)
        override fun savePrefix(handle: Long, length: Int) = savePrefixNative(handle, length)
        override fun restorePrefix(handle: Long) = restorePrefixNative(handle)
        override fun growFrom(destination: Long, source: Long) = growFromNative(destination, source)
        override fun close(handle: Long) = closeNative(handle)
    }
    private val cosine = cosine.map(FloatArray::copyOf)
    private val sine = sine.map(FloatArray::copyOf)
    private val handles = mutableListOf<Long>()
    private var active = 0
    private var nextPosition = 0
    private var closed = false
    private var pendingKey: List<IntArray>? = null
    private var cachedKey: List<IntArray>? = null
    private var cachedHidden: FloatArray? = null
    internal var prefixHits = 0
        private set
    internal var cacheGrowths = 0
        private set

    init {
        require(paths.size == CAPACITIES.size)
        require(this.cosine.size >= 256 && this.sine.size >= 256)
        require((this.cosine + this.sine).all { row -> row.size == 128 && row.all(Float::isFinite) })
        try {
            for ((index, path) in paths.withIndex()) {
                val handle = api.open(path.encodeToByteArray(), 2, 1)
                check(handle != 0L) { "Native Talker initialization failed" }
                handles += handle
                require(api.capacity(handle) == CAPACITIES[index]) { "Unexpected native Talker capacity" }
            }
        } catch (failure: Throwable) {
            handles.asReversed().forEach { runCatching { api.close(it) }.exceptionOrNull()?.let(failure::addSuppressed) }
            handles.clear()
            closed = true
            throw failure
        }
    }

    @Synchronized
    override fun reset() {
        checkOpen()
        api.reset(handles[0])
        active = 0
        nextPosition = 0
        pendingKey = null
    }

    /** Session-local graph/RoPE identity is immutable; every prefix float bit must also match. */
    @Synchronized
    fun preparePrefill(prefill: List<FloatArray>): PrefillReuse? {
        checkOpen()
        check(nextPosition == 0 && active == 0) { "Reset Talker before preparing a phrase" }
        require(prefill.all { it.size == 1024 && it.all(Float::isFinite) })
        pendingKey = prefill.takeIf { it.size >= PREFIX_LENGTH }?.take(PREFIX_LENGTH)
            ?.map { row -> IntArray(row.size) { row[it].toRawBits() } }
        val key = pendingKey ?: return null
        val saved = cachedKey ?: return null
        if (!key.indices.all { key[it].contentEquals(saved[it]) }) return null
        api.restorePrefix(handles[0])
        nextPosition = PREFIX_LENGTH
        prefixHits++
        return PrefillReuse(PREFIX_LENGTH, checkNotNull(cachedHidden).copyOf())
    }

    override suspend fun step(hidden: FloatArray, position: Int, checkActive: suspend () -> Unit): FloatArray {
        checkActive()
        val output = synchronized(this) {
            checkOpen()
            require(hidden.size == 1024 && hidden.all(Float::isFinite))
            require(position == nextPosition && position in 0 until 256) { "Invalid Talker sequence position" }
            if (position >= CAPACITIES[active]) {
                val next = active + 1
                check(next < handles.size)
                api.growFrom(handles[next], handles[active])
                active = next
                cacheGrowths++
            }
            val value = api.step(handles[active], hidden, cosine[position], sine[position], position)
            require(value.size == 1024 && value.all(Float::isFinite))
            if (position == PREFIX_LENGTH - 1 && pendingKey != null) {
                val savedHidden = value.copyOf()
                api.savePrefix(handles[0], PREFIX_LENGTH)
                cachedHidden = savedHidden
                cachedKey = pendingKey
            }
            nextPosition++
            value
        }
        checkActive()
        return output
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        handles.asReversed().forEach { handle ->
            try { api.close(handle) } catch (cause: Throwable) {
                if (failure == null) failure = cause else failure?.addSuppressed(cause)
            }
        }
        handles.clear()
        pendingKey = null
        cachedKey = null
        cachedHidden = null
        failure?.let { throw it }
    }
    private fun checkOpen() = check(!closed) { "Native Talker is closed" }

    private external fun openNative(path: ByteArray, threads: Int, cacheMode: Int): Long
    private external fun capacityNative(handle: Long): Int
    private external fun resetNative(handle: Long)
    private external fun stepNative(
        handle: Long, input: FloatArray, cosine: FloatArray, sine: FloatArray, position: Int,
    ): FloatArray
    private external fun savePrefixNative(handle: Long, length: Int)
    private external fun restorePrefixNative(handle: Long)
    private external fun growFromNative(destination: Long, source: Long)
    private external fun closeNative(handle: Long)

    companion object {
        private const val PREFIX_LENGTH = 9
        private val CAPACITIES = intArrayOf(64, 128, 256)
        private val library by lazy { System.loadLibrary("lami_qwen_talker") }
        fun isAvailable(): Boolean = try { library; true } catch (_: LinkageError) { false }

        fun open(assets: LamiQwenRealtimeAssets, manifest: JSONObject): LamiQwenAdaptiveTalker {
            library
            fun rotary(name: String): List<FloatArray> {
                val rows = manifest.getJSONArray(name)
                return List(256) { row ->
                    val values = rows.getJSONArray(row)
                    FloatArray(128) { column -> values.getDouble(column).toFloat() }
                }
            }
            return LamiQwenAdaptiveTalker(assets.talkers.map { it.path }, rotary("rope_cos"), rotary("rope_sin"))
                .also { Log.i("LamiQwenTts", "qwen_adaptive_talker capacities=64,128,256 threads=2 cache_mode=slot") }
        }

        internal fun forTesting(api: NativeApi): LamiQwenAdaptiveTalker = LamiQwenAdaptiveTalker(
            listOf("64", "128", "256"), List(256) { FloatArray(128) { 1f } },
            List(256) { FloatArray(128) }, api,
        )
    }
}
