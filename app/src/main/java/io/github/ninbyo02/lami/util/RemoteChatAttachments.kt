package io.github.ninbyo02.lami.util

import android.content.Context
import android.net.Uri
import android.util.Base64
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class RemoteChatAttachments private constructor(
    private val imageFiles: List<File>,
    val base64Images: List<String>,
    val audioFile: File?,
    val base64Audio: String?,
    val videoFile: File?,
    val base64Video: String?,
    val includesExtractedVideoAudio: Boolean,
) {
    val savedUriStrings: List<String>
        get() = (imageFiles + listOfNotNull(audioFile, videoFile)).map { it.toURI().toString() }

    // The caller owns the prepared files until its chat message is saved.
    suspend fun delete() {
        withContext(Dispatchers.IO + NonCancellable) {
            imageFiles.forEach(File::delete)
            audioFile?.delete()
            videoFile?.delete()
        }
    }

    companion object {
        suspend fun prepare(
            context: Context,
            imageUris: List<Uri>,
            audioUri: Uri?,
            videoUri: Uri? = null,
            includeVideoAudio: Boolean = false,
        ): RemoteChatAttachments {
            var imageFiles = emptyList<File>()
            var audioFile: File? = null
            var videoFile: File? = null
            try {
                return withContext(Dispatchers.IO) {
                    imageFiles = ChatAttachmentImagePreparer.prepare(context, imageUris, persistent = true)
                    audioFile = audioUri?.let { ChatAttachmentAudioPreparer.prepare(context, it) }
                    videoFile = videoUri?.let { ChatAttachmentVideoPreparer.prepare(context, it) }
                    val base64Images = imageFiles.map { file ->
                        currentCoroutineContext().ensureActive()
                        Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                    }
                    val extractedAudio = if (includeVideoAudio && audioUri == null) {
                        videoFile?.let { ChatAttachmentAudioPreparer.prepareVideoAudio(context, it) }?.let { file ->
                            try {
                                currentCoroutineContext().ensureActive()
                                Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                            } finally {
                                file.delete()
                            }
                        }
                    } else {
                        null
                    }
                    val base64Audio = extractedAudio ?: audioFile?.let { Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) }
                    val base64Video = videoFile?.let { Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) }
                    currentCoroutineContext().ensureActive()
                    RemoteChatAttachments(
                        imageFiles, base64Images, audioFile, base64Audio, videoFile, base64Video,
                        includesExtractedVideoAudio = extractedAudio != null,
                    )
                }
            } catch (failure: Throwable) {
                // Cancellation can arrive at the dispatcher boundary after all files were created.
                withContext(Dispatchers.IO + NonCancellable) {
                    imageFiles.forEach(File::delete)
                    audioFile?.delete()
                    videoFile?.delete()
                }
                throw failure
            }
        }
    }
}
