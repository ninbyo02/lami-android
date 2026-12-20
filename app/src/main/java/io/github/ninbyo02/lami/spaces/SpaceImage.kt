package io.github.ninbyo02.lami.spaces

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

internal const val SPACE_IMAGE_LIMIT = ChatAttachmentImagePreparer.MAX_ATTACHMENTS
internal const val SPACE_IMAGE_MIME = "image/webp"
private const val SPACE_IMAGE_LONG_EDGE = 2048

internal data class SpaceImage(val id: String, val file: File) {
    val urlPath: String get() = spaceImagePath(id)
}

internal fun spaceImagePath(id: String): String = "/images/$id.webp"

internal fun validSpaceImageIds(ids: List<String>): Boolean =
    ids.size <= SPACE_IMAGE_LIMIT && ids.distinct().size == ids.size && ids.all(::isSpaceId)

internal fun encodeSpaceImage(context: Context, uri: Uri): ByteArray {
    val bitmap = ChatAttachmentImagePreparer.decodeScaled(context, uri, SPACE_IMAGE_LONG_EDGE)
    try {
        val output = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, output)) {
            throw IOException("Could not encode the space image")
        }
        return output.toByteArray()
    } finally {
        bitmap.recycle()
    }
}
