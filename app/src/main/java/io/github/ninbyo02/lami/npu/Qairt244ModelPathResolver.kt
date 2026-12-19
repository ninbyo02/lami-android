package io.github.ninbyo02.lami.npu

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

object Qairt244ModelPathResolver {
    const val CANONICAL_MODEL_BASENAME = "ninbyo02-gemma-4-E2B-it-SM8750-NPU.litertlm"
    const val LEGACY_MODEL_BASENAME = "gemma-4-E2B-it_qualcomm_sm8750.litertlm"
    private val COMPATIBLE_MODEL_BASENAMES = setOf(CANONICAL_MODEL_BASENAME, LEGACY_MODEL_BASENAME)
    private val TIMESTAMPED_MODEL_BASENAME = Regex("^\\d+_(?:${COMPATIBLE_MODEL_BASENAMES.joinToString("|") { Regex.escape(it) }})$")

    data class RequiredSm8750ModelInfo(
        val resolvedModelBasename: String,
        val canonicalModelBasename: String,
        val timestampPrefixStripped: Boolean,
        val required: Boolean,
    )

    data class Resolution(
        val path: String?,
        val reasonCode: String,
        val candidates: List<String>,
        val checkedPath: String?,
        val checkedExists: Boolean?,
        val checkedCanRead: Boolean?,
        val checkedLength: Long?,
    ) {
        val resolved: Boolean = path != null && reasonCode == REASON_OK
        val modelInfo: RequiredSm8750ModelInfo? =
            path?.let(Qairt244ModelPathResolver::requiredSm8750ModelInfo)
    }

    data class CleanupResult(
        val selectedPathValid: Boolean,
        val deletedPaths: List<String>,
        val failedPaths: List<String>,
    )

    internal data class ModelFileSnapshot(
        val path: String,
        val size: Long,
        val lastModified: FileTime,
        val fileKey: Any?,
    )

    fun resolve(
        context: Context,
        preferredModelPath: String? = null,
    ): Resolution = resolve(
        localModelsDir = context.applicationContext.filesDir.resolve("local_models"),
        preferredModelPath = preferredModelPath,
    )

    fun resolve(
        localModelsDir: File,
        preferredModelPath: String? = null,
    ): Resolution {
        val litertlmFiles = localModelsDir
            .listFiles { file -> file.isFile && file.extension.equals("litertlm", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        val executionCandidates = litertlmFiles.filter(::isCompatibleSm8750Model)
        val candidatePaths = executionCandidates.map { it.absolutePath }

        preferredModelPath?.trim()?.takeIf { it.isNotBlank() }?.let { preferredPath ->
            val modelsDirectory = runCatching { localModelsDir.canonicalFile }.getOrNull()
            val preferred = runCatching { File(preferredPath).canonicalFile }.getOrNull()
            val preferredExists = preferred?.exists() ?: false
            val preferredCanRead = preferred?.canRead() ?: false
            val preferredLength = preferred?.length() ?: 0L
            val preferredIsManaged = preferred?.parentFile == modelsDirectory
            val preferredIsCompatible = preferred?.let(::isCompatibleSm8750Model) == true
            val preferredValid =
                preferredIsManaged &&
                    preferredIsCompatible &&
                    preferred.isFile &&
                    preferredExists &&
                    preferredCanRead &&
                    preferredLength > 0L
            return Resolution(
                path = preferred?.absolutePath.takeIf { preferredValid },
                reasonCode = if (preferredValid) REASON_OK else REASON_MODEL_FILE_INVALID,
                candidates = candidatePaths,
                checkedPath = preferred?.absolutePath ?: preferredPath,
                checkedExists = preferredExists,
                checkedCanRead = preferredCanRead,
                checkedLength = preferredLength,
            )
        }

        if (executionCandidates.isEmpty()) {
            return Resolution(
                path = null,
                reasonCode = REASON_MODEL_FILE_NOT_FOUND,
                candidates = emptyList(),
                checkedPath = null,
                checkedExists = null,
                checkedCanRead = null,
                checkedLength = null,
            )
        }

        if (executionCandidates.size > 1) {
            return Resolution(
                path = null,
                reasonCode = REASON_MODEL_FILE_AMBIGUOUS,
                candidates = candidatePaths,
                checkedPath = null,
                checkedExists = null,
                checkedCanRead = null,
                checkedLength = null,
            )
        }

        return resolve(localModelsDir, executionCandidates.single().absolutePath)
    }

    internal fun snapshotBeforeLoad(modelPath: String): ModelFileSnapshot? {
        if (!isRequiredSm8750ModelPath(modelPath)) return null
        return try {
            val file = File(modelPath).canonicalFile
            val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (!attributes.isRegularFile || attributes.size() <= 0L) return null
            ModelFileSnapshot(file.path, attributes.size(), attributes.lastModifiedTime(), attributes.fileKey())
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** The caller must have successfully loaded the model captured by [loadedModel]. */
    internal fun cleanupOrphanedCompatibleCopies(
        localModelsDir: File,
        selectedModelPath: String,
        loadedModel: ModelFileSnapshot,
        protectedModelPath: String? = null,
    ): CleanupResult {
        val selectedResolution = resolve(localModelsDir, selectedModelPath)
        if (selectedResolution.path?.let(::snapshotBeforeLoad) != loadedModel) {
            return CleanupResult(
                selectedPathValid = false,
                deletedPaths = emptyList(),
                failedPaths = emptyList(),
            )
        }

        val protected = protectedModelPath?.let { runCatching { File(it).canonicalFile }.getOrNull() }
        val orphaned = selectedResolution.candidates
            .map(::File)
            .filter { candidate ->
                runCatching {
                    val canonical = candidate.canonicalFile
                    canonical.path != loadedModel.path && canonical != protected
                }.getOrDefault(false)
            }
        val deleted = mutableListOf<String>()
        val failed = mutableListOf<String>()
        orphaned.forEach { candidate ->
            if (!candidate.exists() || candidate.delete()) {
                deleted += candidate.absolutePath
            } else {
                failed += candidate.absolutePath
            }
        }
        return CleanupResult(
            selectedPathValid = true,
            deletedPaths = deleted,
            failedPaths = failed,
        )
    }

    private fun isCompatibleSm8750Model(file: File): Boolean {
        return isRequiredSm8750ModelPath(file.absolutePath)
    }

    fun isRequiredSm8750ModelPath(path: String): Boolean =
        requiredSm8750ModelInfo(path).required

    fun requiredSm8750ModelInfo(path: String): RequiredSm8750ModelInfo {
        val basename = File(path).name
        val timestamped = TIMESTAMPED_MODEL_BASENAME.matches(basename)
        return RequiredSm8750ModelInfo(
            resolvedModelBasename = basename,
            canonicalModelBasename = CANONICAL_MODEL_BASENAME,
            timestampPrefixStripped = timestamped,
            required = basename in COMPATIBLE_MODEL_BASENAMES || timestamped,
        )
    }

    const val REASON_OK = "ok"
    const val REASON_MODEL_FILE_NOT_FOUND = "model_file_not_found"
    const val REASON_MODEL_FILE_AMBIGUOUS = "model_file_ambiguous"
    const val REASON_MODEL_FILE_INVALID = "model_file_invalid"
}
