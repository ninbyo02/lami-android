package io.github.ninbyo02.lami.sprite

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import java.io.IOException

/** Reserve room for the decoded image, editor copies and other work in the app process. */
internal class SpriteImageLimits private constructor(val maxPixels: Int) {
    val historyBytes: Long = if (maxPixels == LOW_MEMORY_MAX_PIXELS) 16L * MIB else 32L * MIB
    val mouthCacheBytes: Long = if (maxPixels == LOW_MEMORY_MAX_PIXELS) 4L * MIB else 8L * MIB

    fun accepts(width: Int, height: Int): Boolean =
        width in 1..MAX_EDGE_PX && height in 1..MAX_EDGE_PX &&
            width.toLong() * height <= maxPixels

    fun requireSize(width: Int, height: Int) {
        if (!accepts(width, height)) {
            throw SpriteImageSizeException(
                "画像サイズ ${width}×${height}px は上限を超えています。1辺${MAX_EDGE_PX}px、${maxPixels}画素以内にしてください。",
            )
        }
    }

    companion object {
        const val MAX_EDGE_PX = 4096
        const val MAX_PIXELS = 4_194_304
        const val LOW_MEMORY_MAX_PIXELS = 1_048_576
        private const val MIB = 1024 * 1024

        fun forDevice(context: Context): SpriteImageLimits {
            val manager = context.getSystemService(ActivityManager::class.java)
            return forMemoryClass(manager?.memoryClass ?: 128, manager?.isLowRamDevice ?: true)
        }

        fun forMemoryClass(memoryClassMiB: Int, lowRamDevice: Boolean): SpriteImageLimits =
            SpriteImageLimits(if (lowRamDevice || memoryClassMiB <= 128) LOW_MEMORY_MAX_PIXELS else MAX_PIXELS)
    }
}

internal class SpriteImageSizeException(message: String) : IOException(message)

/** ImageDecoder checks the header of the same source it decodes, including for content URIs. */
internal fun decodeSpritePng(source: ImageDecoder.Source, limits: SpriteImageLimits): Bitmap {
    val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        if (info.mimeType != "image/png") throw IOException("PNG画像を選択してください")
        limits.requireSize(info.size.width, info.size.height)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
    if (decoded.config == Bitmap.Config.ARGB_8888 && limits.accepts(decoded.width, decoded.height)) {
        return decoded
    }
    try {
        limits.requireSize(decoded.width, decoded.height)
        // High bit-depth PNGs can decode to RGBA_F16. The editor uses ARGB_8888.
        // The dimensions already bound both the decoded bitmap and this conversion.
        return decoded.copy(Bitmap.Config.ARGB_8888, false)
            ?: throw IOException("PNGの変換に失敗しました")
    } finally {
        decoded.recycle()
    }
}
