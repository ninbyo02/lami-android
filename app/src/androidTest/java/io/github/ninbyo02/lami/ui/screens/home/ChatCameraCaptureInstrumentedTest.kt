package io.github.ninbyo02.lami.ui.screens.home

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import io.github.ninbyo02.lami.util.ChatCameraCapture
import io.github.ninbyo02.lami.util.TakeChatPicture
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCameraCaptureInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun capturedPhotoCanBePreparedAndTheOriginalDeleted() = runBlocking {
        val capture = ChatCameraCapture.create(context)
        var prepared = emptyList<File>()
        try {
            assertEquals("content", capture.scheme)
            assertTrue(ChatCameraCapture.owns(context, capture))
            assertFalse(ChatCameraCapture.isReady(context, capture))
            val intent = TakeChatPicture().createIntent(context, capture)
            val grants = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            assertEquals(MediaStore.ACTION_IMAGE_CAPTURE, intent.action)
            assertEquals(capture, intent.getParcelableExtra(MediaStore.EXTRA_OUTPUT, Uri::class.java))
            assertEquals(capture, intent.clipData?.getItemAt(0)?.uri)
            assertEquals(grants, intent.flags and grants)

            val bitmap = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888)
            try {
                requireNotNull(context.contentResolver.openOutputStream(capture)).use { output ->
                    assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output))
                }
            } finally {
                bitmap.recycle()
            }
            assertTrue(ChatCameraCapture.isReady(context, capture))

            val preview = ChatAttachmentImagePreparer.decodeScaled(context, capture, 256)
            try {
                assertEquals(256, preview.width)
                assertEquals(128, preview.height)
            } finally {
                preview.recycle()
            }

            prepared = ChatAttachmentImagePreparer.prepare(context, listOf(capture), persistent = true)
            val attachment = prepared.single()
            assertTrue(ChatCameraCapture.delete(context, capture))
            assertFalse(ChatCameraCapture.isReady(context, capture))
            assertEquals(context.filesDir.resolve("chat_attachments"), attachment.parentFile)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(attachment.absolutePath, bounds)
            assertEquals("image/jpeg", bounds.outMimeType)
            assertEquals(1280, bounds.outWidth)
            assertEquals(640, bounds.outHeight)
        } finally {
            prepared.forEach(File::delete)
            ChatCameraCapture.delete(context, capture)
        }
    }

    @Test
    fun cancelledCaptureCanBeDeletedWithoutTouchingOtherFiles() {
        val unrelated = File.createTempFile("other_attachment_", ".jpg", context.cacheDir).apply {
            writeText("unrelated file")
        }
        val capture = ChatCameraCapture.create(context)
        try {
            val fileUri = Uri.fromFile(unrelated)
            val foreignUri = capture.buildUpon().authority("example.invalid").build()
            val traversingUri = capture.buildUpon()
                .path(capture.pathSegments.first())
                .appendPath("../${unrelated.name}")
                .build()

            listOf(fileUri, foreignUri, traversingUri).forEach { uri ->
                assertFalse(ChatCameraCapture.owns(context, uri))
                assertFalse(ChatCameraCapture.delete(context, uri))
            }
            assertEquals("unrelated file", unrelated.readText())
            assertFalse(ChatCameraCapture.isReady(context, capture))
            assertTrue(ChatCameraCapture.delete(context, capture))
        } finally {
            ChatCameraCapture.delete(context, capture)
            unrelated.delete()
        }
    }
}
