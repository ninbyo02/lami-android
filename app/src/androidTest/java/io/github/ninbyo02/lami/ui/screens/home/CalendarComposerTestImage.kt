package io.github.ninbyo02.lami.ui.screens.home

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.provider.MediaStore
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat

/** Only the system picker is substituted; Home, MIME checking, durable images and Japanese OCR run normally. */
internal class CalendarImagePickerTestOwner(private val image: Uri) : ActivityResultRegistryOwner {
    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            when (contract) {
                is ActivityResultContracts.PickMultipleVisualMedia -> dispatchResult(requestCode, listOf(image))
                is ActivityResultContracts.PickVisualMedia -> dispatchResult(requestCode, image)
                else -> error("Unexpected activity launch in calendar composer test: ${contract.javaClass.simpleName}")
            }
        }
    }
}

internal fun createCalendarComposerTestImage(context: Context, facilityName: String? = null): Uri {
    val resolver = context.contentResolver
    val uri = requireNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, "lami-calendar-composer-${System.nanoTime()}.png")
        put(MediaStore.Images.Media.MIME_TYPE, "image/png")
        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/LamiCalendarTest")
    }))
    val bitmap = createCalendarComposerTestBitmap(facilityName)
    try {
        requireNotNull(resolver.openOutputStream(uri)).use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return uri
    } catch (failure: Exception) {
        resolver.delete(uri, null, null)
        throw failure
    } finally { bitmap.recycle() }
}

internal fun createCalendarComposerTestBitmap(facilityName: String? = null): Bitmap {
    val bitmap = Bitmap.createBitmap(1000, 600, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(Color.WHITE)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 44f }
    listOfNotNull(facilityName, "来院日: 2026年12月19日(土)", "来院時間: 09:30〜10:30", "診察担当医師: テスト医師", "受付場所: 19階総合受付")
        .forEachIndexed { index, line -> canvas.drawText(line, 40f, 100f + index * 110f, paint) }
    return bitmap
}
