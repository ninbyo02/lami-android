package io.github.ninbyo02.lami.util

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The timestamp is the requested sampling position. The retrieved frame can be nearby. */
internal data class LocalChatVideoFrame(val file: File, val timestampMs: Long)

internal object LocalChatVideoPreparer {
    const val MAX_FRAMES = 5
    private const val MAX_LONG_EDGE_PX = 480
    private const val FRAME_PREFIX = "video-frame-"
    private const val FRAME_ERROR = "動画から画像フレームを読み込めませんでした"

    suspend fun prepare(
        context: Context,
        preparedVideo: File,
        maxFrames: Int = MAX_FRAMES,
    ): List<LocalChatVideoFrame> {
        require(maxFrames in 1..MAX_FRAMES)
        val frames = mutableListOf<LocalChatVideoFrame>()
        try {
            return withContext(Dispatchers.IO) {
                val video = preparedVideo.canonicalFile
                val directory = context.filesDir.resolve("chat_attachments").canonicalFile
                if (video.parentFile != directory || !ChatAttachmentVideoPreparer.isPreparedFile(video) ||
                    !video.isFile || !video.canRead()
                ) {
                    throw ChatAttachmentVideoPreparer.InvalidAttachmentException(FRAME_ERROR)
                }
                MediaMetadataRetriever().use { retriever ->
                    retriever.setDataSource(video.absolutePath)
                    val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
                    val frameCount = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                        ?.toIntOrNull()?.takeIf { it > 0 } ?: maxFrames
                    val bitmapParams = MediaMetadataRetriever.BitmapParams().apply {
                        preferredConfig = Bitmap.Config.ARGB_8888
                    }
                    for (timestampMs in localVideoFrameTimestamps(durationMs, minOf(maxFrames, frameCount))) {
                        currentCoroutineContext().ensureActive()
                        val bitmap = retriever.getScaledFrameAtTime(
                            timestampMs * 1_000L,
                            MediaMetadataRetriever.OPTION_CLOSEST,
                            MAX_LONG_EDGE_PX,
                            MAX_LONG_EDGE_PX,
                            bitmapParams,
                        ) ?: continue
                        try {
                            val frame = LocalChatVideoFrame(File.createTempFile(FRAME_PREFIX, ".jpg", directory), timestampMs)
                            frames += frame
                            frame.file.outputStream().use { output ->
                                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) {
                                    throw ChatAttachmentVideoPreparer.InvalidAttachmentException(FRAME_ERROR)
                                }
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    if (frames.isEmpty()) throw ChatAttachmentVideoPreparer.InvalidAttachmentException(FRAME_ERROR)
                    currentCoroutineContext().ensureActive()
                    frames.toList()
                }
            }
        } catch (failure: Throwable) {
            deleteFrames(frames)
            if (failure is IllegalArgumentException || failure is IllegalStateException) {
                throw ChatAttachmentVideoPreparer.InvalidAttachmentException(FRAME_ERROR, failure)
            }
            throw failure
        }
    }

    suspend fun deleteFrames(frames: List<LocalChatVideoFrame>) {
        if (frames.isEmpty()) return
        withContext(Dispatchers.IO + NonCancellable) {
            frames.forEach { it.file.delete() }
        }
    }
}

/** Samples the center of each equal-length interval, away from the end-of-file boundary. */
internal fun localVideoFrameTimestamps(durationMs: Long, frameCount: Int): List<Long> =
    List(frameCount) { index -> durationMs * (2L * index + 1) / (2 * frameCount) }.distinct()
