package io.github.ninbyo02.lami.skills.calendar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import io.github.ninbyo02.lami.skills.BundledAgentSkills
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import java.time.Clock
import java.io.File
import java.util.UUID
import java.text.Normalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class CalendarPreparedInput(val draft: CalendarAppointmentDraft, val source: String, val imageUris: List<String> = emptyList(), val facilityPreviewUri: String? = null)

private data class CalendarOcrPage(val text: String, val enlargedName: String, val preview: String?, val note: String? = null)

/** Bundled Japanese OCR is independent of the selected LLM and never uploads the image. */
internal class CalendarImageReader(context: Context) {
    private val app = context.applicationContext

    suspend fun prepare(prompt: String, images: List<Uri>): CalendarPreparedInput {
        val assets = BundledAgentSkills(app)
        val skill = withContext(Dispatchers.IO) { assets.load("google-calendar").also {
            require(it.body.isNotBlank())
            assets.readReference("google-calendar", "references/android.md")
        } }
        check(skill.name == "google-calendar")
        val files = prepareOcrSources(images)
        val texts = mutableListOf<String>()
        val notes = mutableListOf<String>()
        val pages = mutableListOf<CalendarOcrPage>()
        for ((index, file) in files.withIndex()) {
            try {
                val page = readAppointmentPage(Uri.fromFile(file))
                pages += page
                page.note?.let(notes::add)
                if (page.text.isBlank()) notes += "画像${index + 1}の文字を読み取れませんでした。内容を入力してください。"
                else texts += page.text
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { notes += "画像${index + 1}を読み取れませんでした。内容を入力してください。" }
        }
        val source = texts.joinToString("\n\n").take(24_000)
        val draft = calendarAppointmentDraft(prompt, source, Clock.systemDefaultZone(), pages.joinToString("\n") { it.enlargedName })
        val reviewName = files.isNotEmpty() && draft.facilityCandidates.isNotEmpty()
        val preview = pages.firstOrNull { calendarFacilityCandidates(it.text + "\n" + it.enlargedName).isNotEmpty() }?.preview
        return CalendarPreparedInput(draft.copy(notes = draft.notes + notes, facilityReviewRequired = reviewName, facilityNameConfirmed = !reviewName),
            source, files.map { Uri.fromFile(it).toString() }, preview)
    }

    suspend fun read(uri: Uri): String = withContext(Dispatchers.IO) {
        recognizeOwned(ChatAttachmentImagePreparer.decodeScaled(app, uri, 2400)).text
    }

    /** Receipt lettering must not pass through the chat model's lossy JPEG thumbnail. */
    private suspend fun prepareOcrSources(images: List<Uri>): List<File> = withContext(Dispatchers.IO) {
        require(images.size <= ChatAttachmentImagePreparer.MAX_ATTACHMENTS)
        if (images.isEmpty()) return@withContext emptyList()
        val directory = File(app.filesDir, "chat_attachments")
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
        val files = mutableListOf<File>()
        try {
            for (uri in images) {
                currentCoroutineContext().ensureActive()
                val bitmap = ChatAttachmentImagePreparer.decodeScaled(app, uri, 2400)
                try {
                    val file = File.createTempFile("att_", ".png", directory)
                    files += file
                    file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                } finally { bitmap.recycle() }
            }
            currentCoroutineContext().ensureActive()
            files.toList()
        } catch (failure: Throwable) { files.forEach(File::delete); throw failure }
    }

    private suspend fun readAppointmentPage(uri: Uri): CalendarOcrPage = withContext(Dispatchers.IO) {
        val original = ChatAttachmentImagePreparer.decodeScaled(app, uri, 2400)
        try {
            // Each task owns its bitmap, including after coroutine cancellation.
            val full = recognizeOwned(requireNotNull(original.copy(Bitmap.Config.ARGB_8888, false)))
            var preview: String? = null
            try {
                val line = full.textBlocks.asSequence().flatMap { it.lines.asSequence() }
                    .firstOrNull { calendarFacilityCandidates(it.text).isNotEmpty() }
                val rawName = line?.text?.let(::calendarFacilityCandidates)?.firstOrNull()
                // Line boxes can include an adjacent logo. Prefer the boxes of
                // the actual name tokens so its icon is not read as a letter.
                val nameBoxes = line?.elements.orEmpty().filter { element ->
                    element.text.any(Char::isLetterOrDigit) && rawName?.contains(Normalizer.normalize(element.text, Normalizer.Form.NFKC)) == true
                }.mapNotNull { it.boundingBox }
                val found = nameBoxes.takeIf { it.isNotEmpty() }?.let { boxes ->
                    Rect(boxes.first()).apply { boxes.drop(1).forEach(::union) }
                } ?: line?.boundingBox
                val region = if (found != null) Rect(found).apply {
                    inset(-3, -3)
                    intersect(0, 0, original.width, original.height)
                } else Rect(0, 0, original.width, (original.height / 4).coerceAtLeast(1))
                val crop = Bitmap.createBitmap(original, region.left, region.top, region.width(), region.height())
                val zoom: Bitmap
                try {
                    val directory = File(app.cacheDir, "calendar-name-previews").apply { mkdirs() }
                    val file = File(directory, "${UUID.randomUUID()}.png")
                    file.outputStream().use { check(crop.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    preview = Uri.fromFile(file).toString()
                    val scale = minOf(4f, 2400f / maxOf(crop.width, crop.height))
                    val scaled = Bitmap.createScaledBitmap(crop, (crop.width * scale).toInt().coerceAtLeast(1),
                        (crop.height * scale).toInt().coerceAtLeast(1), true)
                    zoom = if (scaled === crop) requireNotNull(crop.copy(Bitmap.Config.ARGB_8888, false)) else scaled
                } finally { if (crop !== original) crop.recycle() }
                CalendarOcrPage(full.text, recognizeOwned(zoom).text, preview)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { CalendarOcrPage(full.text, "", preview, "医療機関名の拡大読み取りができませんでした。元画像と照合してください。") }
        } finally { original.recycle() }
    }

    private suspend fun recognizeOwned(bitmap: Bitmap): Text {
        val recognizer = try { TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build()) }
        catch (failure: Exception) { bitmap.recycle(); throw failure }
        return suspendCancellableCoroutine { continuation ->
                // Cleanup belongs to the ML Kit task, which can outlive coroutine cancellation.
                try {
                    recognizer.process(InputImage.fromBitmap(bitmap, 0))
                        .addOnCompleteListener { task ->
                            bitmap.recycle(); recognizer.close()
                            if (continuation.isActive) {
                                if (task.isSuccessful) continuation.resume(task.result)
                                else continuation.resumeWithException(task.exception ?: IllegalStateException("Japanese OCR failed"))
                            }
                        }
                } catch (failure: Exception) {
                    bitmap.recycle(); recognizer.close()
                    if (continuation.isActive) continuation.resumeWithException(failure)
                }
        }
    }
}
