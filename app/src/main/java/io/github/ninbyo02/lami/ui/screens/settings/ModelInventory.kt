package io.github.ninbyo02.lami.ui.screens.settings

import io.github.ninbyo02.lami.asr.platform.model.ReazonSpeechModel
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.models.ModelCenterCatalog
import io.github.ninbyo02.lami.models.ModelRole
import io.github.ninbyo02.lami.models.PublicModelBundle
import io.github.ninbyo02.lami.models.PublicModelCatalog
import io.github.ninbyo02.lami.models.PublicModelInstaller
import java.io.File
import java.nio.file.Files

internal data class ModelInventoryRegistry(
    val registered: Map<String, GenieXModel>,
    val protectedPaths: Set<String>,
    val liteRtModels: Map<String, String>,
) {
    fun isProtected(path: String): Boolean {
        if (path in protectedPaths) return true
        val canonical = runCatching { File(path).canonicalFile }.getOrNull() ?: return true
        return protectedPaths.any { runCatching { File(it).canonicalFile == canonical }.getOrDefault(true) }
    }
}

private val bodyFileName = Regex("[0-9a-f]{64}\\.gguf")
private val projectorFileName = Regex("[0-9a-f]{64}(-[0-9a-f]{64})?\\.mmproj\\.gguf")

/** Allow the platform's own app-root alias, but no symlink underneath that trusted root. */
private fun ownedPath(root: File, candidate: File): File? = runCatching {
    val rawRoot = root.absoluteFile.toPath()
    val realRoot = root.canonicalFile.toPath()
    val raw = candidate.absoluteFile.toPath()
    val prefix = when {
        raw.startsWith(rawRoot) -> rawRoot
        raw.startsWith(realRoot) -> realRoot
        else -> error("outside")
    }
    val relative = prefix.relativize(raw)
    require(relative.nameCount > 0 && relative.none { it.toString() in setOf(".", "..") })
    var checked = realRoot
    for (segment in relative) {
        checked = checked.resolve(segment)
        require(!Files.isSymbolicLink(checked))
    }
    require(candidate.canonicalFile.toPath() == checked)
    checked.toFile()
}.getOrNull()

/** Only content-addressed app-owned paths may be removed; never follow a symlink. */
internal fun managedGgufFiles(filesRoot: File, model: GenieXModel): List<File>? = runCatching {
    val directory = filesRoot.canonicalFile.resolve("local_models/geniex")
    val body = checkNotNull(ownedPath(filesRoot, model.modelFile))
    require(body.parentFile == directory && bodyFileName.matches(body.name))
    val declaredProjector = model.projectorStorageFile()
    require(model.projectorName == null || declaredProjector != null)
    val projector = declaredProjector?.let { checkNotNull(ownedPath(filesRoot, it)) }
    if (projector != null) require(projector.parentFile == directory && projectorFileName.matches(projector.name))
    listOfNotNull(body, projector).also { files ->
        require(files.all { !it.exists() || it.isFile })
    }
}.getOrNull()

internal enum class InventoryState(val label: String) {
    REGISTERED("登録済み"),
    SAVED("保存済み（サイズ・配置確認）"),
    PARTIAL("途中データ"),
    UNREGISTERED("未登録ファイル"),
    MISSING("未導入・ファイル不足"),
    EXTERNAL("管理対象外・リンクなど"),
    NOT_AVAILABLE("配布・実行対応待ち"),
}

internal data class ModelInventoryEntry(
    val id: String,
    val role: ModelRole,
    val title: String,
    val version: String?,
    val status: InventoryState,
    val files: Map<File, Long> = emptyMap(),
    val selected: Boolean = false,
    val detail: String? = null,
    val removable: GenieXModel? = null,
    val partial: Boolean = false,
) {
    val bytes: Long get() = files.values.sum()
}

internal data class ModelInventorySnapshot(
    val entries: List<ModelInventoryEntry>,
    val availableBytes: Long,
) {
    // Shared references are counted only once. This is tracked payload size, not total app storage.
    val storedBytes: Long get() = entries.flatMap { it.files.entries }.associate { it.key to it.value }.values.sum()
    val partialBytes: Long get() = entries.filter { it.partial }
        .flatMap { it.files.entries }.associate { it.key to it.value }.values.sum()
}

/** Metadata-only inspection: no hashing, installation, runtime load or deletion. */
internal object ModelInventory {
    private fun files(root: File, candidates: Iterable<File>): Map<File, Long> =
        candidates.mapNotNull { candidate ->
            ownedPath(root, candidate)?.takeIf { it.isFile }?.let { it to it.length() }
        }.toMap()

    fun read(filesRoot: File, noBackupRoot: File, registry: ModelInventoryRegistry, includeLaya: Boolean,
             checkCancellation: () -> Unit = {}): ModelInventorySnapshot {
        val root = filesRoot.absoluteFile
        val noBackup = noBackupRoot.absoluteFile
        val entries = mutableListOf<ModelInventoryEntry>()
        val referenced = mutableSetOf<File>()
        for (model in registry.registered.values.sortedBy { it.displayName }) {
            checkCancellation()
            val paths = listOfNotNull(model.modelFile, model.projectorStorageFile())
            val measured = files(root, paths)
            referenced += paths.mapNotNull { ownedPath(root, it) }
            val managed = managedGgufFiles(root, model) != null
            val selected = registry.isProtected(model.path)
            val pin = ModelCenterCatalog.packages.firstOrNull {
                model.modelFile.nameWithoutExtension == it.body.sha256
            }
            val bodySize = measured[ownedPath(root, model.modelFile)] ?: 0L
            val bodyPresent = bodySize > 0 && (pin == null || bodySize == pin.body.bytes)
            val projectorPresent = model.projectorStorageFile()?.let { projector ->
                measured[ownedPath(root, projector)]?.let { it > 0 && model.projectorFile() == projector } == true
            } == true
            val projectorDetail = when {
                model.projectorName == null -> "mmprojなし"
                !projectorPresent -> "mmproj不足・サイズ不一致"
                pin?.projector != null && model.projector?.sha256 == pin.projector.sha256 &&
                    model.projector?.bytes == pin.projector.bytes -> "カタログ対応mmproj（内容未再検証）"
                else -> "手動・別版mmproj"
            }
            entries += ModelInventoryEntry(
                "gguf:" + model.path, ModelRole.LLM, model.displayName,
                pin?.let { "${it.title} / ${it.revision.take(12)}" + if (bodyPresent) "（内容未再検証）" else "（サイズ不一致・不足）" },
                when {
                    !managed -> InventoryState.EXTERNAL
                    !bodyPresent || (model.projectorName != null && !projectorPresent) -> InventoryState.MISSING
                    else -> InventoryState.REGISTERED
                },
                measured, selected,
                projectorDetail,
                removable = model.takeIf { managed && !selected },
            )
        }
        for ((path, title) in registry.liteRtModels) {
            checkCancellation()
            val file = File(path)
            val measured = files(root, listOf(file))
            ownedPath(root, file)?.let { referenced += it }
            entries += ModelInventoryEntry("litert:" + path, ModelRole.LLM, title, null,
                if (measured.isNotEmpty()) InventoryState.REGISTERED else InventoryState.MISSING,
                measured, selected = true, detail = "LiteRT-LM・選択中。解除は既存のローカルモデル設定で行います。")
        }

        for (path in registry.protectedPaths.sorted()) {
            if (path in registry.registered || path in registry.liteRtModels) continue
            val file = File(path)
            val local = ownedPath(root, file)
            if (local != null && local in referenced) continue
            local?.let { referenced += it }
            entries += ModelInventoryEntry("protected:" + path, ModelRole.LLM, file.name, null,
                if (files(root, listOf(file)).isEmpty()) InventoryState.MISSING else InventoryState.UNREGISTERED,
                files(root, listOf(file)), selected = true, detail = "旧設定または未登録の選択参照。自動削除しません。")
        }

        // Recognize orphaned content-addressed GGUF and projector files without recursively walking app storage.
        val geniex = root.canonicalFile.resolve("local_models/geniex")
        if (ownedPath(root, geniex) != null) {
            geniex.listFiles()?.sortedBy { it.name }?.forEach { file ->
                checkCancellation()
                if (file !in referenced && (bodyFileName.matches(file.name) || projectorFileName.matches(file.name))) {
                    val measured = files(root, listOf(file))
                    if (measured.isNotEmpty()) {
                        val known = ModelCenterCatalog.packages.firstOrNull { pin ->
                            file.name == "${pin.body.sha256}.gguf" ||
                                pin.projector?.let { file.name == "${pin.body.sha256}-${it.sha256}.mmproj.gguf" } == true
                        }
                        entries += ModelInventoryEntry("orphan:" + file.name, ModelRole.LLM,
                            (known?.title ?: file.name.take(12)) + if (projectorFileName.matches(file.name)) " mmproj" else " GGUF",
                            known?.revision?.take(12), InventoryState.UNREGISTERED, measured,
                            selected = registry.isProtected(file.absolutePath), detail = "自動削除しません。登録・取得時に再検証されます。")
                    }
                }
            }
        }

        // Only current reviewed revisions are resumable. Unknown prior revisions are never swept automatically.
        for (model in ModelCenterCatalog.packages) {
            checkCancellation()
            val staging = noBackup.resolve("model-downloads/${model.id}/${model.revision}")
            val measured = files(noBackup, model.artifacts.map { staging.resolve(it.name + ".part") })
            if (measured.isNotEmpty()) entries += ModelInventoryEntry("partial:" + model.id, ModelRole.LLM,
                model.title, model.revision.take(12), InventoryState.PARTIAL, measured,
                detail = "モデルセンターの同じモデルから再開・途中ファイル削除ができます。", partial = true)
        }

        for (bundle in PublicModelBundle.entries) {
            checkCancellation()
            val recipe = PublicModelCatalog.recipe(bundle)
            val paths = (listOf(recipe.relativeDirectory) + recipe.legacyDirectories).flatMap { directory ->
                recipe.files.map { root.resolve(directory).resolve(it.destination) }
            }
            val measured = files(root, paths)
            if (bundle == PublicModelBundle.LAYA_SM8750 && !includeLaya && measured.isEmpty()) continue
            val matches = try {
                PublicModelInstaller(root.toPath()).installedDirectory(recipe, checkCancellation) != null
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { false }
            checkCancellation()
            entries += ModelInventoryEntry("bundle:" + bundle.id,
                if (bundle == PublicModelBundle.LAYA_SM8750) ModelRole.ROUTER else ModelRole.TTS,
                bundle.label, "ローカル固定レシピ / 公開版未確定",
                if (matches) InventoryState.SAVED else InventoryState.MISSING, measured,
                detail = if (bundle == PublicModelBundle.LAYA_SM8750 && !includeLaya) "保存データのみ表示。このAPKではLaya取り込み・実行を案内しません。"
                    else "音声・補助モデルの取り込みで管理します。実行可否は別判定。")
        }

        val asr = ReazonSpeechModel.manifest
        val asrDir = noBackup.resolve("asr-models/${asr.id}/${asr.version}/${asr.contentFingerprint}")
        val asrStaging = root.resolve("model-import/${asr.id}")
        val installedAsr = files(noBackup, asr.filesByRole.values.map { asrDir.resolve(it.relativePath) })
        val stagedAsr = files(root, asr.filesByRole.values.map { asrStaging.resolve(it.relativePath) })
        val complete = asr.filesByRole.values.all { installedAsr[ownedPath(noBackup, asrDir.resolve(it.relativePath))] == it.sizeBytes }
        entries += ModelInventoryEntry("asr:" + asr.id, ModelRole.ASR, "ReazonSpeech K2 v2", asr.version,
            if (complete) InventoryState.SAVED else InventoryState.MISSING, installedAsr,
            detail = "日本語音声認識のカードから検証・導入します。同梱APK分は容量集計対象外。")
        if (stagedAsr.isNotEmpty()) entries += ModelInventoryEntry("asr:staged", ModelRole.ASR,
            "ReazonSpeech 取り込みデータ", asr.version, InventoryState.PARTIAL, stagedAsr, partial = true)
        for ((role, label) in listOf(ModelRole.VISION to "独立画像認識", ModelRole.EMBEDDING to "Embedding", ModelRole.VLA to "VLA")) {
            entries += ModelInventoryEntry("role:" + role.name, role, label, null, InventoryState.NOT_AVAILABLE)
        }
        return ModelInventorySnapshot(entries, root.usableSpace)
    }
}
