package io.github.ninbyo02.lami.skills.calendar

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.util.Log
import com.google.mlkit.vision.text.Text
import io.github.ninbyo02.lami.skills.BundledAgentSkills
import io.github.ninbyo02.lami.util.ChatAttachmentImagePreparer
import io.github.ninbyo02.lami.util.readJapaneseImageText
import io.github.ninbyo02.lami.util.recognizeJapaneseTextOwned
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class CalendarPreparedInput(
    val draft: CalendarAppointmentDraft,
    val source: String,
    private val ocrSources: List<File> = emptyList(),
    private val attachmentDirectory: File? = null,
    private val facilityPreview: File? = null,
    private val otherPreviews: List<File> = emptyList(),
) {
    var imageUris = ocrSources.map { it.toURI().toString() }
        private set
    val facilityPreviewUri = facilityPreview?.toURI()?.toString()
    private val historyAttachments = mutableListOf<File>()
    private var historyCommitted = false

    suspend fun prepareHistoryAttachments() {
        if (ocrSources.isEmpty()) return
        withContext(Dispatchers.IO) {
            val directory = requireNotNull(attachmentDirectory)
            check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
            for (source in ocrSources) {
                currentCoroutineContext().ensureActive()
                val attachment = File.createTempFile("att_", ".png", directory)
                historyAttachments += attachment
                Files.move(source.toPath(), attachment.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            imageUris = historyAttachments.map { it.toURI().toString() }
        }
    }

    fun markHistoryCommitted() {
        historyCommitted = true
    }

    /** Ownership of the durable images passes to the history only after the user message commits. */
    fun releaseImages() {
        ocrSources.forEach(::deleteCalendarImage)
        if (!historyCommitted) historyAttachments.forEach(::deleteCalendarImage)
        facilityPreview?.let(::deleteCalendarImage)
        otherPreviews.forEach(::deleteCalendarImage)
    }
}

private fun deleteCalendarImage(file: File): Boolean {
    val removed = runCatching { file.delete() || !file.exists() }.getOrDefault(false)
    if (!removed) Log.w("CalendarImageReader", "Unable to remove a temporary calendar image")
    return removed
}

private data class CalendarOcrPage(val text: String, val enlargedName: String, val preview: File?, val note: String? = null)

/** Bundled Japanese OCR is independent of the selected LLM and never uploads the image. */
internal class CalendarImageReader(
    context: Context,
    private val recognize: suspend (Bitmap) -> Text = ::recognizeJapaneseTextOwned,
) {
    private val app = context.applicationContext

    suspend fun prepare(prompt: String, images: List<Uri>): CalendarPreparedInput {
        val sources = mutableListOf<File>()
        val previews = mutableListOf<File>()
        try {
            return withContext(Dispatchers.IO) {
                removePreviousProcessImages(app.cacheDir)
                val assets = BundledAgentSkills(app)
                val skill = assets.load("google-calendar").also {
                    require(it.body.isNotBlank())
                    assets.readReference("google-calendar", "references/android.md")
                }
                check(skill.name == "google-calendar")
                prepareOcrSources(images, sources)
                val texts = mutableListOf<String>()
                val notes = mutableListOf<String>()
                val pages = mutableListOf<CalendarOcrPage>()
                for ((index, file) in sources.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    try {
                        val page = readAppointmentPage(Uri.fromFile(file), previews)
                        pages += page
                        page.note?.let(notes::add)
                        if (page.text.isBlank()) notes += "画像${index + 1}の文字を読み取れませんでした。内容を入力してください。"
                        else texts += page.text
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { notes += "画像${index + 1}を読み取れませんでした。内容を入力してください。" }
                }
                val source = texts.joinToString("\n\n").take(24_000)
                val draft = calendarAppointmentDraft(prompt, source, Clock.systemDefaultZone(), pages.joinToString("\n") { it.enlargedName })
                val reviewName = sources.isNotEmpty() && draft.facilityCandidates.isNotEmpty()
                val preview = pages.firstOrNull { calendarFacilityCandidates(it.text + "\n" + it.enlargedName).isNotEmpty() }?.preview
                // Only the selected crop is needed by the review. Retry any failed removal when it ends.
                val otherPreviews = previews.filter { it != preview }.filterNot(::deleteCalendarImage)
                CalendarPreparedInput(
                    draft.copy(notes = draft.notes + notes, facilityReviewRequired = reviewName, facilityNameConfirmed = !reviewName),
                    source, sources.toList(), File(app.filesDir, "chat_attachments"), preview, otherPreviews,
                )
            }
        } catch (failure: Throwable) {
            // Track files outside withContext so cancellation while delivering its result also releases them.
            withContext(NonCancellable + Dispatchers.IO) {
                sources.forEach(::deleteCalendarImage)
                previews.forEach(::deleteCalendarImage)
            }
            throw failure
        }
    }

    suspend fun read(uri: Uri): String = readJapaneseImageText(app, uri)

    /** Receipt lettering must not pass through the chat model's lossy JPEG thumbnail. */
    private suspend fun prepareOcrSources(images: List<Uri>, files: MutableList<File>) {
        require(images.size <= ChatAttachmentImagePreparer.MAX_ATTACHMENTS)
        if (images.isEmpty()) return
        val directory = File(app.cacheDir, "calendar-ocr-sources")
        check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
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
    }

    private suspend fun readAppointmentPage(uri: Uri, previews: MutableList<File>): CalendarOcrPage {
        val original = ChatAttachmentImagePreparer.decodeScaled(app, uri, 2400)
        try {
            // Each task owns its bitmap, including after coroutine cancellation.
            val full = recognize(requireNotNull(original.copy(Bitmap.Config.ARGB_8888, false)))
            var preview: File? = null
            return try {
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
                    val directory = File(app.cacheDir, "calendar-name-previews")
                    check(directory.isDirectory || directory.mkdirs() || directory.isDirectory)
                    val file = File.createTempFile("preview_", ".png", directory)
                    previews += file
                    file.outputStream().use { check(crop.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                    preview = file
                    val scale = minOf(4f, 2400f / maxOf(crop.width, crop.height))
                    val scaled = Bitmap.createScaledBitmap(crop, (crop.width * scale).toInt().coerceAtLeast(1),
                        (crop.height * scale).toInt().coerceAtLeast(1), true)
                    zoom = if (scaled === crop) requireNotNull(crop.copy(Bitmap.Config.ARGB_8888, false)) else scaled
                } finally { if (crop !== original) crop.recycle() }
                CalendarOcrPage(full.text, recognize(zoom).text, preview)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { CalendarOcrPage(full.text, "", preview, "医療機関名の拡大読み取りができませんでした。元画像と照合してください。") }
        } finally { original.recycle() }
    }

    private companion object {
        private val initializedCaches = mutableSetOf<File>()

        // Calendar images belong to the current UI process. Recover crops left by earlier
        // versions or a killed process before any request in this process creates files.
        @Synchronized
        private fun removePreviousProcessImages(cache: File) {
            if (!initializedCaches.add(cache)) return
            for (name in listOf("calendar-ocr-sources", "calendar-name-previews")) {
                File(cache, name).listFiles().orEmpty()
                    .filter { it.isFile && it.extension == "png" }
                    .forEach(::deleteCalendarImage)
            }
        }
    }
}
