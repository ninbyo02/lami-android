package io.github.ninbyo02.lami.db

import android.database.sqlite.SQLiteException
import androidx.room.withTransaction
import io.github.ninbyo02.lami.db.entity.ChatAttachmentReferences
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONException

internal class ChatAttachmentCleanup(
    private val database: ChatDatabase,
    private val filesDirectory: File,
    private val deleteFile: (Path) -> Unit = ::deleteRegularFile,
) {
    private val dao = database.attachmentDeletionDao()

    suspend fun watchPending() {
        while (currentCoroutineContext().isActive) {
            val drained = try {
                dao.observePending().first { it }
                drainPending()
            } catch (_: SQLiteException) {
                false
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            }
            if (!drained) delay(RETRY_DELAY_MS)
        }
    }

    // Run after the chat deletion commits. A separate transaction keeps the live
    // reference check and file removal serialized with message writes.
    suspend fun drainPending(): Boolean = database.withTransaction {
        val pending = dao.pending()
        if (pending.isEmpty()) return@withTransaction true
        val root = filesDirectory.canonicalFile.resolve("chat_attachments").toPath()
        val livePaths = dao.liveReferences().flatMap { it.managedPaths(root) }.toSet()
        var drained = true
        for (entry in pending) {
            try {
                entry.attachments.managedPaths(root).distinct().filterNot(livePaths::contains).forEach(deleteFile)
                dao.remove(entry.id)
            } catch (_: IOException) {
                drained = false
            } catch (_: SecurityException) {
                drained = false
            }
        }
        drained
    }

    private fun ChatAttachmentReferences.managedPaths(root: Path): List<Path> {
        val references = listOfNotNull(attachmentUriString) + attachmentUriStringsJson?.let { raw ->
            try {
                val array = JSONArray(raw)
                List(array.length()) { array.opt(it) as? String }.filterNotNull()
            } catch (_: JSONException) {
                // Older callers could store a raw URI in the list field.
                listOf(raw)
            }
        }.orEmpty()
        return references.mapNotNull { reference ->
            val file = try {
                File(URI(reference))
            } catch (_: IllegalArgumentException) {
                return@mapNotNull null
            } catch (_: URISyntaxException) {
                return@mapNotNull null
            }
            file.canonicalFile.toPath().takeIf { it != root && it.startsWith(root) }
        }
    }

    private companion object {
        const val RETRY_DELAY_MS = 30_000L
    }
}

private fun deleteRegularFile(path: Path) {
    val attributes = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        return
    }
    if (attributes.isRegularFile) Files.deleteIfExists(path)
}
