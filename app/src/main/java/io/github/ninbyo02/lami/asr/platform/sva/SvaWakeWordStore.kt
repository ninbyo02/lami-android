package io.github.ninbyo02.lami.asr.platform.sva

import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

internal enum class SvaLanguageSource(val label: String) {
    LAMI("LAMI独自"),
    QUALCOMM("Qualcomm"),
}

internal data class SvaWakeModel @JvmOverloads constructor(
    val bytes: ByteArray,
    val matchingScore: Int,
    val languageSource: SvaLanguageSource = SvaLanguageSource.QUALCOMM,
) : AutoCloseable {
    override fun close() = bytes.fill(0)
}

internal data class SvaEnrollmentInfo(
    val matchingScore: Int,
    val additionalTrainingAvailable: Boolean,
    val previousModelAvailable: Boolean,
    val languageSource: SvaLanguageSource,
)

/** Optional, device-local enrollment. The user's recordings and Qualcomm assets are not packaged. */
internal object SvaWakeWordStore {
    private const val MAGIC = 0x4c53564d
    private const val VERSION = 2
    private const val LEGACY_VERSION = 1
    private const val MAX_LANGUAGE_BYTES = 16 * 1024 * 1024
    private const val MAX_MODEL_FILE_BYTES = 1024 * 1024
    private const val VENDOR_PACKAGE = "com.quicinc.voice.activation"
    private const val LEGACY_VENDOR_PACKAGE = "com.qualcomm.qti.sva"
    private val languageLock = Any()
    private val enrollmentLock = Any()
    const val DEFAULT_THRESHOLD = 50
    val thresholdRange = 20..80
    private val mutableRevision = MutableStateFlow(0L)
    val revision = mutableRevision.asStateFlow()

    fun isQualcommDevice(context: Context): Boolean =
        (Build.SOC_MANUFACTURER.equals("Qualcomm", ignoreCase = true) || Build.SOC_MANUFACTURER.equals("QTI", ignoreCase = true)) &&
            vendorVersion(context) != null

    fun isEnabled(context: Context): Boolean = preferences(context).getBoolean("enabled", false)

    fun threshold(context: Context): Int = preferences(context).getInt("threshold", DEFAULT_THRESHOLD).coerceIn(thresholdRange)

    fun setThreshold(context: Context, threshold: Int) {
        require(threshold in thresholdRange)
        check(preferences(context).edit().putInt("threshold", threshold).commit())
        changed()
    }

    fun reuseLoadedModel(context: Context): Boolean = preferences(context).getBoolean("reuse_loaded_model", true)

    fun setReuseLoadedModel(context: Context, enabled: Boolean) {
        check(preferences(context).edit().putBoolean("reuse_loaded_model", enabled).commit())
        changed()
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        check(preferences(context).edit().putBoolean("enabled", enabled).commit())
        changed()
    }

    fun languageSource(context: Context): SvaLanguageSource {
        val saved = preferences(context).getString("language_source", null)
        return SvaLanguageSource.entries.firstOrNull { it.name == saved }
            ?: if (languageFile(context, SvaLanguageSource.QUALCOMM).isFile) {
                SvaLanguageSource.QUALCOMM
            } else SvaLanguageSource.LAMI
    }

    fun setLanguageSource(context: Context, source: SvaLanguageSource) {
        if (preferences(context).getString("language_source", null) == source.name) return
        check(preferences(context).edit().putString("language_source", source.name).commit())
        changed()
    }

    @JvmOverloads
    fun hasLanguageModel(context: Context, source: SvaLanguageSource = languageSource(context)): Boolean =
        synchronized(languageLock) {
            validLanguageFile(context, source) ||
                (source == SvaLanguageSource.LAMI && prepareBundledLanguage(context))
        }

    private fun validLanguageFile(context: Context, source: SvaLanguageSource): Boolean {
        try {
            val language = AtomicFile(languageFile(context, source)).openRead().use {
                it.readNBytes(MAX_LANGUAGE_BYTES + 1)
            }
            return try {
                when (source) {
                    SvaLanguageSource.LAMI -> SvaShellService.validLamiLanguage(context, language)
                    SvaLanguageSource.QUALCOMM -> SvaShellService.validQualcommLanguage(language)
                }
            } finally { language.fill(0) }
        } catch (_: Exception) { return false }
    }

    private fun prepareBundledLanguage(context: Context): Boolean = try {
        val language = context.assets.open(SvaShellService.LAMI_LANGUAGE_ASSET).use {
            it.readNBytes(MAX_LANGUAGE_BYTES + 1)
        }
        try {
            if (!SvaShellService.validLamiLanguage(context, language)) false
            else {
                writeAtomic(languageFile(context, SvaLanguageSource.LAMI), language)
                true
            }
        } finally { language.fill(0) }
    } catch (_: Exception) { false }

    @JvmOverloads
    fun languageModel(context: Context, source: SvaLanguageSource = languageSource(context)): File {
        check(hasLanguageModel(context, source)) { "UDK language model is unavailable" }
        return languageFile(context, source)
    }

    fun prepareLanguageModels(context: Context) {
        val selected = languageSource(context)
        setLanguageSource(context, selected)
        hasLanguageModel(context, SvaLanguageSource.LAMI)
        if (selected == SvaLanguageSource.QUALCOMM) importInstalledLanguageModel(context)
    }

    /** Accept the known UDK asset directly, or extract just that member of a user-selected APK. */
    fun importLanguageModel(context: Context, uri: Uri) {
        val language = context.contentResolver.openInputStream(uri)?.let(SvaLanguageModelFile::read)
            ?: error("Unable to open UDK language model")
        try { saveLanguage(context, language) } finally { language.fill(0) }
    }

    /** Prefer the vendor resources that are already installed on the user's phone. */
    fun importInstalledLanguageModel(context: Context): Boolean {
        if (hasLanguageModel(context, SvaLanguageSource.QUALCOMM)) return true
        for (name in listOf(VENDOR_PACKAGE, LEGACY_VENDOR_PACKAGE)) {
            val app = try {
                context.packageManager.getApplicationInfo(name, PackageManager.ApplicationInfoFlags.of(0))
            } catch (_: PackageManager.NameNotFoundException) { continue }
            for (path in listOfNotNull(app.sourceDir) + app.splitSourceDirs.orEmpty()) {
                val language = try { SvaLanguageModelFile.readApk(File(path)) }
                catch (_: Exception) { null } ?: continue
                try {
                    if (SvaShellService.validQualcommLanguage(language)) {
                        saveLanguage(context, language, select = false)
                        return true
                    }
                } finally { language.fill(0) }
            }
        }
        return false
    }

    suspend fun downloadLanguageModel(context: Context, address: String) {
        val language = SvaLanguageModelDownload.fetch(context.cacheDir, address)
        try { withContext(Dispatchers.IO) { saveLanguage(context, language) } }
        finally { language.fill(0) }
    }

    private fun saveLanguage(context: Context, language: ByteArray, select: Boolean = true) {
        val source = when {
            SvaShellService.validLamiLanguage(context, language) -> SvaLanguageSource.LAMI
            SvaShellService.validQualcommLanguage(language) -> SvaLanguageSource.QUALCOMM
            else -> error("Unsupported UDK language model")
        }
        synchronized(languageLock) {
            if (!validLanguageFile(context, source)) writeAtomic(languageFile(context, source), language)
        }
        if (select) setLanguageSource(context, source)
        changed()
    }

    fun read(context: Context, phrase: JapaneseWakeWord): SvaWakeModel? = synchronized(enrollmentLock) {
        readModel(context, phrase, modelFile(context))
    }

    private fun readModel(context: Context, phrase: JapaneseWakeWord, file: File): SvaWakeModel? {
        return try {
            DataInputStream(AtomicFile(file).openRead()).use { input ->
                if (input.readInt() != MAGIC) return@use null
                val version = input.readInt()
                if ((version != LEGACY_VERSION && version != VERSION) ||
                    input.readUTF() != Build.FINGERPRINT || input.readLong() != vendorVersion(context) ||
                    input.readUTF() != phrase.phrase || input.readUTF() != phrase.reading
                ) return@use null
                val source = if (version == LEGACY_VERSION) SvaLanguageSource.QUALCOMM
                    else SvaLanguageSource.valueOf(input.readUTF())
                val score = input.readInt()
                val size = input.readInt()
                if (score !in 0..100 || size !in 1..SvaSoundTrigger.MAX_MODEL_BYTES) return@use null
                val model = ByteArray(size)
                try {
                    input.readFully(model)
                    if (input.read() != -1) {
                        model.fill(0)
                        return@use null
                    }
                    SvaWakeModel(model, score, source)
                } catch (failure: Throwable) {
                    model.fill(0)
                    throw failure
                }
            }
        } catch (_: Exception) { null }
    }

    fun enrollmentInfo(context: Context, phrase: JapaneseWakeWord): SvaEnrollmentInfo? = synchronized(enrollmentLock) {
        read(context, phrase)?.use { model ->
            val activeId = modelIdentity(modelFile(context)) ?: return@synchronized null
            val previous = readModel(context, phrase, previousModelFile(context))?.use {
                modelIdentity(previousModelFile(context)) != activeId
            } == true
            SvaEnrollmentInfo(model.matchingScore,
                trainingFile(context, activeId).isFile && SvaTrainingRecordings.hasKey(), previous, model.languageSource)
        }
    }

    fun trainingRecordings(context: Context, phrase: JapaneseWakeWord): List<ShortArray>? = synchronized(enrollmentLock) {
        if (read(context, phrase)?.use { true } != true) return@synchronized null
        val id = modelIdentity(modelFile(context)) ?: return@synchronized null
        try {
            val encrypted = AtomicFile(trainingFile(context, id)).openRead().use {
                it.readNBytes(SvaTrainingRecordings.MAX_ENCRYPTED_BYTES + 1)
            }
            try { SvaTrainingRecordings.decrypt(encrypted, id) } finally { encrypted.fill(0) }
        } catch (_: Exception) { null }
    }

    /** Save only after successful training and HAL validation. Keep the last valid enrollment for rollback. */
    @JvmOverloads
    fun save(context: Context, phrase: JapaneseWakeWord, model: SvaWakeModel, recordings: List<ShortArray>? = null) {
        val encoded = encodeModel(context, phrase, model)
        try {
            synchronized(enrollmentLock) {
                val previous = read(context, phrase)?.use { checkNotNull(readModelFile(modelFile(context))) }
                try {
                    if (recordings != null) {
                        val id = modelIdentity(encoded)
                        val encrypted = SvaTrainingRecordings.encrypt(recordings, id)
                        try { writeAtomic(trainingFile(context, id), encrypted) } finally { encrypted.fill(0) }
                    }
                    if (previous != null && !previous.contentEquals(encoded)) {
                        writeAtomic(previousModelFile(context), previous)
                    }
                    writeAtomic(modelFile(context), encoded)
                    if (previous == null) AtomicFile(previousModelFile(context)).delete()
                    if (recordings == null) deleteTrainingFiles(context)
                } finally {
                    previous?.fill(0)
                    pruneTrainingFiles(context)
                }
            }
            changed()
        } finally { encoded.fill(0) }
    }

    fun restorePrevious(context: Context, phrase: JapaneseWakeWord) {
        synchronized(enrollmentLock) {
            require(readModel(context, phrase, previousModelFile(context))?.use { true } == true)
            val previous = checkNotNull(readModelFile(previousModelFile(context)))
            try {
                writeAtomic(modelFile(context), previous)
                AtomicFile(previousModelFile(context)).delete()
                pruneTrainingFiles(context)
            } finally { previous.fill(0) }
        }
        changed()
    }

    fun clearTrainingRecordings(context: Context) {
        synchronized(enrollmentLock) { deleteTrainingFiles(context) }
        changed()
    }

    private fun encodeModel(context: Context, phrase: JapaneseWakeWord, model: SvaWakeModel): ByteArray {
        val vendor = checkNotNull(vendorVersion(context))
        require(model.matchingScore in 0..100 && model.bytes.size in 1..SvaSoundTrigger.MAX_MODEL_BYTES)
        val output = ByteArrayOutputStream()
        DataOutputStream(output).use { data ->
            data.writeInt(MAGIC)
            data.writeInt(VERSION)
            data.writeUTF(Build.FINGERPRINT)
            data.writeLong(vendor)
            data.writeUTF(phrase.phrase)
            data.writeUTF(phrase.reading)
            data.writeUTF(model.languageSource.name)
            data.writeInt(model.matchingScore)
            data.writeInt(model.bytes.size)
            data.write(model.bytes)
        }
        return output.toByteArray()
    }

    private fun readModelFile(file: File): ByteArray? = try {
        val bytes = AtomicFile(file).openRead().use { it.readNBytes(MAX_MODEL_FILE_BYTES + 1) }
        if (bytes.size > MAX_MODEL_FILE_BYTES) {
            bytes.fill(0)
            null
        } else bytes
    } catch (_: Exception) { null }

    private fun modelIdentity(file: File): String? = readModelFile(file)?.let { bytes ->
        try { modelIdentity(bytes) } finally { bytes.fill(0) }
    }

    private fun modelIdentity(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    private fun writeAtomic(target: File, bytes: ByteArray) {
        val file = AtomicFile(target)
        val output = file.startWrite()
        try {
            output.write(bytes)
            file.finishWrite(output)
        } catch (failure: Throwable) {
            file.failWrite(output)
            throw failure
        }
    }

    private fun pruneTrainingFiles(context: Context) {
        val active = modelFile(context)
        val previous = previousModelFile(context)
        val activeId = modelIdentity(active)
        val previousId = modelIdentity(previous)
        // A storage error must not remove recordings belonging to an unreadable model.
        if ((active.exists() && activeId == null) || (previous.exists() && previousId == null)) return
        val keep = setOfNotNull(activeId, previousId)
        trainingDirectory(context).listFiles()?.forEach { file ->
            val name = file.name.removeSuffix(".new").removeSuffix(".bak")
            val id = name.removeSuffix(".bin")
            if (name.endsWith(".bin") && id !in keep) AtomicFile(File(file.parentFile, name)).delete()
        }
    }

    private fun deleteTrainingFiles(context: Context) {
        trainingDirectory(context).listFiles()?.forEach { file ->
            AtomicFile(File(file.parentFile, file.name.removeSuffix(".new").removeSuffix(".bak"))).delete()
        }
        runCatching { SvaTrainingRecordings.deleteKey() }
    }

    fun clearEnrollment(context: Context) {
        synchronized(enrollmentLock) {
            AtomicFile(modelFile(context)).delete()
            AtomicFile(previousModelFile(context)).delete()
            deleteTrainingFiles(context)
        }
        setEnabled(context, false)
    }

    fun changed() = mutableRevision.update { it + 1 }

    private fun directory(context: Context): File = File(context.noBackupFilesDir, "qualcomm-sva").apply { mkdirs() }
    private fun languageFile(context: Context, source: SvaLanguageSource) = File(directory(context), when (source) {
        SvaLanguageSource.LAMI -> "lami-udk-ja.lm"
        SvaLanguageSource.QUALCOMM -> "default.lm"
    })
    private fun modelFile(context: Context) = File(directory(context), "wake-model.bin")
    private fun previousModelFile(context: Context) = File(directory(context), "wake-model-previous.bin")
    private fun trainingDirectory(context: Context) = File(directory(context), "training").apply { mkdirs() }
    private fun trainingFile(context: Context, modelId: String) = File(trainingDirectory(context), "$modelId.bin")
    private fun preferences(context: Context) = context.getSharedPreferences("qualcomm-sva", Context.MODE_PRIVATE)

    private fun vendorVersion(context: Context): Long? {
        // The dedicated emulator APK uses its own model identity. A simulated
        // enrollment must never be accepted by the hardware backend.
        if (SvaDspSimulation.enabled()) return -1L
        return try {
            context.packageManager.getPackageInfo(VENDOR_PACKAGE, PackageManager.PackageInfoFlags.of(0)).longVersionCode
        } catch (_: PackageManager.NameNotFoundException) { null }
    }
}
