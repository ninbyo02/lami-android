package io.github.ninbyo02.lami.spaces

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class SpaceVersion(
    val id: String,
    val number: Int,
    val title: String,
    val savedAt: Long,
    val messageId: Int?,
    val restoredFrom: Int? = null,
)

internal class SpaceVersionChangedException : IOException()

internal data class SavedSpace(
    val version: SpaceVersion,
    val source: String,
    val page: String,
    val javaScript: String,
    val images: List<SpaceImage> = emptyList(),
)

internal data class SpaceDraftSelection(
    val id: String,
    val repair: SpaceRepairSource? = null,
    val addedImageIds: List<String> = emptyList(),
    val removedImageIds: List<String> = emptyList(),
)

private const val DELETION_PENDING = "cleanup.pending"

internal class SpaceStore internal constructor(private val directory: File) {
    private val lock = Mutex()
    private val draftsDirectory = directory.resolve("drafts")
    private val deletedDirectory = directory.resolve("deleted")
    private val placementFile = AtomicFile(directory.resolve("placements.json"))
    private val catalogState = MutableStateFlow<SpaceCatalog?>(null)
    private val calendarLinks = MutableStateFlow<Map<String, SpaceCalendarLink?>>(emptyMap())
    private val weatherPlaces = MutableStateFlow<Map<String, String?>>(emptyMap())
    val catalog = catalogState.asStateFlow()

    suspend fun loadCatalog() = withContext(Dispatchers.IO) {
        lock.withLock {
            if (catalogState.value == null) {
                deletedDirectory.listFiles().orEmpty().forEach { purgeDeletedFiles(it) }
                refreshLocked()
            }
        }
    }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        lock.withLock { refreshLocked() }
    }

    suspend fun isDeleted(id: String): Boolean = withContext(Dispatchers.IO) { wasDeleted(id) }

    suspend fun pendingDeletions(): List<String> = withContext(Dispatchers.IO) {
        lock.withLock {
            deletedDirectory.listFiles().orEmpty()
                .filter { isSpaceId(it.name) && it.resolve(DELETION_PENDING).isFile }
                .map(File::getName)
        }
    }

    suspend fun completeDeletion(id: String) = withContext(Dispatchers.IO) {
        require(isSpaceId(id))
        lock.withLock {
            Files.deleteIfExists(deletedDirectory.resolve(id).resolve(DELETION_PENDING).toPath())
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        require(isSpaceId(id))
        lock.withLock {
            val removed = deletedDirectory.resolve(id)
            if (!removed.isDirectory) {
                if (files(id).isEmpty()) throw FileNotFoundException("The space could not be read")
                if (!deletedDirectory.isDirectory && !deletedDirectory.mkdirs()) {
                    throw IOException("Could not create the space deletion directory")
                }
                val source = directory.resolve(id)
                val pending = source.resolve(DELETION_PENDING)
                if (!pending.isFile && !pending.createNewFile()) throw IOException("Could not mark space cleanup")
                // Keep the directory after purging so an old chat reply cannot re-create the space.
                Files.move(source.toPath(), removed.toPath(), StandardCopyOption.ATOMIC_MOVE)
            }
            val filesPurged = purgeDeletedFiles(removed)
            calendarLinks.value = calendarLinks.value - id
            weatherPlaces.value = weatherPlaces.value - id
            clearDeletedDrafts(id)
            val pinsPruned = pruneDeletedPins()
            refreshLocked()
            filesPurged && pinsPruned
        }
    }

    private fun wasDeleted(id: String): Boolean = isSpaceId(id) && deletedDirectory.resolve(id).isDirectory

    private fun purgeDeletedFiles(removed: File): Boolean {
        if (!isSpaceId(removed.name)) return true
        val contents = removed.listFiles() ?: return false
        return contents.filterNot { it.name == DELETION_PENDING }.map { it.deleteRecursively() }.all { it }
    }

    private fun clearDeletedDrafts(id: String) {
        draftsDirectory.listFiles().orEmpty()
            .map { it.name.removeSuffix(".bak").removeSuffix(".new") }
            .filter { (it.toIntOrNull() ?: 0) > 0 }
            .distinct()
            .forEach { name ->
                val draft = AtomicFile(draftsDirectory.resolve(name))
                if (runCatching { readDraftSelection(draft)?.id }.getOrNull() == id) draft.delete()
            }
    }

    fun calendarLink(id: String): Flow<SpaceCalendarLink?> = calendarLinks.map { it[id] }.distinctUntilChanged()

    suspend fun loadCalendarLink(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (id !in calendarLinks.value) {
                calendarLinks.value = calendarLinks.value + (id to readCalendarLink(calendarLinkFile(id)))
            }
        }
    }

    suspend fun setCalendarLink(id: String, link: SpaceCalendarLink?) = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = calendarLinkFile(id)
            if (link == null) {
                file.delete()
            } else {
                if (files(id).isEmpty()) throw FileNotFoundException("The saved space could not be read")
                val record = JSONObject().put("calendarId", link.calendarId).put("account", link.account)
                write(file, record.toString().toByteArray(Charsets.UTF_8))
            }
            if (readCalendarLink(file) != link) throw IOException("Could not verify the calendar connection")
            calendarLinks.value = calendarLinks.value + (id to link)
        }
    }

    fun weatherPlace(id: String): Flow<String?> = weatherPlaces.map { it[id] }.distinctUntilChanged()

    suspend fun loadWeatherPlace(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (id !in weatherPlaces.value && !wasDeleted(id)) {
                weatherPlaces.value = weatherPlaces.value + (id to readWeatherPlace(weatherPlaceFile(id)))
            }
        }
    }

    suspend fun setWeatherPlace(id: String, place: String?) = withContext(Dispatchers.IO) {
        require(place == null || (place.isNotBlank() && place.length <= 100))
        lock.withLock {
            if (files(id).isEmpty()) throw FileNotFoundException("The space could not be read")
            val file = weatherPlaceFile(id)
            if (place == null) file.delete() else write(file, place.toByteArray(Charsets.UTF_8))
            if (readWeatherPlace(file) != place) throw IOException("Could not verify the weather location")
            weatherPlaces.value = weatherPlaces.value + (id to place)
        }
    }

    suspend fun setPinned(id: String, location: SpaceLocation, pinned: Boolean) {
        require(isSpaceId(id))
        updatePlacements { current ->
            if (pinned && current[id] == null) throw FileNotFoundException("The space could not be read")
            val ids = current.placements[location]
            val next = if (pinned) (ids + id).distinct() else ids - id
            current.placements.withOrder(location, next)
        }
    }

    suspend fun movePin(id: String, location: SpaceLocation, offset: Int) {
        require(offset == -1 || offset == 1)
        updatePlacements { current ->
            val visible = current.pinned(location)
            val index = visible.indexOfFirst { it.id == id }
            val neighbor = visible.getOrNull(index + offset)
            if (index < 0 || neighbor == null) return@updatePlacements current.placements

            val ids = current.placements[location].toMutableList()
            Collections.swap(ids, ids.indexOf(id), ids.indexOf(neighbor.id))
            current.placements.withOrder(location, ids)
        }
    }

    suspend fun versions(id: String): List<SpaceVersion> = withContext(Dispatchers.IO) {
        lock.withLock { files(id).mapNotNull { read(it, id)?.version } }
    }

    suspend fun read(id: String, number: Int? = null): SavedSpace? = withContext(Dispatchers.IO) {
        lock.withLock {
            files(id).firstNotNullOfOrNull { file ->
                if (number == null || file.nameWithoutExtension.toIntOrNull() == number) read(file, id)
                else null
            }
        }
    }

    suspend fun accepted(id: String, messageId: Int): SpaceVersion? = withContext(Dispatchers.IO) {
        lock.withLock { acceptedLocked(id, messageId) }
    }

    suspend fun draftSelection(chatId: Int): SpaceDraftSelection? = withContext(Dispatchers.IO) {
        lock.withLock { readDraftSelection(draftFile(chatId))?.takeUnless { wasDeleted(it.id) } }
    }

    suspend fun chatsWithDrafts(): Set<Int> = withContext(Dispatchers.IO) {
        lock.withLock {
            draftsDirectory.listFiles().orEmpty()
                .mapNotNull { file -> file.name.toIntOrNull()?.takeIf { it > 0 && file.isFile } }
                .toSet()
        }
    }

    suspend fun setDraftSelection(chatId: Int, selection: SpaceDraftSelection?) = withContext(Dispatchers.IO) {
        require(selection == null || (isSpaceId(selection.id) &&
            validSpaceImageIds(selection.addedImageIds) && validSpaceImageIds(selection.removedImageIds)))
        lock.withLock {
            if (selection != null && wasDeleted(selection.id)) throw FileNotFoundException("The space was deleted")
            writeDraftSelection(draftFile(chatId), selection)
        }
    }

    fun image(spaceId: String, imageId: String): SpaceImage {
        require(isSpaceId(spaceId) && isSpaceId(imageId))
        val file = directory.resolve(spaceId).resolve("images").resolve("$imageId.webp")
        return SpaceImage(imageId, file)
    }

    suspend fun importDraftImages(
        context: Context,
        chatId: Int,
        selection: SpaceDraftSelection,
        uris: List<Uri>,
    ): SpaceDraftSelection = withContext(Dispatchers.IO) {
        require(uris.isNotEmpty() && selection.addedImageIds.size + uris.size <= SPACE_IMAGE_LIMIT)
        lock.withLock {
            val file = draftFile(chatId)
            if (wasDeleted(selection.id) || readDraftSelection(file) != selection) {
                throw IOException("The space draft changed")
            }
            val images = uris.map { image(selection.id, UUID.randomUUID().toString()) }
            val updated = selection.copy(addedImageIds = selection.addedImageIds + images.map(SpaceImage::id))
            try {
                for ((image, uri) in images.zip(uris)) {
                    currentCoroutineContext().ensureActive()
                    write(AtomicFile(image.file), encodeSpaceImage(context, uri))
                }
                currentCoroutineContext().ensureActive()
                writeDraftSelection(file, updated)
                updated
            } catch (failure: Throwable) {
                // Verify the draft before removing files if an error occurred around the commit.
                if (runCatching { readDraftSelection(file) }.getOrNull() == selection) {
                    images.forEach { AtomicFile(it.file).delete() }
                }
                throw failure
            }
        }
    }

    suspend fun finishDraftReply(chatId: Int, request: SpaceRequest) = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = draftFile(chatId)
            val selection = readDraftSelection(file)
            if (selection?.id == request.id && selection.repair == request.repairSource && !wasDeleted(request.id)) {
                val currentImages = latestLocked(request.id)?.images.orEmpty().map(SpaceImage::id)
                val updated = selection.copy(
                    repair = null,
                    addedImageIds = selection.addedImageIds - request.imageIds.toSet(),
                    removedImageIds = selection.removedImageIds.filter { it in currentImages },
                )
                if (updated != selection) writeDraftSelection(file, updated)
            }
        }
    }

    suspend fun save(
        request: SpaceRequest,
        messageId: Int,
        document: SpaceDocument,
        javaScript: String,
    ): SpaceVersion = withContext(Dispatchers.IO) {
        require(isSpaceId(request.id) && messageId > 0 && javaScript.isNotBlank() && validSpaceImageIds(request.imageIds))
        lock.withLock {
            if (wasDeleted(request.id)) throw FileNotFoundException("The space was deleted")
            acceptedLocked(request.id, messageId)?.let { return@withLock it }
            val versions = files(request.id)
            val latest = versions.firstOrNull()?.nameWithoutExtension?.toIntOrNull() ?: 0
            if (latest != request.baseVersion) {
                throw SpaceException("新しい版が保存されています。最新のスペースを開いて改版してください。")
            }
            val sourceVersion = request.repairSource?.version ?: latest
            val oldImages = versions.firstOrNull { it.nameWithoutExtension.toInt() == sourceVersion }
                ?.let { read(it, request.id) }?.images.orEmpty()
            val usedRemovedImage = oldImages.any { it.id !in request.imageIds && it.urlPath in document.source }
            if (usedRemovedImage) {
                throw SpaceException("外した画像素材への参照が残っています。新しいHTMLから参照を取り除いてください。")
            }
            val images = request.imageIds.map { image(request.id, it) }
            if (images.any { !it.file.isFile }) throw IOException("A space image could not be read")
            val version = SpaceVersion(request.id, latest + 1, document.title, System.currentTimeMillis(), messageId)
            saveLocked(SavedSpace(version, document.source, document.page, javaScript, images))
        }
    }

    suspend fun restore(id: String, fromVersion: Int, expectedLatest: Int): SpaceVersion = withContext(Dispatchers.IO) {
        require(isSpaceId(id) && fromVersion in 1 until expectedLatest)
        lock.withLock {
            val savedFiles = files(id)
            val latest = savedFiles.firstNotNullOfOrNull { read(it, id)?.version?.number }
                ?: throw FileNotFoundException("The space has no readable versions")
            if (latest != expectedLatest) throw SpaceVersionChangedException()
            val original = savedFiles.firstOrNull { it.nameWithoutExtension.toInt() == fromVersion }
                ?.let { read(it, id) } ?: throw FileNotFoundException("The selected space version could not be read")
            val restored = original.version.copy(
                number = savedFiles.first().nameWithoutExtension.toInt() + 1,
                savedAt = System.currentTimeMillis(),
                messageId = null,
                restoredFrom = fromVersion,
            )
            saveLocked(original.copy(version = restored))
        }
    }

    private fun saveLocked(space: SavedSpace): SpaceVersion {
        val version = space.version
        val folder = directory.resolve(version.id)
        if (!folder.isDirectory && !folder.mkdirs()) {
            throw IOException("Could not create the space directory")
        }
        val file = AtomicFile(folder.resolve("${version.number}.json"))
        val record = JSONObject()
            .put("title", version.title)
            .put("savedAt", version.savedAt)
            .put("messageId", version.messageId ?: 0)
            .put("restoredFrom", version.restoredFrom)
            .put("source", space.source)
            .put("page", space.page)
            .put("javaScript", space.javaScript)
            .put("imageIds", JSONArray(space.images.map(SpaceImage::id)))
            .toString().toByteArray(Charsets.UTF_8)
        write(file, record)
        if (read(file.baseFile, version.id) != space) {
            throw IOException("Could not verify the saved space version")
        }
        refreshLocked()
        return version
    }

    private fun draftFile(chatId: Int): AtomicFile {
        require(chatId > 0)
        return AtomicFile(draftsDirectory.resolve(chatId.toString()))
    }

    private fun writeDraftSelection(file: AtomicFile, selection: SpaceDraftSelection?) {
        if (selection == null) {
            file.delete()
        } else {
            val text = listOf(
                selection.id, selection.repair?.encode().orEmpty(), selection.addedImageIds.joinToString(" "),
                selection.removedImageIds.joinToString(" "),
            ).dropLastWhile(String::isEmpty).joinToString("\n")
            write(file, text.toByteArray(Charsets.UTF_8))
        }
        if (readDraftSelection(file) != selection) throw IOException("Could not verify the space draft")
    }

    private fun readDraftSelection(file: AtomicFile): SpaceDraftSelection? {
        val text = try {
            file.readFully().toString(Charsets.UTF_8)
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            return null
        }
        val lines = text.split('\n', limit = 4)
        val id = lines.first().takeIf(::isSpaceId) ?: return null
        val repair = lines.getOrNull(1)?.takeIf(String::isNotEmpty)?.let {
            SpaceRepairSource.decode(it) ?: throw IOException("Could not read the space repair source")
        }
        val imageIds = lines.getOrNull(2)?.takeIf(String::isNotEmpty)?.split(' ').orEmpty()
        val removed = lines.getOrNull(3)?.takeIf(String::isNotEmpty)?.split(' ').orEmpty()
        if (!validSpaceImageIds(imageIds) || !validSpaceImageIds(removed)) {
            throw IOException("Could not read the space draft images")
        }
        return SpaceDraftSelection(id, repair, imageIds, removed)
    }

    private fun calendarLinkFile(id: String): AtomicFile {
        require(isSpaceId(id))
        return AtomicFile(directory.resolve(id).resolve("calendar-link.json"))
    }

    private fun readCalendarLink(file: AtomicFile): SpaceCalendarLink? = try {
        val record = JSONObject(file.readFully().toString(Charsets.UTF_8))
        SpaceCalendarLink(record.getLong("calendarId"), record.getString("account"))
    } catch (missing: FileNotFoundException) {
        if (file.baseFile.exists()) throw missing
        null
    } catch (failure: JSONException) {
        throw IOException("Could not read the calendar connection", failure)
    }

    private fun weatherPlaceFile(id: String): AtomicFile {
        require(isSpaceId(id))
        return AtomicFile(directory.resolve(id).resolve("weather-place.txt"))
    }

    private fun readWeatherPlace(file: AtomicFile): String? = try {
        file.readFully().toString(Charsets.UTF_8).takeIf { it.isNotBlank() && it.length <= 100 }
    } catch (missing: FileNotFoundException) {
        if (file.baseFile.exists()) throw missing
        null
    }

    private fun write(file: AtomicFile, contents: ByteArray) {
        val output = file.startWrite()
        try {
            output.write(contents)
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
    }

    private suspend fun updatePlacements(change: (SpaceCatalog) -> SpacePlacements) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (catalogState.value == null) refreshLocked()
            val persisted = readPlacements()
            val current = checkNotNull(catalogState.value).copy(placements = persisted.withoutDeleted())
            val updated = change(current)
            if (updated != persisted) {
                write(placementFile, updated.toJson().toString().toByteArray(Charsets.UTF_8))
                if (readPlacements() != updated) throw IOException("Could not verify the space placement")
            }
            catalogState.value = current.copy(placements = updated)
        }
    }

    private fun pruneDeletedPins(): Boolean = try {
        val original = readPlacements()
        val updated = original.withoutDeleted()
        if (updated != original) {
            write(placementFile, updated.toJson().toString().toByteArray(Charsets.UTF_8))
        }
        readPlacements() == updated
    } catch (_: IOException) {
        false
    }

    private fun readPlacements(): SpacePlacements = try {
        SpacePlacements.fromJson(JSONObject(placementFile.readFully().toString(Charsets.UTF_8)))
    } catch (missing: FileNotFoundException) {
        if (placementFile.baseFile.exists()) throw missing
        SpacePlacements()
    } catch (failure: JSONException) {
        throw IOException("Could not read the space placements", failure)
    }

    private fun refreshLocked() {
        val spaces = directory.listFiles().orEmpty()
            .filter { it.isDirectory && isSpaceId(it.name) }
            .mapNotNull { latestLocked(it.name)?.version }
            .sortedByDescending(SpaceVersion::savedAt)
        val placements = try {
            readPlacements().withoutDeleted()
        } catch (_: IOException) {
            catalogState.value?.placements?.withoutDeleted() ?: SpacePlacements()
        }
        catalogState.value = SpaceCatalog(spaces, placements)
    }

    private fun SpacePlacements.withoutDeleted() =
        SpacePlacements(sidebar.filterNot(::wasDeleted), tabs.filterNot(::wasDeleted))

    private fun latestLocked(id: String): SavedSpace? = files(id).firstNotNullOfOrNull { read(it, id) }

    private fun acceptedLocked(id: String, messageId: Int): SpaceVersion? =
        files(id).firstNotNullOfOrNull { read(it, id)?.version?.takeIf { v -> v.messageId == messageId } }

    private fun files(id: String): List<File> {
        if (!isSpaceId(id) || wasDeleted(id)) return emptyList()
        return directory.resolve(id).listFiles().orEmpty()
            .filter { it.isFile && it.extension == "json" && (it.nameWithoutExtension.toIntOrNull() ?: 0) > 0 }
            .sortedByDescending { it.nameWithoutExtension.toInt() }
    }

    private fun read(file: File, id: String): SavedSpace? = runCatching {
        val json = JSONObject(AtomicFile(file).readFully().toString(Charsets.UTF_8))
        val number = file.nameWithoutExtension.toInt()
        val imageIds = json.optJSONArray("imageIds")?.let { array -> List(array.length(), array::getString) }.orEmpty()
        if (!validSpaceImageIds(imageIds)) throw IOException("Could not read the space images")
        SavedSpace(
            SpaceVersion(
                id = id,
                number = number,
                title = json.getString("title"),
                savedAt = json.getLong("savedAt"),
                messageId = json.getInt("messageId").takeIf { it > 0 },
                restoredFrom = json.optInt("restoredFrom").takeIf { it in 1 until number },
            ),
            json.getString("source"), json.getString("page"), json.getString("javaScript"),
            imageIds.map { image(id, it) },
        )
    }.getOrNull()

    companion object {
        @Volatile private var shared: SpaceStore? = null

        fun get(context: Context): SpaceStore = shared ?: synchronized(this) {
            shared ?: SpaceStore(context.applicationContext.filesDir.resolve("spaces")).also { shared = it }
        }
    }
}
