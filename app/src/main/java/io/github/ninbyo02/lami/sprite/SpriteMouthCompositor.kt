package io.github.ninbyo02.lami.sprite

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import io.github.ninbyo02.lami.data.BoxPosition
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.boxesWithInternalIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val DEFAULT_CACHE_BYTES = 8L * 1024 * 1024

internal data class SpriteMouthFrameKey(val baseIndex: Int, val mouthIndex: Int)

internal class SpriteMouthCompositor private constructor(
    private val sheet: Bitmap,
    private val normalBoxes: List<BoxPosition>,
    private val mouthBoxes: List<BoxPosition>,
) {
    val frameCount: Int get() = normalBoxes.size

    fun normalOrigin(index: Int): IntOffset? =
        normalBoxes.getOrNull(index)?.let { IntOffset(it.x, it.y) }

    fun byteCount(index: Int): Long =
        normalBoxes.getOrNull(index)?.let { it.width.toLong() * it.height * 4L } ?: 0L

    /** Compose at the original pixel resolution, including replacement of transparent pixels. */
    fun compose(key: SpriteMouthFrameKey, maxBytes: Long = DEFAULT_CACHE_BYTES): Bitmap? {
        if (byteCount(key.baseIndex) !in 1..maxBytes) return null
        val normal = normalBoxes.getOrNull(key.baseIndex) ?: return null
        val targetMouth = mouthBoxes.getOrNull(key.baseIndex) ?: return null
        val sourceMouth = mouthBoxes.getOrNull(key.mouthIndex) ?: return null
        val result = Bitmap.createBitmap(
            normal.width,
            normal.height,
            Bitmap.Config.ARGB_8888,
            true,
            sheet.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB),
        )
        try {
            val canvas = Canvas(result)
            val paint = Paint().apply {
                isFilterBitmap = false
                xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC)
            }
            canvas.drawBitmap(sheet, normal.toRect(), Rect(0, 0, normal.width, normal.height), paint)
            canvas.drawBitmap(
                sheet,
                sourceMouth.toRect(),
                targetMouth.toRect().apply { offset(-normal.x, -normal.y) },
                paint,
            )
            return result
        } catch (failure: Throwable) {
            result.recycle()
            throw failure
        }
    }

    companion object {
        fun create(sheet: Bitmap, config: SpriteSheetConfig): SpriteMouthCompositor? {
            val crop = config.mouthCrop ?: return null
            val normal = config.boxesWithInternalIndex().sortedBy { it.frameIndex }
            if (!crop.fits(normal) || !config.fitsImage(sheet.width, sheet.height)) return null
            return SpriteMouthCompositor(sheet, normal, crop.regions(normal))
        }
    }
}

private fun BoxPosition.toRect() = Rect(x, y, x + width, y + height)

/** Prewarm the requested base and vowel combinations when they fit the cache budget. */
internal class SpriteMouthCompositionCache(
    private val compositor: SpriteMouthCompositor,
    private val budgetBytes: Long = DEFAULT_CACHE_BYTES,
) {
    private data class CachedFrame(val image: ImageBitmap, val bytes: Long)

    private val mutex = Mutex()
    private val entries = LinkedHashMap<SpriteMouthFrameKey, CachedFrame>(16, 0.75f, true)
    private val failed = mutableSetOf<SpriteMouthFrameKey>()
    private var bytes = 0L
    private val mutableImages = MutableStateFlow<Map<SpriteMouthFrameKey, ImageBitmap>>(emptyMap())
    val images = mutableImages.asStateFlow()

    fun normalOrigin(index: Int): IntOffset? = compositor.normalOrigin(index)

    suspend fun prepare(donors: List<Int>, bases: List<Int> = (0 until compositor.frameCount).toList()) = withContext(Dispatchers.Default) {
        val indices = donors.distinct().filter { it in 0 until compositor.frameCount }
        val baseIndices = bases.distinct().filter { it in 0 until compositor.frameCount }
        val estimated = baseIndices.sumOf(compositor::byteCount) * indices.size
        if (estimated > budgetBytes) return@withContext
        mutex.withLock {
            try {
                for (base in baseIndices) {
                    for (mouth in indices) {
                        currentCoroutineContext().ensureActive()
                        loadLocked(SpriteMouthFrameKey(base, mouth))
                    }
                }
            } finally {
                publishImages()
            }
        }
    }

    suspend fun load(key: SpriteMouthFrameKey) = withContext(Dispatchers.Default) {
        mutex.withLock {
            if (loadLocked(key)) publishImages()
        }
    }

    private fun publishImages() {
        mutableImages.value = entries.mapValues { it.value.image }
    }

    private fun loadLocked(key: SpriteMouthFrameKey): Boolean {
        if (entries[key] != null || key in failed) return false
        val estimatedBytes = compositor.byteCount(key.baseIndex)
        if (estimatedBytes !in 1..budgetBytes || key.mouthIndex !in 0 until compositor.frameCount) {
            failed += key
            return false
        }

        // Reserve space and drop the published references before allocating another bitmap.
        // The renderer may still be drawing a previous snapshot, so evicted bitmaps must not be recycled.
        var evicted = false
        while (entries.isNotEmpty() && bytes > budgetBytes - estimatedBytes) {
            val oldest = entries.entries.iterator().next()
            bytes -= oldest.value.bytes
            entries.remove(oldest.key)
            evicted = true
        }
        if (evicted) publishImages()

        val bitmap = runCatching { compositor.compose(key, budgetBytes - bytes) }.onFailure {
            Log.w("SpriteMouthCompositor", "Unable to compose frame $key", it)
        }.getOrNull()
        if (bitmap == null) {
            failed += key
            return false
        }
        val allocatedBytes = bitmap.allocationByteCount.toLong()
        if (allocatedBytes > budgetBytes - bytes) {
            bitmap.recycle()
            failed += key
            return false
        }
        entries[key] = CachedFrame(bitmap.asImageBitmap(), allocatedBytes)
        bytes += allocatedBytes
        return true
    }
}
