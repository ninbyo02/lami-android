package io.github.ninbyo02.lami.sprite

import android.app.ActivityManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

class SpritePngDecoderInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val limits = SpriteImageLimits.forDevice(context)

    @Test
    fun normalPngsKeepTheirOriginalDimensionsAndPixelsThroughFileAndUriSources() {
        for (side in listOf(288, 576, 1024)) {
            val original = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).apply {
                eraseColor(Color.TRANSPARENT)
                setPixel(10, 10, Color.MAGENTA)
                setPixel(11, 10, Color.argb(127, 48, 96, 144))
            }
            val file = File.createTempFile("sprite-normal-", ".png", context.cacheDir)
            try {
                file.outputStream().use { assertTrue(original.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                for (source in listOf(ImageDecoder.createSource(file), ImageDecoder.createSource(context.contentResolver, Uri.fromFile(file)))) {
                    val decoded = decodeSpritePng(source, limits)
                    try {
                        assertEquals(side, decoded.width)
                        assertEquals(side, decoded.height)
                        assertEquals(Bitmap.Config.ARGB_8888, decoded.config)
                        assertTrue(original.sameAs(decoded))
                    } finally {
                        decoded.recycle()
                    }
                }
            } finally {
                original.recycle()
                file.delete()
            }
        }
    }

    @Test
    fun validOverLimitPngsAreRejectedByTheHeaderCheckThroughTheUriSource() {
        // The first image expands to 256 MiB. Generate its encoded PNG row by row,
        // so the test itself never needs the decoded bitmap.
        for ((width, height) in listOf(8192 to 8192, 4096 to 1025, 4097 to 8)) {
            val file = File.createTempFile("sprite-oversize-", ".png", context.cacheDir)
            try {
                file.writeBytes(solidSpritePng(width, height))
                val failure = runCatching {
                    decodeSpritePng(ImageDecoder.createSource(context.contentResolver, Uri.fromFile(file)), limits).recycle()
                }.exceptionOrNull()
                assertTrue("Expected the size check for ${width}×${height}, got $failure", failure is SpriteImageSizeException)
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun highBitDepthPngStillProducesBoundedArgb8888Pixels() {
        val decoded = decodeSpritePng(ImageDecoder.createSource(solidSpritePng(576, 576, bitDepth = 16)), limits)
        try {
            assertEquals(576, decoded.width)
            assertEquals(576, decoded.height)
            assertEquals(Bitmap.Config.ARGB_8888, decoded.config)
            assertEquals(576 * 576 * 4, decoded.allocationByteCount)
        } finally {
            decoded.recycle()
        }
    }

    @Test
    fun invalidAndTruncatedImagesFailWithoutReturningAPartialBitmap() {
        val png = solidSpritePng(288, 288)
        for (bytes in listOf(byteArrayOf(1, 2, 3, 4), png.copyOf(40))) {
            val failure = runCatching { decodeSpritePng(ImageDecoder.createSource(bytes), limits).recycle() }
            assertTrue(failure.isFailure)
        }
        // A failed decode must leave the decoder usable for the next request.
        decodeSpritePng(ImageDecoder.createSource(png), limits).recycle()
    }

    @Test
    fun deviceMemoryClassSelectsTheRealDecodeBudget() {
        val manager = context.getSystemService(ActivityManager::class.java)!!
        Log.i("SpriteMemoryTest", "lowRam=${manager.isLowRamDevice} memoryClass=${manager.memoryClass}MiB " +
            "maxHeap=${Runtime.getRuntime().maxMemory() / (1024 * 1024)}MiB maxPixels=${limits.maxPixels}")
        if (InstrumentationRegistry.getArguments().getString("expectLowMemory") == "true") {
            assertTrue("Expected a low-RAM device", manager.isLowRamDevice)
            assertTrue("Expected at most 128 MiB app heap", manager.memoryClass <= 128)
        }
        if (manager.isLowRamDevice || manager.memoryClass <= 128) {
            assertEquals(1_048_576, limits.maxPixels)
            val png = solidSpritePng(1536, 768)
            assertTrue(limits.accepts(576, 576))
            assertTrue(runCatching {
                decodeSpritePng(ImageDecoder.createSource(png), limits).recycle()
            }.exceptionOrNull() is SpriteImageSizeException)
        } else {
            assertEquals(4_194_304, limits.maxPixels)
        }
    }
}

/** Generate an actual RGBA PNG using only one decoded row and the compressed data. */
internal fun solidSpritePng(width: Int, height: Int, bitDepth: Int = 8): ByteArray {
    require(bitDepth == 8 || bitDepth == 16)
    val output = ByteArrayOutputStream()
    DataOutputStream(output).use { png ->
        png.write(byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a))
        fun writeChunk(name: String, data: ByteArray) {
            val type = name.toByteArray(Charsets.US_ASCII)
            val crc = CRC32().apply {
                update(type)
                update(data)
            }
            png.writeInt(data.size)
            png.write(type)
            png.write(data)
            png.writeInt(crc.value.toInt())
        }
        val header = ByteBuffer.allocate(13).putInt(width).putInt(height)
            .put(bitDepth.toByte()).put(6.toByte()).put(0.toByte()).put(0.toByte()).put(0.toByte()).array()
        writeChunk("IHDR", header)
        val compressed = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            DeflaterOutputStream(compressed, deflater).use { stream ->
                val row = ByteArray(width * 4 * (bitDepth / 8) + 1)
                repeat(height) { stream.write(row) }
            }
        } finally {
            deflater.end()
        }
        writeChunk("IDAT", compressed.toByteArray())
        writeChunk("IEND", ByteArray(0))
    }
    return output.toByteArray()
}
