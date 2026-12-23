package io.github.ninbyo02.lami.sprite

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Process
import android.util.AtomicFile
import android.util.Log
import androidx.annotation.VisibleForTesting
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.isAndroidInstrumentationActive
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.data.SpriteSheetSelection
import io.github.ninbyo02.lami.data.normalize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val TAG = "LamiSpriteSheetRepo"
private const val SPRITE_OVERRIDE_FILE_NAME = "current_sprite_sheet.png"
private const val ANDROID_TEST_SPRITE_OVERRIDE_FILE_NAME_PREFIX = "current_sprite_sheet_android_test_run_"
private val legacyOverrideName = Regex("current_sprite_sheet_android_test_run_(\\d+)\\.png")

@VisibleForTesting
internal fun resolveCurrentSpriteSheetOverrideFile(context: Context): File {
    val fileName = if (isAndroidInstrumentationActive()) {
        "$ANDROID_TEST_SPRITE_OVERRIDE_FILE_NAME_PREFIX${Process.myPid()}.png"
    } else {
        SPRITE_OVERRIDE_FILE_NAME
    }
    return File(context.filesDir, "sprite_settings/$fileName")
}

private fun pendingOverrideFile(target: File, updatedAt: Long): File =
    File(target.parentFile, "${target.nameWithoutExtension}.pending-$updatedAt.png")

/** The old editor wrote the PNG immediately before recording its application time. */
internal fun findLegacySpriteOverride(files: List<File>, updatedAt: Long?): File? {
    if (updatedAt == null) return null
    return files.filter { file ->
        file.lastModified() in (updatedAt - 10_000)..(updatedAt + 1_000)
    }.singleOrNull()
}

data class SpriteSheetFrameRegion(
    val srcOffset: IntOffset,
    val srcSize: IntSize,
)

data class SpriteSheetData(
    val bitmap: Bitmap,
    val imageBitmap: ImageBitmap,
    val config: SpriteSheetConfig,
    val selection: SpriteSheetSelection,
    val isOverride: Boolean,
) {
    val rows: Int get() = config.rows
    val cols: Int get() = config.cols
    val requestedOverrideMissing: Boolean get() = selection.overrideEnabled && !isOverride
    val cellSize: IntSize = IntSize(
        width = (bitmap.width / cols).coerceAtLeast(1),
        height = (bitmap.height / rows).coerceAtLeast(1),
    )
    val frameCount: Int = (rows * cols).coerceAtLeast(0)

    fun frameRegion(frameIndex: Int, offsetX: Int = 0, offsetY: Int = 0): SpriteSheetFrameRegion? {
        return calculateFrameRegion(
            bitmapSize = IntSize(width = bitmap.width, height = bitmap.height),
            frameIndex = frameIndex,
            rows = rows,
            cols = cols,
            offsetX = offsetX,
            offsetY = offsetY,
        )
    }
}

sealed interface SpriteSheetLoadResult {
    object Idle : SpriteSheetLoadResult
    object Loading : SpriteSheetLoadResult
    data class Success(val data: SpriteSheetData) : SpriteSheetLoadResult
    data class Error(val message: String, val throwable: Throwable? = null) : SpriteSheetLoadResult
}

object LamiSpriteSheetRepository {
    private val loadMutex = Mutex()
    private val loadState = MutableStateFlow<SpriteSheetLoadResult>(SpriteSheetLoadResult.Idle)

    val state: StateFlow<SpriteSheetLoadResult> = loadState

    suspend fun loadLamiSpriteSheet(
        context: Context,
        config: SpriteSheetConfig? = null,
        forceReload: Boolean = false,
    ): SpriteSheetLoadResult = loadMutex.withLock {
        val selection = SettingsPreferences(context.applicationContext).spriteSheetSelection.first()
        val requested = if (config == null) selection else selection.copy(
            config = config.normalize(bundledImage = !selection.overrideEnabled),
        )
        loadSelection(context, requested, forceReload)
    }

    suspend fun reload(
        context: Context,
        config: SpriteSheetConfig? = null,
    ): SpriteSheetLoadResult {
        return loadLamiSpriteSheet(context = context, config = config, forceReload = true)
    }

    fun cachedData(): SpriteSheetData? = (loadState.value as? SpriteSheetLoadResult.Success)?.data

    private suspend fun loadSelection(
        context: Context,
        selection: SpriteSheetSelection,
        forceReload: Boolean = false,
    ): SpriteSheetLoadResult {
        val current = cachedData()
        if (!forceReload && current != null) {
            if (current.selection == selection) return SpriteSheetLoadResult.Success(current)
            if (current.selection.overrideEnabled == selection.overrideEnabled &&
                current.selection.updatedAt == selection.updatedAt &&
                isBitmapSizeValid(current.bitmap, selection.config)
            ) {
                return publish(current.bitmap, selection, current.isOverride)
            }
        }
        if (current == null) loadState.value = SpriteSheetLoadResult.Loading
        val override = if (selection.overrideEnabled) loadOverride(context, selection) else null
        val bitmap = override ?: decodeBundledBitmap(context)
        if (bitmap == null) {
            val failure = SpriteSheetLoadResult.Error("Failed to decode sprite sheet (override and drawable)")
            loadState.value = failure
            return failure
        }
        return publish(bitmap, selection, override != null)
    }

    private fun publish(bitmap: Bitmap, selection: SpriteSheetSelection, isOverride: Boolean): SpriteSheetLoadResult.Success {
        val requestedConfig = if (selection.overrideEnabled && !isOverride) {
            SpriteSheetConfig.default3x3()
        } else selection.config
        val geometryConfig = if (requestedConfig.fitsImage(bitmap.width, bitmap.height)) {
            requestedConfig
        } else {
            val centered = requestedConfig.centeredGrid(bitmap.width, bitmap.height) ?: SpriteSheetConfig.default3x3()
            centered.copy(
                mouthFrames = requestedConfig.mouthFrames?.takeIf { it.fits(centered.frameCount) },
                mouthMode = requestedConfig.mouthMode?.let {
                    if (it == SpriteMouthMode.REGION) {
                        SpriteMouthMode.STATE_ANIMATION
                    } else it
                },
            )
        }
        val effectiveConfig = if (!isOverride && bitmap.width == 288 && bitmap.height == 288) {
            geometryConfig.withBundledMouthDefaults()
        } else geometryConfig
        val imageBitmap = cachedData()?.takeIf { it.bitmap === bitmap }?.imageBitmap ?: bitmap.asImageBitmap()
        return SpriteSheetLoadResult.Success(
            SpriteSheetData(bitmap, imageBitmap, effectiveConfig, selection, isOverride)
        ).also { loadState.value = it }
    }

    /** Stage the PNG, commit the matching settings, then atomically promote the PNG. On restart
     * a committed pending PNG is recoverable even if the process died before promotion. */
    suspend fun applyOverride(
        context: Context,
        bitmap: Bitmap,
        config: SpriteSheetConfig,
        expectedSelection: SpriteSheetSelection,
    ): Result<SpriteSheetData> = loadMutex.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            runCatching {
                SpriteImageLimits.forDevice(context).requireSize(bitmap.width, bitmap.height)
                require(config.fitsImage(bitmap.width, bitmap.height)) { "切り出し範囲が画像内に収まっていません" }
                val settings = SettingsPreferences(context.applicationContext)
                val previous = settings.spriteSheetSelection.first()
                check(previous == expectedSelection) { "適用中の画像または設定が変更されました。再確認してください" }
                val revision = nextRevision(previous)
                val selection = SpriteSheetSelection(config.copy(faceCrop = null), true, revision)
                val target = resolveCurrentSpriteSheetOverrideFile(context)
                val pending = pendingOverrideFile(target, revision)
                var committed = false
                try {
                    writeAtomic(pending) { output ->
                        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNGの保存に失敗しました" }
                    }
                    settings.saveSpriteSheetSelection(selection)
                    committed = true
                    promotePending(pending, target)
                    publish(bitmap, selection, true).data
                } finally {
                    if (!committed) pending.delete()
                }
            }
        }
    }

    suspend fun saveConfig(
        context: Context,
        config: SpriteSheetConfig,
        expectedSelection: SpriteSheetSelection,
    ) = loadMutex.withLock {
        val settings = SettingsPreferences(context.applicationContext)
        val previous = settings.spriteSheetSelection.first()
        check(previous == expectedSelection) { "適用中の画像または設定が変更されました。再確認してください" }
        val data = (loadSelection(context, previous) as? SpriteSheetLoadResult.Success)?.data
            ?: error("スプライト画像を読み込めません")
        check(!data.requestedOverrideMissing) { "適用する画像を再選択してください" }
        require(config.fitsImage(data.bitmap.width, data.bitmap.height)) { "切り出し範囲が画像内に収まっていません" }
        val selection = previous.copy(config = config.copy(faceCrop = null))
        settings.saveSpriteSheetSelection(selection)
        publish(data.bitmap, selection, data.isOverride)
    }

    suspend fun resetOverride(context: Context, expectedSelection: SpriteSheetSelection): Result<SpriteSheetData> =
        loadMutex.withLock {
            withContext(Dispatchers.IO + NonCancellable) {
                runCatching {
                    val settings = SettingsPreferences(context.applicationContext)
                    val previous = settings.spriteSheetSelection.first()
                    check(previous == expectedSelection) { "適用中の画像または設定が変更されました。再確認してください" }
                    val bitmap = decodeBundledBitmap(context) ?: error("標準画像を読み込めません")
                    val selection = SpriteSheetSelection(SpriteSheetConfig.default3x3(), false, nextRevision(previous))
                    settings.saveSpriteSheetSelection(selection)
                    val target = resolveCurrentSpriteSheetOverrideFile(context)
                    target.delete()
                    previous.updatedAt?.let { pendingOverrideFile(target, it).delete() }
                    publish(bitmap, selection, false).data
                }
            }
        }

    private fun nextRevision(previous: SpriteSheetSelection): Long =
        maxOf(System.currentTimeMillis(), (previous.updatedAt ?: 0L) + 1L)

    private fun writeAtomic(file: File, write: (java.io.FileOutputStream) -> Unit) {
        file.parentFile?.mkdirs()
        val atomic = AtomicFile(file)
        val output = atomic.startWrite()
        try {
            write(output)
            atomic.finishWrite(output)
        } catch (error: Throwable) {
            atomic.failWrite(output)
            throw error
        }
        if (!file.isFile || file.length() == 0L) throw IOException("PNGの保存に失敗しました")
    }

    private fun promotePending(pending: File, target: File) {
        if (!pending.isFile) return
        runCatching {
            Files.move(pending.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }.onFailure { error ->
            // The committed pending file remains the source until the next successful promotion.
            Log.w(TAG, "Unable to promote pending sprite sheet", error)
        }
    }

    suspend fun legacyOverrides(context: Context): List<File> = withContext(Dispatchers.IO) {
        if (isAndroidInstrumentationActive()) return@withContext emptyList()
        val limits = SpriteImageLimits.forDevice(context)
        resolveCurrentSpriteSheetOverrideFile(context).parentFile?.listFiles().orEmpty()
            .filter { file ->
                file.isFile && legacyOverrideName.matches(file.name) &&
                    BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                        BitmapFactory.decodeFile(file.path, this)
                    }.let {
                        it.outWidth >= 3 && it.outHeight >= 3 && it.outMimeType == "image/png" &&
                            limits.accepts(it.outWidth, it.outHeight)
                    }
            }
            .sortedByDescending { it.lastModified() }
    }

    private suspend fun loadOverride(context: Context, selection: SpriteSheetSelection): Bitmap? = withContext(Dispatchers.IO) {
        val limits = SpriteImageLimits.forDevice(context)
        val target = resolveCurrentSpriteSheetOverrideFile(context)
        val pending = selection.updatedAt?.let { pendingOverrideFile(target, it) }
        if (pending?.isFile == true) {
            val bitmap = decodeOverrideFile(pending, selection.config, limits)
            if (bitmap != null) {
                promotePending(pending, target)
                return@withContext bitmap
            }
            Log.w(TAG, "Committed sprite sheet could not be decoded")
            return@withContext null
        }
        if (!target.isFile) {
            val source = findLegacySpriteOverride(legacyOverrides(context), selection.updatedAt)
            if (source != null) {
                val bitmap = decodeOverrideFile(source, selection.config, limits)
                if (bitmap != null) {
                    runCatching { writeAtomic(target) { output -> source.inputStream().use { it.copyTo(output) } } }
                        .onSuccess { Log.i(TAG, "Recovered legacy sprite sheet ${source.name}") }
                        .onFailure { Log.w(TAG, "Failed to persist recovered sprite sheet", it) }
                    return@withContext bitmap
                }
            }
            Log.w(TAG, "Override enabled but file is missing. Fallback to drawable.")
            return@withContext null
        }
        decodeOverrideFile(target, selection.config, limits)?.also {
            Log.d(TAG, "Loaded override sprite sheet (${it.width}x${it.height})")
        }
    }

    private fun decodeOverrideFile(file: File, config: SpriteSheetConfig, limits: SpriteImageLimits): Bitmap? = runCatching {
        val bitmap = decodeSpritePng(ImageDecoder.createSource(file), limits)
        if (isBitmapSizeValid(bitmap, config)) {
            bitmap
        } else {
            bitmap.recycle()
            null
        }
    }.onFailure { Log.w(TAG, "Unable to decode sprite sheet ${file.name}", it) }.getOrNull()

    private fun isBitmapSizeValid(bitmap: Bitmap, config: SpriteSheetConfig): Boolean {
        val cellWidth = (bitmap.width / config.cols).coerceAtLeast(0)
        val cellHeight = (bitmap.height / config.rows).coerceAtLeast(0)
        return cellWidth > 0 && cellHeight > 0
    }

    internal suspend fun decodeBundledBitmap(context: Context): Bitmap? = withContext(Dispatchers.IO) {
        BitmapFactory.decodeResource(context.resources, R.drawable.lami_sprite_3x3_288)?.also { bitmap ->
            if (bitmap.width <= 0 || bitmap.height <= 0) {
                Log.w(TAG, "Decoded bitmap is empty: ${bitmap.width}x${bitmap.height}")
                return@withContext null
            }
            Log.d(TAG, "Loaded sprite sheet lami_sprite_3x3_288 (${bitmap.width}x${bitmap.height})")
        }
    }
}

fun calculateFrameRegion(
    bitmapSize: IntSize,
    frameIndex: Int,
    rows: Int,
    cols: Int,
    offsetX: Int = 0,
    offsetY: Int = 0,
): SpriteSheetFrameRegion? {
    val frameCount = rows * cols
    if (rows <= 0 || cols <= 0 || bitmapSize.width <= 0 || bitmapSize.height <= 0) {
        Log.w(TAG, "Invalid frame region arguments: rows=$rows, cols=$cols, size=$bitmapSize")
        return null
    }
    if (frameIndex !in 0 until frameCount) {
        Log.w(TAG, "frameIndex out of range: $frameIndex / $frameCount")
        return null
    }
    val cellWidth = (bitmapSize.width / cols).coerceAtLeast(1)
    val cellHeight = (bitmapSize.height / rows).coerceAtLeast(1)
    val col = frameIndex % cols
    val row = frameIndex / cols
    val baseOffset = IntOffset(x = col * cellWidth, y = row * cellHeight)
    val safeOffset = IntOffset(x = baseOffset.x + offsetX, y = baseOffset.y + offsetY)
    return SpriteSheetFrameRegion(
        srcOffset = safeOffset,
        srcSize = IntSize(width = cellWidth, height = cellHeight),
    )
}

@Composable
fun rememberLamiSpriteSheetState(
    config: SpriteSheetConfig? = null,
): State<SpriteSheetLoadResult> {
    val context = LocalContext.current
    val stateFlow = remember { LamiSpriteSheetRepository.state }
    LaunchedEffect(context, config) {
        SettingsPreferences(context.applicationContext).spriteSheetSelection.collect {
            LamiSpriteSheetRepository.loadLamiSpriteSheet(context = context, config = config)
        }
    }
    return stateFlow.collectAsState()
}
