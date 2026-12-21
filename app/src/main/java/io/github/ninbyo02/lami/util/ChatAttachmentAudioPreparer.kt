package io.github.ninbyo02.lami.util

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.SystemClock
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal object ChatAttachmentAudioPreparer {
    const val MAX_DURATION_SECONDS = 30
    const val MAX_CACHED_SOURCE_BYTES = 64 * 1024 * 1024
    private const val SOURCE_READ_TIMEOUT_MS = 30_000L
    private const val SAMPLE_RATE = 16_000
    private const val PREFIX = "litert-audio-"
    private const val DIRECTORY = "chat_attachments"
    private const val FORMAT_ERROR = "WAV または MP3 の音声を選択してください"
    private const val VIDEO_AUDIO_ERROR = "動画の音声を読み込めませんでした"
    private const val DURATION_ERROR = "音声は${MAX_DURATION_SECONDS}秒以内にしてください"
    private const val SOURCE_SIZE_ERROR = "音声の一時読み込みは 64 MB 以下にしてください"
    private const val SOURCE_TIMEOUT_ERROR = "音声の読み込みがタイムアウトしました"

    class InvalidAttachmentException(message: String, cause: Throwable? = null) : IOException(message, cause)

    fun isPreparedFile(file: File): Boolean =
        file.parentFile?.name == DIRECTORY && file.name.startsWith(PREFIX) && file.extension == "wav"

    fun displayName(file: File): String? =
        file.takeIf(::isPreparedFile)?.name?.substringAfter('_', "")?.removeSuffix(".wav")?.takeIf(String::isNotBlank)

    fun saveRecordedWav(context: Context, wav: ByteArray): File {
        require(wav.size > 44) { "音声データがありません" }
        val file = createAttachmentFile(context, "カメラ音声")
        try {
            file.writeBytes(wav)
            return file
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    suspend fun prepare(context: Context, attachmentUri: Uri): File {
        var savedFile: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val extractor = MediaExtractor()
                val pcm = PcmWave()
                var cachedSource: File? = null
                try {
                    cachedSource = openSource(extractor, context, attachmentUri)
                    val track = (0 until extractor.trackCount).firstOrNull { index ->
                        val mime = extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                        mime == MediaFormat.MIMETYPE_AUDIO_RAW || mime == MediaFormat.MIMETYPE_AUDIO_MPEG
                    } ?: throw InvalidAttachmentException(FORMAT_ERROR)
                    val format = extractor.getTrackFormat(track)
                    if (format.getLong(MediaFormat.KEY_DURATION, 0) > MAX_DURATION_SECONDS * 1_000_000L) {
                        throw InvalidAttachmentException(DURATION_ERROR)
                    }
                    extractor.selectTrack(track)
                    if (format.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW) {
                        readPcm(extractor, format, pcm)
                    } else {
                        decodeAudio(extractor, format, MediaFormat.MIMETYPE_AUDIO_MPEG, pcm)
                    }
                } finally {
                    try {
                        extractor.release()
                    } finally {
                        cachedSource?.delete()
                    }
                }
                currentCoroutineContext().ensureActive()
                val file = createAttachmentFile(context, sourceName(context, attachmentUri))
                savedFile = file
                pcm.write(file)
                currentCoroutineContext().ensureActive()
                file
            }
        } catch (failure: Throwable) {
            savedFile?.delete()
            throw failure
        }
    }

    suspend fun prepareVideoAudio(context: Context, video: File): File? {
        var savedFile: File? = null
        try {
            return withContext(Dispatchers.IO) {
                val source = video.canonicalFile
                val directory = context.filesDir.resolve(DIRECTORY).canonicalFile
                if (source.parentFile != directory || !ChatAttachmentVideoPreparer.isPreparedFile(source) ||
                    !source.isFile || source.length() !in 1..ChatAttachmentVideoPreparer.MAX_BYTES.toLong()
                ) {
                    throw InvalidAttachmentException(VIDEO_AUDIO_ERROR)
                }

                val extractor = MediaExtractor()
                val pcm = PcmWave()
                try {
                    extractor.setDataSource(source.absolutePath)
                    val track = (0 until extractor.trackCount).firstOrNull { index ->
                        extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                    } ?: return@withContext null
                    val format = extractor.getTrackFormat(track)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: throw InvalidAttachmentException(VIDEO_AUDIO_ERROR)
                    if (format.getLong(MediaFormat.KEY_DURATION, 0L) > MAX_DURATION_SECONDS * 1_000_000L) {
                        throw InvalidAttachmentException(DURATION_ERROR)
                    }
                    extractor.selectTrack(track)
                    if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                        readPcm(extractor, format, pcm)
                    } else {
                        decodeAudio(extractor, format, mime, pcm)
                    }
                } finally {
                    extractor.release()
                }
                currentCoroutineContext().ensureActive()
                val file = createAttachmentFile(context, "動画音声")
                savedFile = file
                pcm.write(file)
                currentCoroutineContext().ensureActive()
                file
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { savedFile?.delete() }
            throw when (failure) {
                is CancellationException -> failure
                is InvalidAttachmentException -> if (failure.message == FORMAT_ERROR) {
                    InvalidAttachmentException(VIDEO_AUDIO_ERROR, failure)
                } else {
                    failure
                }
                is IOException, is IllegalArgumentException, is IllegalStateException ->
                    InvalidAttachmentException(VIDEO_AUDIO_ERROR, failure)
                else -> failure
            }
        }
    }

    private fun createAttachmentFile(context: Context, name: String): File {
        val directory = context.filesDir.resolve(DIRECTORY)
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory) {
            "音声の保存先を作成できません"
        }
        return File.createTempFile(PREFIX, "_$name.wav", directory)
    }

    private suspend fun openSource(extractor: MediaExtractor, context: Context, uri: Uri): File? {
        var cached: File? = null
        try {
            if (uri.scheme != "content") {
                extractor.setDataSource(context, uri, null)
                return null
            }

            val completed = withTimeoutOrNull(SOURCE_READ_TIMEOUT_MS) {
                openContentDescriptor(context, uri).use { descriptor ->
                    currentCoroutineContext().ensureActive()
                    if (openSeekableSource(extractor, descriptor)) return@withTimeoutOrNull true

                    // A document provider can expose a pipe, which MediaExtractor cannot seek.
                    val file = File.createTempFile("audio-source-", null, context.cacheDir)
                    cached = file
                    copyContentSource(descriptor, file)
                    extractor.setDataSource(file.absolutePath)
                }
                true
            }
            if (completed == null) throw InvalidAttachmentException(SOURCE_TIMEOUT_ERROR)
            return cached
        } catch (failure: Throwable) {
            cached?.delete()
            throw when (failure) {
                is CancellationException, is InvalidAttachmentException -> failure
                is IOException, is IllegalArgumentException, is OperationCanceledException ->
                    InvalidAttachmentException(FORMAT_ERROR, failure)
                else -> failure
            }
        }
    }

    private suspend fun openContentDescriptor(context: Context, uri: Uri): AssetFileDescriptor =
        suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { runCatching { signal.cancel() } }
            // A provider may ignore cancellation while opening a descriptor. Let the
            // caller stop waiting and close any descriptor the provider returns later.
            Dispatchers.IO.dispatch(continuation.context) {
                if (!continuation.isActive) return@dispatch
                try {
                    val descriptor = context.contentResolver.openAssetFileDescriptor(uri, "r", signal)
                        ?: throw InvalidAttachmentException(FORMAT_ERROR)
                    continuation.resume(descriptor) { _, opened, _ -> runCatching { opened.close() } }
                } catch (failure: Throwable) {
                    continuation.resumeWithException(failure)
                }
            }
        }

    private fun openSeekableSource(extractor: MediaExtractor, descriptor: AssetFileDescriptor): Boolean {
        val fd = descriptor.fileDescriptor
        try {
            Os.lseek(fd, 0, OsConstants.SEEK_CUR)
        } catch (_: ErrnoException) {
            return false
        }
        try {
            extractor.setDataSource(descriptor)
            return true
        } catch (_: IOException) {
            // Rewind before falling back to a stream, including assets with an offset.
            try {
                Os.lseek(fd, 0, OsConstants.SEEK_SET)
            } catch (failure: ErrnoException) {
                throw IOException(failure)
            }
            return false
        }
    }

    private suspend fun copyContentSource(descriptor: AssetFileDescriptor, file: File) =
        suspendCancellableCoroutine<Unit> { continuation ->
            // Android closes the FD and wakes reads blocked on a provider's pipe.
            // Keep the worker in this coroutine so its finally blocks finish before
            // the caller can discard the temporary file.
            continuation.invokeOnCancellation { runCatching { descriptor.close() } }
            continuation.resumeWith(runCatching {
                continuation.context.ensureActive()
                descriptor.createInputStream().use { source ->
                    file.outputStream().use { output ->
                        copySourceBytes(source, output, continuation.context)
                    }
                }
            })
        }

    internal fun copySourceBytes(source: InputStream, output: OutputStream, coroutineContext: CoroutineContext) {
        val buffer = ByteArray(64 * 1024)
        var total = 0
        while (true) {
            coroutineContext.ensureActive()
            val size = source.read(buffer, 0, minOf(buffer.size, MAX_CACHED_SOURCE_BYTES - total + 1))
            coroutineContext.ensureActive()
            if (size < 0) break
            total += size
            if (total > MAX_CACHED_SOURCE_BYTES) throw InvalidAttachmentException(SOURCE_SIZE_ERROR)
            output.write(buffer, 0, size)
        }
    }

    private fun sourceName(context: Context, uri: Uri): String {
        val displayName = if (uri.scheme == "content") {
            try {
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
            } catch (_: RuntimeException) {
                null
            }
        } else {
            null
        }
        return (displayName ?: uri.lastPathSegment).orEmpty().map { character ->
            if (character.isISOControl() || character == '/' || character == '\\') '_' else character
        }.joinToString("").take(50).ifBlank { "音声" }
    }

    private suspend fun readPcm(extractor: MediaExtractor, format: MediaFormat, pcm: PcmWave) {
        val spec = PcmFormat.from(format)
        val buffer = ByteBuffer.allocateDirect(64 * 1024)
        while (true) {
            currentCoroutineContext().ensureActive()
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            buffer.position(0)
            buffer.limit(size)
            pcm.append(buffer, spec)
            extractor.advance()
        }
    }

    private suspend fun decodeAudio(extractor: MediaExtractor, format: MediaFormat, mime: String, pcm: PcmWave) {
        val decoder = MediaCodec.createDecoderByType(mime)
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputFormat: PcmFormat? = null
            var lastProgress = SystemClock.elapsedRealtime()
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!inputDone) {
                    val index = decoder.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val input = checkNotNull(decoder.getInputBuffer(index))
                        input.clear()
                        val size = extractor.readSampleData(input, 0)
                        if (size >= 0) {
                            val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
                                MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                            } else {
                                0
                            }
                            decoder.queueInputBuffer(index, 0, size, extractor.sampleTime, flags)
                            extractor.advance()
                        } else {
                            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                        lastProgress = SystemClock.elapsedRealtime()
                    }
                }
                val index = decoder.dequeueOutputBuffer(info, 10_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    outputFormat = PcmFormat.from(decoder.outputFormat)
                    lastProgress = SystemClock.elapsedRealtime()
                } else if (index >= 0) {
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val output = checkNotNull(decoder.getOutputBuffer(index))
                            output.clear()
                            output.limit(info.offset + info.size)
                            output.position(info.offset)
                            val spec = outputFormat ?: PcmFormat.from(decoder.getOutputFormat(index))
                            pcm.append(output, spec)
                        }
                    } finally {
                        decoder.releaseOutputBuffer(index, false)
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    lastProgress = SystemClock.elapsedRealtime()
                }
                if (SystemClock.elapsedRealtime() - lastProgress >= 5_000) {
                    throw InvalidAttachmentException("音声の読み込みが途中で止まりました")
                }
            }
        } finally {
            decoder.release()
        }
    }

    private data class PcmFormat(val sampleRate: Int, val channels: Int, val encoding: Int) {
        val sampleBytes: Int = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> throw InvalidAttachmentException(FORMAT_ERROR)
        }
        val frameBytes: Int = sampleBytes * channels

        fun readSample(input: ByteBuffer): Int = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) {
            (input.float.coerceIn(-1f, 1f) * 32_768).toInt().coerceAtMost(Short.MAX_VALUE.toInt())
        } else {
            input.short.toInt()
        }

        companion object {
            fun from(format: MediaFormat): PcmFormat {
                val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, 0)
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, 0)
                if (rate <= 0 || channels !in 1..32) throw InvalidAttachmentException(FORMAT_ERROR)
                return PcmFormat(
                    rate,
                    channels,
                    format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT),
                )
            }
        }
    }

    private class PcmWave {
        private val samples = ByteBuffer.allocate(MAX_DURATION_SECONDS * SAMPLE_RATE * 2).order(ByteOrder.LITTLE_ENDIAN)
        private var sourceFormat: PcmFormat? = null
        private var sourceFrames = 0L
        private var remainingOutputUnits = 0
        private var weightedSum = 0L

        fun append(input: ByteBuffer, format: PcmFormat) {
            if (sourceFormat == null) {
                sourceFormat = format
                remainingOutputUnits = format.sampleRate
            }
            if (sourceFormat != format || input.remaining() % format.frameBytes != 0) {
                throw InvalidAttachmentException(FORMAT_ERROR)
            }
            sourceFrames += input.remaining() / format.frameBytes
            if (sourceFrames > MAX_DURATION_SECONDS.toLong() * format.sampleRate) {
                throw InvalidAttachmentException(DURATION_ERROR)
            }
            input.order(ByteOrder.LITTLE_ENDIAN)
            while (input.hasRemaining()) {
                var channelSum = 0
                repeat(format.channels) { channelSum += format.readSample(input) }
                val sample = channelSum / format.channels
                // Average source samples over each destination interval without resetting at buffer boundaries.
                var remainingInputUnits = SAMPLE_RATE
                while (remainingInputUnits > 0) {
                    val units = minOf(remainingInputUnits, remainingOutputUnits)
                    weightedSum += sample.toLong() * units
                    remainingInputUnits -= units
                    remainingOutputUnits -= units
                    if (remainingOutputUnits == 0) {
                        samples.putShort((weightedSum / format.sampleRate).toShort())
                        weightedSum = 0
                        remainingOutputUnits = format.sampleRate
                    }
                }
            }
        }

        fun write(file: File) {
            val size = samples.position()
            if (size == 0) throw InvalidAttachmentException("音声データがありません")
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + size)
                .put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(SAMPLE_RATE).putInt(SAMPLE_RATE * 2)
                .putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(size)
            file.outputStream().use { output ->
                output.write(header.array())
                output.write(samples.array(), 0, size)
            }
        }
    }
}
