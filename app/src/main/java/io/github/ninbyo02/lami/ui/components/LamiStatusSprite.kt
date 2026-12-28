package io.github.ninbyo02.lami.ui.components

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.UiState
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteMouthFrames
import io.github.ninbyo02.lami.data.SpriteMouthMode
import io.github.ninbyo02.lami.sprite.SpriteSheetData
import io.github.ninbyo02.lami.sprite.SpriteSheetLoadResult
import io.github.ninbyo02.lami.sprite.rememberLamiSpriteSheetState
import io.github.ninbyo02.lami.ui.animation.SpriteAnimationDefaults
import io.github.ninbyo02.lami.ui.screens.settings.ErrorCause
import io.github.ninbyo02.lami.ui.screens.settings.InsertionAnimationSettings
import io.github.ninbyo02.lami.ui.screens.settings.InsertionPattern
import io.github.ninbyo02.lami.ui.screens.settings.ReadyAnimationSettings
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.effectiveInsertionIntervalMs
import io.github.ninbyo02.lami.ui.screens.settings.SpriteState
import io.github.ninbyo02.lami.ui.screens.settings.shouldAttemptInsertion
import io.github.ninbyo02.lami.ui.screens.settings.toAnimationSettings
import io.github.ninbyo02.lami.util.DebugTraceFile
import io.github.ninbyo02.lami.util.RuntimeFlags
import io.github.ninbyo02.lami.viewmodels.LamiAnimationStatus
import io.github.ninbyo02.lami.viewmodels.LamiState
import io.github.ninbyo02.lami.viewmodels.LamiStatus
import io.github.ninbyo02.lami.viewmodels.bucket
import io.github.ninbyo02.lami.viewmodels.inferErrorCause
import io.github.ninbyo02.lami.viewmodels.mapToAnimationLamiStatus
import kotlinx.coroutines.delay
import org.json.JSONObject
import kotlin.random.Random

enum class LamiSpriteStatus {
    Idle,
    Thinking,
    Speaking,
    TalkShort,
    TalkLong,
    TalkCalm,
    ErrorLight,
    ErrorHeavy,
    OfflineLoop,
    Ready,
    Listening,
}

data class LamiStatusSpriteLayout(
    val sizeDp: Dp = 48.dp,
    val maxSizeDp: Dp = 100.dp,
    val contentOffsetDp: Dp = 2.dp,
    val contentOffsetYDp: Dp = 0.dp,
    val useFaceCrop: Boolean = false, // Legacy layout argument; all avatars use normal frames.
)

data class LamiStatusSpriteOptions(
    val animationsEnabled: Boolean = true,
    val replacementEnabled: Boolean = true,
    val blinkEffectEnabled: Boolean = true,
    val debugOverlayEnabled: Boolean = true,
    val onLightErrorCycleFinished: (() -> Unit)? = null,
    val showMuteMask: Boolean = false,
)

data class LamiStatusSpriteFrameOverrides(
    val frameXOffsetPxMap: Map<Int, Int> = emptyMap(),
    val frameYOffsetPxMap: Map<Int, Int> = emptyMap(),
    val frameSrcOffsetMap: Map<Int, IntOffset> = emptyMap(),
    val frameSrcSizeMap: Map<Int, IntSize> = emptyMap(),
    val autoCropTransparentArea: Boolean = false,
    val frameIndexProvider: (() -> Int)? = null,
    val mouthFrameIndexProvider: ((SpriteMouthFrames) -> Int?)? = null,
)

data class LamiStatusSpriteTrace(
    val debugOverloadLabel: String = "core(status: LamiSpriteStatus)",
    val lamiStatus: LamiStatus? = null,
    val lamiState: LamiState? = null,
    val resolvedAnimationStatus: LamiAnimationStatus? = null,
    val isSpeaking: Boolean = false,
)

private val DEBUG_OVERLAY_ENABLED: Boolean = BuildConfig.DEBUG

@VisibleForTesting internal val LocalAllowSpriteAnimationsInTests = staticCompositionLocalOf { false }

private fun appendSpriteTraceToFile(context: Context, line: String) {
    DebugTraceFile.append(context, "[LAMI_SPRITE_TRACE] $line")
}

// 96x96 各フレームの不透明バウンディングボックス下端（顎先基準想定）は
// 0:95, 1:95, 2:95, 3:94, 4:94, 5:94, 6:90, 7:90, 8:90。
// 下端を 95px に揃えるための補正量（+ は下方向シフト）。
@Suppress("unused")
private val spriteFrameYOffsetPx: Map<Int, Int> = mapOf(
    0 to 0,
    1 to 0,
    2 to 0,
    3 to 1,
    4 to 1,
    5 to 1,
    6 to 5,
    7 to 5,
    8 to 5,
)

data class FrameDurationSpec(
    val minMs: Long,
    val maxMs: Long,
    val jitterFraction: Float? = null,
) {
    fun draw(random: Random): Long {
        val clampedMin = minMs.coerceAtMost(maxMs)
        val clampedMax = maxMs.coerceAtLeast(minMs)
        val raw = random.nextLong(clampedMin, clampedMax + 1)
        val jitterBound = jitterFraction?.takeIf { it > 0f }
        if (jitterBound != null) {
            val midpoint = (clampedMin + clampedMax) / 2f
            val spread = (midpoint * jitterBound).toLong().coerceAtLeast(0L)
            val lower = (midpoint - spread).toLong()
            val upper = (midpoint + spread).toLong()
            return raw.coerceIn(lower, upper)
        }
        return raw
    }
}

sealed class InsertionFrequency {
    data class ByTime(val msRange: LongRange) : InsertionFrequency()
    data class ByLoops(val loopRange: IntRange) : InsertionFrequency()
    data class ByProbability(val probability: Float) : InsertionFrequency()
}

data class InsertionSpec(
    val frames: List<Int>,
    val frequency: InsertionFrequency,
    val exclusive: Boolean = false,
    val frameDuration: FrameDurationSpec? = null,
)

data class AnimationSpec(
    val frames: List<Int>,
    val frameDuration: FrameDurationSpec,
    val loop: Boolean = true,
    val insertions: List<InsertionSpec> = emptyList(),
)

private data class InsertionSettingsKey(
    val enabled: Boolean,
    val everyNLoops: Int,
    val probabilityPercent: Int,
    val cooldownLoops: Int,
    val exclusive: Boolean,
    val intervalMs: Int,
    val patterns: List<InsertionPattern>,
)

private data class SyncDiagnostics(
    val loopCount: Int,
    val tickIndex: Long,
)

private data class LamiSpritePlayback(
    val modifier: Modifier,
    val constrainedSize: Dp,
    val contentOffsetDp: Dp,
    val contentOffsetYDp: Dp,
    val animationsEnabled: Boolean,
    val overlayOn: Boolean,
    val debugOverloadLabel: String,
    val frameXOffsetPxMap: Map<Int, Int>,
    val frameYOffsetPxMap: Map<Int, Int>,
    val resolvedFrameSrcOffsetMap: Map<Int, IntOffset>,
    val resolvedFrameSrcSizeMap: Map<Int, IntSize>,
    val autoCropTransparentArea: Boolean,
    val frameMaps: LamiSpriteFrameMaps,
    val spriteSheetConfig: SpriteSheetConfig,
    val sheetData: SpriteSheetData?,
    val maxFrameIndex: Int,
    val resolvedStatus: LamiSpriteStatus,
    val spriteStateForAnim: SpriteState?,
    val perStateAnimJson: String?,
    val animSpec: AnimationSpec,
    val insertionSettings: InsertionAnimationSettings?,
    val insertionSettingsLatest: State<InsertionAnimationSettings?>,
    val insertionKey: Int,
    val insertionCache: DeterministicInsertionCache,
    val syncEpochMs: Long,
    val useSyncMode: Boolean,
    val syncTimeMsState: MutableState<Long>,
    val loopCountState: MutableState<Int>,
    val lastInsertionLoopState: MutableState<Int?>,
    val lastInsertionPatternIndexState: MutableState<Int?>,
    val lastInsertionResolvedIntervalMsState: MutableState<Int?>,
    val lastInsertionFramesState: MutableState<List<Int>?>,
    val frameOverrideProvider: (() -> Int)?,
    val mouthFrameIndexProvider: ((Int) -> Int?)?,
    val showMuteMask: Boolean,
    val waitingForErrorSettings: Boolean,
    val onLightErrorCycleFinished: (() -> Unit)?,
)

private fun buildDebugOverlayText(
    overlayOn: Boolean,
    debugOverloadLabel: String,
    resolvedStatus: LamiSpriteStatus,
    spriteStateForAnim: SpriteState?,
    perStateAnimJson: String?,
    animSpec: AnimationSpec,
    resolvedFrameIndex: Int,
    currentFrameXOffsetPx: Int,
    currentFrameYOffsetPx: Int,
): String {
    if (!overlayOn) {
        return ""
    }
    val perStateJsonState = when {
        perStateAnimJson == null -> "null"
        perStateAnimJson.isBlank() -> "blank"
        else -> "present"
    }
    val animationKey = when {
        perStateAnimJson.isNullOrBlank() -> "fallback"
        else -> "json:${perStateAnimJson.hashCode()}"
    }
    return "usedOverload=$debugOverloadLabel\n" +
        "resolvedStatus=$resolvedStatus spriteState=$spriteStateForAnim\n" +
        "animationKey=$animationKey perStateAnimJson=$perStateJsonState\n" +
        "baseFrames=${animSpec.frames} baseIntervalMs=${animSpec.frameDuration.minMs}\n" +
        "currentFrameIndex=$resolvedFrameIndex\n" +
        "dstOffsetPx=(x=$currentFrameXOffsetPx, y=$currentFrameYOffsetPx)"
}

// 挿入判定は InsertionAnimationSettings に統一し、旧 insertions は無効化する。
private val statusAnimationMap: Map<LamiSpriteStatus, AnimationSpec> = mapOf(
    LamiSpriteStatus.Idle to AnimationSpec(
        frames = listOf(0, 8, 0, 5, 0),
        frameDuration = FrameDurationSpec(minMs = 420L, maxMs = 560L, jitterFraction = 0.2f),
        loop = true,
        insertions = emptyList(),
    ),
    LamiSpriteStatus.Thinking to AnimationSpec(
        frames = ReadyAnimationSettings.THINKING_DEFAULT.frameSequence,
        frameDuration = FrameDurationSpec(
            minMs = ReadyAnimationSettings.THINKING_DEFAULT.intervalMs.toLong(),
            maxMs = ReadyAnimationSettings.THINKING_DEFAULT.intervalMs.toLong(),
        ),
    ),
    LamiSpriteStatus.Speaking to AnimationSpec(
        frames = ReadyAnimationSettings.TALKING_DEFAULT.frameSequence,
        frameDuration = FrameDurationSpec(
            minMs = ReadyAnimationSettings.TALKING_DEFAULT.intervalMs.toLong(),
            maxMs = ReadyAnimationSettings.TALKING_DEFAULT.intervalMs.toLong(),
        ),
    ),
    LamiSpriteStatus.TalkShort to AnimationSpec(
        frames = listOf(0, 6, 2, 6, 0),
        frameDuration = FrameDurationSpec(minMs = 120L, maxMs = 140L, jitterFraction = 0.1f),
        insertions = emptyList(),
    ),
    LamiSpriteStatus.TalkLong to AnimationSpec(
        frames = listOf(0, 4, 6, 4, 4, 6, 4, 0),
        frameDuration = FrameDurationSpec(minMs = 170L, maxMs = 210L, jitterFraction = 0.1f),
        loop = true,
        insertions = emptyList(),
    ),
    LamiSpriteStatus.TalkCalm to AnimationSpec(
        frames = listOf(7, 4, 7, 8, 7),
        frameDuration = FrameDurationSpec(minMs = 240L, maxMs = 320L, jitterFraction = 0.1f),
        insertions = emptyList(),
    ),
    LamiSpriteStatus.ErrorLight to AnimationSpec(
        frames = SpriteAnimationDefaults.ERROR_LIGHT_FRAMES,
        frameDuration = FrameDurationSpec(
            minMs = SpriteAnimationDefaults.ERROR_LIGHT_INTERVAL_MS.toLong(),
            maxMs = SpriteAnimationDefaults.ERROR_LIGHT_INTERVAL_MS.toLong(),
            jitterFraction = 0f,
        ),
        insertions = emptyList(),
    ),
    LamiSpriteStatus.ErrorHeavy to AnimationSpec(
        frames = SpriteAnimationDefaults.ERROR_HEAVY_FRAMES,
        frameDuration = FrameDurationSpec(
            minMs = SpriteAnimationDefaults.ERROR_HEAVY_BASE_INTERVAL_MS.toLong(),
            maxMs = SpriteAnimationDefaults.ERROR_HEAVY_BASE_INTERVAL_MS.toLong(),
            jitterFraction = 0f,
        ),
        insertions = emptyList(),
    ),
    LamiSpriteStatus.OfflineLoop to AnimationSpec(
        frames = listOf(8, 8),
        frameDuration = FrameDurationSpec(minMs = 1_000L, maxMs = 1_500L),
        loop = true,
        insertions = emptyList(),
    ),
    LamiSpriteStatus.Ready to AnimationSpec(
        frames = listOf(0),
        frameDuration = FrameDurationSpec(minMs = 700L, maxMs = 1_200L, jitterFraction = 0.15f),
        insertions = emptyList(),
    ),
    LamiSpriteStatus.Listening to ReadyAnimationSettings.LISTENING_DEFAULT.let { settings ->
        val intervalMs = settings.intervalMs.toLong()
        AnimationSpec(
            frames = settings.frameSequence,
            frameDuration = FrameDurationSpec(minMs = intervalMs, maxMs = intervalMs),
        )
    },
)

private fun LamiSpriteStatus.toSpriteState(): SpriteState = when (this) {
    LamiSpriteStatus.Ready -> SpriteState.READY
    LamiSpriteStatus.Listening -> SpriteState.LISTENING
    LamiSpriteStatus.Idle -> SpriteState.IDLE
    LamiSpriteStatus.Thinking -> SpriteState.THINKING
    LamiSpriteStatus.Speaking, LamiSpriteStatus.TalkShort -> SpriteState.SPEAKING
    LamiSpriteStatus.TalkLong -> SpriteState.TALK_LONG
    LamiSpriteStatus.TalkCalm -> SpriteState.TALK_CALM
    LamiSpriteStatus.ErrorLight,
    LamiSpriteStatus.ErrorHeavy,
    -> SpriteState.ERROR
    LamiSpriteStatus.OfflineLoop -> SpriteState.OFFLINE
}

private fun animSpecFromPerStateJsonOrFallback(
    json: String?,
    fallback: AnimationSpec,
    maxFrameIndex: Int,
): AnimationSpec {
    if (json.isNullOrBlank()) return fallback
    return runCatching {
        val root = JSONObject(json)
        val base = root.getJSONObject("base")
        val framesJson = base.getJSONArray("frames")
        val frames = buildList(framesJson.length()) {
            for (index in 0 until framesJson.length()) {
                add(framesJson.getInt(index))
            }
        }.ifEmpty { fallback.frames }
        val intervalMs = base.getInt("intervalMs").coerceAtLeast(1)
        val clampedFrames = frames.map { it.coerceIn(0, maxFrameIndex) }
        AnimationSpec(
            frames = clampedFrames,
            frameDuration = FrameDurationSpec(
                minMs = intervalMs.toLong(),
                maxMs = intervalMs.toLong(),
                jitterFraction = 0f,
            ),
            loop = true,
            insertions = emptyList(),
        )
    }.getOrElse { fallback }
}

private fun resolveAnimationKeyForTrace(perStateAnimJson: String?): String {
    if (perStateAnimJson.isNullOrBlank()) return "fallback"
    return runCatching {
        val root = JSONObject(perStateAnimJson)
        val directAnimationKey = root.optString("animationKey").takeIf { it.isNotBlank() }
        val directKey = root.optString("key").takeIf { it.isNotBlank() }
        val metaAnimationKey = root.optJSONObject("meta")
            ?.optString("animationKey")
            ?.takeIf { it.isNotBlank() }
        directAnimationKey ?: directKey ?: metaAnimationKey ?: "per-state-json(no-key-extracted)"
    }.getOrElse {
        "per-state-json(no-key-extracted)"
    }
}

internal fun selectWeightedInsertionPattern(
    patterns: List<InsertionPattern>,
    random: Random,
): Pair<Int, InsertionPattern>? {
    // 抽選対象は weight>0 かつ frameSequence が空でないものに限定する
    val candidates = patterns.withIndex().filter { (_, pattern) ->
        pattern.weight > 0 && pattern.frameSequence.isNotEmpty()
    }
    if (candidates.isEmpty()) return null
    val totalWeight = candidates.sumOf { (_, pattern) -> pattern.weight }
    if (totalWeight <= 0) return null
    val roll = random.nextInt(totalWeight)
    var cursor = 0
    for ((index, pattern) in candidates) {
        cursor += pattern.weight
        if (roll < cursor) return index to pattern
    }
    return candidates.lastOrNull()?.let { (index, pattern) -> index to pattern }
}

private data class DeterministicInsertionDecision(
    val patternIndex: Int,
    val frames: List<Int>,
    val intervalMs: Int,
    val exclusive: Boolean,
)

private class DeterministicInsertionCache {
    var lastComputedLoop: Int = 0
    var lastInsertionLoop: Int? = null
    var lastDecisionLoop: Int = 0
    var lastDecision: DeterministicInsertionDecision? = null
}

private val DETERMINISTIC_GOLDEN_GAMMA: Long = 0x9E3779B97F4A7C15uL.toLong()
private val DETERMINISTIC_MIX1: Long = 0xBF58476D1CE4E5B9uL.toLong()
private val DETERMINISTIC_MIX2: Long = 0x94D049BB133111EBuL.toLong()

private fun deterministicSeed(
    syncEpochMs: Long,
    status: LamiSpriteStatus,
    loopCount: Int,
    insertionKey: Int,
    salt: Long,
): Long {
    val base = syncEpochMs xor (status.ordinal.toLong() shl 32) xor insertionKey.toLong()
    val mixed = base + (loopCount.toLong() * DETERMINISTIC_GOLDEN_GAMMA) + salt
    return mixed
}

private fun deterministicNextInt(seed: Long, bound: Int): Int {
    if (bound <= 0) return 0
    var value = seed
    value = value xor (value ushr 30)
    value *= DETERMINISTIC_MIX1
    value = value xor (value ushr 27)
    value *= DETERMINISTIC_MIX2
    value = value xor (value ushr 31)
    val positive = value ushr 1
    return (positive % bound.toLong()).toInt()
}

private fun selectWeightedInsertionPatternDeterministic(
    patterns: List<InsertionPattern>,
    seed: Long,
): Pair<Int, InsertionPattern>? {
    // 抽選対象は weight>0 かつ frameSequence が空でないものに限定する
    val candidates = patterns.withIndex().filter { (_, pattern) ->
        pattern.weight > 0 && pattern.frameSequence.isNotEmpty()
    }
    if (candidates.isEmpty()) return null
    val totalWeight = candidates.sumOf { (_, pattern) -> pattern.weight }
    if (totalWeight <= 0) return null
    val roll = deterministicNextInt(seed, totalWeight)
    var cursor = 0
    for ((index, pattern) in candidates) {
        cursor += pattern.weight
        if (roll < cursor) return index to pattern
    }
    return candidates.lastOrNull()?.let { (index, pattern) -> index to pattern }
}

internal fun shouldAttemptInsertionDeterministic(
    settings: InsertionAnimationSettings,
    loopCount: Int,
    lastInsertionLoop: Int?,
    seed: Long,
): Boolean {
    if (!settings.enabled) return false
    val hasCooldown = settings.cooldownLoops > 0 && lastInsertionLoop != null
    if (hasCooldown && (loopCount - lastInsertionLoop) < settings.cooldownLoops) return false
    if (settings.everyNLoops <= 0) return false
    if (loopCount % settings.everyNLoops != 0) return false
    if (settings.probabilityPercent == 0) return false
    if (settings.probabilityPercent == 100) return true
    val roll = deterministicNextInt(seed, 100) // roll は 0..99
    return roll < settings.probabilityPercent
}

private fun createSyncFrameResolver(
    animSpec: AnimationSpec,
    syncEpochMs: Long,
    insertionSettings: InsertionAnimationSettings?,
    insertionKey: Int,
    insertionCache: DeterministicInsertionCache,
    resolvedStatus: LamiSpriteStatus,
    maxFrameIndex: Int,
): (Long) -> SpriteFrameSample {
    val baseFrames = animSpec.frames.ifEmpty { listOf(0) }
    val baseIntervalMs = animSpec.frameDuration.minMs.coerceAtLeast(1L)
    val loopDurationMs = baseIntervalMs * baseFrames.size
    val canInsert = insertionSettings?.let { settings ->
        settings.enabled && settings.everyNLoops > 0 && settings.probabilityPercent > 0 &&
            settings.patterns.any { it.weight > 0 && it.frameSequence.isNotEmpty() }
    } == true
    var cachedLoop = -1
    var cachedDecision: DeterministicInsertionDecision? = null
    var cachedTimeline: SpriteEventTimeline? = null
    return { nowMs ->
        val elapsedMs = (nowMs - syncEpochMs).coerceAtLeast(0L)
        val loopCount = (elapsedMs / loopDurationMs).toInt() + 1
        if (cachedTimeline == null || (canInsert && cachedLoop != loopCount)) {
            val insertionDecision = insertionSettings?.takeIf { canInsert }?.let { settings ->
                if (loopCount < insertionCache.lastComputedLoop) {
                    insertionCache.lastComputedLoop = 0
                    insertionCache.lastInsertionLoop = null
                    insertionCache.lastDecisionLoop = 0
                    insertionCache.lastDecision = null
                }
                for (loop in (insertionCache.lastComputedLoop + 1)..loopCount) {
                    val attemptSeed = deterministicSeed(
                        syncEpochMs = syncEpochMs,
                        status = resolvedStatus,
                        loopCount = loop,
                        insertionKey = insertionKey,
                        salt = 0x51C7FCD39C65E5E0L,
                    )
                    val shouldInsert = shouldAttemptInsertionDeterministic(
                        settings = settings,
                        loopCount = loop,
                        lastInsertionLoop = insertionCache.lastInsertionLoop,
                        seed = attemptSeed,
                    )
                    val decision = if (shouldInsert && settings.patterns.isNotEmpty()) {
                        val defaultIntervalMs = effectiveInsertionIntervalMs(
                            settings,
                            settings.intervalMs ?: InsertionAnimationSettings.DEFAULT.intervalMs ?: 0,
                        )
                        val patternSeed = deterministicSeed(
                            syncEpochMs = syncEpochMs,
                            status = resolvedStatus,
                            loopCount = loop,
                            insertionKey = insertionKey,
                            salt = DETERMINISTIC_GOLDEN_GAMMA,
                        )
                        val selection = selectWeightedInsertionPatternDeterministic(
                            patterns = settings.patterns,
                            seed = patternSeed,
                        )
                        selection?.let { (patternIndex, pattern) ->
                            val resolvedIntervalMs = pattern.intervalMs ?: defaultIntervalMs
                            DeterministicInsertionDecision(
                                patternIndex = patternIndex,
                                frames = pattern.frameSequence.toList(),
                                intervalMs = resolvedIntervalMs,
                                exclusive = settings.exclusive,
                            )
                        }
                    } else {
                        null
                    }
                    if (decision != null) {
                        insertionCache.lastInsertionLoop = loop
                    }
                    insertionCache.lastComputedLoop = loop
                    if (loop == loopCount) {
                        insertionCache.lastDecisionLoop = loop
                        insertionCache.lastDecision = decision
                    }
                }
                if (insertionCache.lastDecisionLoop == loopCount) {
                    insertionCache.lastDecision
                } else {
                    null
                }
            }
            if (cachedTimeline == null || cachedDecision != insertionDecision) {
                cachedTimeline = SpriteEventTimeline(
                    baseFrames = baseFrames,
                    intervalMs = baseIntervalMs,
                    insertionFrames = insertionDecision?.frames.orEmpty(),
                    insertionIntervalMs = insertionDecision?.intervalMs?.toLong() ?: baseIntervalMs,
                    exclusive = insertionDecision?.exclusive == true,
                    maxFrameIndex = maxFrameIndex,
                )
                cachedDecision = insertionDecision
            }
            cachedLoop = loopCount
        }
        requireNotNull(cachedTimeline).sample(elapsedMs % loopDurationMs, canInsert)
    }
}

@Composable
private fun LamiSpritePlaybackContent(playback: LamiSpritePlayback) = with(playback) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val firstFrame = animSpec.frames.firstOrNull()?.coerceIn(0, maxFrameIndex) ?: 0
    val currentFrameState = remember(resolvedStatus, maxFrameIndex, firstFrame, onLightErrorCycleFinished) {
        mutableStateOf(firstFrame)
    }
    var currentFrameIndex by currentFrameState
    val resolveSyncSample = remember(
        animSpec, syncEpochMs, insertionSettings, insertionKey, insertionCache, resolvedStatus, maxFrameIndex,
    ) {
        createSyncFrameResolver(
            animSpec = animSpec,
            syncEpochMs = syncEpochMs,
            insertionSettings = insertionSettings,
            insertionKey = insertionKey,
            insertionCache = insertionCache,
            resolvedStatus = resolvedStatus,
            maxFrameIndex = maxFrameIndex,
        )
    }
    val syncFrameState = remember(animSpec, maxFrameIndex) {
        mutableStateOf(animSpec.frames.firstOrNull()?.coerceIn(0, maxFrameIndex) ?: 0)
    }
    var syncFrameIndex by syncFrameState
    val disableContinuousAnimations =
        !LocalAllowSpriteAnimationsInTests.current && RuntimeFlags.shouldDisableContinuousAnimations()
    LaunchedEffect(lifecycleOwner, syncEpochMs, animationsEnabled, useSyncMode, resolveSyncSample, disableContinuousAnimations) {
        if (disableContinuousAnimations) return@LaunchedEffect
        if (!useSyncMode || !animationsEnabled) {
            syncFrameIndex = animSpec.frames.firstOrNull()?.coerceIn(0, maxFrameIndex) ?: 0
            return@LaunchedEffect
        }
        lifecycleOwner.lifecycle.runSpriteEventClock(SystemClock::uptimeMillis) { now ->
            val sample = resolveSyncSample(now)
            syncTimeMsState.value = now
            syncFrameIndex = sample.frame
            sample.delayMs
        }
    }
    val frameIndexProvider = remember(frameOverrideProvider, useSyncMode, syncFrameState, currentFrameState) {
        frameOverrideProvider ?: {
            if (useSyncMode) syncFrameState.value else currentFrameState.value
        }
    }
    // Only the optional diagnostic text needs a composition-time frame read.
    val resolvedFrameIndex = if (overlayOn) frameIndexProvider() else 0
    val currentFrameXOffsetPx = frameXOffsetPxMap[resolvedFrameIndex] ?: 0
    val currentFrameYOffsetPx = frameYOffsetPxMap[resolvedFrameIndex] ?: 0
    val debugOverlayText = remember(
        overlayOn,
        debugOverloadLabel,
        lastInsertionResolvedIntervalMsState.value,
        lastInsertionFramesState.value,
        resolvedStatus,
        spriteStateForAnim,
        perStateAnimJson,
        animSpec,
        resolvedFrameIndex,
        currentFrameXOffsetPx,
        currentFrameYOffsetPx,
    ) {
        buildDebugOverlayText(
            overlayOn = overlayOn,
            debugOverloadLabel = debugOverloadLabel,
            resolvedStatus = resolvedStatus,
            spriteStateForAnim = spriteStateForAnim,
            perStateAnimJson = perStateAnimJson,
            animSpec = animSpec,
            resolvedFrameIndex = resolvedFrameIndex,
            currentFrameXOffsetPx = currentFrameXOffsetPx,
            currentFrameYOffsetPx = currentFrameYOffsetPx,
        )
    }

    if (!useSyncMode) {
        var errorCycleFinished by remember(resolvedStatus, animSpec, insertionKey, onLightErrorCycleFinished) {
            mutableStateOf(false)
        }
        LaunchedEffect(
            lifecycleOwner, resolvedStatus, animationsEnabled, animSpec, insertionKey,
            disableContinuousAnimations, waitingForErrorSettings, onLightErrorCycleFinished,
        ) {
            val playErrorOnce = !animSpec.loop && onLightErrorCycleFinished != null
            if (waitingForErrorSettings || (disableContinuousAnimations && !playErrorOnce) || errorCycleFinished) {
                return@LaunchedEffect
            }
            loopCountState.value = 0
            lastInsertionLoopState.value = null
            lastInsertionPatternIndexState.value = null
            lastInsertionResolvedIntervalMsState.value = null
            lastInsertionFramesState.value = null
            currentFrameIndex = animSpec.frames.firstOrNull()?.coerceIn(0, maxFrameIndex) ?: 0
            if ((!animationsEnabled && !playErrorOnce) || animSpec.frames.isEmpty()) {
                return@LaunchedEffect
            }

            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (errorCycleFinished) return@repeatOnLifecycle

                fun finishErrorCycle() {
                    if (!playErrorOnce) return
                    errorCycleFinished = true
                    onLightErrorCycleFinished?.invoke()
                }

                if (!animationsEnabled || disableContinuousAnimations) {
                    val interval = animSpec.frameDuration.minMs.coerceAtLeast(MIN_SPRITE_FRAME_DELAY_MS)
                    delay(interval * animSpec.frames.size)
                    finishErrorCycle()
                    return@repeatOnLifecycle
                }

                val random = Random(System.currentTimeMillis())

                suspend fun playInsertionFrames(frameSequence: List<Int>, intervalMs: Int) {
                    if (frameSequence.isEmpty()) return
                    // 設定の intervalMs を固定間隔として使用する
                    val resolvedIntervalMs = intervalMs.toLong().coerceAtLeast(MIN_SPRITE_FRAME_DELAY_MS)
                    for (frame in frameSequence) {
                        currentFrameIndex = frame.coerceIn(0, maxFrameIndex)
                        delay(resolvedIntervalMs)
                    }
                }

                while (true) {
                    loopCountState.value += 1
                    val loopCount = loopCountState.value
                    val lastInsertionLoop = lastInsertionLoopState.value
                    val settings = insertionSettingsLatest.value
                    // 設定に基づく挿入判定はループ単位で行う（挿入の可否は shouldAttemptInsertion のみで決定）
                    val shouldInsert = settings?.shouldAttemptInsertion(
                        loopCount = loopCount,
                        lastInsertionLoop = lastInsertionLoop,
                        random = random,
                    ) == true
                    val selection = if (shouldInsert) selectWeightedInsertionPattern(settings.patterns, random) else null
                    if (selection != null) {
                        val activeSettings = requireNotNull(settings)
                        val defaultIntervalMs = effectiveInsertionIntervalMs(
                            activeSettings,
                            activeSettings.intervalMs ?: InsertionAnimationSettings.DEFAULT.intervalMs ?: 0,
                        )
                        // 挿入イベント内で重み付き抽選を行う（weight/frames が有効なもののみ）
                        val (patternIndex, pattern) = selection
                        val resolvedIntervalMs = pattern.intervalMs ?: defaultIntervalMs
                        lastInsertionPatternIndexState.value = patternIndex
                        lastInsertionResolvedIntervalMsState.value = resolvedIntervalMs
                        lastInsertionFramesState.value = pattern.frameSequence.toList()
                        if (BuildConfig.DEBUG) {
                            // 実効 interval の決定根拠をログで確認できるようにする
                            Log.d(
                                "LamiStatusSprite",
                                "insertion pick: status=$resolvedStatus loopCount=$loopCount " +
                                    "patternIndex=$patternIndex " +
                                    "frames=${pattern.frameSequence} " +
                                    "patternInterval=${pattern.intervalMs} " +
                                    "defaultInterval=$defaultIntervalMs " +
                                    "resolvedInterval=$resolvedIntervalMs " +
                                    "weight=${pattern.weight} lastInsertionLoop=$lastInsertionLoop"
                            )
                        }
                        playInsertionFrames(
                            frameSequence = pattern.frameSequence,
                            intervalMs = resolvedIntervalMs,
                        )
                        lastInsertionLoopState.value = loopCount
                        if (activeSettings.exclusive) {
                            // exclusive：挿入が発生したループでは Base を再生せず次へ進む
                            if (!animSpec.loop) {
                                break
                            }
                            continue
                        }
                    }

                    for (frame in animSpec.frames) {
                        currentFrameIndex = frame.coerceIn(0, maxFrameIndex)
                        delay(animSpec.frameDuration.draw(random).coerceAtLeast(MIN_SPRITE_FRAME_DELAY_MS))
                    }

                    if (!animSpec.loop) {
                        break
                    }
                }
                finishErrorCycle()
            }
        }
    }

    Box(modifier = modifier) {
        if (sheetData != null) {
            LamiSprite3x3(
                frameIndex = 0,
                frameIndexProvider = frameIndexProvider,
                mouthFrameIndexProvider = mouthFrameIndexProvider,
                modifier = Modifier,
                layout = LamiSprite3x3Layout(
                    sizeDp = constrainedSize,
                    contentOffsetDp = contentOffsetDp,
                    contentOffsetYDp = contentOffsetYDp,
                ),
                frameOverrides = LamiSprite3x3FrameOverrides(
                    frameXOffsetPxMap = frameXOffsetPxMap,
                    frameYOffsetPxMap = frameYOffsetPxMap,
                    frameSrcOffsetMap = resolvedFrameSrcOffsetMap,
                    frameSrcSizeMap = resolvedFrameSrcSizeMap,
                    autoCropTransparentArea = autoCropTransparentArea,
                    frameSizePx = frameMaps.frameSize,
                    frameMaps = frameMaps,
                ),
                spriteSheetConfig = spriteSheetConfig,
                sheetData = sheetData,
                showMuteMask = showMuteMask,
            )
        }
        if (overlayOn) {
            Text(
                text = debugOverlayText,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .background(
                        color = Color.Black.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(4.dp),
                    )
                    // デバッグ表示の読みやすさのため最小限の内側余白
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                color = Color.White,
                fontSize = 9.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 11.sp,
            )
        }
    }
}

@Composable
fun LamiStatusSprite(
    status: LamiSpriteStatus,
    modifier: Modifier = Modifier,
    layout: LamiStatusSpriteLayout = LamiStatusSpriteLayout(),
    options: LamiStatusSpriteOptions = LamiStatusSpriteOptions(),
    frameOverrides: LamiStatusSpriteFrameOverrides = LamiStatusSpriteFrameOverrides(),
    resolvedErrorKey: String? = null,
    syncEpochMs: Long = 0L,
    trace: LamiStatusSpriteTrace = LamiStatusSpriteTrace(),
    errorCause: ErrorCause? = null,
) {
    val sizeDp = layout.sizeDp
    val maxSizeDp = layout.maxSizeDp
    val contentOffsetDp = layout.contentOffsetDp
    val contentOffsetYDp = layout.contentOffsetYDp
    val replacementEnabled = options.replacementEnabled
    val blinkEffectEnabled = options.blinkEffectEnabled
    val debugOverlayEnabled = options.debugOverlayEnabled
    val frameXOffsetPxMap = frameOverrides.frameXOffsetPxMap
    val frameYOffsetPxMap = frameOverrides.frameYOffsetPxMap
    val frameSrcOffsetMap = frameOverrides.frameSrcOffsetMap
    val frameSrcSizeMap = frameOverrides.frameSrcSizeMap
    val autoCropTransparentArea = frameOverrides.autoCropTransparentArea
    val debugOverloadLabel = trace.debugOverloadLabel
    val traceLamiStatus = trace.lamiStatus
    val traceLamiState = trace.lamiState
    val traceResolvedAnimationStatus = trace.resolvedAnimationStatus
    val traceIsSpeaking = trace.isSpeaking
    val overlayOn = DEBUG_OVERLAY_ENABLED && debugOverlayEnabled
    val constrainedSize = remember(sizeDp, maxSizeDp) { sizeDp.coerceIn(32.dp, maxSizeDp) }
    val sheetState by rememberLamiSpriteSheetState()
    val sheetData = (sheetState as? SpriteSheetLoadResult.Success)?.data
    val defaultConfig = remember { SpriteSheetConfig.default3x3() }
    val spriteSheetConfig = sheetData?.config ?: defaultConfig
    val useMouthComposition = spriteSheetConfig.effectiveMouthMode(sheetData?.isOverride == true) ==
        SpriteMouthMode.REGION
    val mouthFrames = spriteSheetConfig.effectiveMouthFrames(sheetData?.isOverride == true)
    val frameMaps = remember(spriteSheetConfig) {
        spriteSheetConfig.displayBoxes(useFaceCrop = false).toFrameMaps(spriteSheetConfig)
    }
    val maxFrameIndex = remember(spriteSheetConfig) { (spriteSheetConfig.frameCount - 1).coerceAtLeast(0) }
    val resolvedFrameSrcOffsetMap = remember(
        autoCropTransparentArea,
        frameSrcOffsetMap,
        frameMaps,
    ) {
        if (!autoCropTransparentArea) {
            emptyMap()
        } else if (frameSrcOffsetMap.isNotEmpty()) {
            frameSrcOffsetMap
        } else {
            frameMaps.offsetMap
        }
    }
    val resolvedFrameSrcSizeMap = remember(autoCropTransparentArea, frameSrcSizeMap, frameMaps) {
        if (!autoCropTransparentArea) {
            emptyMap()
        } else if (frameSrcSizeMap.isNotEmpty()) {
            frameSrcSizeMap
        } else {
            frameMaps.sizeMap
        }
    }
    val context = LocalContext.current
    val settingsPreferences = remember(context) {
        SettingsPreferences(context.applicationContext)
    }
    val mouthReplacementAnimations by settingsPreferences.spriteMouthReplacementAnimations.collectAsState(initial = emptySet())
    val isError = status.toSpriteState() == SpriteState.ERROR
    val errorAnimation = if (isError) {
        key(errorCause, resolvedErrorKey) {
            remember(settingsPreferences) {
                settingsPreferences.resolvedErrorSpriteAnimationFlow(errorCause, resolvedErrorKey)
            }.collectAsState(initial = null).value
        }
    } else {
        null
    }
    val errorAdjustedStatus = when (errorAnimation?.key) {
        "ErrorHeavy" -> LamiSpriteStatus.ErrorHeavy
        "ErrorLight" -> LamiSpriteStatus.ErrorLight
        else -> status
    }
    val resolvedStatus = remember(errorAdjustedStatus, replacementEnabled, blinkEffectEnabled) {
        when {
            !replacementEnabled -> LamiSpriteStatus.Idle
            !blinkEffectEnabled && errorAdjustedStatus == LamiSpriteStatus.Ready -> LamiSpriteStatus.Idle
            else -> errorAdjustedStatus
        }
    }
    val mouthFrameIndexProvider: ((Int) -> Int?)? = remember(
        useMouthComposition, mouthFrames, resolvedStatus, options.animationsEnabled,
        frameOverrides.mouthFrameIndexProvider, mouthReplacementAnimations,
    ) {
        val provider = frameOverrides.mouthFrameIndexProvider
        if (useMouthComposition && options.animationsEnabled && resolvedStatus in mouthReplacementAnimations &&
            mouthFrames?.activeVowels != null && !mouthFrames.permittedFrames.isNullOrEmpty() && provider != null
        ) {
            { baseIndex: Int -> if (mouthFrames.permitsReplacement(baseIndex)) provider(mouthFrames) else null }
        } else null
    }
    val spriteStateForAnim = resolvedStatus.toSpriteState()
    val perStateAnimJson = if (spriteStateForAnim == SpriteState.ERROR) {
        errorAnimation?.json
    } else {
        key(spriteStateForAnim) {
            remember(settingsPreferences) {
                settingsPreferences.resolvedSpriteAnimationJsonFlow(spriteStateForAnim)
            }.collectAsState(initial = null).value
        }
    }
    val onLightErrorCycleFinished = options.onLightErrorCycleFinished.takeIf { spriteStateForAnim == SpriteState.ERROR }
    val playErrorOnce = resolvedStatus == LamiSpriteStatus.ErrorLight && onLightErrorCycleFinished != null
    val fallbackAnimSpec = remember(resolvedStatus) {
        statusAnimationMap[resolvedStatus] ?: statusAnimationMap.getValue(LamiSpriteStatus.Idle)
    }
    val animSpec = remember(perStateAnimJson, fallbackAnimSpec, maxFrameIndex, playErrorOnce) {
        val spec = animSpecFromPerStateJsonOrFallback(
            json = perStateAnimJson,
            fallback = fallbackAnimSpec,
            maxFrameIndex = maxFrameIndex,
        )
        if (playErrorOnce) spec.copy(loop = false) else spec
    }
    val readyInsertionSettings by settingsPreferences.readyInsertionAnimationSettings.collectAsState(
        initial = InsertionAnimationSettings.READY_DEFAULT,
    )
    val talkingInsertionSettings by settingsPreferences.talkingInsertionAnimationSettings.collectAsState(
        initial = InsertionAnimationSettings.TALKING_DEFAULT,
    )
    val insertionSettings = remember(resolvedStatus, perStateAnimJson, readyInsertionSettings, talkingInsertionSettings) {
        when (resolvedStatus) {
            LamiSpriteStatus.Thinking,
            LamiSpriteStatus.Speaking,
            LamiSpriteStatus.Listening,
            LamiSpriteStatus.ErrorLight,
            LamiSpriteStatus.ErrorHeavy,
            -> perStateAnimJson
                ?.let { settingsPreferences.parseAndValidatePerStateAnimationJson(it, spriteStateForAnim).getOrNull()?.insertion }
                ?.toAnimationSettings() ?: when (resolvedStatus) {
                    LamiSpriteStatus.Thinking -> InsertionAnimationSettings.THINKING_DEFAULT
                    LamiSpriteStatus.Speaking -> talkingInsertionSettings
                    LamiSpriteStatus.Listening -> InsertionAnimationSettings.DISABLED
                    else -> settingsPreferences.defaultErrorAnimationSettingsForKey(resolvedStatus.name).second
                }
            LamiSpriteStatus.Ready,
            LamiSpriteStatus.Idle,
            -> readyInsertionSettings
            LamiSpriteStatus.TalkShort,
            LamiSpriteStatus.TalkLong,
            LamiSpriteStatus.TalkCalm,
            -> talkingInsertionSettings
            LamiSpriteStatus.OfflineLoop -> null
        }
    }
    val animationsEnabled = options.animationsEnabled &&
        (resolvedStatus != LamiSpriteStatus.Listening || animSpec.frames.size > 1 || insertionSettings?.enabled == true)
    val resolvedAnimationKeyForTrace = remember(perStateAnimJson) {
        resolveAnimationKeyForTrace(perStateAnimJson)
    }
    // 挿入設定の変更検知用キー（null は 0 固定）
    val insertionKey = remember(insertionSettings) {
        insertionSettings?.let { settings ->
            val effectiveIntervalMs = effectiveInsertionIntervalMs(
                settings,
                settings.intervalMs ?: InsertionAnimationSettings.DEFAULT.intervalMs ?: 0,
            )
            InsertionSettingsKey(
                enabled = settings.enabled,
                everyNLoops = settings.everyNLoops,
                probabilityPercent = settings.probabilityPercent,
                cooldownLoops = settings.cooldownLoops,
                exclusive = settings.exclusive,
                intervalMs = effectiveIntervalMs,
                patterns = settings.patterns,
            ).hashCode()
        } ?: 0
    }
    // 設定変更時は Effect 開始時にループ状態をリセットする
    val loopCountState = remember(resolvedStatus) { mutableStateOf(0) }
    // 設定変更時は Effect 開始時にクールダウン状態もリセットする
    val lastInsertionLoopState = remember(resolvedStatus) { mutableStateOf<Int?>(null) }
    // 挿入イベントの確定値を保持する
    val lastInsertionPatternIndexState = remember(resolvedStatus, insertionKey) { mutableStateOf<Int?>(null) }
    val lastInsertionPatternIndex by lastInsertionPatternIndexState
    val lastInsertionResolvedIntervalMsState = remember(resolvedStatus, insertionKey) { mutableStateOf<Int?>(null) }
    val lastInsertionResolvedIntervalMs by lastInsertionResolvedIntervalMsState
    val lastInsertionFramesState = remember(resolvedStatus, insertionKey) { mutableStateOf<List<Int>?>(null) }
    val lastInsertionFrames by lastInsertionFramesState
    val lastLoggedSyncLoopState = remember(syncEpochMs, resolvedStatus, insertionKey) {
        mutableStateOf<Int?>(null)
    }
    var lastLoggedSyncAtMs by remember(syncEpochMs, resolvedStatus, insertionKey) { mutableStateOf(0L) }
    // Effect を再起動せずに最新設定を即時反映するため rememberUpdatedState を使う
    val insertionSettingsLatest = rememberUpdatedState(insertionSettings)

    // Chat errors start from the first frame when they become visible, including after speech.
    val useSyncMode = syncEpochMs > 0L && onLightErrorCycleFinished == null
    val insertionCache = remember(syncEpochMs, resolvedStatus, insertionKey) {
        DeterministicInsertionCache()
    }
    val syncTimeMsState = remember(syncEpochMs) { mutableStateOf(SystemClock.uptimeMillis()) }
    val syncTimeMs by syncTimeMsState
    val syncDiagnostics by remember(useSyncMode, animationsEnabled, animSpec, syncEpochMs) {
        derivedStateOf {
            if (!useSyncMode || !animationsEnabled) {
                SyncDiagnostics(loopCount = 0, tickIndex = 0L)
            } else {
                val baseFrames = animSpec.frames.ifEmpty { listOf(0) }
                val baseIntervalMs = animSpec.frameDuration.minMs.coerceAtLeast(1L)
                val loopDurationMs = baseIntervalMs * baseFrames.size
                val elapsedMs = (syncTimeMs - syncEpochMs).coerceAtLeast(0L)
                val loopCount = if (loopDurationMs > 0L) {
                    (elapsedMs / loopDurationMs).toInt() + 1
                } else {
                    1
                }
                val loopElapsedMs = if (loopDurationMs > 0L) {
                    (elapsedMs % loopDurationMs).toInt()
                } else {
                    0
                }
                val ticksPerFrame = if (baseIntervalMs > 0L) baseIntervalMs else 1L
                val tickIndex = if (ticksPerFrame > 0L) {
                    (loopElapsedMs / ticksPerFrame).coerceAtLeast(0)
                } else {
                    0
                }
                SyncDiagnostics(loopCount = loopCount, tickIndex = tickIndex)
            }
        }
    }
    LaunchedEffect(
        useSyncMode,
        animationsEnabled,
        animSpec,
        resolvedStatus,
        insertionKey,
        lastInsertionPatternIndex,
        lastInsertionFrames,
        lastInsertionResolvedIntervalMs,
        syncEpochMs,
    ) {
        if (!BuildConfig.DEBUG || !useSyncMode || !animationsEnabled) {
            return@LaunchedEffect
        }
        // Diagnostics observe the clock in a coroutine, not in the composition's keys.
        snapshotFlow { syncDiagnostics }.collect { diagnostics ->
            val loopCount = diagnostics.loopCount
            val nowMs = SystemClock.uptimeMillis()
            val lastLoggedLoop = lastLoggedSyncLoopState.value
            val shouldLog = loopCount != lastLoggedLoop || nowMs - lastLoggedSyncAtMs >= 1_000L
            if (!shouldLog) {
                return@collect
            }
            Log.d(
                "LamiSync",
                "useSyncMode=$useSyncMode " +
                    "syncEpochMs=$syncEpochMs " +
                    "resolvedStatus=$resolvedStatus " +
                    "loopCount=$loopCount " +
                    "tickIndex=${diagnostics.tickIndex} " +
                    "insertionKey=$insertionKey " +
                    "lastInsertionPatternIndex=$lastInsertionPatternIndex " +
                    "lastInsertionFrames=$lastInsertionFrames " +
                    "lastInsertionResolvedIntervalMs=$lastInsertionResolvedIntervalMs",
            )
            lastLoggedSyncLoopState.value = loopCount
            lastLoggedSyncAtMs = nowMs
        }
    }

    LaunchedEffect(resolvedStatus, perStateAnimJson, animSpec) {
        if (overlayOn) {
            val json = perStateAnimJson
            Log.d(
                "LamiStatusSprite",
                "resolvedStatus=$resolvedStatus spriteState=$spriteStateForAnim " +
                    "baseMs=${animSpec.frameDuration.minMs} frames=${animSpec.frames} " +
                    "json=${json?.take(80)}",
            )
        }
    }
    val tracePayload = remember(
        traceLamiStatus,
        traceLamiState,
        traceResolvedAnimationStatus,
        resolvedStatus,
        spriteStateForAnim,
        resolvedAnimationKeyForTrace,
        animSpec.frames,
        animSpec.frameDuration.minMs,
        traceIsSpeaking,
    ) {
        "lamiStatus=$traceLamiStatus " +
            "lamiState=$traceLamiState " +
            "resolvedAnimationStatus=$traceResolvedAnimationStatus " +
            "resolvedSpriteStatus=$resolvedStatus " +
            "spriteStateForAnim=$spriteStateForAnim " +
            "animationKey=$resolvedAnimationKeyForTrace " +
            "frameSequence=${animSpec.frames} " +
            "intervalMs=${animSpec.frameDuration.minMs} " +
            "isSpeaking=$traceIsSpeaking"
    }
    val lastTracePayload = remember { mutableStateOf<String?>(null) }
    LaunchedEffect(BuildConfig.DEBUG, tracePayload) {
        if (!BuildConfig.DEBUG) return@LaunchedEffect
        if (lastTracePayload.value == tracePayload) return@LaunchedEffect
        Log.d("LamiSpriteTrace", tracePayload)
        appendSpriteTraceToFile(
            context = context,
            line = tracePayload,
        )
        lastTracePayload.value = tracePayload
    }

    LamiSpritePlaybackContent(
        playback = LamiSpritePlayback(
            modifier = modifier,
            constrainedSize = constrainedSize,
            contentOffsetDp = contentOffsetDp,
            contentOffsetYDp = contentOffsetYDp,
            animationsEnabled = animationsEnabled,
            overlayOn = overlayOn,
            debugOverloadLabel = debugOverloadLabel,
            frameXOffsetPxMap = frameXOffsetPxMap,
            frameYOffsetPxMap = frameYOffsetPxMap,
            resolvedFrameSrcOffsetMap = resolvedFrameSrcOffsetMap,
            resolvedFrameSrcSizeMap = resolvedFrameSrcSizeMap,
            autoCropTransparentArea = autoCropTransparentArea,
            frameMaps = frameMaps,
            spriteSheetConfig = spriteSheetConfig,
            sheetData = sheetData,
            maxFrameIndex = maxFrameIndex,
            resolvedStatus = resolvedStatus,
            spriteStateForAnim = spriteStateForAnim,
            perStateAnimJson = perStateAnimJson,
            animSpec = animSpec,
            insertionSettings = insertionSettings,
            insertionSettingsLatest = insertionSettingsLatest,
            insertionKey = insertionKey,
            insertionCache = insertionCache,
            syncEpochMs = syncEpochMs,
            useSyncMode = useSyncMode,
            syncTimeMsState = syncTimeMsState,
            loopCountState = loopCountState,
            lastInsertionLoopState = lastInsertionLoopState,
            lastInsertionPatternIndexState = lastInsertionPatternIndexState,
            lastInsertionResolvedIntervalMsState = lastInsertionResolvedIntervalMsState,
            lastInsertionFramesState = lastInsertionFramesState,
            frameOverrideProvider = frameOverrides.frameIndexProvider,
            mouthFrameIndexProvider = mouthFrameIndexProvider,
            showMuteMask = options.showMuteMask,
            waitingForErrorSettings = spriteStateForAnim == SpriteState.ERROR && errorAnimation == null,
            onLightErrorCycleFinished = onLightErrorCycleFinished,
        ),
    )
}

@Composable
fun LamiStatusSprite(
    status: State<LamiStatus?>,
    lamiState: LamiState? = null,
    modifier: Modifier = Modifier,
    layout: LamiStatusSpriteLayout = LamiStatusSpriteLayout(),
    options: LamiStatusSpriteOptions = LamiStatusSpriteOptions(),
    frameOverrides: LamiStatusSpriteFrameOverrides = LamiStatusSpriteFrameOverrides(),
    resolvedErrorKey: String? = null,
    syncEpochMs: Long = 0L,
    lastError: String? = null,
) {
    val resolvedAnimationStatusForTrace = remember(status.value, lastError) {
        status.value?.toAnimationStatus(lastError = lastError)
    }
    val isSpeakingForTrace = status.value == LamiStatus.TALKING || lamiState is LamiState.Speaking
    val spriteStatus = remember(status.value, lamiState, lastError) {
        mapToLamiSpriteStatus(
            lamiStatus = status.value,
            lamiState = lamiState,
            lastError = lastError,
        )
    }
    LamiStatusSprite(
        status = spriteStatus,
        modifier = modifier,
        layout = layout,
        options = options,
        frameOverrides = frameOverrides,
        resolvedErrorKey = resolvedErrorKey,
        syncEpochMs = syncEpochMs,
        errorCause = remember(lastError) { lastError?.let(::inferErrorCause) },
        trace = LamiStatusSpriteTrace(
            debugOverloadLabel = "wrapper(status: State<LamiStatus>)",
            lamiStatus = status.value,
            lamiState = lamiState,
            resolvedAnimationStatus = resolvedAnimationStatusForTrace,
            isSpeaking = isSpeakingForTrace,
        ),
    )
}

@Composable
fun LamiStatusSprite(
    status: State<LamiAnimationStatus>,
    modifier: Modifier = Modifier,
    layout: LamiStatusSpriteLayout = LamiStatusSpriteLayout(),
    options: LamiStatusSpriteOptions = LamiStatusSpriteOptions(),
    selectedModel: String? = null,
    lastError: String? = null,
    retryCount: Int = 0,
    talkingTextLength: Int? = null,
    frameOverrides: LamiStatusSpriteFrameOverrides = LamiStatusSpriteFrameOverrides(),
    resolvedErrorKey: String? = null,
    syncEpochMs: Long = 0L,
) {
    var previousAnimationStatus by remember {
        mutableStateOf(status.value)
    }
    val animationStatus = status.value
    val spriteStatus = remember(
        animationStatus,
        selectedModel,
        lastError,
        retryCount,
        talkingTextLength,
    ) {
        mapToLamiSpriteStatus(
            animationStatus = animationStatus,
            selectedModel = selectedModel,
            lastError = lastError,
            retryCount = retryCount,
            talkingTextLength = talkingTextLength,
            previousAnimationStatus = previousAnimationStatus,
        )
    }
    LaunchedEffect(animationStatus) {
        previousAnimationStatus = animationStatus
    }
    LamiStatusSprite(
        status = spriteStatus,
        modifier = modifier,
        layout = layout,
        options = options,
        frameOverrides = frameOverrides,
        resolvedErrorKey = resolvedErrorKey,
        syncEpochMs = syncEpochMs,
        trace = LamiStatusSpriteTrace(
            debugOverloadLabel = "wrapper(status: State<LamiAnimationStatus>)",
        ),
    )
}

fun mapToLamiSpriteStatus(
    animationStatus: LamiAnimationStatus? = null,
    lamiStatus: LamiStatus? = null,
    uiState: UiState? = null,
    lamiState: LamiState? = null,
    isSpeaking: Boolean = false,
    lastError: String? = null,
    talkingTextLength: Int? = null,
    selectedModel: String? = null,
    retryCount: Int = 0,
    previousAnimationStatus: LamiAnimationStatus = animationStatus ?: LamiAnimationStatus.Idle,
): LamiSpriteStatus {
    if (isSpeaking) return LamiSpriteStatus.Speaking
    if (animationStatus != null) return animationStatus.toSpriteStatus()
    if (uiState != null) {
        return mapToAnimationLamiStatus(
            lamiState = lamiState,
            uiState = uiState,
            selectedModel = selectedModel,
            lastError = lastError,
            retryCount = retryCount,
            previousStatus = previousAnimationStatus,
        ).toSpriteStatus()
    }

    val resolvedAnimationStatus = lamiStatus?.toAnimationStatus(lastError)
    if (resolvedAnimationStatus == LamiAnimationStatus.Speaking || resolvedAnimationStatus == LamiAnimationStatus.Thinking) {
        return resolvedAnimationStatus.toSpriteStatus()
    }

    val speakingLength = (lamiState as? LamiState.Speaking)?.textLength
        ?: talkingTextLength.takeIf { resolvedAnimationStatus == null }
    return when (bucket(speakingLength ?: 0)) {
        1 -> LamiSpriteStatus.TalkShort
        2 -> LamiSpriteStatus.TalkLong
        3 -> LamiSpriteStatus.TalkCalm
        else -> resolvedAnimationStatus?.toSpriteStatus() ?: when (lamiState) {
            LamiState.Thinking -> LamiSpriteStatus.Thinking
            else -> LamiSpriteStatus.Idle
        }
    }
}

private fun LamiAnimationStatus.toSpriteStatus(): LamiSpriteStatus {
    return when (this) {
        LamiAnimationStatus.Idle -> LamiSpriteStatus.Idle
        LamiAnimationStatus.Thinking -> LamiSpriteStatus.Thinking
        LamiAnimationStatus.Speaking -> LamiSpriteStatus.Speaking
        LamiAnimationStatus.TalkShort -> LamiSpriteStatus.TalkShort
        LamiAnimationStatus.TalkLong -> LamiSpriteStatus.TalkLong
        LamiAnimationStatus.TalkCalm -> LamiSpriteStatus.TalkCalm
        LamiAnimationStatus.ErrorLight -> LamiSpriteStatus.ErrorLight
        LamiAnimationStatus.ErrorHeavy -> LamiSpriteStatus.ErrorHeavy
        LamiAnimationStatus.OfflineLoop -> LamiSpriteStatus.OfflineLoop
        LamiAnimationStatus.Ready -> LamiSpriteStatus.Ready
    }
}

private fun LamiStatus.toAnimationStatus(
    lastError: String? = null,
): LamiAnimationStatus {
    return when (this) {
        LamiStatus.TALKING -> LamiAnimationStatus.Speaking
        LamiStatus.CONNECTING,
        LamiStatus.THINKING,
        -> LamiAnimationStatus.Thinking
        LamiStatus.READY -> LamiAnimationStatus.Ready
        LamiStatus.DEGRADED -> LamiAnimationStatus.Thinking
        LamiStatus.NO_MODELS -> LamiAnimationStatus.OfflineLoop
        LamiStatus.OFFLINE -> LamiAnimationStatus.OfflineLoop
        LamiStatus.ERROR -> when (inferErrorCause(lastError)) {
            ErrorCause.HEAVY -> LamiAnimationStatus.ErrorHeavy
            else -> LamiAnimationStatus.ErrorLight
        }
    }
}

private fun LamiAnimationStatus.isOfflineStatus(): Boolean {
    return this == LamiAnimationStatus.OfflineLoop
}
