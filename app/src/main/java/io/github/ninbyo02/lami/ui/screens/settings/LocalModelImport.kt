package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.GenieXProjector
import io.github.ninbyo02.lami.geniex.GgufModelPolicy
import io.github.ninbyo02.lami.geniex.GgufProjectorCapabilities
import io.github.ninbyo02.lami.geniex.isGgufModelName
import io.github.ninbyo02.lami.geniex.isLiteRtModelName
import io.github.ninbyo02.lami.geniex.isLocalModelName
import io.github.ninbyo02.lami.models.DownloadedModelFile
import io.github.ninbyo02.lami.models.ModelPackage
import io.github.ninbyo02.lami.models.PinnedModelDownloader
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class LocalModelDocument(val uri: Uri, val name: String, val size: Long?)

internal suspend fun readLocalModelDocuments(context: Context, uris: List<Uri>) =
    withContext(Dispatchers.IO) {
        uris.map { uri ->
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null,
            )?.use { cursor ->
                check(cursor.moveToFirst()) { "ファイルの情報を取得できません" }
                val name = cursor.getString(0) ?: error("ファイル名を取得できません")
                require(isLocalModelName(name)) { ".litertlm または .gguf を選択してください" }
                LocalModelDocument(uri, name, if (cursor.isNull(1)) null else cursor.getLong(1).takeIf { it > 0 })
            } ?: error("ファイルの情報を取得できません")
        }
    }

internal object LocalModelImport {
    private val lock = Mutex()

    private data class CopiedModel(val document: LocalModelDocument, val file: File, val sha256: String?)
    private data class ImportedModel(
        val name: String,
        val file: File,
        val body: CopiedModel,
        val genieX: GenieXModel? = null,
        val projector: CopiedModel? = null,
    )

    suspend fun availableBytes(context: Context): Long = lock.withLock {
        withContext(Dispatchers.IO) {
            clearInterruptedImports(context.filesDir.resolve("local_models/geniex"))
            context.filesDir.usableSpace
        }
    }

    private fun clearInterruptedImports(directory: File) {
        // The lock excludes active copies when reclaiming space after process death.
        directory.listFiles { file -> file.isDirectory && file.name.startsWith(".import-") }
            ?.forEach(File::deleteRecursively)
    }

    suspend fun register(
        context: Context,
        prefs: SettingsPreferences,
        slot: LocalModelSlot,
        documents: List<LocalModelDocument>,
        forProjector: GenieXModel? = null,
        onProgress: suspend (Long) -> Unit,
    ) = lock.withLock {
        withContext(Dispatchers.IO) {
            require(documents.size in 1..2) { "モデル本体と mmproj を合わせて2ファイルまで選択できます" }
            require(slot != LocalModelSlot.GenieXShared || documents.all { isGgufModelName(it.name) }) {
                "GenieX には .gguf ファイルを選択してください"
            }
            require(documents.size == 1 || documents.all { isGgufModelName(it.name) }) {
                "まとめて登録する場合は GGUF のモデル本体と mmproj を選択してください"
            }
            require(forProjector == null || documents.size == 1 && isGgufModelName(documents.single().name)) {
                "mmproj の .gguf ファイルを選択してください"
            }
            val root = File(context.filesDir, "local_models")
            val geniex = root.resolve("geniex")
            check(geniex.isDirectory || geniex.mkdirs()) { "モデルの保存先を作成できません" }
            clearInterruptedImports(geniex)
            check(documents.sumOf { it.size ?: 0L } <= root.usableSpace) { "モデルの保存に必要な空き容量がありません" }
            val staging = geniex.resolve(".import-" + UUID.randomUUID())
            check(staging.mkdir()) { "一時保存先を作成できません" }
            val published = mutableListOf<File>()
            var committed = false
            try {
                val oldPath = slot.filePathFlow(prefs).first()
                val known = prefs.genieXModelsFlow.first()
                var total = 0L
                val copied = documents.mapIndexed { index, document ->
                    copy(context, document, staging.resolve(index.toString()), root.usableSpace) { bytes ->
                        total += bytes
                        onProgress(total)
                    }
                }
                currentCoroutineContext().ensureActive()
                val attached = forProjector?.let { model ->
                    check(known[model.path] == model) { "モデルの設定が変わりました。選び直してください" }
                    val projector = copied.single()
                    val capabilities = requireNotNull(GgufModelPolicy.inspectProjector(projector.file)) {
                        "画像または音声に対応する mmproj を選択してください"
                    }
                    attachProjector(model, model.modelFile, projector, capabilities)
                }
                val imported = if (forProjector == null) {
                    prepareModel(copied, known, slot, root, geniex)
                } else null
                currentCoroutineContext().ensureActive()
                // Commit the checked files and their preferences together from the user's point of view.
                withContext(NonCancellable) {
                    if (attached != null) {
                        publish(copied.single().file, checkNotNull(attached.projectorStorageFile()), published)
                        prefs.updateGenieXModel(attached)
                    } else {
                        val model = checkNotNull(imported)
                        publish(model.body.file, model.file, published)
                        if (model.projector != null) {
                            val target = checkNotNull(model.genieX?.projectorStorageFile())
                            publish(model.projector.file, target, published)
                        }
                        slot.saveModelInfo(prefs, model.name, model.file.absolutePath, model.genieX)
                    }
                    committed = true
                    val updated = attached ?: imported?.genieX
                    if (updated != null) {
                        val previous = known[updated.path]?.projectorStorageFile()
                        if (previous != updated.projectorStorageFile()) previous?.delete()
                    }
                    if (imported != null && oldPath != imported.file.absolutePath) {
                        deleteUnusedLiteRt(root, prefs, oldPath)
                    }
                }
            } finally {
                if (!committed) published.forEach(File::delete)
                staging.deleteRecursively()
            }
        }
    }

    /** Same registry, paths and compatibility checks as SAF, without a second multi-GB copy.
     * Downloaded models are registered but not selected; an existing voice or model remains active.
     */
    suspend fun registerDownload(
        context: Context,
        prefs: SettingsPreferences,
        model: ModelPackage,
        files: List<DownloadedModelFile>,
    ) = lock.withLock {
        withContext(Dispatchers.IO) {
            require(files.map { it.pin } == model.files(files.size == 2))
            val root = context.filesDir.resolve("local_models")
            val geniex = root.resolve("geniex")
            check(geniex.isDirectory || geniex.mkdirs()) { "モデルの保存先を作成できません" }
            val staging = context.noBackupFilesDir.resolve("model-downloads/${model.id}/${model.revision}").canonicalFile
            val copied = files.map { download ->
                val source = download.file
                val installed = installedModelArtifact(context.filesDir, model, download.pin)
                val installedSource = source.absoluteFile == installed && source.canonicalFile == installed
                check((source.parentFile?.canonicalFile == staging && source.canonicalFile == source.absoluteFile &&
                    source.name == download.pin.name + ".part") ||
                    installedSource) { "無効なモデル保存元です" }
                check(source.isFile && source.length() == download.pin.bytes)
                CopiedModel(LocalModelDocument(Uri.fromFile(source), download.pin.name, download.pin.bytes),
                    source, download.pin.sha256)
            }
            val known = prefs.genieXModelsFlow.first()
            val prepared = prepareModel(copied, known, LocalModelSlot.GenieXShared, root, geniex)
            val candidate = checkNotNull(prepared.genieX)
            val old = known[candidate.path]
            val entry = if (old == null) candidate else candidate.copy(displayName = old.displayName)
            // Never replace an existing projector association from a different import.
            if (prepared.projector != null && old?.projectorStorageFile() != null) {
                check(old.projectorStorageFile() == entry.projectorStorageFile()) {
                    "別のmmprojが登録されています。既存の設定を確認してください"
                }
            }
            val moves = mutableListOf<Pair<File, File>>()
            val targets = listOf(prepared.body to prepared.file) +
                listOfNotNull(prepared.projector?.let { it to checkNotNull(entry.projectorStorageFile()) })
            for ((source, target) in targets) {
                check(target.canonicalFile == checkNotNull(target.parentFile).canonicalFile.resolve(target.name)) { "無効な保存先です" }
                if (target.exists()) {
                    check(target.isFile && target.length() == source.file.length() &&
                        (target.canonicalFile == source.file.canonicalFile ||
                            PinnedModelDownloader.sha256(target) == source.sha256)) {
                        "既存モデルの内容が異なります。上書きしません"
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                try {
                    for ((source, target) in targets) {
                        if (!target.exists()) {
                            check(source.file.renameTo(target)) { "検証済みモデルを保存できません" }
                            moves += source.file to target
                        }
                    }
                    prefs.registerGenieXModel(entry)
                } catch (failure: Exception) {
                    moves.asReversed().forEach { (source, target) -> target.renameTo(source) }
                    throw failure
                }
                // Registration is committed; only these verified staging files may be removed.
                files.filter { it.file.parentFile?.canonicalFile == staging }.forEach { it.file.delete() }
            }
        }
    }

    private fun prepareModel(
        files: List<CopiedModel>,
        known: Map<String, GenieXModel>,
        slot: LocalModelSlot,
        root: File,
        geniex: File,
    ): ImportedModel {
        val first = files.first()
        if (isLiteRtModelName(first.document.name)) {
            val safeName = first.document.name.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(180)
            // LiteRT's SM8750 resolver recognizes a numeric import prefix.
            val target = generateSequence(System.currentTimeMillis()) { it + 1L }
                .map { root.resolve(it.toString() + "_" + safeName) }
                .first { !it.exists() }
            return ImportedModel(first.document.name, target, first)
        }

        val checkedProjector = if (files.size == 2) {
            files.mapNotNull { file -> GgufModelPolicy.inspectProjector(file.file)?.let { file to it } }
                .singleOrNull() ?: error("GGUF のモデル本体と対応する mmproj を1つずつ選択してください")
        } else {
            null
        }
        val projector = checkedProjector?.first
        val body = files.first { it != projector }
        val canRequestNpu = GgufModelPolicy.requireUsableModel(
            body.file, if (slot == LocalModelSlot.NpuPreview) ComputeTarget.NPU else ComputeTarget.CPU,
        )
        val target = geniex.resolve(checkNotNull(body.sha256) + ".gguf")
        val entry = GenieXModel(
            body.document.name, target.absolutePath, canRequestNpu,
            projectorName = known[target.absolutePath]?.projectorName,
            projector = known[target.absolutePath]?.projector,
        )
        val pairedEntry = if (checkedProjector == null) entry else {
            attachProjector(entry, body.file, checkedProjector.first, checkedProjector.second)
        }
        return ImportedModel(body.document.name, target, body, pairedEntry, projector)
    }

    private fun attachProjector(
        model: GenieXModel,
        bodyFile: File,
        projector: CopiedModel,
        capabilities: GgufProjectorCapabilities,
    ): GenieXModel {
        require(capabilities.supportsImage || capabilities.supportsAudio) {
            "画像または音声に対応する mmproj を選択してください"
        }
        GgufModelPolicy.requireCompatibleProjector(bodyFile, capabilities)
        return model.copy(
            projectorName = projector.document.name,
            projector = GenieXProjector(
                sha256 = checkNotNull(projector.sha256),
                bytes = projector.file.length(),
                supportsImage = capabilities.supportsImage,
                supportsAudio = capabilities.supportsAudio,
            ),
        )
    }

    private fun publish(source: File, target: File, published: MutableList<File>) {
        if (target.isFile && target.length() == source.length()) return
        check(source.renameTo(target)) { "検証済みファイルを保存できません" }
        published += target
    }

    private suspend fun copy(
        context: Context,
        document: LocalModelDocument,
        destination: File,
        freeBytes: Long,
        onProgress: suspend (Long) -> Unit,
    ): CopiedModel {
        val digest = if (isGgufModelName(document.name)) MessageDigest.getInstance("SHA-256") else null
        val input = context.contentResolver.openInputStream(document.uri)
            ?: throw IOException("ファイルを開けません")
        var copied = 0L
        var unreported = 0L
        input.use { source ->
            destination.outputStream().use { output ->
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = source.read(buffer)
                    if (count < 0) break
                    copied += count
                    check(copied <= freeBytes) { "モデルの保存に必要な空き容量がありません" }
                    output.write(buffer, 0, count)
                    digest?.update(buffer, 0, count)
                    unreported += count
                    if (unreported >= 8L * buffer.size) {
                        onProgress(unreported)
                        unreported = 0
                    }
                }
                output.fd.sync()
            }
        }
        check(copied > 0 && (document.size == null || copied == document.size)) {
            "ファイルの読み込みが途中で終了しました"
        }
        if (unreported > 0) onProgress(unreported)
        return CopiedModel(document, destination, digest?.digest()?.joinToString("") { "%02x".format(it) })
    }

    suspend fun select(context: Context, prefs: SettingsPreferences, slot: LocalModelSlot, model: GenieXModel) =
        lock.withLock {
            withContext(Dispatchers.IO + NonCancellable) {
                check(prefs.genieXModelsFlow.first()[model.path] == model && model.modelFile.isFile) {
                    "登録済みモデルのファイルが見つかりません"
                }
                require(slot != LocalModelSlot.NpuPreview || model.canRequestNpu) { "NPU向けには Q4_0 の GGUF が必要です" }
                val oldPath = slot.filePathFlow(prefs).first()
                slot.saveModelInfo(prefs, model.displayName, model.path)
                deleteUnusedLiteRt(context.filesDir.resolve("local_models"), prefs, oldPath)
            }
        }

    suspend fun clear(context: Context, prefs: SettingsPreferences, slot: LocalModelSlot) = lock.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            val oldPath = slot.filePathFlow(prefs).first()
            slot.clearModelInfo(prefs)
            deleteUnusedLiteRt(context.filesDir.resolve("local_models"), prefs, oldPath)
        }
    }

    suspend fun removeProjector(prefs: SettingsPreferences, model: GenieXModel) = lock.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            check(prefs.genieXModelsFlow.first()[model.path] == model) { "モデルの設定が変わりました。選び直してください" }
            prefs.updateGenieXModel(model.copy(projectorName = null, projector = null))
            model.projectorStorageFile()?.delete()
        }
    }

    suspend fun deleteGguf(context: Context, prefs: SettingsPreferences, model: GenieXModel) = lock.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            val registry = prefs.modelInventoryRegistryFlow.first()
            check(registry.registered[model.path] == model) { "モデルの設定が変わりました。選び直してください" }
            check(!registry.isProtected(model.path)) { "選択中のモデルは削除できません" }
            val files = checkNotNull(managedGgufFiles(context.filesDir, model)) { "アプリ管理対象外のモデルは削除できません" }
            // A legacy projector can be shared by multiple registrations. Never unlink a referenced file.
            val references = registry.registered.values.filter { it.path != model.path }
                .flatMap { listOfNotNull(it.modelFile, it.projectorStorageFile()) }.map { it.canonicalFile }.toSet()
            val removable = files.filterNot { it in references }
            check(model.modelFile.canonicalFile in removable) { "別の登録から参照中のモデルです" }
            // Atomic preferences edit also rechecks all current and legacy selected paths.
            prefs.removeUnusedGenieXModel(model.path)
            var failed = false
            for (file in removable) {
                if (file.exists() && !file.delete()) failed = true
            }
            check(!failed) { "登録は解除しましたが一部のファイルを削除できませんでした。容量一覧を再確認してください" }
        }
    }

    private suspend fun deleteUnusedLiteRt(root: File, prefs: SettingsPreferences, path: String?) {
        if (path == null || !isLiteRtModelName(path)) return
        val file = File(path)
        if (file.parentFile != root ||
            prefs.localBaseModelFilePathFlow.first() == path ||
            prefs.localGenericModelFilePathFlow.first() == path
        ) return
        file.delete()
    }
}
