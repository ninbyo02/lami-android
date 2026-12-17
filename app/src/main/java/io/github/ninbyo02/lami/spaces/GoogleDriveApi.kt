package io.github.ninbyo02.lami.spaces

import java.time.Instant
import java.util.Locale
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject

internal const val SPACE_DRIVE_FILE_LIMIT = 15

internal data class SpaceDriveFolderRef(val id: String, val resourceKey: String? = null, val driveId: String? = null) {
    internal fun resourceHeaders(): Map<String, String> = resourceKey?.let { key ->
        mapOf("X-Goog-Drive-Resource-Keys" to "$id/$key")
    }.orEmpty()
}

internal data class SpaceDriveFolder(val ref: SpaceDriveFolderRef, val name: String)

internal data class SpaceDriveFile(val id: String, val name: String, val mimeType: String, val modifiedAt: Long?, val openUrl: String)

internal data class SpaceDriveFolders(val folders: List<SpaceDriveFolder>, val nextPageToken: String?)

internal data class SpaceDriveListing(val folder: SpaceDriveFolder, val files: List<SpaceDriveFile>, val checkedAt: Long)

internal class GoogleDriveApi(client: OkHttpClient = SpaceDataHttp.client) {
    private val http = SpaceDataHttp(client, SpaceConnectionIssue.SETUP_REQUIRED)

    suspend fun account(token: SpaceAccessGrant.Token): SpaceAccount {
        val url = service.newBuilder().addPathSegment("about")
            .addQueryParameter("fields", "user(permissionId,emailAddress)").build()
        val user = requireNotNull(http.get(url, token.value)).getJSONObject("user")
        val id = user.getString("permissionId")
        val email = user.getString("emailAddress").trim().lowercase(Locale.ROOT)
        if (id.isBlank() || email.isBlank()) throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
        return SpaceAccount(id, email)
    }

    suspend fun folder(token: SpaceAccessGrant.Token, ref: SpaceDriveFolderRef): SpaceDriveFolder {
        validateRef(ref)
        val url = filesEndpoint().addPathSegment(ref.id)
            .addQueryParameter("supportsAllDrives", "true")
            .addQueryParameter("fields", "id,name,mimeType,trashed,resourceKey,driveId")
            .build()
        val json = http.get(url, token.value, allowMissing = true, headers = ref.resourceHeaders())
        if (json == null || json.optBoolean("trashed") || json.optString("mimeType") != DRIVE_FOLDER_MIME) {
            throw SpaceConnectionFailure(SpaceConnectionIssue.RESOURCE_UNAVAILABLE)
        }
        return json.toFolder(ref.resourceKey)
    }

    suspend fun folders(token: SpaceAccessGrant.Token, parent: SpaceDriveFolderRef, pageToken: String?): SpaceDriveFolders {
        val page = list(token, parent, "mimeType = '$DRIVE_FOLDER_MIME'", "name_natural", 50,
            "id,name,resourceKey,driveId", pageToken)
        return SpaceDriveFolders(page.items.map { it.toFolder() }.distinctBy { it.ref.id }, page.next)
    }

    suspend fun listing(token: SpaceAccessGrant.Token, ref: SpaceDriveFolderRef): SpaceDriveListing {
        val linkedFolder = folder(token, ref)
        val files = linkedMapOf<String, SpaceDriveFile>()
        val seen = mutableSetOf<String>()
        var next: String? = null
        do {
            val page = list(token, linkedFolder.ref, "mimeType != '$DRIVE_FOLDER_MIME'", "modifiedTime desc",
                SPACE_DRIVE_FILE_LIMIT - files.size, "id,name,mimeType,modifiedTime,webViewLink,resourceKey", next)
            for (item in page.items) {
                val file = item.toFile()
                files[file.id] = file
            }
            next = page.next
            if (next != null && files.size < SPACE_DRIVE_FILE_LIMIT && (!seen.add(next) || seen.size == 8)) {
                throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
            }
        } while (next != null && files.size < SPACE_DRIVE_FILE_LIMIT)
        return SpaceDriveListing(linkedFolder, files.values.sortedByDescending(SpaceDriveFile::modifiedAt)
            .take(SPACE_DRIVE_FILE_LIMIT), System.currentTimeMillis())
    }

    private suspend fun list(
        token: SpaceAccessGrant.Token,
        parent: SpaceDriveFolderRef,
        mimeFilter: String,
        order: String,
        size: Int,
        fileFields: String,
        pageToken: String?,
    ): Page {
        validateRef(parent)
        val url = filesEndpoint()
            .addQueryParameter("q", "'${parent.id}' in parents and trashed = false and $mimeFilter")
            .addQueryParameter("orderBy", order)
            .addQueryParameter("pageSize", size.toString())
            .addQueryParameter("fields", "nextPageToken,incompleteSearch,files($fileFields)")
            .addQueryParameter("spaces", "drive")
            .addQueryParameter("supportsAllDrives", "true")
            .addQueryParameter("includeItemsFromAllDrives", "true")
            .apply { if (pageToken != null) addQueryParameter("pageToken", pageToken) }
            .build()
        val headers = parent.resourceHeaders()
        val shared = parent.driveId?.let { id ->
            val driveUrl = url.newBuilder().addQueryParameter("corpora", "drive").addQueryParameter("driveId", id).build()
            try {
                http.get(driveUrl, token.value, headers = headers)
            } catch (failure: SpaceConnectionFailure) {
                // A folder can be shared with someone who is not a member of its shared drive.
                if (failure.status != 403 && failure.status != 404) throw failure
                null
            }
        }
        val json = shared ?: requireNotNull(http.get(url, token.value, headers = headers))
        if (json.optBoolean("incompleteSearch")) throw SpaceConnectionFailure(SpaceConnectionIssue.UNAVAILABLE)
        val files = json.optJSONArray("files")
        val items = files?.let { array -> List(array.length()) { array.getJSONObject(it) } }.orEmpty()
        return Page(items, json.optionalText("nextPageToken"))
    }

    private data class Page(val items: List<JSONObject>, val next: String?)

    private fun JSONObject.toFolder(fallbackKey: String? = null): SpaceDriveFolder {
        val ref = SpaceDriveFolderRef(getString("id"), optionalText("resourceKey") ?: fallbackKey, optionalText("driveId"))
        validateRef(ref)
        return SpaceDriveFolder(ref, displayMailText(getString("name")))
    }

    private fun JSONObject.toFile(): SpaceDriveFile {
        val ref = SpaceDriveFolderRef(getString("id"), optionalText("resourceKey"))
        validateRef(ref)
        val url = optionalText("webViewLink")?.toHttpUrlOrNull()?.takeIf { it.isGoogleDriveLink() }
            ?: fallbackDriveLink(ref)
        return SpaceDriveFile(ref.id, displayMailText(getString("name")), getString("mimeType"),
            optionalText("modifiedTime")?.let { Instant.parse(it).toEpochMilli() }, url.toString())
    }

    private fun filesEndpoint() = service.newBuilder().addPathSegment("files")

    companion object {
        private const val DRIVE_FOLDER_MIME = "application/vnd.google-apps.folder"
        private val service = "https://www.googleapis.com/drive/v3/".toHttpUrl()
    }
}

private val driveIdentifier = Regex("[A-Za-z0-9_-]{1,256}")

private fun SpaceDriveFolderRef.isValid() = driveIdentifier.matches(id) &&
    (resourceKey == null || driveIdentifier.matches(resourceKey)) && (driveId == null || driveIdentifier.matches(driveId))

private fun validateRef(ref: SpaceDriveFolderRef) {
    if (!ref.isValid()) throw SpaceConnectionFailure(SpaceConnectionIssue.RESOURCE_UNAVAILABLE)
}

internal fun driveFolderRef(link: String): SpaceDriveFolderRef? {
    val url = link.trim().toHttpUrlOrNull()?.takeIf { it.isGoogleDriveLink() && it.host == "drive.google.com" } ?: return null
    val id = url.pathSegments.indexOf("folders").takeIf { it >= 0 }?.let { url.pathSegments.getOrNull(it + 1) }
        ?: url.takeIf { it.encodedPath == "/open" }?.queryParameter("id")
        ?: return null
    return SpaceDriveFolderRef(id, url.queryParameter("resourcekey")).takeIf { it.isValid() }
}

internal fun HttpUrl.isGoogleDriveLink(): Boolean =
    isHttps && port == 443 && host in setOf("drive.google.com", "docs.google.com") && username.isEmpty() && password.isEmpty()

private fun fallbackDriveLink(ref: SpaceDriveFolderRef) = "https://drive.google.com/open".toHttpUrl().newBuilder()
    .addQueryParameter("id", ref.id)
    .apply { ref.resourceKey?.let { addQueryParameter("resourcekey", it) } }
    .build()

private fun JSONObject.optionalText(key: String): String? = if (isNull(key)) null else optString(key).takeIf(String::isNotBlank)
