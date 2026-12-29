package io.github.ninbyo02.lami.ui.screens.settings

import io.github.ninbyo02.lami.asr.platform.haas.LamiHaasAsr
import io.github.ninbyo02.lami.asr.foundation.vad.AsrListeningSettings
import io.github.ninbyo02.lami.asr.foundation.wake.DEFAULT_WAKE_WORD
import io.github.ninbyo02.lami.asr.foundation.wake.JapaneseWakeWord
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordConfiguration
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordMatcher

import io.github.ninbyo02.lami.tts.TtsEngineChoice

import android.content.Context
import android.os.Process
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.conversation.ConversationStyleSettings
import io.github.ninbyo02.lami.conversation.ConversationStyleCodec
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteSheetSelection
import io.github.ninbyo02.lami.data.normalize
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.geniex.isGgufModelName
import io.github.ninbyo02.lami.geniex.isLiteRtModelName
import io.github.ninbyo02.lami.ui.animation.SpriteAnimationDefaults
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.components.DEFAULT_MOUTH_REPLACEMENT_STATUSES
import io.github.ninbyo02.lami.ui.components.LamiSpriteStatus
import io.github.ninbyo02.lami.ui.screens.home.NpuStandardRouteMode
import io.github.ninbyo02.lami.ui.screens.home.NpuStandardRoutePreferences
import io.github.ninbyo02.lami.ui.text.MarkdownStreamingMode
import io.github.ninbyo02.lami.ui.text.resolveEffectiveMarkdownStreamingMode
import io.github.ninbyo02.lami.tts.ANDROID_VOICE_MODEL_ID
import io.github.ninbyo02.lami.tts.AndroidTtsController
import io.github.ninbyo02.lami.tts.LamiSupertonicGpuBundle
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.StrataConnectionSettings
import io.github.ninbyo02.lami.viewmodels.CodexExecutionSettings
import io.github.ninbyo02.lami.viewmodels.OpenAiCompatibleConfig
import io.github.ninbyo02.lami.viewmodels.parseConnectionUrl
import io.github.ninbyo02.lami.viewmodels.resolveErrorKey
import io.github.ninbyo02.lami.util.DebugTraceFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.random.Random
import java.io.File

private const val SETTINGS_DATA_STORE_NAME = "ollama_settings"

internal const val LOCAL_BASE_MODEL_DISPLAY_NAME_DATASTORE_KEY = "local_base_model_display_name"
internal const val LOCAL_BASE_MODEL_FILE_PATH_DATASTORE_KEY = "local_base_model_file_path"
internal const val LOCAL_GENERIC_MODEL_DISPLAY_NAME_DATASTORE_KEY = "local_generic_model_display_name"
internal const val LOCAL_GENERIC_MODEL_FILE_PATH_DATASTORE_KEY = "local_generic_model_file_path"
private const val ANDROID_TEST_SETTINGS_DATA_STORE_NAME_PREFIX = "ollama_settings_android_test_run_"
const val DEFAULT_CHAT_LAMI_AVATAR_SIZE_DP = 64
const val MIN_CHAT_LAMI_AVATAR_SIZE_DP = 48
const val MAX_CHAT_LAMI_AVATAR_SIZE_DP = 64

private val Context.dataStore by preferencesDataStore(
    name = resolveSettingsDataStoreName(),
    produceMigrations = { context -> listOf(GenieXNpuCompatibilityMigration(context.applicationContext)) },
)

@VisibleForTesting
internal fun resolvedSettingsDataStoreNameForTesting(): String = resolveSettingsDataStoreName()

private fun resolveSettingsDataStoreName(): String {
    return if (isAndroidInstrumentationActive()) {
        "$ANDROID_TEST_SETTINGS_DATA_STORE_NAME_PREFIX${Process.myPid()}"
    } else {
        SETTINGS_DATA_STORE_NAME
    }
}

internal fun isAndroidInstrumentationActive(): Boolean {
    return runCatching {
        val activityThreadClass = Class.forName("android.app.ActivityThread")
        val currentThread = activityThreadClass
            .getDeclaredMethod("currentActivityThread")
            .invoke(null)
        val instrumentation = activityThreadClass
            .getDeclaredMethod("getInstrumentation")
            .invoke(currentThread)
        isAndroidTestInstrumentationClassName(instrumentation?.javaClass?.name)
    }.getOrDefault(false)
}

@VisibleForTesting
internal fun isAndroidTestInstrumentationClassName(className: String?): Boolean {
    if (className.isNullOrBlank()) return false
    if (className == "android.app.Instrumentation") return false
    return className.startsWith("androidx.test.") ||
        className.contains(".test.", ignoreCase = true) ||
        className.contains("AndroidJUnitRunner")
}

private fun migrateMisdetectedInstrumentationDataStoreIfNeeded(context: Context) {
    if (isAndroidInstrumentationActive()) return
    val datastoreDir = File(context.filesDir, "datastore")
    val target = File(datastoreDir, "$SETTINGS_DATA_STORE_NAME.preferences_pb")
    if (target.exists() && target.length() > 0L) return
    val source = findLatestMisdetectedInstrumentationDataStore(datastoreDir) ?: return
    runCatching {
        datastoreDir.mkdirs()
        source.copyTo(target, overwrite = false)
        Log.w(
            "SettingsPreferences",
            "Migrated settings DataStore from ${source.name} to ${target.name}",
        )
    }.onFailure {
        Log.w(
            "SettingsPreferences",
            "Failed to migrate settings DataStore from ${source.name}: ${it::class.java.simpleName}:${it.message}",
        )
    }
}

@VisibleForTesting
internal fun findLatestMisdetectedInstrumentationDataStore(datastoreDir: File): File? {
    return datastoreDir
        .listFiles { file ->
            file.isFile &&
                file.name.startsWith(ANDROID_TEST_SETTINGS_DATA_STORE_NAME_PREFIX) &&
                file.name.endsWith(".preferences_pb") &&
                file.length() > 0L
        }
        ?.maxByOrNull { it.lastModified() }
}

enum class ErrorCause {
    LIGHT,
    HEAVY,
    UNKNOWN;

    companion object {
        fun fromStorage(raw: String?): ErrorCause =
            when (raw) {
                HEAVY.name -> HEAVY
                LIGHT.name -> LIGHT
                else -> UNKNOWN
            }
    }
}

internal enum class LiveConversationMicPreference(val displayName: String) {
    AUTO("自動（ヘッドセットを優先）"),
    PHONE("端末のマイク"),
    HEADSET("ヘッドセットのマイク"),
}

// エラー原因と手動選択の優先度を統一するため、同じ正規化関数を使う
internal fun normalizeErrorKey(key: String?): String =
    when (key) {
        "ErrorHeavy" -> "ErrorHeavy"
        else -> "ErrorLight"
    }

data class ReadyAnimationSettings(
    val frameSequence: List<Int>,
    val intervalMs: Int,
) {
    companion object {
        val IDLE_DEFAULT = ReadyAnimationSettings(
            frameSequence = listOf(8, 8, 8, 8),
            intervalMs = 150,
        )
        val READY_DEFAULT = ReadyAnimationSettings(
            frameSequence = listOf(0, 0, 0, 0),
            intervalMs = 180,
        )
        val LISTENING_DEFAULT = ReadyAnimationSettings(
            frameSequence = listOf(7, 7, 7),
            intervalMs = 120,
        )
        val TALKING_DEFAULT = ReadyAnimationSettings(
            frameSequence = listOf(0, 6, 0, 6),
            intervalMs = 120,
        )
        // Thinking のデフォルト: base の intervalMs=180ms/frames は指定JSONに合わせる
        val THINKING_DEFAULT = ReadyAnimationSettings(
            frameSequence = listOf(7, 7, 7, 6, 7, 7, 6, 7),
            intervalMs = 180,
        )
        // OFFLINE のデフォルト: UI側の OfflineLoop に合わせる
        val OFFLINE_DEFAULT = ReadyAnimationSettings(
            frameSequence = listOf(8, 8, 5, 5),
            intervalMs = 1_000,
        )
        // ERROR のデフォルト: per-state JSON の ErrorLight に合わせる
        val ERROR_DEFAULT = ReadyAnimationSettings(
            frameSequence = SpriteAnimationDefaults.ERROR_LIGHT_FRAMES,
            intervalMs = SpriteAnimationDefaults.ERROR_LIGHT_INTERVAL_MS,
        )
        val DEFAULT = READY_DEFAULT

        const val MIN_INTERVAL_MS: Int = 50
        const val MAX_INTERVAL_MS: Int = 5_000
    }
}

data class InsertionPattern(
    val frameSequence: List<Int>,
    val weight: Int = 1,
    val intervalMs: Int? = null,
)

data class InsertionAnimationSettings(
    val enabled: Boolean,
    val patterns: List<InsertionPattern>,
    val intervalMs: Int?,
    val everyNLoops: Int,
    val probabilityPercent: Int,
    val cooldownLoops: Int,
    val exclusive: Boolean,
) {
    companion object {
        val IDLE_DEFAULT = InsertionAnimationSettings(
            enabled = true,
            patterns = listOf(
                InsertionPattern(frameSequence = listOf(5, 8, 5), weight = 3, intervalMs = 120),
                InsertionPattern(frameSequence = listOf(4, 8, 5), weight = 1, intervalMs = 120),
            ),
            intervalMs = null,
            everyNLoops = 5,
            probabilityPercent = 45,
            cooldownLoops = 4,
            exclusive = true,
        )
        val READY_DEFAULT = InsertionAnimationSettings(
            enabled = true,
            patterns = listOf(
                // Ready insertion のデフォルトを仕様に合わせて更新
                InsertionPattern(frameSequence = listOf(5, 0), weight = 3, intervalMs = 110),
                InsertionPattern(frameSequence = listOf(5, 0, 5, 0, 0), weight = 1, intervalMs = 90),
            ),
            intervalMs = null,
            everyNLoops = 5,
            probabilityPercent = 60,
            cooldownLoops = 5,
            exclusive = false,
        )
        val LISTENING_DEFAULT = InsertionAnimationSettings(
            enabled = true,
            patterns = listOf(InsertionPattern(frameSequence = listOf(5), weight = 1, intervalMs = 120)),
            intervalMs = null,
            everyNLoops = 3,
            probabilityPercent = 40,
            cooldownLoops = 0,
            exclusive = false,
        )
        val TALKING_DEFAULT = InsertionAnimationSettings(
            enabled = true,
            patterns = listOf(
                InsertionPattern(frameSequence = listOf(8, 6), weight = 1, intervalMs = 120),
                InsertionPattern(frameSequence = listOf(6, 8), weight = 1, intervalMs = 120),
            ),
            intervalMs = null,
            everyNLoops = 5,
            probabilityPercent = 40,
            cooldownLoops = 4,
            exclusive = true,
        )
        // Thinking のデフォルト: pattern intervalMs/intervalMs は指定JSONに合わせる
        // everyNLoops/probabilityPercent/cooldownLoops は連発抑制のための挿入判定パラメータ
        val THINKING_DEFAULT = InsertionAnimationSettings(
            enabled = true,
            patterns = listOf(
                InsertionPattern(frameSequence = listOf(5, 7), weight = 2, intervalMs = 130),
                InsertionPattern(frameSequence = listOf(4, 8, 4), weight = 1, intervalMs = 140),
            ),
            intervalMs = null,
            everyNLoops = 5,
            probabilityPercent = 50,
            cooldownLoops = 5,
            exclusive = true,
        )
        val DISABLED = InsertionAnimationSettings(
            enabled = false,
            patterns = emptyList(),
            intervalMs = null,
            everyNLoops = 0,
            probabilityPercent = 0,
            cooldownLoops = 0,
            exclusive = false,
        )
        val OFFLINE_DEFAULT = DISABLED
        // ERROR のデフォルト: per-state JSON の ErrorLight に合わせる
        val ERROR_DEFAULT = InsertionAnimationSettings(
            enabled = true,
            patterns = listOf(
                InsertionPattern(
                    frameSequence = listOf(2, 4),
                    weight = 1,
                    intervalMs = 390,
                ),
            ),
            intervalMs = null,
            everyNLoops = 3,
            probabilityPercent = 60,
            cooldownLoops = 4,
            exclusive = false,
        )
        val DEFAULT = READY_DEFAULT

        const val MIN_INTERVAL_MS: Int = ReadyAnimationSettings.MIN_INTERVAL_MS
        const val MAX_INTERVAL_MS: Int = ReadyAnimationSettings.MAX_INTERVAL_MS
        const val MIN_EVERY_N_LOOPS: Int = 1
        const val MIN_PROBABILITY_PERCENT: Int = 0
        const val MAX_PROBABILITY_PERCENT: Int = 100
        const val MIN_COOLDOWN_LOOPS: Int = 0
    }
}

fun effectiveInsertionIntervalMs(
    settings: InsertionAnimationSettings,
    fallbackIntervalMs: Int,
): Int {
    val resolvedInterval = settings.intervalMs
        ?: settings.patterns.firstOrNull()?.intervalMs
        ?: fallbackIntervalMs
    return resolvedInterval.coerceAtLeast(0)
}

data class PerStateAnimationConfig(
    val animationKey: String,
    val baseFrames: List<Int>,
    val baseIntervalMs: Int,
    val insertion: InsertionConfig,
)

internal data class ErrorSpriteAnimation(val key: String, val json: String?)

data class InsertionConfig(
    val enabled: Boolean,
    val patterns: List<InsertionPatternConfig>,
    val intervalMs: Int?,
    val everyNLoops: Int,
    val probabilityPercent: Int,
    val cooldownLoops: Int,
    val exclusive: Boolean,
)

data class InsertionPatternConfig(
    val frames: List<Int>,
    val weight: Int,
    val intervalMs: Int,
)

// state別選択キー保存用の最小enum（既存定義が無い前提）
enum class SpriteState {
    READY,
    LISTENING,
    IDLE,
    SPEAKING,
    TALK_SHORT,
    TALK_LONG,
    TALK_CALM,
    THINKING,
    ERROR,
    OFFLINE,
}

internal data class GenieXModelSelection(
    val shared: GenieXModel? = null,
    val legacyNpu: GenieXModel? = null,
    val legacyGeneric: GenieXModel? = null,
    val sharedExplicit: Boolean = false,
) {
    val hasSelection: Boolean get() = shared != null || legacyNpu != null || legacyGeneric != null
}

internal enum class LocalModelEngine(val label: String) {
    GENIEX("GenieX"),
    LITERT_LM("LiteRT-LM"),
}

internal data class LocalModelRoutingSettings(
    val genieX: GenieXModelSelection = GenieXModelSelection(),
    val npuModelPath: String? = null,
    val npuModelDisplayName: String? = null,
    val genericModelPath: String? = null,
    val genericModelDisplayName: String? = null,
    val preferredBackend: PreferredBackendDryRunSetting = PreferredBackendDryRunSetting.DEFAULT,
    val npuStandardRouteMode: NpuStandardRouteMode = NpuStandardRouteMode.OFF,
    val npuStandardRouteSelectionSource: NpuStandardRouteSelectionSource = NpuStandardRouteSelectionSource.LEGACY_UNSPECIFIED,
    val inferenceTarget: InferenceTarget = InferenceTarget.LOCAL,
    val remoteProvider: RemoteProvider = RemoteProvider.OLLAMA,
    val selectedEngine: LocalModelEngine? = null,
)

class SettingsPreferences(private val context: Context) {
    private val asrStableDetectionKey = booleanPreferencesKey("asr_stable_detection")
    private val asrStartThresholdKey = intPreferencesKey("asr_start_threshold_rms")
    private val asrEndSilenceKey = intPreferencesKey("asr_end_silence_millis")
    private val asrNoSpeechTimeoutKey = intPreferencesKey("asr_no_speech_timeout_millis")
    private val wakeWordPhraseKey = stringPreferencesKey("asr_wake_word_phrase")
    private val wakeWordEnabledKey = booleanPreferencesKey("wake_word_enabled")
    private val wakeWordReadingKey = stringPreferencesKey("wake_word_reading")
    private val voiceInputAutoSendKey = booleanPreferencesKey("voice_input_auto_send")
    private val voiceInputSilenceSecondsKey = intPreferencesKey("voice_input_silence_seconds")
    val voiceInputAutoSendFlow = context.dataStore.data.map { it[voiceInputAutoSendKey] ?: false }
    val voiceInputSilenceSecondsFlow = context.dataStore.data.map { (it[voiceInputSilenceSecondsKey] ?: 2).coerceIn(1, 5) }
    suspend fun setVoiceInputAutoSend(autoSend: Boolean) {
        context.dataStore.edit { it[voiceInputAutoSendKey] = autoSend }
    }
    suspend fun setVoiceInputSubmissionSettings(autoSend: Boolean, silenceSeconds: Int) {
        require(silenceSeconds in 1..5)
        context.dataStore.edit {
            it[voiceInputAutoSendKey] = autoSend
            it[voiceInputSilenceSecondsKey] = silenceSeconds
        }
    }

    val asrListeningSettingsFlow = context.dataStore.data.map { preferences ->
        AsrListeningSettings(
            stableDetection = preferences[asrStableDetectionKey] ?: false,
            startThresholdRms = (preferences[asrStartThresholdKey] ?: 650).coerceIn(100, 4_000),
            endSilenceMillis = ((preferences[asrEndSilenceKey] ?: 800).coerceIn(420, 800) / 20) * 20,
            noSpeechTimeoutMillis = ((preferences[asrNoSpeechTimeoutKey] ?: 10_000).coerceIn(3_000, 10_000) / 20) * 20,
        )
    }

    val wakeWordPhraseFlow = context.dataStore.data.map { preferences ->
        preferences[wakeWordPhraseKey] ?: DEFAULT_WAKE_WORD
    }

    internal val wakeWordConfigurationFlow = context.dataStore.data.map { preferences ->
        WakeWordConfiguration(
            enabled = preferences[wakeWordEnabledKey] ?: false,
            phrase = preferences[wakeWordPhraseKey] ?: DEFAULT_WAKE_WORD,
            reading = preferences[wakeWordReadingKey].orEmpty(),
        )
    }

    internal suspend fun setWakeWordConfiguration(phrase: String, reading: String, enabled: Boolean) {
        val wakeWord = JapaneseWakeWord.compile(phrase, reading)
        context.dataStore.edit { preferences ->
            preferences[wakeWordPhraseKey] = wakeWord.phrase
            preferences[wakeWordReadingKey] = wakeWord.reading
            preferences[wakeWordEnabledKey] = enabled
        }
    }

    internal suspend fun disableWakeWord() {
        context.dataStore.edit { preferences -> preferences[wakeWordEnabledKey] = false }
    }

    suspend fun setAsrListeningSettings(value: AsrListeningSettings) {
        context.dataStore.edit { preferences ->
            preferences[asrStableDetectionKey] = value.stableDetection
            preferences[asrStartThresholdKey] = value.startThresholdRms
            preferences[asrEndSilenceKey] = value.endSilenceMillis
            preferences[asrNoSpeechTimeoutKey] = value.noSpeechTimeoutMillis
        }
    }

    suspend fun setWakeWordPhrase(value: String) {
        WakeWordMatcher(value, 1..64)
        val phrase = value.trim()
        context.dataStore.edit { preferences ->
            if ((preferences[wakeWordPhraseKey] ?: DEFAULT_WAKE_WORD) != phrase) {
                if (preferences[wakeWordEnabledKey] == true) {
                    val wakeWord = JapaneseWakeWord.compile(phrase)
                    preferences[wakeWordReadingKey] = wakeWord.reading
                } else {
                    preferences.remove(wakeWordReadingKey)
                }
            }
            preferences[wakeWordPhraseKey] = phrase
        }
    }



    private val npuStandardRoutePreferences = NpuStandardRoutePreferences(context.dataStore)
    private val defaultSpriteSheetConfig = SpriteSheetConfig.default3x3()
    private val dynamicColorKey = booleanPreferencesKey("dynamic_color_enabled")
    private val characterAnimationEnabledKey = booleanPreferencesKey("character_animation_enabled")
    private val spriteSheetConfigKey = stringPreferencesKey("sprite_sheet_config")
    private val spriteMouthReplacementAnimationsKey = stringSetPreferencesKey("sprite_mouth_replacement_animations")
    private val spriteCurrentSheetOverrideEnabledKey = booleanPreferencesKey("sprite_current_sheet_override_enabled")
    private val spriteCurrentSheetOverrideUpdatedAtKey = longPreferencesKey("sprite_current_sheet_override_updated_at")
    private val readyFrameSequenceKey = stringPreferencesKey("ready_frame_sequence")
    private val readyIntervalMsKey = intPreferencesKey("ready_interval_ms")
    private val readyInsertionEnabledKey = booleanPreferencesKey("insertion_enabled")
    private val readyInsertionFrameSequenceKey = stringPreferencesKey("insertion_frame_sequence")
    private val readyInsertionIntervalMsKey = intPreferencesKey("insertion_interval_ms")
    private val readyInsertionPattern1IntervalMsKey = intPreferencesKey("ready_insertion_pattern1_interval_ms")
    private val readyInsertionPattern2IntervalMsKey = intPreferencesKey("ready_insertion_pattern2_interval_ms")
    private val readyInsertionEveryNLoopsKey = intPreferencesKey("insertion_every_n_loops")
    private val readyInsertionProbabilityKey = intPreferencesKey("insertion_probability_percent")
    private val readyInsertionCooldownLoopsKey = intPreferencesKey("insertion_cooldown_loops")
    private val readyInsertionExclusiveKey = booleanPreferencesKey("insertion_exclusive")
    private val talkingFrameSequenceKey = stringPreferencesKey("talking_frame_sequence")
    private val talkingIntervalMsKey = intPreferencesKey("talking_interval_ms")
    private val talkingInsertionEnabledKey = booleanPreferencesKey("talking_insertion_enabled")
    private val talkingInsertionFrameSequenceKey = stringPreferencesKey("talking_insertion_frame_sequence")
    private val talkingInsertionIntervalMsKey = intPreferencesKey("talking_insertion_interval_ms")
    private val talkingInsertionPattern1IntervalMsKey = intPreferencesKey("talking_insertion_pattern1_interval_ms")
    private val talkingInsertionPattern2IntervalMsKey = intPreferencesKey("talking_insertion_pattern2_interval_ms")
    private val talkingInsertionEveryNLoopsKey = intPreferencesKey("talking_insertion_every_n_loops")
    private val talkingInsertionProbabilityKey = intPreferencesKey("talking_insertion_probability_percent")
    private val talkingInsertionCooldownLoopsKey = intPreferencesKey("talking_insertion_cooldown_loops")
    private val talkingInsertionExclusiveKey = booleanPreferencesKey("talking_insertion_exclusive")
    // 段階移行の再実行を避けるため、完了フラグで1回だけ実行する
    private val spriteAnimationsMigratedV1Key = booleanPreferencesKey("sprite_animations_migrated_v1")
    // state別に最後に選択したアニメキーを保存する（段階移行用）
    private val selectedKeyReadyKey = stringPreferencesKey("sprite_selected_key_ready")
    private val selectedKeyListeningKey = stringPreferencesKey("sprite_selected_key_listening")
    private val selectedKeyIdleKey = stringPreferencesKey("sprite_selected_key_idle")
    private val selectedKeySpeakingKey = stringPreferencesKey("sprite_selected_key_speaking")
    private val selectedKeyTalkShortKey = stringPreferencesKey("sprite_selected_key_talk_short")
    private val selectedKeyTalkLongKey = stringPreferencesKey("sprite_selected_key_talk_long")
    private val selectedKeyTalkCalmKey = stringPreferencesKey("sprite_selected_key_talk_calm")
    private val selectedKeyThinkingKey = stringPreferencesKey("sprite_selected_key_thinking")
    private val selectedKeyErrorKey = stringPreferencesKey("sprite_selected_key_error")
    private val errorCauseKey = stringPreferencesKey("sprite_error_cause")
    private val selectedKeyOfflineKey = stringPreferencesKey("sprite_selected_key_offline")
    // 最後に選択したアニメ種別（AnimationType.internalKey）を保存して復元する
    private val lastSelectedAnimationTypeKey = stringPreferencesKey("sprite_last_selected_animation_type")
    // 最後に選択したタブ（SpriteTab名を保存して復元する）
    private val lastSelectedSpriteTabKey = stringPreferencesKey("sprite_last_selected_tab")
    // 画像調整で最後に選択したコマ番号（1始まり）
    private val lastSelectedBoxNumberKey = intPreferencesKey("sprite_last_selected_box_number")
    // 再起動時の復元用に最後の画面Routeを保持する
    private val lastRouteKey = stringPreferencesKey("last_route")
    private val ttsSpeechRateKey = floatPreferencesKey("tts_speech_rate")
    private val ttsPitchKey = floatPreferencesKey("tts_pitch")
    private val genieXComputeKey = stringPreferencesKey("geniex_compute")
    private val ttsEngineKey = stringPreferencesKey("tts_engine")
    private val ttsEnabledKey = booleanPreferencesKey("tts_enabled")
    private val calendarSpeechTitlesKey = booleanPreferencesKey("calendar_speech_titles")
    private val calendarSpeechHeadsetKey = stringPreferencesKey("calendar_speech_headset")
    private val showMuteMaskKey = booleanPreferencesKey("sprite_show_mute_mask")
    private val ttsVoiceModelIdKey = stringPreferencesKey("tts_voice_model_id")
    private val liveConversationMicPreferenceKey = stringPreferencesKey("live_conversation_microphone")
    private val liveConversationReadAloudKey = booleanPreferencesKey("live_conversation_read_aloud")
    private val liveConversationEarlyPlaybackKey = booleanPreferencesKey("live_conversation_early_playback")
    private val liveConversationBackchannelKey = booleanPreferencesKey("live_conversation_backchannel")
    private val liveConversationRequireAddressKey = booleanPreferencesKey("live_conversation_require_address")
    private val liveConversationFollowUpKey = booleanPreferencesKey("live_conversation_follow_up")
    private val liveConversationLatencyKey = booleanPreferencesKey("live_conversation_latency")
    private val liveConversationCameraKey = booleanPreferencesKey("live_conversation_camera")
    private val devEnableStreamingSentenceTtsKey = booleanPreferencesKey("dev_enable_streaming_sentence_tts")
    private val chatLamiAvatarSizeDpKey = intPreferencesKey("chat_lami_avatar_size_dp")
    private val localBaseModelDisplayNameKey = stringPreferencesKey(LOCAL_BASE_MODEL_DISPLAY_NAME_DATASTORE_KEY)
    private val localBaseModelFilePathKey = stringPreferencesKey(LOCAL_BASE_MODEL_FILE_PATH_DATASTORE_KEY)
    private val localGenericModelDisplayNameKey = stringPreferencesKey(LOCAL_GENERIC_MODEL_DISPLAY_NAME_DATASTORE_KEY)
    private val localGenericModelFilePathKey = stringPreferencesKey(LOCAL_GENERIC_MODEL_FILE_PATH_DATASTORE_KEY)
    private val genieXModelsKey = stringPreferencesKey("geniex_models")
    private val genieXSelectedModelPathKey = stringPreferencesKey("geniex_selected_model_path")
    private val legacyNpuGenieXPathKey = stringPreferencesKey("geniex_legacy_npu_model_path")
    private val legacyGenericGenieXPathKey = stringPreferencesKey("geniex_legacy_generic_model_path")
    private val localModelEngineKey = stringPreferencesKey("local_model_engine")
    private val inferenceTargetKey = stringPreferencesKey("inference_target")
    private val inferenceStatsDisplayModeKey = stringPreferencesKey("inference_stats_display_mode")
    private val preferredBackendDryRunKey = stringPreferencesKey("lami_dev_preferred_backend_dry_run")
    private val markdownStreamingModeKey = stringPreferencesKey("dev_markdown_streaming_mode")
    private val remoteProviderKey = stringPreferencesKey("remote_provider")
    private val strataBaseUrlKey = stringPreferencesKey("strata_base_url")
    private val strataApiKey = stringPreferencesKey("strata_api_key")
    private val strataDeviceTimeSharingUrlsKey = stringSetPreferencesKey("strata_device_time_sharing_urls")
    private val openAiBaseUrlKey = stringPreferencesKey("openai_compatible_base_url")
    private val openAiApiKey = stringPreferencesKey("openai_compatible_api_key")
    private val codexBaseUrlKey = stringPreferencesKey("codex_base_url")
    private val codexApiKey = stringPreferencesKey("codex_api_key")
    private val codexEnabledKey = booleanPreferencesKey("codex_enabled")
    private val lemonadeAutoUnloadModeKey = stringPreferencesKey("lemonade_auto_unload_mode")
    private val pendingLemonadeAutoUnloadBaseUrlKey = stringPreferencesKey("pending_lemonade_auto_unload_base_url")
    private val pendingLemonadeAutoUnloadModelKey = stringPreferencesKey("pending_lemonade_auto_unload_model")
    private val pendingLemonadeAutoUnloadModeKey = stringPreferencesKey("pending_lemonade_auto_unload_mode")
    private val pendingLemonadeAutoUnloadDeadlineEpochMsKey = longPreferencesKey("pending_lemonade_auto_unload_deadline_epoch_ms")
    private val pendingLemonadeAutoUnloadLastUseKey = longPreferencesKey("pending_lemonade_auto_unload_last_use")
    private val pendingLemonadeAutoUnloadIdKey = stringPreferencesKey("pending_lemonade_auto_unload_id")
    private val screenOrientationModeKey = stringPreferencesKey("screen_orientation_mode")
    private val conversationStyleKey = stringPreferencesKey("conversation_style_v1")

    internal val conversationStyleFlow: Flow<ConversationStyleSettings> = context.dataStore.data.map {
        ConversationStyleCodec.stored(it[conversationStyleKey])
    }.distinctUntilChanged()

    internal suspend fun updateConversationStyle(transform: (ConversationStyleSettings) -> ConversationStyleSettings) {
        context.dataStore.edit { preferences ->
            val next = transform(ConversationStyleCodec.stored(preferences[conversationStyleKey])).validate()
            preferences[conversationStyleKey] = ConversationStyleCodec.encode(next)
        }
    }
    private val developerAccessEnabledKey = booleanPreferencesKey("developer_access_enabled")
    private val devEnableNpuChatScreenRouteKey = booleanPreferencesKey("dev_enable_npu_chatscreen_route")
    private val devEnableQairt244Sm8750NpuRouteKey = booleanPreferencesKey("dev_enable_qairt244_sm8750_npu_route")
    private val npuStandardRouteSelectionSourceKey = stringPreferencesKey("npu_standard_route_selection_source")
    private val hiddenQairt244PromptTemplateModeKey = stringPreferencesKey("hidden_qairt244_prompt_template_mode")
    // 旧: 全アニメーション設定の一括保存用キー（読み取り専用の移行/フォールバック）
    // state別JSONが正の保存形式のため、新規保存では書き込まない（PR24で完全削除可能）
    // JSON形式（全体）: { "version": 1, "animations": { "<statusKey>": { "base": {...}, "insertion": {...} } } }
    private val spriteAnimationsJsonKey = stringPreferencesKey("sprite_animations_json")
    // PR17: state別JSONが正（読み取り/保存の本命）
    // JSON形式（state別最小）: { "animationKey": "...", "base": {...}, "insertion": {...} }
    private val spriteAnimationJsonReadyKey = stringPreferencesKey("sprite_animation_json_ready")
    private val spriteAnimationJsonListeningKey = stringPreferencesKey("sprite_animation_json_listening")
    private val spriteAnimationJsonSpeakingKey = stringPreferencesKey("sprite_animation_json_speaking")
    private val spriteAnimationJsonIdleKey = stringPreferencesKey("sprite_animation_json_idle")
    private val spriteAnimationJsonTalkShortKey = stringPreferencesKey("sprite_animation_json_talk_short")
    private val spriteAnimationJsonTalkLongKey = stringPreferencesKey("sprite_animation_json_talk_long")
    private val spriteAnimationJsonTalkCalmKey = stringPreferencesKey("sprite_animation_json_talk_calm")
    private val spriteAnimationJsonThinkingKey = stringPreferencesKey("sprite_animation_json_thinking")
    private val spriteAnimationJsonOfflineKey = stringPreferencesKey("sprite_animation_json_offline")
    private val spriteAnimationJsonErrorKey = stringPreferencesKey("sprite_animation_json_error")

    init {
        migrateMisdetectedInstrumentationDataStoreIfNeeded(context.applicationContext)
    }

    // DataStoreの実体確認用ログ(デバッグ専用)
    private fun dumpDataStoreDebug(caller: String) {
        if (!BuildConfig.DEBUG) return
        val filesDirPath = context.filesDir.absolutePath
        val dataDirPath = context.applicationInfo.dataDir
        val filesDirCandidate = File(filesDirPath, "datastore/$SETTINGS_DATA_STORE_NAME.preferences_pb")
        val dataDirCandidate = File(dataDirPath, "datastore/$SETTINGS_DATA_STORE_NAME.preferences_pb")
        Log.d(
            "LamiSprite",
            "DataStore debug($caller): filesDir=$filesDirPath dataDir=$dataDirPath"
        )
        Log.d(
            "LamiSprite",
            "DataStore debug($caller): filesCandidate=${filesDirCandidate.absolutePath} " +
                "exists=${filesDirCandidate.exists()} size=${filesDirCandidate.length()}"
        )
        Log.d(
            "LamiSprite",
            "DataStore debug($caller): dataDirCandidate=${dataDirCandidate.absolutePath} " +
                "exists=${dataDirCandidate.exists()} size=${dataDirCandidate.length()}"
        )
    }

    @VisibleForTesting
    internal suspend fun debugPreferenceKeysForTest(limit: Int = 20): List<String> {
        val preferences = context.dataStore.data.first()
        return preferences.asMap().keys
            .map { it.name }
            .sorted()
            .take(limit)
    }

    val settingsData: Flow<SettingsData> = context.dataStore.data.map { preferences ->
        SettingsData(
            useDynamicColor = preferences[dynamicColorKey] ?: false,
            characterAnimationEnabled = preferences[characterAnimationEnabledKey] ?: true,
            inferenceStatsDisplayMode = InferenceStatsDisplayMode.fromStorage(preferences[inferenceStatsDisplayModeKey]),
            preferredBackendDryRunSetting = PreferredBackendDryRunSetting.fromStorage(preferences[preferredBackendDryRunKey]),
            markdownStreamingMode = resolveEffectiveMarkdownStreamingMode(
                storedMode = MarkdownStreamingMode.fromStorage(preferences[markdownStreamingModeKey]),
                isDebugBuild = BuildConfig.DEBUG,
            ),
            remoteProvider = RemoteProvider.fromStorage(preferences[remoteProviderKey]),
            lemonadeAutoUnloadMode = LemonadeAutoUnloadMode.fromStorage(preferences[lemonadeAutoUnloadModeKey]),
            screenOrientationMode = ScreenOrientationMode.fromStorage(preferences[screenOrientationModeKey]),
            developerAccessEnabled =
                BuildConfig.DEBUG &&
                    (preferences[developerAccessEnabledKey] ?: false),
            devEnableNpuChatScreenRoute =
                BuildConfig.CUSTOM_BUILD_EXPERIMENT &&
                    (preferences[devEnableNpuChatScreenRouteKey] ?: false),
            devEnableQairt244Sm8750NpuRoute = isQairt244Sm8750NpuRouteEnabled(preferences),
            npuStandardRouteMode = NpuStandardRoutePreferences.fromDataStoreValue(
                preferences[NpuStandardRoutePreferences.npuStandardRouteModeKey],
            ),
            npuStandardRouteSelectionSource = NpuStandardRouteSelectionSource.fromStorage(
                preferences[npuStandardRouteSelectionSourceKey],
            ),
            npuStandardRouteMaxOutputTokens = NpuStandardRoutePreferences.sanitizeMaxOutputTokens(
                preferences[NpuStandardRoutePreferences.npuStandardRouteMaxOutputTokensKey],
            ),
            hiddenQairt244PromptTemplateMode = resolveHiddenQairt244PromptTemplateMode(preferences),
        )
    }

    val spriteSheetConfigJson: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[spriteSheetConfigKey]
    }

    val spriteAnimationsJson: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[spriteAnimationsJsonKey]
    }

    // state別JSONが正（読み取り/保存の本命）
    fun spriteAnimationJsonFlow(state: SpriteState): Flow<String?> = context.dataStore.data
        .onStart {
            migrateLegacyAllAnimationsJsonToPerStateIfNeeded()
            ensurePerStateAnimationJsonsInitialized()
            upgradePerStateAnimationJsonsIfNeeded()
            repairOfflineErrorPerStateJsonIfNeeded()
        }
        .map { preferences ->
            spriteAnimationJsonForCurrentSheet(preferences, state)
        }

    // 復元優先順位:
    // 1) state別JSON（sprite_animation_json_*）※正（Single Source of Truth）
    // 2) 旧全体JSON（sprite_animations_json）※読み取り専用 fallback
    // 3) それ以前のlegacy（legacyToAllAnimationsJsonOrNull が担当）
    fun resolvedSpriteAnimationJsonFlow(state: SpriteState): Flow<String?> = context.dataStore.data.map { preferences ->
        val perState = spriteAnimationJsonForCurrentSheet(preferences, state)
        val legacy = preferences[spriteAnimationsJsonKey]
        perState?.takeIf { it.isNotBlank() } ?: legacy?.takeIf { it.isNotBlank() }
    }

    private val bundledListeningDefaultJson by lazy {
        buildPerStateAnimationJsonOrNull(
            animationKey = ALL_ANIMATIONS_LISTENING_KEY,
            baseSettings = ReadyAnimationSettings.LISTENING_DEFAULT,
            insertionSettings = InsertionAnimationSettings.LISTENING_DEFAULT,
        )
    }

    private val customSheetListeningDefaultJson by lazy {
        buildPerStateAnimationJsonOrNull(
            animationKey = ALL_ANIMATIONS_LISTENING_KEY,
            baseSettings = ReadyAnimationSettings(frameSequence = listOf(0), intervalMs = 1_000),
            insertionSettings = InsertionAnimationSettings.DISABLED,
        )
    }

    private fun spriteAnimationJsonForCurrentSheet(preferences: Preferences, state: SpriteState): String? {
        val saved = preferences[spriteAnimationJsonPreferencesKey(state)]
        if (state != SpriteState.LISTENING || (!saved.isNullOrBlank() && readMetaUserModifiedOrNull(saved) != false)) {
            return saved
        }
        // Resolve unmodified Listening settings against the current sheet and bundled defaults.
        return if (preferences[spriteCurrentSheetOverrideEnabledKey] == true) {
            customSheetListeningDefaultJson
        } else {
            bundledListeningDefaultJson
        }
    }

    internal fun resolvedErrorSpriteAnimationFlow(
        cause: ErrorCause?,
        keyOverride: String?,
    ): Flow<ErrorSpriteAnimation> = context.dataStore.data.map { preferences ->
        val storedKey = preferences[selectedKeyPreferencesKey(SpriteState.ERROR)]
        val errorCause = cause ?: ErrorCause.fromStorage(preferences[errorCauseKey])
        val key = keyOverride?.let(::normalizeErrorKey) ?: resolveErrorKey(storedKey, errorCause)
        val savedJson = preferences[spriteAnimationJsonPreferencesKey(SpriteState.ERROR)]?.let { json ->
            runCatching {
                val root = JSONObject(json)
                val savedKey = root.optString(JSON_ANIMATION_KEY).trim()
                    .ifBlank { root.optString("key").trim() }
                    .ifBlank { root.optJSONObject(JSON_META_KEY)?.optString(JSON_ANIMATION_KEY)?.trim().orEmpty() }
                    .ifBlank { normalizeErrorKey(storedKey) }
                if (savedKey == key && root.optJSONObject(JSON_BASE_KEY) != null) {
                    root.put(JSON_ANIMATION_KEY, key).toString()
                } else {
                    null
                }
            }.getOrNull()
        }
        val json = savedJson ?: preferences[spriteAnimationsJsonKey]?.let { legacy ->
            runCatching {
                extractPerStateJsonFromAllAnimationsJson(legacy, SpriteState.ERROR, candidateKeys = listOf(key))
            }.getOrNull()
        }
        ErrorSpriteAnimation(key, json)
    }.distinctUntilChanged()

    // state別の選択キー取得（DataStore未保存時は null を返す）
    fun selectedKeyFlow(state: SpriteState): Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[selectedKeyPreferencesKey(state)]
    }

    val errorCauseFlow: Flow<ErrorCause> = context.dataStore.data.map { preferences ->
        ErrorCause.fromStorage(preferences[errorCauseKey])
    }

    val lastSelectedSpriteTab: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[lastSelectedSpriteTabKey]
    }

    val lastSelectedAnimationType: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[lastSelectedAnimationTypeKey]
    }

    val lastSelectedBoxNumber: Flow<Int?> = context.dataStore.data.map { preferences ->
        preferences[lastSelectedBoxNumberKey]
    }

    val lastRoute: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[lastRouteKey]
    }

    val ttsSpeechRateFlow: Flow<Float> = context.dataStore.data.map { preferences ->
        (preferences[ttsSpeechRateKey] ?: AndroidTtsController.DEFAULT_SPEECH_RATE)
            .coerceIn(AndroidTtsController.MIN_SPEECH_RATE, AndroidTtsController.MAX_SPEECH_RATE)
    }

    val ttsPitchFlow: Flow<Float> = context.dataStore.data.map { preferences ->
        (preferences[ttsPitchKey] ?: AndroidTtsController.DEFAULT_PITCH)
            .coerceIn(AndroidTtsController.MIN_PITCH, AndroidTtsController.MAX_PITCH)
    }

    // Retain the saved engine preference used by the existing comparison screen.
    val ttsEngineFlow: Flow<TtsEngineChoice> = context.dataStore.data.map { preferences ->
        TtsEngineChoice.fromStoredValue(preferences[ttsEngineKey])
    }

    suspend fun setTtsEngine(value: TtsEngineChoice) {
        context.dataStore.edit { preferences -> preferences[ttsEngineKey] = value.storedValue }
    }

    val genieXCompute: Flow<String> = context.dataStore.data.map { preferences ->
        GenieXComputeChoice.fromStoredValue(preferences[genieXComputeKey]).storedValue
    }

    suspend fun saveGenieXCompute(value: String) {
        require(GenieXComputeChoice.entries.any { it.storedValue == value })
        context.dataStore.edit { preferences ->
            preferences[genieXComputeKey] = value
        }
    }

    val ttsEnabledFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[ttsEnabledKey] ?: true
    }

    internal val calendarSpeechTitlesFlow: Flow<Boolean> = context.dataStore.data.map { it[calendarSpeechTitlesKey] ?: false }.distinctUntilChanged()
    internal val calendarSpeechHeadsetFlow: Flow<String?> = context.dataStore.data.map { it[calendarSpeechHeadsetKey] }.distinctUntilChanged()

    internal suspend fun setCalendarSpeechTitles(value: Boolean) {
        context.dataStore.edit { it[calendarSpeechTitlesKey] = value }
    }

    internal suspend fun setCalendarSpeechHeadset(value: String?) {
        context.dataStore.edit { preferences ->
            if (value == null) preferences.remove(calendarSpeechHeadsetKey) else preferences[calendarSpeechHeadsetKey] = value
        }
    }

    val showMuteMaskFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[showMuteMaskKey] ?: false
    }.distinctUntilChanged()

    val ttsVoiceModelIdFlow: Flow<String> = context.dataStore.data.map { preferences ->
        preferences[ttsVoiceModelIdKey]?.takeIf(String::isNotBlank) ?: ANDROID_VOICE_MODEL_ID
    }.distinctUntilChanged()

    internal val serverLight5GpuStartupFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        readInferenceTarget(preferences) == InferenceTarget.SERVER &&
            preferences[ttsVoiceModelIdKey] == LamiSupertonicGpuBundle.MODEL_ID &&
            (preferences[ttsEnabledKey] != false || preferences[liveConversationReadAloudKey] != false)
    }.distinctUntilChanged()

    internal val liveConversationMicPreferenceFlow: Flow<LiveConversationMicPreference> = context.dataStore.data.map { preferences ->
        val stored = preferences[liveConversationMicPreferenceKey]
        LiveConversationMicPreference.entries.firstOrNull { it.name == stored } ?: LiveConversationMicPreference.AUTO
    }

    internal val liveConversationReadAloudFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[liveConversationReadAloudKey] ?: true
    }

    internal val liveConversationEarlyPlaybackFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[liveConversationEarlyPlaybackKey] ?: false
    }.distinctUntilChanged()

    internal val liveConversationBackchannelFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[liveConversationBackchannelKey] ?: true
    }.distinctUntilChanged()

    internal val liveConversationRequireAddressFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[liveConversationRequireAddressKey] ?: false
    }.distinctUntilChanged()

    internal val liveConversationFollowUpFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[liveConversationFollowUpKey] ?: false
    }.distinctUntilChanged()

    internal val liveConversationLatencyFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[liveConversationLatencyKey] ?: false
    }.distinctUntilChanged()

    internal val liveConversationCameraFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[liveConversationCameraKey] ?: false
    }.distinctUntilChanged()

    val devEnableStreamingSentenceTtsFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[devEnableStreamingSentenceTtsKey] ?: true
    }

    val chatLamiAvatarSizeDpFlow: Flow<Int> = context.dataStore.data.map { preferences ->
        (preferences[chatLamiAvatarSizeDpKey] ?: DEFAULT_CHAT_LAMI_AVATAR_SIZE_DP)
            .coerceIn(MIN_CHAT_LAMI_AVATAR_SIZE_DP, MAX_CHAT_LAMI_AVATAR_SIZE_DP)
    }

    val localBaseModelDisplayNameFlow: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[localBaseModelDisplayNameKey]
    }

    val localBaseModelFilePathFlow: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[localBaseModelFilePathKey]
    }

    val localGenericModelDisplayNameFlow: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[localGenericModelDisplayNameKey]
    }

    val localGenericModelFilePathFlow: Flow<String?> = context.dataStore.data.map { preferences ->
        preferences[localGenericModelFilePathKey]
    }

    internal val genieXModelsFlow: Flow<Map<String, GenieXModel>> =
        context.dataStore.data.map(::readRegisteredGenieXModels).distinctUntilChanged()

    internal val genieXModelSelectionFlow: Flow<GenieXModelSelection> =
        context.dataStore.data.map(::readGenieXSelection).distinctUntilChanged()

    internal val localModelRoutingSettingsFlow: Flow<LocalModelRoutingSettings> = context.dataStore.data.map { preferences ->
        val npuPath = preferences[localBaseModelFilePathKey]?.takeIf(::isLiteRtModelName)
        val genericPath = preferences[localGenericModelFilePathKey]?.takeIf(::isLiteRtModelName)
        LocalModelRoutingSettings(
            genieX = readGenieXSelection(preferences),
            npuModelPath = npuPath,
            npuModelDisplayName = npuPath?.let { preferences[localBaseModelDisplayNameKey] },
            genericModelPath = genericPath,
            genericModelDisplayName = genericPath?.let { preferences[localGenericModelDisplayNameKey] },
            preferredBackend = PreferredBackendDryRunSetting.fromStorage(preferences[preferredBackendDryRunKey]),
            npuStandardRouteMode = NpuStandardRoutePreferences.fromDataStoreValue(
                preferences[NpuStandardRoutePreferences.npuStandardRouteModeKey],
            ),
            npuStandardRouteSelectionSource =
                NpuStandardRouteSelectionSource.fromStorage(preferences[npuStandardRouteSelectionSourceKey]),
            inferenceTarget = readInferenceTarget(preferences),
            remoteProvider = RemoteProvider.fromStorage(preferences[remoteProviderKey]),
            selectedEngine = LocalModelEngine.entries.firstOrNull { it.name == preferences[localModelEngineKey] },
        )
    }.distinctUntilChanged()

    val inferenceTargetFlow: Flow<InferenceTarget> = context.dataStore.data.map(::readInferenceTarget)

    private fun readInferenceTarget(preferences: Preferences): InferenceTarget {
        val stored = preferences[inferenceTargetKey]
        return InferenceTarget.entries.firstOrNull { it.name == stored } ?: InferenceTarget.LOCAL
    }

    val inferenceStatsDisplayModeFlow: Flow<InferenceStatsDisplayMode> = context.dataStore.data.map { preferences ->
        InferenceStatsDisplayMode.fromStorage(preferences[inferenceStatsDisplayModeKey])
    }

    val preferredBackendDryRunSettingFlow: Flow<PreferredBackendDryRunSetting> = context.dataStore.data.map { preferences ->
        PreferredBackendDryRunSetting.fromStorage(preferences[preferredBackendDryRunKey])
    }

    val npuStandardRouteSelectionSourceFlow: Flow<NpuStandardRouteSelectionSource> =
        context.dataStore.data.map { preferences ->
            NpuStandardRouteSelectionSource.fromStorage(preferences[npuStandardRouteSelectionSourceKey])
        }

    val markdownStreamingModeFlow: Flow<MarkdownStreamingMode> = context.dataStore.data.map { preferences ->
        resolveEffectiveMarkdownStreamingMode(
            storedMode = MarkdownStreamingMode.fromStorage(preferences[markdownStreamingModeKey]),
            isDebugBuild = BuildConfig.DEBUG,
        )
    }

    private fun Preferences.legacyServerSettingsSnapshot(): LegacyServerSettings =
        LegacyServerSettings(
            provider = RemoteProvider.fromStorage(this[remoteProviderKey]),
            strata = StrataConnectionSettings(this[strataBaseUrlKey].orEmpty(), this[strataApiKey].orEmpty()),
            openAi = StrataConnectionSettings(this[openAiBaseUrlKey].orEmpty(), this[openAiApiKey].orEmpty()),
            codex = CodexExecutionSettings(
                enabled = this[codexEnabledKey] ?: false,
                connection = StrataConnectionSettings(this[codexBaseUrlKey].orEmpty(), this[codexApiKey].orEmpty()),
            ),
            unloadMode = LemonadeAutoUnloadMode.fromStorage(this[lemonadeAutoUnloadModeKey]),
        )

    private val legacyServerSettingsFlow = context.dataStore.data.map { it.legacyServerSettingsSnapshot() }

    private val serverProfilesDao by lazy {
        AppDatabase.getDatabase(context).serverProfileDao()
    }
    internal val remoteConnectionProfileFlow: Flow<RemoteConnectionProfile>
        get() = combine(legacyServerSettingsFlow, serverProfilesDao.observeActive()) { legacy, saved ->
            legacy.resolve(saved)
        }.distinctUntilChanged()

    // Resolve against the transaction's actual legacy settings and the selected
    // Room endpoint, without reading DataStore again during an edit.
    private suspend fun Preferences.activeRemoteProfile(): RemoteConnectionProfile =
        legacyServerSettingsSnapshot().resolve(serverProfilesDao.observeActive().first())

    internal suspend fun legacyServerSettings(): LegacyServerSettings = legacyServerSettingsFlow.first()

    internal suspend fun codexConnectionForBridge(bridgeUrl: String): OpenAiCompatibleConfig? {
        fun StrataConnectionSettings.config(): OpenAiCompatibleConfig? {
            if (baseUrl.isBlank() || apiKey.isBlank()) return null
            val config = RemoteProvider.CODEX.toOpenAiCompatibleConfig(baseUrl, this)
            return config.takeIf { it.baseUrl == bridgeUrl && !it.defaultApiKey.isNullOrBlank() }
        }
        remoteConnectionProfileFlow.first().codex.connection.config()?.let { return it }
        val registered = serverProfilesDao.hosts().firstNotNullOfOrNull { host ->
            StrataConnectionSettings(host.codexUrl, host.codexKey).config()
        }
        return registered ?: legacyServerSettings().codex.connection.config()
    }

    internal suspend fun remoteProfileFor(baseUrl: String, fallback: RemoteProvider? = null): RemoteConnectionProfile {
        val legacy = legacyServerSettings()
        val saved = serverProfilesDao.findConnection(baseUrl)
            ?: parseConnectionUrl(baseUrl)?.let { requested ->
                serverProfilesDao.observeActive().first()?.takeIf {
                    parseConnectionUrl(it.endpoint.url)?.toString()?.trimEnd('/') == requested.toString().trimEnd('/')
                }
            }
        return legacy.resolve(saved, fallback ?: legacy.provider)
    }

    val remoteProviderFlow: Flow<RemoteProvider>
        get() = remoteConnectionProfileFlow.map { it.provider }.distinctUntilChanged()

    internal val strataConnectionSettingsFlow: Flow<StrataConnectionSettings> = context.dataStore.data.map { preferences ->
        StrataConnectionSettings(
            baseUrl = preferences[strataBaseUrlKey].orEmpty(),
            apiKey = preferences[strataApiKey].orEmpty(),
        )
    }.distinctUntilChanged()

    internal fun strataDeviceTimeSharingFlow(baseUrl: String): Flow<Boolean> {
        val url = parseConnectionUrl(baseUrl)?.toString()?.trimEnd('/') ?: return flowOf(false)
        return context.dataStore.data.map { url in it[strataDeviceTimeSharingUrlsKey].orEmpty() }
            .distinctUntilChanged()
    }

    internal val openAiConnectionSettingsFlow: Flow<StrataConnectionSettings> = context.dataStore.data.map { preferences ->
        StrataConnectionSettings(preferences[openAiBaseUrlKey].orEmpty(), preferences[openAiApiKey].orEmpty())
    }.distinctUntilChanged()

    // Keep inference service keys and the PC execution key separate when switching providers.
    internal val remoteConnectionSettingsFlow: Flow<StrataConnectionSettings>
        get() = remoteConnectionProfileFlow.map { it.connection }.distinctUntilChanged()

    internal val codexExecutionSettingsFlow: Flow<CodexExecutionSettings>
        get() = remoteConnectionProfileFlow.map { it.codex }.distinctUntilChanged()

    // Resolve credentials for the captured request provider, independently of later UI selection changes.
    internal fun connectionSettingsFor(provider: RemoteProvider): Flow<StrataConnectionSettings> = when (provider) {
        RemoteProvider.STRATA -> strataConnectionSettingsFlow
        RemoteProvider.OPENAI_COMPATIBLE, RemoteProvider.YASAKANI -> openAiConnectionSettingsFlow
        RemoteProvider.CODEX -> codexExecutionSettingsFlow.map { it.connection }.distinctUntilChanged()
        else -> flowOf(StrataConnectionSettings())
    }

    val lemonadeAutoUnloadModeFlow: Flow<LemonadeAutoUnloadMode>
        get() = remoteConnectionProfileFlow.map { it.unloadMode }.distinctUntilChanged()

    val developerAccessEnabledFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        BuildConfig.DEBUG &&
            (preferences[developerAccessEnabledKey] ?: false)
    }

    val devEnableNpuChatScreenRouteFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        BuildConfig.CUSTOM_BUILD_EXPERIMENT &&
            (preferences[devEnableNpuChatScreenRouteKey] ?: false)
    }

    val devEnableQairt244Sm8750NpuRouteFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        isQairt244Sm8750NpuRouteEnabled(preferences)
    }

    val hiddenQairt244PromptTemplateModeFlow: Flow<HiddenQairt244PromptTemplateMode> =
        context.dataStore.data.map { preferences ->
            resolveHiddenQairt244PromptTemplateMode(preferences)
        }

    val npuStandardRouteModeFlow: Flow<NpuStandardRouteMode> =
        context.dataStore.data.map { preferences ->
            NpuStandardRoutePreferences.fromDataStoreValue(
                preferences[NpuStandardRoutePreferences.npuStandardRouteModeKey],
            )
        }

    val npuStandardRouteMaxOutputTokensFlow: Flow<Int> =
        context.dataStore.data.map { preferences ->
            NpuStandardRoutePreferences.sanitizeMaxOutputTokens(
                preferences[NpuStandardRoutePreferences.npuStandardRouteMaxOutputTokensKey],
            )
        }

    val characterAnimationEnabledFlow: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[characterAnimationEnabledKey] ?: true
    }

    private fun mouthReplacementAnimationKeys(preferences: Preferences): Set<String> {
        preferences[spriteMouthReplacementAnimationsKey]?.let { return it }
        val legacy = preferences[spriteSheetConfigKey]?.let { SpriteSheetConfig.fromJson(it) }
            ?.mouthFrames
        // Keep the old master switch OFF when the user had already assigned mouth shapes.
        return if (legacy?.vowelFrames != null && !legacy.vowelSyncEnabled) emptySet()
        else DEFAULT_MOUTH_REPLACEMENT_STATUSES.map { it.name }.toSet()
    }

    private fun preserveMouthReplacementDefaults(preferences: MutablePreferences) {
        if (preferences[spriteMouthReplacementAnimationsKey] == null) {
            preferences[spriteMouthReplacementAnimationsKey] = mouthReplacementAnimationKeys(preferences)
        }
    }

    internal val spriteMouthReplacementAnimations: Flow<Set<LamiSpriteStatus>> = context.dataStore.data.map { preferences ->
        val keys = mouthReplacementAnimationKeys(preferences)
        LamiSpriteStatus.entries.filter { it.name in keys }.toSet()
    }.distinctUntilChanged()

    val spriteSheetSelection: Flow<SpriteSheetSelection> = context.dataStore.data.map { preferences ->
        val json = preferences[spriteSheetConfigKey]
        val parsed = json?.let { SpriteSheetConfig.fromJson(it) }
        val overrideEnabled = preferences[spriteCurrentSheetOverrideEnabledKey] ?: false
        SpriteSheetSelection(
            config = parsed?.normalize(defaultSpriteSheetConfig, bundledImage = !overrideEnabled) ?: defaultSpriteSheetConfig,
            overrideEnabled = overrideEnabled,
            updatedAt = preferences[spriteCurrentSheetOverrideUpdatedAtKey],
        )
    }.distinctUntilChanged()

    val spriteSheetConfig: Flow<SpriteSheetConfig> = spriteSheetSelection.map { it.config }.distinctUntilChanged()

    val spriteCurrentSheetOverrideEnabled: Flow<Boolean> = context.dataStore.data.map { preferences ->
        preferences[spriteCurrentSheetOverrideEnabledKey] ?: false
    }

    val spriteCurrentSheetOverrideUpdatedAt: Flow<Long?> = context.dataStore.data.map { preferences ->
        preferences[spriteCurrentSheetOverrideUpdatedAtKey]
    }

    val readyAnimationSettings: Flow<ReadyAnimationSettings> = context.dataStore.data.map { preferences ->
        val frameSequenceString = preferences[readyFrameSequenceKey]
        val parsedFrames = frameSequenceString
            ?.split(",")
            ?.mapNotNull { value -> value.trim().toIntOrNull() }
            ?.filter { it in 0 until defaultSpriteSheetConfig.frameCount }
            .orEmpty()
            .ifEmpty { ReadyAnimationSettings.READY_DEFAULT.frameSequence }

        val intervalMs = preferences[readyIntervalMsKey]
            ?.coerceIn(ReadyAnimationSettings.MIN_INTERVAL_MS, ReadyAnimationSettings.MAX_INTERVAL_MS)
            ?: ReadyAnimationSettings.READY_DEFAULT.intervalMs

        ReadyAnimationSettings(
            frameSequence = parsedFrames,
            intervalMs = intervalMs,
        )
    }

    val talkingAnimationSettings: Flow<ReadyAnimationSettings> = context.dataStore.data.map { preferences ->
        val frameSequenceString = preferences[talkingFrameSequenceKey]
        val parsedFrames = frameSequenceString
            ?.split(",")
            ?.mapNotNull { value -> value.trim().toIntOrNull() }
            ?.filter { it in 0 until defaultSpriteSheetConfig.frameCount }
            .orEmpty()
            .ifEmpty { ReadyAnimationSettings.TALKING_DEFAULT.frameSequence }

        val intervalMs = preferences[talkingIntervalMsKey]
            ?.coerceIn(ReadyAnimationSettings.MIN_INTERVAL_MS, ReadyAnimationSettings.MAX_INTERVAL_MS)
            ?: ReadyAnimationSettings.TALKING_DEFAULT.intervalMs

        ReadyAnimationSettings(
            frameSequence = parsedFrames,
            intervalMs = intervalMs,
        )
    }

    val readyInsertionAnimationSettings: Flow<InsertionAnimationSettings> = context.dataStore.data.map { preferences ->
        val patternsText = preferences[readyInsertionFrameSequenceKey]
        val parsedPatterns = parseInsertionPatternsFromText(
            text = patternsText,
            fallback = InsertionAnimationSettings.READY_DEFAULT.patterns,
        )
        val patternIntervals = listOf(
            resolveStoredPatternInterval(preferences[readyInsertionPattern1IntervalMsKey]),
            resolveStoredPatternInterval(preferences[readyInsertionPattern2IntervalMsKey]),
        )
        val adjustedPatterns = applyPatternIntervals(parsedPatterns, patternIntervals)

        val intervalMs = preferences[readyInsertionIntervalMsKey]
            ?.coerceIn(InsertionAnimationSettings.MIN_INTERVAL_MS, InsertionAnimationSettings.MAX_INTERVAL_MS)

        val everyNLoops = preferences[readyInsertionEveryNLoopsKey]
            ?.coerceAtLeast(InsertionAnimationSettings.MIN_EVERY_N_LOOPS)
            ?: InsertionAnimationSettings.READY_DEFAULT.everyNLoops

        val probabilityPercent = preferences[readyInsertionProbabilityKey]
            ?.coerceIn(
                InsertionAnimationSettings.MIN_PROBABILITY_PERCENT,
                InsertionAnimationSettings.MAX_PROBABILITY_PERCENT
            )
            ?: InsertionAnimationSettings.READY_DEFAULT.probabilityPercent

        val cooldownLoops = preferences[readyInsertionCooldownLoopsKey]
            ?.coerceAtLeast(InsertionAnimationSettings.MIN_COOLDOWN_LOOPS)
            ?: InsertionAnimationSettings.READY_DEFAULT.cooldownLoops

        val enabled = preferences[readyInsertionEnabledKey] ?: InsertionAnimationSettings.READY_DEFAULT.enabled
        val exclusive = preferences[readyInsertionExclusiveKey] ?: InsertionAnimationSettings.READY_DEFAULT.exclusive
        if (BuildConfig.DEBUG) {
            Log.d(
                "LamiSprite",
                "ready insertion restore: patternsText=${patternsText?.take(120)} " +
                    "intervals=$patternIntervals " +
                    "parsed=${formatPatternsForLog(parsedPatterns)} " +
                    "adjusted=${formatPatternsForLog(adjustedPatterns)} " +
                    "defaultInterval=$intervalMs"
            )
        }

        InsertionAnimationSettings(
            enabled = enabled,
            patterns = adjustedPatterns,
            intervalMs = intervalMs,
            everyNLoops = everyNLoops,
            probabilityPercent = probabilityPercent,
            cooldownLoops = cooldownLoops,
            exclusive = exclusive,
        )
    }

    val talkingInsertionAnimationSettings: Flow<InsertionAnimationSettings> = context.dataStore.data.map { preferences ->
        val patternsText = preferences[talkingInsertionFrameSequenceKey]
        val parsedPatterns = parseInsertionPatternsFromText(
            text = patternsText,
            fallback = InsertionAnimationSettings.TALKING_DEFAULT.patterns,
        )
        val patternIntervals = listOf(
            resolveStoredPatternInterval(preferences[talkingInsertionPattern1IntervalMsKey]),
            resolveStoredPatternInterval(preferences[talkingInsertionPattern2IntervalMsKey]),
        )
        val adjustedPatterns = applyPatternIntervals(parsedPatterns, patternIntervals)

        val intervalMs = preferences[talkingInsertionIntervalMsKey]
            ?.coerceIn(InsertionAnimationSettings.MIN_INTERVAL_MS, InsertionAnimationSettings.MAX_INTERVAL_MS)

        val everyNLoops = preferences[talkingInsertionEveryNLoopsKey]
            ?.coerceAtLeast(InsertionAnimationSettings.MIN_EVERY_N_LOOPS)
            ?: InsertionAnimationSettings.TALKING_DEFAULT.everyNLoops

        val probabilityPercent = preferences[talkingInsertionProbabilityKey]
            ?.coerceIn(
                InsertionAnimationSettings.MIN_PROBABILITY_PERCENT,
                InsertionAnimationSettings.MAX_PROBABILITY_PERCENT
            )
            ?: InsertionAnimationSettings.TALKING_DEFAULT.probabilityPercent

        val cooldownLoops = preferences[talkingInsertionCooldownLoopsKey]
            ?.coerceAtLeast(InsertionAnimationSettings.MIN_COOLDOWN_LOOPS)
            ?: InsertionAnimationSettings.TALKING_DEFAULT.cooldownLoops

        val enabled = preferences[talkingInsertionEnabledKey] ?: InsertionAnimationSettings.TALKING_DEFAULT.enabled
        val exclusive = preferences[talkingInsertionExclusiveKey] ?: InsertionAnimationSettings.TALKING_DEFAULT.exclusive
        if (BuildConfig.DEBUG) {
            Log.d(
                "LamiSprite",
                "talking insertion restore: patternsText=${patternsText?.take(120)} " +
                    "intervals=$patternIntervals " +
                    "parsed=${formatPatternsForLog(parsedPatterns)} " +
                    "adjusted=${formatPatternsForLog(adjustedPatterns)} " +
                    "defaultInterval=$intervalMs"
            )
        }

        InsertionAnimationSettings(
            enabled = enabled,
            patterns = adjustedPatterns,
            intervalMs = intervalMs,
            everyNLoops = everyNLoops,
            probabilityPercent = probabilityPercent,
            cooldownLoops = cooldownLoops,
            exclusive = exclusive,
        )
    }

    suspend fun updateDynamicColor(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[dynamicColorKey] = enabled
        }
    }

    suspend fun setCharacterAnimationEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[characterAnimationEnabledKey] = enabled
        }
    }

    suspend fun saveSpriteSheetConfig(config: SpriteSheetConfig) {
        context.dataStore.edit { preferences ->
            preserveMouthReplacementDefaults(preferences)
            preferences[spriteSheetConfigKey] = config.toJson()
        }
    }

    internal suspend fun saveLocalBaseModelInfo(
        displayName: String,
        filePath: String,
        genieXModel: GenieXModel? = null,
    ) {
        context.dataStore.edit { preferences ->
            preserveLegacyGenieXSelection(preferences, localBaseModelFilePathKey, legacyNpuGenieXPathKey, filePath)
            preferences[localBaseModelDisplayNameKey] = displayName
            preferences[localBaseModelFilePathKey] = filePath
            if (genieXModel != null) {
                preferences[genieXModelsKey] = readGenieXModels(preferences)
                    .put(genieXModel.path, genieXModel.toJson()).toString()
            }
        }
    }

    suspend fun getValidLocalBaseModelPathOrNull(): String? {
        val preferences = context.dataStore.data.first()
        return resolveValidLocalBaseModelPathOrNull(
            displayName = preferences[localBaseModelDisplayNameKey],
            filePath = preferences[localBaseModelFilePathKey],
        )
    }

    suspend fun clearLocalBaseModelInfo() {
        context.dataStore.edit { preferences ->
            preferences.remove(localBaseModelDisplayNameKey)
            preferences.remove(localBaseModelFilePathKey)
            if (!isLiteRtModelName(preferences[localGenericModelFilePathKey])) {
                clearEngineOverride(preferences, LocalModelEngine.LITERT_LM)
            }
        }
    }

    internal suspend fun saveLocalGenericModelInfo(
        displayName: String,
        filePath: String,
        genieXModel: GenieXModel? = null,
    ) {
        context.dataStore.edit { preferences ->
            preserveLegacyGenieXSelection(preferences, localGenericModelFilePathKey, legacyGenericGenieXPathKey, filePath)
            preferences[localGenericModelDisplayNameKey] = displayName
            preferences[localGenericModelFilePathKey] = filePath
            if (genieXModel != null) {
                preferences[genieXModelsKey] = readGenieXModels(preferences)
                    .put(genieXModel.path, genieXModel.toJson()).toString()
            }
        }
    }

    suspend fun getValidLocalGenericModelPathOrNull(): String? {
        val preferences = context.dataStore.data.first()
        return resolveValidLocalBaseModelPathOrNull(
            displayName = preferences[localGenericModelDisplayNameKey],
            filePath = preferences[localGenericModelFilePathKey],
        )
    }

    suspend fun clearLocalGenericModelInfo() {
        context.dataStore.edit { preferences ->
            preferences.remove(localGenericModelDisplayNameKey)
            preferences.remove(localGenericModelFilePathKey)
            if (!isLiteRtModelName(preferences[localBaseModelFilePathKey])) {
                clearEngineOverride(preferences, LocalModelEngine.LITERT_LM)
            }
        }
    }

    internal suspend fun saveSharedGenieXModel(path: String, model: GenieXModel? = null) {
        context.dataStore.edit { preferences ->
            require(isGgufModelName(path) && (model == null || model.path == path))
            val models = readGenieXModels(preferences)
            if (model != null) {
                preferences[genieXModelsKey] = models.put(path, model.toJson()).toString()
            } else {
                check(models.has(path)) { "モデルが登録されていません" }
            }
            setSharedGenieXSelection(preferences, path)
        }
    }

    internal suspend fun clearSharedGenieXModel() {
        context.dataStore.edit { preferences ->
            setSharedGenieXSelection(preferences, "")
            clearEngineOverride(preferences, LocalModelEngine.GENIEX)
        }
    }

    internal suspend fun saveLocalModelEngine(engine: LocalModelEngine?) {
        context.dataStore.edit { preferences ->
            if (engine == null) {
                preferences.remove(localModelEngineKey)
            } else {
                preferences[localModelEngineKey] = engine.name
            }
        }
    }

    internal suspend fun updateGenieXModel(model: GenieXModel) {
        context.dataStore.edit { preferences ->
            val models = readGenieXModels(preferences)
            check(models.has(model.path)) { "モデルが登録されていません" }
            preferences[genieXModelsKey] = models.put(model.path, model.toJson()).toString()
        }
    }

    internal suspend fun removeUnusedGenieXModel(path: String) {
        context.dataStore.edit { preferences ->
            check(
                path != preferences[genieXSelectedModelPathKey] &&
                    path != preferences[localBaseModelFilePathKey] &&
                    path != preferences[localGenericModelFilePathKey] &&
                    path != preferences[legacyNpuGenieXPathKey] &&
                    path != preferences[legacyGenericGenieXPathKey],
            ) {
                "使用中のモデルです。モデルの選択を解除してから削除してください"
            }
            val models = readGenieXModels(preferences)
            models.remove(path)
            preferences[genieXModelsKey] = models.toString()
        }
    }

    private fun readGenieXModels(preferences: Preferences): JSONObject =
        runCatching { JSONObject(preferences[genieXModelsKey].orEmpty()) }.getOrElse { JSONObject() }

    private fun readRegisteredGenieXModels(preferences: Preferences): Map<String, GenieXModel> {
        val models = readGenieXModels(preferences)
        return models.keys().asSequence().mapNotNull { path ->
            readRegisteredGenieXModel(models, path)?.let { path to it }
        }.toMap()
    }

    private fun readRegisteredGenieXModel(models: JSONObject, path: String?): GenieXModel? =
        path?.let(models::optJSONObject)
            ?.let { runCatching { GenieXModel.fromJson(it) }.getOrNull() }
            ?.takeIf { it.path == path }

    private fun readGenieXSelection(preferences: Preferences): GenieXModelSelection {
        val models = readGenieXModels(preferences)
        val sharedPath = preferences[genieXSelectedModelPathKey]
        if (sharedPath != null) {
            return GenieXModelSelection(shared = readRegisteredGenieXModel(models, sharedPath), sharedExplicit = true)
        }
        val legacyNpuPath =
            preferences[localBaseModelFilePathKey]?.takeIf(::isGgufModelName) ?: preferences[legacyNpuGenieXPathKey]
        val legacyGenericPath =
            preferences[localGenericModelFilePathKey]?.takeIf(::isGgufModelName) ?: preferences[legacyGenericGenieXPathKey]
        val legacyNpu = readRegisteredGenieXModel(models, legacyNpuPath)
        val legacyGeneric = readRegisteredGenieXModel(models, legacyGenericPath)
        return GenieXModelSelection(
            shared = listOfNotNull(legacyNpu, legacyGeneric).distinctBy(GenieXModel::path).singleOrNull(),
            legacyNpu = legacyNpu,
            legacyGeneric = legacyGeneric,
        )
    }

    private fun preserveLegacyGenieXSelection(
        preferences: MutablePreferences,
        pathKey: Preferences.Key<String>,
        legacyPathKey: Preferences.Key<String>,
        replacementPath: String,
    ) {
        if (isLiteRtModelName(replacementPath) && preferences[genieXSelectedModelPathKey] == null) {
            // The LiteRT slot can be filled without changing a GGUF added by an older build.
            preferences[pathKey]?.takeIf(::isGgufModelName)?.let { preferences[legacyPathKey] = it }
        }
    }

    private fun setSharedGenieXSelection(preferences: MutablePreferences, path: String) {
        preferences[genieXSelectedModelPathKey] = path
        preferences.remove(legacyNpuGenieXPathKey)
        preferences.remove(legacyGenericGenieXPathKey)
        if (isGgufModelName(preferences[localBaseModelFilePathKey])) {
            preferences.remove(localBaseModelDisplayNameKey)
            preferences.remove(localBaseModelFilePathKey)
        }
        if (isGgufModelName(preferences[localGenericModelFilePathKey])) {
            preferences.remove(localGenericModelDisplayNameKey)
            preferences.remove(localGenericModelFilePathKey)
        }
    }

    private fun clearEngineOverride(preferences: MutablePreferences, engine: LocalModelEngine) {
        if (preferences[localModelEngineKey] == engine.name) {
            preferences.remove(localModelEngineKey)
        }
    }

    suspend fun saveInferenceTarget(target: InferenceTarget) {
        context.dataStore.edit { preferences ->
            preferences[inferenceTargetKey] = target.name
        }
    }

    suspend fun saveInferenceStatsDisplayMode(mode: InferenceStatsDisplayMode) {
        context.dataStore.edit { preferences ->
            preferences[inferenceStatsDisplayModeKey] = mode.name
        }
    }

    suspend fun savePreferredBackendDryRunSetting(setting: PreferredBackendDryRunSetting) {
        context.dataStore.edit { preferences ->
            preferences[preferredBackendDryRunKey] = setting.name
            preferences[npuStandardRouteSelectionSourceKey] = NpuStandardRouteSelectionSource.LOCAL_BACKEND.name
        }
    }

    suspend fun saveInferenceBackendSelection(selection: InferenceBackendSelection) {
        context.dataStore.edit { preferences ->
            preferences[preferredBackendDryRunKey] = selection.preferredBackend.name
            preferences[NpuStandardRoutePreferences.npuStandardRouteModeKey] = selection.npuStandardRouteMode.name
            preferences[npuStandardRouteSelectionSourceKey] =
                NpuStandardRouteSelectionSource.forSelection(selection).name
        }
    }

    suspend fun saveMarkdownStreamingMode(mode: MarkdownStreamingMode) {
        context.dataStore.edit { preferences ->
            preferences[markdownStreamingModeKey] = mode.storageValue
        }
    }

    suspend fun saveRemoteProvider(provider: RemoteProvider) {
        context.dataStore.edit { preferences ->
            preferences[remoteProviderKey] = provider.storageValue
        }
    }

    internal suspend fun saveStrataConnectionSettings(settings: StrataConnectionSettings) {
        context.dataStore.edit { preferences ->
            preferences[strataBaseUrlKey] = settings.baseUrl
            preferences[strataApiKey] = settings.apiKey.trim()
        }
    }

    internal suspend fun saveStrataDeviceTimeSharing(baseUrl: String, enabled: Boolean) {
        val url = requireNotNull(parseConnectionUrl(baseUrl)).toString().trimEnd('/')
        context.dataStore.edit { preferences ->
            val allowedUrls = preferences[strataDeviceTimeSharingUrlsKey].orEmpty()
            preferences[strataDeviceTimeSharingUrlsKey] = if (enabled) allowedUrls + url else allowedUrls - url
        }
    }

    internal suspend fun saveOpenAiConnectionSettings(settings: StrataConnectionSettings) {
        context.dataStore.edit { preferences ->
            preferences[openAiBaseUrlKey] = settings.baseUrl
            preferences[openAiApiKey] = settings.apiKey.trim()
        }
    }

    internal suspend fun saveCodexConnectionSettings(settings: StrataConnectionSettings) {
        context.dataStore.edit { preferences ->
            preferences[codexBaseUrlKey] = settings.baseUrl
            preferences[codexApiKey] = settings.apiKey.trim()
        }
    }

    internal suspend fun saveCodexEnabled(enabled: Boolean) {
        context.dataStore.edit { preferences -> preferences[codexEnabledKey] = enabled }
    }

    suspend fun saveLemonadeAutoUnloadMode(mode: LemonadeAutoUnloadMode) {
        context.dataStore.edit { preferences ->
            preferences[lemonadeAutoUnloadModeKey] = mode.storageValue
        }
    }

    internal suspend fun savePendingLemonadeAutoUnload(
        pending: PendingLemonadeAutoUnload,
        isCurrent: ((PendingLemonadeAutoUnload?, RemoteConnectionProfile) -> Boolean)? = null,
    ): Boolean {
        var saved = false
        context.dataStore.edit { preferences ->
            // Evaluate ownership inside the transaction, after earlier edits have finished.
            if (isCurrent != null &&
                !isCurrent(preferences.pendingLemonadeAutoUnload(), preferences.activeRemoteProfile())
            ) return@edit
            preferences[pendingLemonadeAutoUnloadBaseUrlKey] = pending.baseUrl
            preferences[pendingLemonadeAutoUnloadModelKey] = pending.targetModel
            preferences[pendingLemonadeAutoUnloadModeKey] = pending.mode.storageValue
            preferences[pendingLemonadeAutoUnloadDeadlineEpochMsKey] = pending.deadlineEpochMs
            val lastUse = pending.expectedLastUse
            if (lastUse != null) preferences[pendingLemonadeAutoUnloadLastUseKey] = lastUse
            else preferences.remove(pendingLemonadeAutoUnloadLastUseKey)
            val reservationId = pending.reservationId
            if (reservationId != null) preferences[pendingLemonadeAutoUnloadIdKey] = reservationId
            else preferences.remove(pendingLemonadeAutoUnloadIdKey)
            saved = true
        }
        return saved
    }

    suspend fun getPendingLemonadeAutoUnloadOrNull(): PendingLemonadeAutoUnload? =
        context.dataStore.data.first().pendingLemonadeAutoUnload()

    private fun Preferences.pendingLemonadeAutoUnload(): PendingLemonadeAutoUnload? {
        val pending = PendingLemonadeAutoUnload(
            baseUrl = this[pendingLemonadeAutoUnloadBaseUrlKey].orEmpty(),
            targetModel = this[pendingLemonadeAutoUnloadModelKey].orEmpty(),
            mode = LemonadeAutoUnloadMode.fromStorage(this[pendingLemonadeAutoUnloadModeKey]),
            deadlineEpochMs = this[pendingLemonadeAutoUnloadDeadlineEpochMsKey] ?: 0L,
            expectedLastUse = this[pendingLemonadeAutoUnloadLastUseKey],
            reservationId = this[pendingLemonadeAutoUnloadIdKey],
        )
        return pending.takeIf { it.isValid() }
    }

    suspend fun clearPendingLemonadeAutoUnload(expected: PendingLemonadeAutoUnload) {
        clearPendingLemonadeAutoUnloadIf { it == expected }
    }

    internal suspend fun clearPendingLemonadeAutoUnloadIf(shouldClear: (PendingLemonadeAutoUnload?) -> Boolean): Boolean =
        clearPendingLemonadeAutoUnloadWhen { shouldClear(it.pendingLemonadeAutoUnload()) }

    internal suspend fun consumePendingLemonadeAutoUnload(
        expected: PendingLemonadeAutoUnload,
        admit: (RemoteConnectionProfile) -> Boolean,
    ): Boolean = clearPendingLemonadeAutoUnloadWhen {
        it.pendingLemonadeAutoUnload() == expected && admit(it.activeRemoteProfile())
    }

    private suspend fun clearPendingLemonadeAutoUnloadWhen(shouldClear: suspend (Preferences) -> Boolean): Boolean {
        var cleared = false
        context.dataStore.edit { preferences ->
            if (!shouldClear(preferences)) return@edit
            preferences.remove(pendingLemonadeAutoUnloadBaseUrlKey)
            preferences.remove(pendingLemonadeAutoUnloadModelKey)
            preferences.remove(pendingLemonadeAutoUnloadModeKey)
            preferences.remove(pendingLemonadeAutoUnloadDeadlineEpochMsKey)
            preferences.remove(pendingLemonadeAutoUnloadLastUseKey)
            preferences.remove(pendingLemonadeAutoUnloadIdKey)
            cleared = true
        }
        return cleared
    }

    suspend fun saveDeveloperAccessEnabled(enabled: Boolean) {
        if (!enabled) withContext(Dispatchers.IO) {
            DebugTraceFile.setEnabled(context.applicationContext, false)
        }
        context.dataStore.edit { preferences ->
            preferences[developerAccessEnabledKey] = BuildConfig.DEBUG && enabled
        }
    }

    suspend fun saveDevEnableNpuChatScreenRoute(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            val effectiveEnabled = BuildConfig.CUSTOM_BUILD_EXPERIMENT && enabled
            preferences[devEnableNpuChatScreenRouteKey] = effectiveEnabled
            preferences[devEnableQairt244Sm8750NpuRouteKey] = effectiveEnabled
        }
    }

    suspend fun saveDevEnableQairt244Sm8750NpuRoute(enabled: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[devEnableQairt244Sm8750NpuRouteKey] =
                canPersistQairt244Sm8750NpuRoute(preferences) && enabled
        }
    }

    suspend fun saveHiddenQairt244PromptTemplateMode(mode: HiddenQairt244PromptTemplateMode) {
        context.dataStore.edit { preferences ->
            if (canPersistHiddenQairt244PromptTemplateMode(preferences)) {
                preferences[hiddenQairt244PromptTemplateModeKey] = mode.storageValue
            } else {
                preferences[hiddenQairt244PromptTemplateModeKey] = HiddenQairt244PromptTemplateMode.RAW.storageValue
            }
        }
    }

    suspend fun saveNpuStandardRouteMode(mode: NpuStandardRouteMode) {
        npuStandardRoutePreferences.setMode(mode)
    }

    suspend fun saveNpuStandardRouteMaxOutputTokens(maxOutputTokens: Int) {
        npuStandardRoutePreferences.setMaxOutputTokens(maxOutputTokens)
    }

    private fun isQairt244Sm8750NpuRouteEnabled(preferences: Preferences): Boolean =
        canPersistQairt244Sm8750NpuRoute(preferences) &&
            (preferences[devEnableQairt244Sm8750NpuRouteKey] ?: false)

    private fun canPersistQairt244Sm8750NpuRoute(preferences: Preferences): Boolean =
        BuildConfig.CUSTOM_BUILD_EXPERIMENT ||
            (
                BuildConfig.DEBUG &&
                    (preferences[developerAccessEnabledKey] ?: false)
                )

    private fun resolveHiddenQairt244PromptTemplateMode(
        preferences: Preferences,
    ): HiddenQairt244PromptTemplateMode =
        if (canPersistHiddenQairt244PromptTemplateMode(preferences)) {
            HiddenQairt244PromptTemplateMode.fromStorage(preferences[hiddenQairt244PromptTemplateModeKey])
        } else {
            HiddenQairt244PromptTemplateMode.RAW
        }

    private fun canPersistHiddenQairt244PromptTemplateMode(preferences: Preferences): Boolean =
        BuildConfig.DEBUG &&
            !BuildConfig.CUSTOM_BUILD_EXPERIMENT &&
            (preferences[developerAccessEnabledKey] ?: false)

    suspend fun saveSpriteCurrentSheetOverrideEnabled(enabled: Boolean, updatedAt: Long = System.currentTimeMillis()) {
        context.dataStore.edit { preferences ->
            preferences[spriteCurrentSheetOverrideEnabledKey] = enabled
            preferences[spriteCurrentSheetOverrideUpdatedAtKey] = updatedAt
        }
    }

    internal suspend fun saveSpriteSheetSelection(selection: SpriteSheetSelection) {
        context.dataStore.edit { preferences ->
            preserveMouthReplacementDefaults(preferences)
            preferences[spriteSheetConfigKey] = selection.config.toJson()
            preferences[spriteCurrentSheetOverrideEnabledKey] = selection.overrideEnabled
            val updatedAt = selection.updatedAt
            if (updatedAt == null) {
                preferences.remove(spriteCurrentSheetOverrideUpdatedAtKey)
            } else {
                preferences[spriteCurrentSheetOverrideUpdatedAtKey] = updatedAt
            }
        }
    }

    // 旧全体JSONは migration / legacy fallback 専用（通常フローからは呼ばない）
    @Suppress("unused")
    internal suspend fun saveSpriteAnimationsJson(json: String) {
        dumpDataStoreDebug("before saveSpriteAnimationsJson")
        context.dataStore.edit { preferences ->
            preferences[spriteAnimationsJsonKey] = json
        }
        dumpDataStoreDebug("after saveSpriteAnimationsJson")
    }

    // state別JSONが正（保存の本命）
    suspend fun saveSpriteAnimationJson(
        state: SpriteState,
        json: String,
        mouthReplacement: Pair<LamiSpriteStatus, Boolean>? = null,
    ) {
        val normalizedJson = normalizePerStateAnimationJsonMeta(json) ?: json
        if (BuildConfig.DEBUG) {
            val key = spriteAnimationJsonPreferencesKey(state)
            val snippet = normalizedJson.take(120)
            val current = context.dataStore.data.first()[key]
            Log.d(
                "LamiSprite",
                "saveSpriteAnimationJson start: state=${state.name} key=${key.name} " +
                    "length=${normalizedJson.length} head=${snippet}"
            )
            Log.d(
                "LamiSprite",
                "saveSpriteAnimationJson before: state=${state.name} " +
                    "storedLength=${current?.length ?: 0} storedHead=${current?.take(120)}"
            )
            dumpDataStoreDebug("before saveSpriteAnimationJson:${state.name}")
        }
        context.dataStore.edit { preferences ->
            preferences[spriteAnimationJsonPreferencesKey(state)] = normalizedJson
            mouthReplacement?.let { (status, enabled) ->
                val keys = mouthReplacementAnimationKeys(preferences)
                preferences[spriteMouthReplacementAnimationsKey] = if (enabled) keys + status.name else keys - status.name
            }
        }
        if (BuildConfig.DEBUG) {
            val key = spriteAnimationJsonPreferencesKey(state)
            val updated = context.dataStore.data.first()[key]
            Log.d(
                "LamiSprite",
                "saveSpriteAnimationJson after: state=${state.name} " +
                    "storedLength=${updated?.length ?: 0} storedHead=${updated?.take(120)}"
            )
            dumpDataStoreDebug("after saveSpriteAnimationJson:${state.name}")
        }
    }

    // 旧キー→state別キーへの安全な段階移行（失敗時は何もしない）
    suspend fun migrateLegacyAllAnimationsToPerStateIfNeeded() {
        val preferences = context.dataStore.data.first()
        if (preferences[spriteAnimationsMigratedV1Key] == true) return
        val legacyJson = preferences[spriteAnimationsJsonKey]?.takeIf { it.isNotBlank() } ?: return
        val missingStates = SpriteState.values().filter { state ->
            val perStateJson = preferences[spriteAnimationJsonPreferencesKey(state)]
            perStateJson.isNullOrBlank()
        }
        if (missingStates.isEmpty()) return
        runCatching {
            // 旧JSONは既存の正規化/検証ロジックを再利用して安全に移行する
            val normalizedJson = parseAndValidateAllAnimationsJson(legacyJson).getOrThrow()
            val animationsObject = JSONObject(normalizedJson).optJSONObject(JSON_ANIMATIONS_KEY)
                ?: error("animations is missing")
            val savedStates = mutableListOf<SpriteState>()
            missingStates.forEach { state ->
                val animationObject = findLegacyAnimationObjectForState(state, animationsObject) ?: return@forEach
                val (baseDefaults, insertionDefaults) = defaultsForState(state)
                val baseSettings = parseReadySettings(animationObject.optJSONObject(JSON_BASE_KEY), baseDefaults)
                val insertionSettings = parseInsertionSettings(
                    animationObject.optJSONObject(JSON_INSERTION_KEY),
                    insertionDefaults
                )
                val perStateJson = buildPerStateAnimationJsonOrNull(
                    animationKey = defaultKeyForState(state),
                    baseSettings = baseSettings,
                    insertionSettings = insertionSettings,
                ) ?: return@forEach
                saveSpriteAnimationJson(state, perStateJson)
                savedStates.add(state)
            }
            context.dataStore.edit { updated ->
                updated[spriteAnimationsMigratedV1Key] = true
            }
            if (BuildConfig.DEBUG) {
                Log.d(
                    "LamiSprite",
                    "sprite animations migrate v1 completed: saved=${savedStates.joinToString { it.name }}"
                )
            }
        }.onFailure { throwable ->
            // 失敗時はクラッシュさせず、既存の旧キーを温存して安全側に倒す
            if (BuildConfig.DEBUG) {
                Log.d(
                    "LamiSprite",
                    "sprite animations migrate v1 skipped: ${throwable.message}"
                )
            }
        }
    }

    // 旧全体JSONをstate別JSONへ安全に移行する（初回のみ・冪等）
    suspend fun migrateLegacyAllAnimationsJsonToPerStateIfNeeded(): Result<Boolean> = runCatching {
        val preferences = context.dataStore.data.first()
        val legacyJson = preferences[spriteAnimationsJsonKey]?.takeIf { it.isNotBlank() }
            ?: return@runCatching false
        val hasPerState = SpriteState.values().any { state ->
            preferences[spriteAnimationJsonPreferencesKey(state)].isNullOrBlank().not()
        }
        if (hasPerState) return@runCatching false

        val normalizedJson = parseAndValidateAllAnimationsJson(legacyJson).getOrThrow()
        val perStateJsons = buildMap<SpriteState, String> {
            SpriteState.values().forEach { state ->
                val extracted = extractPerStateJsonFromAllAnimationsJson(normalizedJson, state)
                if (extracted != null) {
                    val validated = parseAndValidatePerStateAnimationJson(extracted, state)
                    if (validated.isSuccess) {
                        put(state, extracted)
                    }
                }
            }
        }
        if (perStateJsons.isEmpty()) return@runCatching false

        context.dataStore.edit { updated ->
            perStateJsons.forEach { (state, json) ->
                updated[spriteAnimationJsonPreferencesKey(state)] = json
            }
        }
        true
    }

    suspend fun ensurePerStateAnimationJsonsInitialized(): Result<Boolean> = runCatching {
        val preferences = context.dataStore.data.first()
        val missingStates = SpriteState.values().filter { state ->
            preferences[spriteAnimationJsonPreferencesKey(state)].isNullOrBlank()
        }
        var saved = false
        missingStates.forEach { state ->
            val (animationKey, baseDefaults, insertionDefaults) = if (state == SpriteState.ERROR) {
                val selectedKey = normalizeErrorKey(preferences[selectedKeyErrorKey])
                val (base, insertion) = defaultErrorAnimationSettingsForKey(selectedKey)
                Triple(selectedKey, base, insertion)
            } else {
                val defaultKey = defaultKeyForState(state)
                val (base, insertion) = defaultAnimationSettingsForStateAndKey(state, defaultKey)
                Triple(defaultKey, base, insertion)
            }
            val perStateJson = buildPerStateAnimationJsonOrNull(
                animationKey = animationKey,
                baseSettings = baseDefaults,
                insertionSettings = insertionDefaults,
            )
            if (perStateJson != null) {
                val key = spriteAnimationJsonPreferencesKey(state)
                context.dataStore.edit { updated ->
                    if (updated[key].isNullOrBlank()) {
                        updated[key] = perStateJson
                        saved = true
                    }
                }
            }
        }
        val corrected = correctOfflineBaseIntervalIfNeeded(preferences)
        val cleaned = correctPerStateInsertionJsonsIfNeeded(preferences)
        saved || corrected || cleaned
    }

    suspend fun upgradePerStateAnimationJsonsIfNeeded(): Result<Boolean> = runCatching {
        val preferences = context.dataStore.data.first()
        var updated = false
        SpriteState.values().forEach { state ->
            val currentJson = preferences[spriteAnimationJsonPreferencesKey(state)]
                ?.takeIf { it.isNotBlank() }
                ?: return@forEach
            val userModified = readMetaUserModifiedOrNull(currentJson)
            val defaultVersion = readMetaDefaultVersionOrNull(currentJson)
            if (userModified == null || defaultVersion == null) {
                val (animationKey, baseDefaults, insertionDefaults) = if (state == SpriteState.ERROR) {
                    val selectedKey = normalizeErrorKey(preferences[selectedKeyErrorKey])
                    val (base, insertion) = defaultErrorAnimationSettingsForKey(selectedKey)
                    Triple(selectedKey, base, insertion)
                } else {
                    val defaultKey = defaultKeyForState(state)
                    val (base, insertion) = defaultAnimationSettingsForStateAndKey(state, defaultKey)
                    Triple(defaultKey, base, insertion)
                }
                val perStateJson = buildPerStateAnimationJsonOrNull(
                    animationKey = animationKey,
                    baseSettings = baseDefaults,
                    insertionSettings = insertionDefaults,
                ) ?: return@forEach
                saveSpriteAnimationJson(state, perStateJson)
                updated = true
                Log.i(
                    "LamiSprite",
                    "per-state migrate: state=${state.name} version=${defaultVersion ?: "none"} -> $CURRENT_DEFAULT_VERSION"
                )
                return@forEach
            }
            if (userModified == true) {
                if (BuildConfig.DEBUG) {
                    Log.d(
                        "LamiSprite",
                        "per-state既定差替えをスキップ: state=${state.name} reason=userModified"
                    )
                }
                return@forEach
            }
            val shouldUpgrade = defaultVersion < CURRENT_DEFAULT_VERSION
            if (!shouldUpgrade) {
                if (BuildConfig.DEBUG) {
                    Log.d(
                        "LamiSprite",
                        "per-state upgrade skip: state=${state.name} reason=upToDate version=$defaultVersion"
                    )
                }
                return@forEach
            }
            val currentRoot = runCatching { JSONObject(currentJson) }.getOrNull()
            if (currentRoot == null) {
                if (BuildConfig.DEBUG) {
                    Log.d(
                        "LamiSprite",
                        "per-state upgrade skip: state=${state.name} reason=parseFailed"
                    )
                }
                return@forEach
            }
            val storedKey = currentRoot.optString(JSON_ANIMATION_KEY, "").trim()
            val resolvedKey = if (state == SpriteState.ERROR) {
                normalizeErrorKey(storedKey.ifBlank { defaultKeyForState(state) })
            } else {
                storedKey.ifBlank { defaultKeyForState(state) }
            }
            if (state == SpriteState.ERROR && resolvedKey == "ErrorHeavy") {
                val metaObject = currentRoot.optJSONObject(JSON_META_KEY) ?: JSONObject().also {
                    currentRoot.put(JSON_META_KEY, it)
                }
                metaObject.put(META_DEFAULT_VERSION_KEY, CURRENT_DEFAULT_VERSION)
                if (!metaObject.has(META_USER_MODIFIED_KEY)) {
                    metaObject.put(META_USER_MODIFIED_KEY, false)
                }
                saveSpriteAnimationJson(state, currentRoot.toString())
                updated = true
                if (BuildConfig.DEBUG) {
                    Log.d(
                        "LamiSprite",
                        "per-state既定差替えを最小化: state=${state.name} " +
                            "version=$defaultVersion -> $CURRENT_DEFAULT_VERSION"
                    )
                }
                return@forEach
            }
            val (animationKey, baseDefaults, insertionDefaults) = if (state == SpriteState.ERROR) {
                val (base, insertion) = defaultErrorAnimationSettingsForKey(resolvedKey)
                Triple(resolvedKey, base, insertion)
            } else {
                val (base, insertion) = defaultAnimationSettingsForStateAndKey(state, resolvedKey)
                Triple(resolvedKey, base, insertion)
            }
            val perStateJson = buildPerStateAnimationJsonOrNull(
                animationKey = animationKey,
                baseSettings = baseDefaults,
                insertionSettings = insertionDefaults,
            ) ?: return@forEach
            saveSpriteAnimationJson(state, perStateJson)
            updated = true
            if (BuildConfig.DEBUG) {
                Log.d(
                    "LamiSprite",
                    "per-state既定差替えを実行: state=${state.name} " +
                        "version=$defaultVersion -> $CURRENT_DEFAULT_VERSION"
                )
            }
        }
        updated
    }

    private suspend fun correctOfflineBaseIntervalIfNeeded(preferences: androidx.datastore.preferences.core.Preferences): Boolean {
        val offlineJson = preferences[spriteAnimationJsonPreferencesKey(SpriteState.OFFLINE)]
            ?.takeIf { it.isNotBlank() } ?: return false
        val root = runCatching { JSONObject(offlineJson) }.getOrNull() ?: return false
        var changed = false
        val insertionDefaults = InsertionAnimationSettings.OFFLINE_DEFAULT
        val insertionObject = root.optJSONObject(JSON_INSERTION_KEY) ?: JSONObject().also { created ->
            created.put(JSON_ENABLED_KEY, insertionDefaults.enabled)
            created.put(JSON_PATTERNS_KEY, JSONArray())
            // 無効時は intervalMs を保存しない（オフラインの最小JSON）
            if (insertionDefaults.enabled) {
                created.put(JSON_INTERVAL_MS_KEY, insertionDefaults.intervalMs)
            }
            root.put(JSON_INSERTION_KEY, created)
            changed = true
        }
        if (!insertionObject.has(JSON_ENABLED_KEY)) {
            insertionObject.put(JSON_ENABLED_KEY, insertionDefaults.enabled)
            changed = true
        }
        if (!insertionObject.has(JSON_PATTERNS_KEY)) {
            insertionObject.put(JSON_PATTERNS_KEY, JSONArray())
            changed = true
        }
        val insertionEnabled = insertionObject.optBoolean(JSON_ENABLED_KEY, insertionDefaults.enabled)
        if (insertionEnabled) {
            if (!insertionObject.has(JSON_INTERVAL_MS_KEY)) {
                insertionObject.put(JSON_INTERVAL_MS_KEY, insertionDefaults.intervalMs)
                changed = true
            }
        } else if (insertionObject.has(JSON_INTERVAL_MS_KEY)) {
            insertionObject.remove(JSON_INTERVAL_MS_KEY)
            changed = true
        }
        if (!insertionEnabled) {
            val patterns = insertionObject.optJSONArray(JSON_PATTERNS_KEY)
            if (patterns == null || patterns.length() > 0) {
                insertionObject.put(JSON_PATTERNS_KEY, JSONArray())
                changed = true
            }
        }
        val baseObject = root.optJSONObject(JSON_BASE_KEY)
        if (baseObject?.has(JSON_INTERVAL_MS_KEY) == true) {
            val baseIntervalMs = baseObject.getInt(JSON_INTERVAL_MS_KEY)
            val clampedIntervalMs = baseIntervalMs.coerceIn(
                ReadyAnimationSettings.MIN_INTERVAL_MS,
                ReadyAnimationSettings.MAX_INTERVAL_MS,
            )
            if (clampedIntervalMs != baseIntervalMs) {
                baseObject.put(JSON_INTERVAL_MS_KEY, clampedIntervalMs)
                root.put(JSON_BASE_KEY, baseObject)
                changed = true
            }
        }
        if (!changed) return false
        saveSpriteAnimationJson(SpriteState.OFFLINE, root.toString())
        return true
    }

    private suspend fun correctPerStateInsertionJsonsIfNeeded(
        preferences: androidx.datastore.preferences.core.Preferences,
    ): Boolean {
        var corrected = false
        SpriteState.values().forEach { state ->
            val json = preferences[spriteAnimationJsonPreferencesKey(state)]
                ?.takeIf { it.isNotBlank() }
                ?: return@forEach
            val root = runCatching { JSONObject(json) }.getOrNull() ?: return@forEach
            val insertionObject = root.optJSONObject(JSON_INSERTION_KEY) ?: return@forEach
            val animationKey = root.optString(JSON_ANIMATION_KEY, "").trim()
            val resolvedKey = animationKey.ifBlank { defaultKeyForState(state) }
            val insertionDefaults = insertionDefaultsForState(state, resolvedKey)
            val enabled = insertionObject.optBoolean(JSON_ENABLED_KEY, insertionDefaults.enabled)
            var changed = false
            if (!enabled) {
                if (insertionObject.has(JSON_INTERVAL_MS_KEY)) {
                    insertionObject.remove(JSON_INTERVAL_MS_KEY)
                    changed = true
                }
                val patterns = insertionObject.optJSONArray(JSON_PATTERNS_KEY)
                if (patterns == null || patterns.length() > 0) {
                    insertionObject.put(JSON_PATTERNS_KEY, JSONArray())
                    changed = true
                }
            }
            if (changed) {
                root.put(JSON_INSERTION_KEY, insertionObject)
                saveSpriteAnimationJson(state, root.toString())
                corrected = true
            }
        }
        return corrected
    }

    private fun updatePerStateBaseIntervalMs(json: String, intervalMs: Int): String? {
        return runCatching {
            val root = JSONObject(json)
            val baseObject = root.optJSONObject(JSON_BASE_KEY) ?: return@runCatching null
            baseObject.put(JSON_INTERVAL_MS_KEY, intervalMs)
            root.put(JSON_BASE_KEY, baseObject)
            root.toString()
        }.getOrNull()
    }

    suspend fun repairOfflineErrorPerStateJsonIfNeeded(): Result<Boolean> = runCatching {
        val preferences = context.dataStore.data.first()
        val targetStates = listOf(SpriteState.OFFLINE, SpriteState.ERROR)
        var repaired = false
        targetStates.forEach { state ->
            val currentJson = preferences[spriteAnimationJsonPreferencesKey(state)]
                ?.takeIf { it.isNotBlank() }
                ?: return@forEach
            val config = parseAndValidatePerStateAnimationJson(currentJson, state).getOrNull()
                ?: return@forEach
            if (!shouldRepairLegacyPerStateConfig(state, config)) return@forEach
            val (animationKey, baseDefaults, insertionDefaults) = if (state == SpriteState.ERROR) {
                val selectedKey = normalizeErrorKey(preferences[selectedKeyErrorKey])
                val (base, insertion) = defaultErrorAnimationSettingsForKey(selectedKey)
                Triple(selectedKey, base, insertion)
            } else {
                val defaultKey = defaultKeyForState(state)
                val (base, insertion) = defaultsForState(state)
                Triple(defaultKey, base, insertion)
            }
            // OFFLINE の intervalMs は UI と同じ範囲で保持する
            val resolvedBaseDefaults = if (state == SpriteState.OFFLINE) {
                val clampedIntervalMs = config.baseIntervalMs.coerceIn(
                    ReadyAnimationSettings.MIN_INTERVAL_MS,
                    ReadyAnimationSettings.MAX_INTERVAL_MS,
                )
                baseDefaults.copy(intervalMs = clampedIntervalMs)
            } else {
                baseDefaults
            }
            val perStateJson = buildPerStateAnimationJsonOrNull(
                animationKey = animationKey,
                baseSettings = resolvedBaseDefaults,
                insertionSettings = insertionDefaults,
            ) ?: return@forEach
            saveSpriteAnimationJson(state, perStateJson)
            repaired = true
        }
        repaired
    }

    // state別の選択キーを保存する
    suspend fun saveSelectedKey(state: SpriteState, key: String) {
        if (key.isBlank()) return
        context.dataStore.edit { preferences ->
            preferences[selectedKeyPreferencesKey(state)] = key
        }
    }

    // エラー原因は UI と表示が読むだけにし、発火元が書き込む
    suspend fun saveErrorCause(cause: ErrorCause?) {
        context.dataStore.edit { preferences ->
            if (cause == null) {
                preferences.remove(errorCauseKey)
            } else {
                preferences[errorCauseKey] = cause.name
            }
        }
    }

    // state別の選択キーを保存する（段階移行用）
    suspend fun setSelectedKey(state: SpriteState, key: String) {
        saveSelectedKey(state, key)
    }

    suspend fun saveLastSelectedSpriteTab(tabKey: String) {
        if (tabKey.isBlank()) return
        context.dataStore.edit { preferences ->
            preferences[lastSelectedSpriteTabKey] = tabKey
        }
    }

    suspend fun setLastSelectedAnimationType(value: String) {
        if (value.isBlank()) return
        context.dataStore.edit { preferences ->
            preferences[lastSelectedAnimationTypeKey] = value
        }
    }

    suspend fun saveLastSelectedBoxNumber(value: Int) {
        if (value <= 0) return
        context.dataStore.edit { preferences ->
            preferences[lastSelectedBoxNumberKey] = value
        }
    }

    suspend fun saveLastRoute(route: String) {
        if (route.isBlank()) return
        context.dataStore.edit { preferences ->
            preferences[lastRouteKey] = route
        }
    }

    suspend fun getTtsSpeechRate(): Float = ttsSpeechRateFlow.first()

    suspend fun getTtsPitch(): Float = ttsPitchFlow.first()

    suspend fun setTtsSpeechRate(value: Float) {
        context.dataStore.edit { preferences ->
            preferences[ttsSpeechRateKey] = value.coerceIn(
                AndroidTtsController.MIN_SPEECH_RATE,
                AndroidTtsController.MAX_SPEECH_RATE,
            )
        }
    }

    suspend fun setTtsPitch(value: Float) {
        context.dataStore.edit { preferences ->
            preferences[ttsPitchKey] = value.coerceIn(
                AndroidTtsController.MIN_PITCH,
                AndroidTtsController.MAX_PITCH,
            )
        }
    }

    suspend fun setDevEnableStreamingSentenceTts(value: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[devEnableStreamingSentenceTtsKey] = value
        }
    }

    suspend fun setTtsEnabled(value: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[ttsEnabledKey] = value
        }
    }

    suspend fun setShowMuteMask(value: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[showMuteMaskKey] = value
        }
    }

    suspend fun setTtsVoiceModelId(id: String) {
        require(id.isNotBlank())
        context.dataStore.edit { preferences ->
            preferences[ttsVoiceModelIdKey] = id
        }
    }

    internal suspend fun setLiveConversationMicPreference(value: LiveConversationMicPreference) {
        context.dataStore.edit { preferences ->
            preferences[liveConversationMicPreferenceKey] = value.name
        }
    }

    internal suspend fun setLiveConversationReadAloud(value: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[liveConversationReadAloudKey] = value
        }
    }

    internal suspend fun setLiveConversationEarlyPlayback(value: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[liveConversationEarlyPlaybackKey] = value
        }
    }

    internal suspend fun setLiveConversationBackchannel(value: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[liveConversationBackchannelKey] = value
        }
    }

    internal suspend fun setLiveConversationRequireAddress(value: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[liveConversationRequireAddressKey] = value
        }
    }

    internal suspend fun setLiveConversationFollowUp(value: Boolean) {
        context.dataStore.edit { preferences -> preferences[liveConversationFollowUpKey] = value }
    }

    internal suspend fun setLiveConversationLatency(value: Boolean) {
        context.dataStore.edit { preferences -> preferences[liveConversationLatencyKey] = value }
    }

    internal suspend fun setLiveConversationCamera(value: Boolean) {
        context.dataStore.edit { preferences -> preferences[liveConversationCameraKey] = value }
    }

    suspend fun setChatLamiAvatarSizeDp(value: Int) {
        context.dataStore.edit { preferences ->
            preferences[chatLamiAvatarSizeDpKey] = value
                .coerceIn(MIN_CHAT_LAMI_AVATAR_SIZE_DP, MAX_CHAT_LAMI_AVATAR_SIZE_DP)
        }
    }

    suspend fun saveScreenOrientationMode(mode: ScreenOrientationMode) {
        context.dataStore.edit { preferences ->
            preferences[screenOrientationModeKey] = mode.storageValue
        }
    }

    @VisibleForTesting
    suspend fun clearAllPreferencesForTest() {
        // テスト用にDataStoreを初期化する
        context.dataStore.edit { preferences ->
            preferences.clear()
        }
    }

    suspend fun resetSpriteSheetConfig() {
        saveSpriteSheetConfig(defaultSpriteSheetConfig)
    }

    /**
     * 互換性維持のために残している個別キー保存API。
     * 永続化の正は per-state JSON（saveSpriteAnimationJson）なので新規コードからは呼ばないこと。
     */
    @Deprecated(
        "Use per-state JSON via saveSpriteAnimationJson(state, json). Per-key storage is legacy and will be removed in a later step."
    )
    suspend fun saveReadyAnimationSettings(settings: ReadyAnimationSettings) {
        if (BuildConfig.DEBUG) {
            Log.w("LamiSprite", "legacy per-key write: saveReadyAnimationSettings")
        }
        context.dataStore.edit { preferences ->
            preferences[readyFrameSequenceKey] = settings.frameSequence.joinToString(separator = ",")
            preferences[readyIntervalMsKey] = settings.intervalMs
        }
    }

    /**
     * 互換性維持のために残している個別キー保存API。
     * 永続化の正は per-state JSON（saveSpriteAnimationJson）なので新規コードからは呼ばないこと。
     */
    @Deprecated(
        "Use per-state JSON via saveSpriteAnimationJson(state, json). Per-key storage is legacy and will be removed in a later step."
    )
    suspend fun saveTalkingAnimationSettings(settings: ReadyAnimationSettings) {
        if (BuildConfig.DEBUG) {
            Log.w("LamiSprite", "legacy per-key write: saveTalkingAnimationSettings")
        }
        context.dataStore.edit { preferences ->
            preferences[talkingFrameSequenceKey] = settings.frameSequence.joinToString(separator = ",")
            preferences[talkingIntervalMsKey] = settings.intervalMs
        }
    }

    /**
     * 互換性維持のために残している個別キー保存API。
     * 永続化の正は per-state JSON（saveSpriteAnimationJson）なので新規コードからは呼ばないこと。
     */
    @Deprecated(
        "Use per-state JSON via saveSpriteAnimationJson(state, json). Per-key storage is legacy and will be removed in a later step."
    )
    suspend fun saveReadyInsertionAnimationSettings(settings: InsertionAnimationSettings) {
        if (BuildConfig.DEBUG) {
            Log.w("LamiSprite", "legacy per-key write: saveReadyInsertionAnimationSettings")
            settings.patterns.forEachIndexed { index, pattern ->
                Log.d(
                    "LamiSprite",
                    "ready insertion save: index=$index frames=${pattern.frameSequence} " +
                        "weight=${pattern.weight} interval=${pattern.intervalMs} " +
                        "storedInterval=${patternIntervalToStorageValue(pattern.intervalMs)} " +
                        "defaultInterval=${settings.intervalMs}"
                )
            }
        }
        context.dataStore.edit { preferences ->
            preferences[readyInsertionEnabledKey] = settings.enabled
            preferences[readyInsertionFrameSequenceKey] = settings.patterns.toStorageText()
            if (settings.intervalMs == null) {
                preferences.remove(readyInsertionIntervalMsKey)
            } else {
                preferences[readyInsertionIntervalMsKey] = settings.intervalMs
            }
            preferences[readyInsertionPattern1IntervalMsKey] =
                patternIntervalToStorageValue(settings.patterns.getOrNull(0)?.intervalMs)
            preferences[readyInsertionPattern2IntervalMsKey] =
                patternIntervalToStorageValue(settings.patterns.getOrNull(1)?.intervalMs)
            preferences[readyInsertionEveryNLoopsKey] = settings.everyNLoops
            preferences[readyInsertionProbabilityKey] = settings.probabilityPercent
            preferences[readyInsertionCooldownLoopsKey] = settings.cooldownLoops
            preferences[readyInsertionExclusiveKey] = settings.exclusive
        }
    }

    /**
     * 互換性維持のために残している個別キー保存API。
     * 永続化の正は per-state JSON（saveSpriteAnimationJson）なので新規コードからは呼ばないこと。
     */
    @Deprecated(
        "Use per-state JSON via saveSpriteAnimationJson(state, json). Per-key storage is legacy and will be removed in a later step."
    )
    suspend fun saveTalkingInsertionAnimationSettings(settings: InsertionAnimationSettings) {
        if (BuildConfig.DEBUG) {
            Log.w("LamiSprite", "legacy per-key write: saveTalkingInsertionAnimationSettings")
            settings.patterns.forEachIndexed { index, pattern ->
                Log.d(
                    "LamiSprite",
                    "talking insertion save: index=$index frames=${pattern.frameSequence} " +
                        "weight=${pattern.weight} interval=${pattern.intervalMs} " +
                        "storedInterval=${patternIntervalToStorageValue(pattern.intervalMs)} " +
                        "defaultInterval=${settings.intervalMs}"
                )
            }
        }
        context.dataStore.edit { preferences ->
            preferences[talkingInsertionEnabledKey] = settings.enabled
            preferences[talkingInsertionFrameSequenceKey] = settings.patterns.toStorageText()
            if (settings.intervalMs == null) {
                preferences.remove(talkingInsertionIntervalMsKey)
            } else {
                preferences[talkingInsertionIntervalMsKey] = settings.intervalMs
            }
            preferences[talkingInsertionPattern1IntervalMsKey] =
                patternIntervalToStorageValue(settings.patterns.getOrNull(0)?.intervalMs)
            preferences[talkingInsertionPattern2IntervalMsKey] =
                patternIntervalToStorageValue(settings.patterns.getOrNull(1)?.intervalMs)
            preferences[talkingInsertionEveryNLoopsKey] = settings.everyNLoops
            preferences[talkingInsertionProbabilityKey] = settings.probabilityPercent
            preferences[talkingInsertionCooldownLoopsKey] = settings.cooldownLoops
            preferences[talkingInsertionExclusiveKey] = settings.exclusive
        }
    }

    // stateごとのデフォルトキーはDataStoreに書かず、解決関数で返す
    fun defaultKeyForState(state: SpriteState): String =
        when (state) {
            SpriteState.READY -> "Ready"
            SpriteState.LISTENING -> ALL_ANIMATIONS_LISTENING_KEY
            SpriteState.IDLE -> "Idle"
            SpriteState.SPEAKING -> "TalkDefault"
            SpriteState.TALK_SHORT -> "TalkShort"
            SpriteState.TALK_LONG -> "TalkLong"
            SpriteState.TALK_CALM -> "TalkCalm"
            SpriteState.THINKING -> "Thinking"
            SpriteState.ERROR -> "ErrorLight"
            SpriteState.OFFLINE -> "OfflineLoop"
        }

    // UI から参照する state 別デフォルト設定の単一ソース
    fun defaultAnimationSettingsForState(
        state: SpriteState,
    ): Pair<ReadyAnimationSettings, InsertionAnimationSettings> = defaultsForState(state)

    fun defaultErrorAnimationSettingsForKey(
        key: String?,
    ): Pair<ReadyAnimationSettings, InsertionAnimationSettings> =
        when (normalizeErrorKey(key)) {
            "ErrorHeavy" -> errorHeavyBaseDefaults to errorHeavyInsertionDefaults
            else -> errorLightBaseDefaults to errorLightInsertionDefaults
        }

    fun defaultAnimationSettingsForStateAndKey(
        state: SpriteState,
        selectedKey: String,
    ): Pair<ReadyAnimationSettings, InsertionAnimationSettings> =
        when (state) {
            SpriteState.ERROR -> defaultErrorAnimationSettingsForKey(selectedKey)
            else -> defaultsForState(state)
        }

    fun buildAllAnimationsJsonFromLegacy(
        readyBase: ReadyAnimationSettings,
        readyInsertion: InsertionAnimationSettings,
        talkingBase: ReadyAnimationSettings,
        talkingInsertion: InsertionAnimationSettings,
    ): String {
        val animations = JSONObject()
        animations.put(
            ALL_ANIMATIONS_READY_KEY,
            JSONObject()
                .put(JSON_BASE_KEY, normalizeReadySettings(readyBase, ReadyAnimationSettings.READY_DEFAULT).toJsonObject())
                .put(JSON_INSERTION_KEY, normalizeInsertionSettings(readyInsertion).toJsonObject())
        )
        animations.put(
            ALL_ANIMATIONS_TALKING_KEY,
            JSONObject()
                .put(JSON_BASE_KEY, normalizeReadySettings(talkingBase, ReadyAnimationSettings.TALKING_DEFAULT).toJsonObject())
                .put(JSON_INSERTION_KEY, normalizeInsertionSettings(talkingInsertion).toJsonObject())
        )
        return JSONObject()
            .put(JSON_VERSION_KEY, ALL_ANIMATIONS_JSON_VERSION)
            .put(JSON_ANIMATIONS_KEY, animations)
            .toString()
    }

    fun parseAndValidateAllAnimationsJson(json: String): Result<String> = runCatching {
        val root = JSONObject(json)
        val version = root.optInt(JSON_VERSION_KEY, -1)
        if (version != ALL_ANIMATIONS_JSON_VERSION) {
            error("unsupported version: $version")
        }
        val animationsObject = root.optJSONObject(JSON_ANIMATIONS_KEY)
            ?: error("animations is missing")
        val normalizedAnimations = JSONObject()
        val keys = animationsObject.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val animationObject = animationsObject.optJSONObject(key) ?: continue
            val baseObject = animationObject.optJSONObject(JSON_BASE_KEY)
            val insertionObject = animationObject.optJSONObject(JSON_INSERTION_KEY)
            val normalizedKey = if (key == ALL_ANIMATIONS_READY_LEGACY_KEY) {
                ALL_ANIMATIONS_READY_KEY
            } else {
                key
            }
            val (baseDefaults, insertionDefaults) = when (normalizedKey) {
                ALL_ANIMATIONS_READY_KEY -> ReadyAnimationSettings.READY_DEFAULT to InsertionAnimationSettings.READY_DEFAULT
                ALL_ANIMATIONS_LISTENING_KEY -> defaultsForState(SpriteState.LISTENING)
                ALL_ANIMATIONS_TALKING_KEY -> ReadyAnimationSettings.TALKING_DEFAULT to InsertionAnimationSettings.TALKING_DEFAULT
                ALL_ANIMATIONS_THINKING_KEY -> ReadyAnimationSettings.THINKING_DEFAULT to InsertionAnimationSettings.THINKING_DEFAULT
                else -> ReadyAnimationSettings.DEFAULT to InsertionAnimationSettings.DEFAULT
            }
            val normalizedBase = parseReadySettings(baseObject, baseDefaults).toJsonObject()
            val normalizedInsertion = parseInsertionSettings(insertionObject, insertionDefaults).toJsonObject()
            normalizedAnimations.put(
                normalizedKey,
                JSONObject()
                    .put(JSON_BASE_KEY, normalizedBase)
                    .put(JSON_INSERTION_KEY, normalizedInsertion)
            )
        }
        JSONObject()
            .put(JSON_VERSION_KEY, ALL_ANIMATIONS_JSON_VERSION)
            .put(JSON_ANIMATIONS_KEY, normalizedAnimations)
            .toString()
    }

    // PR20: state別最小JSON（1アニメ=1JSON）の読み取り/反映のためのパーサ
    // PR20ではREADY/SPEAKINGのみ適用
    fun parseAndValidatePerStateAnimationJson(
        json: String,
        state: SpriteState,
    ): Result<PerStateAnimationConfig> = runCatching {
        val root = JSONObject(json)
        val animationKey = root.optString(JSON_ANIMATION_KEY, "").trim()
        if (animationKey.isBlank()) {
            error("animationKey is missing: state=${state.name}")
        }
        val (_, insertionDefaults) = defaultAnimationSettingsForStateAndKey(state, animationKey)
        val baseObject = root.optJSONObject(JSON_BASE_KEY) ?: error("base is missing: state=${state.name}")
        val baseFramesArray = baseObject.optJSONArray(JSON_FRAMES_KEY)
            ?: error("base.frames is missing: state=${state.name}")
        if (!baseObject.has(JSON_INTERVAL_MS_KEY)) {
            error("base.intervalMs is missing: state=${state.name}")
        }
        val baseFrames = parsePerStateFrames(baseFramesArray)
        val baseIntervalMs = baseObject.getInt(JSON_INTERVAL_MS_KEY)
        val insertionObject = root.optJSONObject(JSON_INSERTION_KEY)
            ?: error("insertion is missing: state=${state.name}")
        if (!insertionObject.has(JSON_ENABLED_KEY)) {
            error("insertion.enabled is missing: state=${state.name}")
        }
        val enabled = insertionObject.getBoolean(JSON_ENABLED_KEY)
        val intervalMs = if (insertionObject.has(JSON_INTERVAL_MS_KEY)) {
            insertionObject.getInt(JSON_INTERVAL_MS_KEY)
        } else {
            null
        }
        val fallbackIntervalMs = effectiveInsertionIntervalMs(
            insertionDefaults,
            insertionDefaults.intervalMs ?: InsertionAnimationSettings.DEFAULT.intervalMs ?: 0,
        )
        val patterns = if (enabled) {
            parsePerStatePatterns(
                insertionObject.optJSONArray(JSON_PATTERNS_KEY),
                intervalMs ?: fallbackIntervalMs,
            )
        } else {
            emptyList()
        }
        val everyNLoopsRaw = insertionObject.optInt(
            JSON_EVERY_N_LOOPS_KEY,
            if (enabled) 1 else 0,
        )
        val everyNLoops = if (enabled) {
            everyNLoopsRaw.coerceAtLeast(1)
        } else {
            everyNLoopsRaw.coerceAtLeast(0)
        }
        val probabilityPercent = if (enabled) {
            insertionObject.optInt(JSON_PROBABILITY_PERCENT_KEY, 50)
                .coerceIn(0, 100)
        } else {
            0
        }
        val cooldownLoops = if (enabled) {
            insertionObject.optInt(JSON_COOLDOWN_LOOPS_KEY, 0).coerceAtLeast(0)
        } else {
            0
        }
        val exclusive = insertionObject.optBoolean(JSON_EXCLUSIVE_KEY, false)
        PerStateAnimationConfig(
            animationKey = animationKey,
            baseFrames = baseFrames,
            baseIntervalMs = baseIntervalMs,
            insertion = InsertionConfig(
                enabled = enabled,
                patterns = patterns,
                intervalMs = intervalMs,
                everyNLoops = everyNLoops,
                probabilityPercent = probabilityPercent,
                cooldownLoops = cooldownLoops,
                exclusive = exclusive,
            ),
        )
    }

    fun readMetaUserModifiedOrNull(json: String): Boolean? = runCatching {
        val root = JSONObject(json)
        val meta = root.optJSONObject(JSON_META_KEY) ?: return@runCatching null
        if (!meta.has(META_USER_MODIFIED_KEY)) return@runCatching null
        meta.getBoolean(META_USER_MODIFIED_KEY)
    }.getOrNull()

    fun readMetaDefaultVersionOrNull(json: String): Int? = runCatching {
        val root = JSONObject(json)
        val meta = root.optJSONObject(JSON_META_KEY) ?: return@runCatching null
        if (!meta.has(META_DEFAULT_VERSION_KEY)) return@runCatching null
        meta.getInt(META_DEFAULT_VERSION_KEY)
    }.getOrNull()

    fun legacyToAllAnimationsJsonOrNull(
        currentAllAnimationsJson: String?,
        readyBase: ReadyAnimationSettings,
        readyInsertion: InsertionAnimationSettings,
        talkingBase: ReadyAnimationSettings,
        talkingInsertion: InsertionAnimationSettings,
    ): String? {
        if (!currentAllAnimationsJson.isNullOrBlank()) return null
        return buildAllAnimationsJsonFromLegacy(
            readyBase = readyBase,
            readyInsertion = readyInsertion,
            talkingBase = talkingBase,
            talkingInsertion = talkingInsertion,
        )
    }

    private val talkShortBaseDefaults = ReadyAnimationSettings(
        frameSequence = listOf(0, 6, 2, 6, 0, 0),
        intervalMs = 125,
    )
    private val talkShortInsertionDefaults = InsertionAnimationSettings(
        enabled = false,
        patterns = emptyList(),
        intervalMs = null,
        everyNLoops = 0,
        probabilityPercent = 0,
        cooldownLoops = 0,
        exclusive = false,
    )
    private val talkLongBaseDefaults = ReadyAnimationSettings(
        frameSequence = listOf(0, 6, 1, 0, 6),
        intervalMs = 125,
    )
    private val talkLongInsertionDefaults = InsertionAnimationSettings(
        enabled = true,
        patterns = listOf(
            InsertionPattern(frameSequence = listOf(1, 5), weight = 3, intervalMs = 120),
            InsertionPattern(frameSequence = listOf(2, 5), weight = 1, intervalMs = 130),
        ),
        intervalMs = null,
        everyNLoops = 3,
        probabilityPercent = 70,
        cooldownLoops = 4,
        exclusive = true,
    )
    private val talkCalmBaseDefaults = ReadyAnimationSettings(
        frameSequence = listOf(0, 1, 5, 1, 0, 1, 0),
        intervalMs = 240,
    )
    private val talkCalmInsertionDefaults = InsertionAnimationSettings(
        enabled = false,
        patterns = emptyList(),
        intervalMs = null,
        everyNLoops = 0,
        probabilityPercent = 0,
        cooldownLoops = 0,
        exclusive = false,
    )
    private val errorLightBaseDefaults = ReadyAnimationSettings.ERROR_DEFAULT
    private val errorLightInsertionDefaults = InsertionAnimationSettings.ERROR_DEFAULT
    private val errorHeavyBaseDefaults = ReadyAnimationSettings(
        frameSequence = SpriteAnimationDefaults.ERROR_HEAVY_FRAMES,
        intervalMs = SpriteAnimationDefaults.ERROR_HEAVY_BASE_INTERVAL_MS,
    )
    private val errorHeavyInsertionDefaults = InsertionAnimationSettings(
        enabled = true,
        patterns = listOf(
            InsertionPattern(frameSequence = listOf(2, 4), weight = 1, intervalMs = 300),
        ),
        intervalMs = null,
        everyNLoops = 3,
        probabilityPercent = 60,
        cooldownLoops = 4,
        exclusive = false,
    )

    private fun defaultsForState(state: SpriteState): Pair<ReadyAnimationSettings, InsertionAnimationSettings> =
        when (state) {
            SpriteState.READY -> ReadyAnimationSettings.READY_DEFAULT to InsertionAnimationSettings.READY_DEFAULT
            SpriteState.LISTENING -> ReadyAnimationSettings.LISTENING_DEFAULT to InsertionAnimationSettings.LISTENING_DEFAULT
            SpriteState.IDLE -> ReadyAnimationSettings.IDLE_DEFAULT to InsertionAnimationSettings.IDLE_DEFAULT
            SpriteState.SPEAKING -> ReadyAnimationSettings.TALKING_DEFAULT to InsertionAnimationSettings.TALKING_DEFAULT
            SpriteState.TALK_SHORT -> talkShortBaseDefaults to talkShortInsertionDefaults
            SpriteState.TALK_LONG -> talkLongBaseDefaults to talkLongInsertionDefaults
            SpriteState.TALK_CALM -> talkCalmBaseDefaults to talkCalmInsertionDefaults
            SpriteState.THINKING -> ReadyAnimationSettings.THINKING_DEFAULT to InsertionAnimationSettings.THINKING_DEFAULT
            SpriteState.OFFLINE -> ReadyAnimationSettings.OFFLINE_DEFAULT to InsertionAnimationSettings.OFFLINE_DEFAULT
            SpriteState.ERROR -> ReadyAnimationSettings.ERROR_DEFAULT to InsertionAnimationSettings.ERROR_DEFAULT
        }

    private fun insertionDefaultsForState(
        state: SpriteState,
        animationKey: String?,
    ): InsertionAnimationSettings =
        if (state == SpriteState.ERROR) {
            val normalizedKey = normalizeErrorKey(animationKey)
            defaultErrorAnimationSettingsForKey(normalizedKey).second
        } else {
            val resolvedKey = animationKey?.takeIf { it.isNotBlank() } ?: defaultKeyForState(state)
            defaultAnimationSettingsForStateAndKey(state, resolvedKey).second
        }

    private fun shouldRepairLegacyPerStateConfig(
        state: SpriteState,
        config: PerStateAnimationConfig,
    ): Boolean {
        if (config.animationKey != defaultKeyForState(state)) return false
        if (config.baseFrames != ReadyAnimationSettings.DEFAULT.frameSequence) return false
        if (config.baseIntervalMs != ReadyAnimationSettings.DEFAULT.intervalMs) return false
        val insertion = config.insertion
        val defaultInsertion = InsertionAnimationSettings.DEFAULT
        if (insertion.enabled != defaultInsertion.enabled) return false
        if (insertion.intervalMs != defaultInsertion.intervalMs) return false
        if (insertion.everyNLoops != defaultInsertion.everyNLoops) return false
        if (insertion.probabilityPercent != defaultInsertion.probabilityPercent) return false
        if (insertion.cooldownLoops != defaultInsertion.cooldownLoops) return false
        if (insertion.exclusive != defaultInsertion.exclusive) return false
        val defaultPatterns = defaultInsertion.patterns.take(2).mapNotNull { pattern ->
            val intervalMs = pattern.intervalMs ?: return@mapNotNull null
            InsertionPatternConfig(
                frames = pattern.frameSequence,
                weight = pattern.weight,
                intervalMs = intervalMs,
            )
        }
        return insertion.patterns == defaultPatterns
    }

    private fun legacyAnimationKeysForState(state: SpriteState): List<String> =
        when (state) {
            SpriteState.READY -> listOf(ALL_ANIMATIONS_READY_KEY, ALL_ANIMATIONS_READY_LEGACY_KEY)
            SpriteState.LISTENING -> listOf(ALL_ANIMATIONS_LISTENING_KEY)
            SpriteState.SPEAKING -> listOf(ALL_ANIMATIONS_TALKING_KEY, "Speaking")
            SpriteState.TALK_SHORT -> listOf("TalkShort")
            SpriteState.TALK_LONG -> listOf("TalkLong")
            SpriteState.TALK_CALM -> listOf("TalkCalm")
            SpriteState.IDLE -> listOf("Idle")
            SpriteState.THINKING -> listOf(ALL_ANIMATIONS_THINKING_KEY)
            SpriteState.OFFLINE -> listOf("OfflineLoop")
            SpriteState.ERROR -> listOf("ErrorLight", "ErrorHeavy")
        }

    private fun extractPerStateJsonFromAllAnimationsJson(
        allJson: String,
        state: SpriteState,
        candidateKeys: List<String> = legacyAnimationKeysForState(state),
    ): String? {
        val root = JSONObject(allJson)
        val animationsObject = root.optJSONObject(JSON_ANIMATIONS_KEY) ?: return null
        val matchedKey = candidateKeys.firstOrNull { key ->
            animationsObject.has(key)
        } ?: return null
        val animationObject = animationsObject.optJSONObject(matchedKey) ?: return null
        val (baseDefaults, insertionDefaults) = defaultAnimationSettingsForStateAndKey(state, matchedKey)
        val baseSettings = parseReadySettings(animationObject.optJSONObject(JSON_BASE_KEY), baseDefaults)
        val insertionSettings = parseInsertionSettings(
            animationObject.optJSONObject(JSON_INSERTION_KEY),
            insertionDefaults,
        )
        return buildPerStateAnimationJsonOrNull(
            animationKey = matchedKey,
            baseSettings = baseSettings,
            insertionSettings = insertionSettings,
        )
    }

    private fun findLegacyAnimationObjectForState(
        state: SpriteState,
        animationsObject: JSONObject,
    ): JSONObject? =
        legacyAnimationKeysForState(state).firstNotNullOfOrNull { key ->
            animationsObject.optJSONObject(key)
        }

    private fun buildPerStateAnimationJsonOrNull(
        animationKey: String,
        baseSettings: ReadyAnimationSettings,
        insertionSettings: InsertionAnimationSettings,
    ): String? {
        val normalizedInsertion = normalizeInsertionSettings(insertionSettings)
        val patterns = if (normalizedInsertion.enabled) {
            normalizedInsertion.patterns.take(2)
        } else {
            emptyList()
        }
        val insertionIntervalMs = effectiveInsertionIntervalMs(
            normalizedInsertion,
            normalizedInsertion.intervalMs ?: InsertionAnimationSettings.DEFAULT.intervalMs ?: 0,
        )
        val baseJson = JSONObject()
            .put(JSON_FRAMES_KEY, baseSettings.frameSequence.toJsonArray())
            .put(JSON_INTERVAL_MS_KEY, baseSettings.intervalMs)
        val insertionJson = JSONObject().apply {
            put(JSON_ENABLED_KEY, normalizedInsertion.enabled)
            put(
                JSON_PATTERNS_KEY,
                if (normalizedInsertion.enabled) {
                    JSONArray().also { array ->
                        patterns.forEach { pattern ->
                            val intervalMs = pattern.intervalMs ?: insertionIntervalMs
                            array.put(
                                JSONObject().apply {
                                    put(JSON_FRAMES_KEY, pattern.frameSequence.toJsonArray())
                                    put(JSON_WEIGHT_KEY, pattern.weight)
                                    put(JSON_PATTERN_INTERVAL_MS_KEY, intervalMs)
                                }
                            )
                        }
                    }
                } else {
                    JSONArray()
                }
            )
            // 無効時は intervalMs を保存しない（per-state JSONを最小化する）
            if (normalizedInsertion.enabled && normalizedInsertion.intervalMs != null) {
                put(JSON_INTERVAL_MS_KEY, normalizedInsertion.intervalMs)
            }
            put(JSON_EVERY_N_LOOPS_KEY, normalizedInsertion.everyNLoops)
            put(JSON_PROBABILITY_PERCENT_KEY, normalizedInsertion.probabilityPercent)
            put(JSON_COOLDOWN_LOOPS_KEY, normalizedInsertion.cooldownLoops)
            put(JSON_EXCLUSIVE_KEY, normalizedInsertion.exclusive)
        }
        val metaJson = JSONObject()
            .put(META_DEFAULT_VERSION_KEY, CURRENT_DEFAULT_VERSION)
            .put(META_USER_MODIFIED_KEY, false)
        return JSONObject()
            .put(JSON_ANIMATION_KEY, animationKey)
            .put(JSON_BASE_KEY, baseJson)
            .put(JSON_INSERTION_KEY, insertionJson)
            .put(JSON_META_KEY, metaJson)
            .toString()
    }

    private fun normalizePerStateAnimationJsonMeta(json: String): String? = runCatching {
        val root = JSONObject(json)
        val meta = root.optJSONObject(JSON_META_KEY) ?: JSONObject().also {
            root.put(JSON_META_KEY, it)
        }
        if (!meta.has(META_DEFAULT_VERSION_KEY)) {
            // meta無しJSONはユーザー投入の可能性が高いので最新既定として扱う
            meta.put(META_DEFAULT_VERSION_KEY, CURRENT_DEFAULT_VERSION)
        }
        if (!meta.has(META_USER_MODIFIED_KEY)) {
            // meta無しJSONはユーザー改変扱いにして既定差替えを避ける
            meta.put(META_USER_MODIFIED_KEY, true)
        }
        root.toString()
    }.getOrNull()

    @VisibleForTesting
    internal suspend fun saveRawSpriteAnimationJsonForTest(state: SpriteState, json: String) {
        // テスト用にmeta無しJSONを直接保存する
        context.dataStore.edit { preferences ->
            preferences[spriteAnimationJsonPreferencesKey(state)] = json
        }
    }

    /**
     * per-state JSONのanimationKeyを上書きする（per-key legacy移行時の補正用途）。
     */
    private fun overridePerStateAnimationKey(json: String, animationKey: String): String? =
        runCatching {
            val root = JSONObject(json)
            root.put(JSON_ANIMATION_KEY, animationKey)
            root.toString()
        }.getOrNull()

    private fun parseReadySettings(
        json: JSONObject?,
        defaults: ReadyAnimationSettings = ReadyAnimationSettings.DEFAULT,
    ): ReadyAnimationSettings {
        val frames = parseFrames(json?.optJSONArray(JSON_FRAMES_KEY), defaults.frameSequence)
        val intervalMs = (json?.optInt(JSON_INTERVAL_MS_KEY, defaults.intervalMs)
            ?: defaults.intervalMs)
            .coerceIn(ReadyAnimationSettings.MIN_INTERVAL_MS, ReadyAnimationSettings.MAX_INTERVAL_MS)
        return ReadyAnimationSettings(frameSequence = frames, intervalMs = intervalMs)
    }

    private fun parseInsertionSettings(
        json: JSONObject?,
        defaults: InsertionAnimationSettings = InsertionAnimationSettings.DEFAULT,
    ): InsertionAnimationSettings {
        val enabled = json?.optBoolean(JSON_ENABLED_KEY, defaults.enabled)
            ?: defaults.enabled
        val patterns = if (enabled) {
            parseInsertionPatterns(json, defaults.patterns)
        } else {
            emptyList()
        }
        val intervalMs = when {
            !enabled -> null
            json?.has(JSON_INTERVAL_MS_KEY) == true ->
                json.getInt(JSON_INTERVAL_MS_KEY)
                    .coerceIn(InsertionAnimationSettings.MIN_INTERVAL_MS, InsertionAnimationSettings.MAX_INTERVAL_MS)
            else -> defaults.intervalMs?.coerceIn(
                InsertionAnimationSettings.MIN_INTERVAL_MS,
                InsertionAnimationSettings.MAX_INTERVAL_MS,
            )
        }
        val everyNLoops = if (enabled) {
            (json?.optInt(JSON_EVERY_N_LOOPS_KEY, defaults.everyNLoops)
                ?: defaults.everyNLoops)
                .coerceAtLeast(InsertionAnimationSettings.MIN_EVERY_N_LOOPS)
        } else {
            0
        }
        val probabilityPercent = if (enabled) {
            (json?.optInt(
                JSON_PROBABILITY_PERCENT_KEY,
                defaults.probabilityPercent
            ) ?: defaults.probabilityPercent)
                .coerceIn(
                    InsertionAnimationSettings.MIN_PROBABILITY_PERCENT,
                    InsertionAnimationSettings.MAX_PROBABILITY_PERCENT
                )
        } else {
            0
        }
        val cooldownLoops = if (enabled) {
            (json?.optInt(JSON_COOLDOWN_LOOPS_KEY, defaults.cooldownLoops)
                ?: defaults.cooldownLoops)
                .coerceAtLeast(InsertionAnimationSettings.MIN_COOLDOWN_LOOPS)
        } else {
            0
        }
        val exclusive = json?.optBoolean(JSON_EXCLUSIVE_KEY, defaults.exclusive)
            ?: defaults.exclusive
        return InsertionAnimationSettings(
            enabled = enabled,
            patterns = patterns,
            intervalMs = intervalMs,
            everyNLoops = everyNLoops,
            probabilityPercent = probabilityPercent,
            cooldownLoops = cooldownLoops,
            exclusive = exclusive,
        )
    }

    private fun normalizeReadySettings(
        settings: ReadyAnimationSettings,
        defaults: ReadyAnimationSettings,
    ): ReadyAnimationSettings =
        ReadyAnimationSettings(
            frameSequence = settings.frameSequence
                .filter { it in 0 until defaultSpriteSheetConfig.frameCount }
                .ifEmpty { defaults.frameSequence },
            intervalMs = settings.intervalMs.coerceIn(
                ReadyAnimationSettings.MIN_INTERVAL_MS,
                ReadyAnimationSettings.MAX_INTERVAL_MS
            ),
        )

    private fun normalizeInsertionSettings(settings: InsertionAnimationSettings): InsertionAnimationSettings =
        run {
            val normalizedPatterns = if (settings.enabled) {
                normalizeInsertionPatterns(settings.patterns)
            } else {
                emptyList()
            }
            val normalizedIntervalMs = settings.intervalMs?.coerceIn(
                InsertionAnimationSettings.MIN_INTERVAL_MS,
                InsertionAnimationSettings.MAX_INTERVAL_MS
            )
            val trimmedIntervalMs = if (settings.enabled) {
                val patternIntervalMs = normalizedPatterns.firstOrNull()?.intervalMs
                if (patternIntervalMs != null && patternIntervalMs == normalizedIntervalMs) {
                    null
                } else {
                    normalizedIntervalMs
                }
            } else {
                null
            }
            InsertionAnimationSettings(
                enabled = settings.enabled,
                patterns = normalizedPatterns,
                intervalMs = trimmedIntervalMs,
                everyNLoops = if (settings.enabled) {
                    settings.everyNLoops.coerceAtLeast(InsertionAnimationSettings.MIN_EVERY_N_LOOPS)
                } else {
                    0
                },
                probabilityPercent = if (settings.enabled) {
                    settings.probabilityPercent.coerceIn(
                        InsertionAnimationSettings.MIN_PROBABILITY_PERCENT,
                        InsertionAnimationSettings.MAX_PROBABILITY_PERCENT
                    )
                } else {
                    0
                },
                cooldownLoops = if (settings.enabled) {
                    settings.cooldownLoops.coerceAtLeast(InsertionAnimationSettings.MIN_COOLDOWN_LOOPS)
                } else {
                    0
                },
                exclusive = settings.exclusive,
            )
        }

    private fun parseInsertionPatterns(
        json: JSONObject?,
        defaultPatterns: List<InsertionPattern>,
    ): List<InsertionPattern> {
        val patternsArray = json?.optJSONArray(JSON_PATTERNS_KEY)
        if (patternsArray != null) {
            val parsedPatterns = buildList {
                for (index in 0 until patternsArray.length()) {
                    val patternObject = patternsArray.optJSONObject(index) ?: continue
                    val frames = parsePatternFrames(patternObject.optJSONArray(JSON_FRAMES_KEY))
                    val weight = patternObject.optInt(JSON_WEIGHT_KEY, 1).coerceAtLeast(0)
                    val intervalMs = if (patternObject.has(JSON_PATTERN_INTERVAL_MS_KEY)) {
                        patternObject.optInt(JSON_PATTERN_INTERVAL_MS_KEY, PATTERN_INTERVAL_UNSET)
                            .takeIf { value -> value >= 0 }
                            ?.coerceIn(0, InsertionAnimationSettings.MAX_INTERVAL_MS)
                    } else {
                        null
                    }
                    if (frames.isNotEmpty()) {
                        add(
                            InsertionPattern(
                                frameSequence = frames,
                                weight = weight,
                                intervalMs = intervalMs,
                            )
                        )
                    }
                }
            }
            return parsedPatterns
        }
        val legacyFrames = json?.optJSONArray(JSON_FRAMES_KEY)?.let { array ->
            parseFrames(array, defaultPatterns.firstOrNull()?.frameSequence ?: emptyList())
        } ?: defaultPatterns.firstOrNull()?.frameSequence.orEmpty()
        return listOf(InsertionPattern(frameSequence = legacyFrames, weight = 1))
    }

    private fun parsePatternFrames(array: JSONArray?): List<Int> {
        if (array == null) return emptyList()
        return buildList {
            for (index in 0 until array.length()) {
                val value = array.optInt(index, -1)
                if (value in 0 until defaultSpriteSheetConfig.frameCount) {
                    add(value)
                }
            }
        }
    }

    private fun parseInsertionPatternsFromText(
        text: String?,
        fallback: List<InsertionPattern>,
    ): List<InsertionPattern> {
        if (text.isNullOrBlank()) return fallback
        val rawPatterns = text
            .replace("｜", "|")
            .split("|")
            .map { token -> token.trim() }
            .filter { token -> token.isNotEmpty() }
        if (rawPatterns.isEmpty()) return fallback
        val parsed = rawPatterns.mapNotNull { patternText ->
            val (framesText, weightText) = patternText.split(":", limit = 2).let { parts ->
                parts.firstOrNull().orEmpty() to parts.getOrNull(1)
            }
            val frames = framesText
                .split(",")
                .mapNotNull { value -> value.trim().toIntOrNull() }
                .filter { it in 0 until defaultSpriteSheetConfig.frameCount }
            val weight = weightText?.trim()?.toIntOrNull()?.coerceAtLeast(0) ?: 1
            if (frames.isEmpty()) null else InsertionPattern(frameSequence = frames, weight = weight)
        }
        return parsed.ifEmpty { fallback }
    }

    private fun normalizeInsertionPatterns(patterns: List<InsertionPattern>): List<InsertionPattern> {
        if (patterns.isEmpty()) return emptyList()
        return patterns.mapNotNull { pattern ->
            val frames = pattern.frameSequence.filter { it in 0 until defaultSpriteSheetConfig.frameCount }
            val weight = pattern.weight.coerceAtLeast(0)
            val intervalMs = pattern.intervalMs
                ?.takeIf { value -> value >= 0 }
                ?.coerceIn(0, InsertionAnimationSettings.MAX_INTERVAL_MS)
            if (frames.isEmpty()) {
                null
            } else {
                InsertionPattern(
                    frameSequence = frames,
                    weight = weight,
                    intervalMs = intervalMs,
                )
            }
        }
    }

    private fun parseFrames(array: JSONArray?, defaultSequence: List<Int>): List<Int> {
        if (array == null) return defaultSequence
        val frames = buildList {
            for (index in 0 until array.length()) {
                val value = array.optInt(index, -1)
                if (value in 0 until defaultSpriteSheetConfig.frameCount) {
                    add(value)
                }
            }
        }
        return frames.ifEmpty { defaultSequence }
    }

    private fun parsePerStateFrames(array: JSONArray): List<Int> {
        if (array.length() == 0) error("frames is empty")
        return buildList {
            for (index in 0 until array.length()) {
                val value = array.getInt(index)
                if (value !in 0 until defaultSpriteSheetConfig.frameCount) {
                    error("frames out of range: $value")
                }
                add(value)
            }
        }
    }

    private fun parsePerStatePatterns(
        array: JSONArray?,
        fallbackIntervalMs: Int,
    ): List<InsertionPatternConfig> {
        if (array == null) return emptyList()
        val limit = minOf(array.length(), 2)
        return buildList {
            for (index in 0 until limit) {
                val patternObject = array.optJSONObject(index) ?: error("pattern is missing")
                val framesArray = patternObject.optJSONArray(JSON_FRAMES_KEY)
                    ?: error("pattern.frames is missing")
                val frames = buildList {
                    if (framesArray.length() == 0) error("pattern.frames is empty")
                    for (frameIndex in 0 until framesArray.length()) {
                        val value = framesArray.getInt(frameIndex)
                        if (value !in 0 until defaultSpriteSheetConfig.frameCount) {
                            error("pattern.frames out of range: $value")
                        }
                        add(value)
                    }
                }
                val weight = patternObject.optInt(JSON_WEIGHT_KEY, 1).coerceAtLeast(0)
                val intervalMs = if (patternObject.has(JSON_PATTERN_INTERVAL_MS_KEY)) {
                    patternObject.getInt(JSON_PATTERN_INTERVAL_MS_KEY)
                } else {
                    fallbackIntervalMs
                }
                add(
                    InsertionPatternConfig(
                        frames = frames,
                        weight = weight,
                        intervalMs = intervalMs,
                    )
                )
            }
        }
    }

    private fun ReadyAnimationSettings.toJsonObject(): JSONObject =
        JSONObject()
            .put(JSON_FRAMES_KEY, frameSequence.toJsonArray())
            .put(JSON_INTERVAL_MS_KEY, intervalMs)

    private fun InsertionAnimationSettings.toJsonObject(): JSONObject =
        normalizeInsertionSettings(this).let { normalized ->
            val effectiveIntervalMs = effectiveInsertionIntervalMs(
                normalized,
                normalized.intervalMs ?: InsertionAnimationSettings.DEFAULT.intervalMs ?: 0,
            )
            JSONObject().apply {
                put(JSON_ENABLED_KEY, normalized.enabled)
                put(
                    JSON_PATTERNS_KEY,
                    if (normalized.enabled) {
                        normalized.patterns.toPatternsJsonArray(effectiveIntervalMs)
                    } else {
                        JSONArray()
                    }
                )
            // 無効時は intervalMs を保存しない（JSONを最小化する）
                if (normalized.enabled && normalized.intervalMs != null) {
                    put(JSON_INTERVAL_MS_KEY, normalized.intervalMs)
                }
                put(JSON_EVERY_N_LOOPS_KEY, normalized.everyNLoops)
                put(JSON_PROBABILITY_PERCENT_KEY, normalized.probabilityPercent)
                put(JSON_COOLDOWN_LOOPS_KEY, normalized.cooldownLoops)
                put(JSON_EXCLUSIVE_KEY, normalized.exclusive)
            }
        }

    private fun List<InsertionPattern>.toPatternsJsonArray(fallbackIntervalMs: Int): JSONArray =
        JSONArray().also { array ->
            forEach { pattern ->
                val intervalMs = pattern.intervalMs ?: fallbackIntervalMs
                val patternObject = JSONObject()
                    .put(JSON_FRAMES_KEY, pattern.frameSequence.toJsonArray())
                    .put(JSON_WEIGHT_KEY, pattern.weight)
                    .put(JSON_PATTERN_INTERVAL_MS_KEY, intervalMs)
                array.put(patternObject)
            }
        }

    private fun List<Int>.toJsonArray(): JSONArray =
        JSONArray().also { array -> forEach { array.put(it) } }

    private fun List<InsertionPattern>.toStorageText(): String =
        joinToString(separator = " | ") { pattern ->
            "${pattern.frameSequence.joinToString(separator = ",")}:${pattern.weight}"
        }

    private fun applyPatternIntervals(
        patterns: List<InsertionPattern>,
        intervals: List<Int?>,
    ): List<InsertionPattern> =
        patterns.mapIndexed { index, pattern ->
            val intervalMs = intervals.getOrNull(index)
            val resolvedIntervalMs = pattern.intervalMs ?: intervalMs
            if (resolvedIntervalMs == null) {
                pattern
            } else {
                pattern.copy(intervalMs = resolvedIntervalMs)
            }
        }

    private fun resolveStoredPatternInterval(rawValue: Int?): Int? {
        if (rawValue == null || rawValue == PATTERN_INTERVAL_UNSET) return null
        if (rawValue < 0) return null
        return rawValue.coerceIn(0, InsertionAnimationSettings.MAX_INTERVAL_MS)
    }

    private fun patternIntervalToStorageValue(intervalMs: Int?): Int =
        intervalMs?.coerceIn(0, InsertionAnimationSettings.MAX_INTERVAL_MS) ?: PATTERN_INTERVAL_UNSET

    private fun formatPatternsForLog(patterns: List<InsertionPattern>): String =
        patterns.mapIndexed { index, pattern ->
            "index=$index frames=${pattern.frameSequence} weight=${pattern.weight} interval=${pattern.intervalMs}"
        }.joinToString(separator = ", ")

    fun currentDefaultAnimationVersion(): Int = CURRENT_DEFAULT_VERSION

    // state別キーのマッピングはここで一元化する
    private fun selectedKeyPreferencesKey(state: SpriteState) = when (state) {
        SpriteState.READY -> selectedKeyReadyKey
        SpriteState.LISTENING -> selectedKeyListeningKey
        SpriteState.IDLE -> selectedKeyIdleKey
        SpriteState.SPEAKING -> selectedKeySpeakingKey
        SpriteState.TALK_SHORT -> selectedKeyTalkShortKey
        SpriteState.TALK_LONG -> selectedKeyTalkLongKey
        SpriteState.TALK_CALM -> selectedKeyTalkCalmKey
        SpriteState.THINKING -> selectedKeyThinkingKey
        SpriteState.ERROR -> selectedKeyErrorKey
        SpriteState.OFFLINE -> selectedKeyOfflineKey
    }

    private fun spriteAnimationJsonPreferencesKey(state: SpriteState) = when (state) {
        SpriteState.READY -> spriteAnimationJsonReadyKey
        SpriteState.LISTENING -> spriteAnimationJsonListeningKey
        SpriteState.IDLE -> spriteAnimationJsonIdleKey
        SpriteState.SPEAKING -> spriteAnimationJsonSpeakingKey
        SpriteState.TALK_SHORT -> spriteAnimationJsonTalkShortKey
        SpriteState.TALK_LONG -> spriteAnimationJsonTalkLongKey
        SpriteState.TALK_CALM -> spriteAnimationJsonTalkCalmKey
        SpriteState.THINKING -> spriteAnimationJsonThinkingKey
        SpriteState.ERROR -> spriteAnimationJsonErrorKey
        SpriteState.OFFLINE -> spriteAnimationJsonOfflineKey
    }

    private fun resolveValidLocalBaseModelPathOrNull(
        displayName: String?,
        filePath: String?,
    ): String? {
        if (displayName.isNullOrBlank() || filePath.isNullOrBlank()) return null
        if (!displayName.endsWith(".litertlm", ignoreCase = true)) return null
        return runCatching {
            val modelFile = File(filePath)
            if (
                modelFile.isFile &&
                modelFile.length() > 0L &&
                modelFile.name.endsWith(".litertlm", ignoreCase = true)
            ) {
                modelFile.absolutePath
            } else {
                null
            }
        }.getOrNull()
    }

    private companion object {
        const val CURRENT_DEFAULT_VERSION = 4
        const val ALL_ANIMATIONS_JSON_VERSION = 1
        const val ALL_ANIMATIONS_READY_KEY = "Ready"
        const val ALL_ANIMATIONS_TALKING_KEY = "Talking"
        const val ALL_ANIMATIONS_THINKING_KEY = "Thinking"
        private const val ALL_ANIMATIONS_LISTENING_KEY = "Listening"
        const val ALL_ANIMATIONS_READY_LEGACY_KEY = "ReadyBlink"
        const val JSON_VERSION_KEY = "version"
        const val JSON_ANIMATIONS_KEY = "animations"
        const val JSON_ANIMATION_KEY = "animationKey"
        const val JSON_BASE_KEY = "base"
        const val JSON_INSERTION_KEY = "insertion"
        const val JSON_META_KEY = "meta"
        const val META_DEFAULT_VERSION_KEY = "defaultVersion"
        const val META_USER_MODIFIED_KEY = "userModified"
        const val JSON_ENABLED_KEY = "enabled"
        const val JSON_PATTERNS_KEY = "patterns"
        const val JSON_FRAMES_KEY = "frames"
        const val JSON_WEIGHT_KEY = "weight"
        const val JSON_INTERVAL_MS_KEY = "intervalMs"
        const val JSON_PATTERN_INTERVAL_MS_KEY = "intervalMs"
        const val JSON_EVERY_N_LOOPS_KEY = "everyNLoops"
        const val JSON_PROBABILITY_PERCENT_KEY = "probabilityPercent"
        const val JSON_COOLDOWN_LOOPS_KEY = "cooldownLoops"
        const val JSON_EXCLUSIVE_KEY = "exclusive"
        const val PATTERN_INTERVAL_UNSET = -1
    }
}

/**
 * TODO: ランタイムの挿入判定に統合する。
 * この関数は設定値に基づき「挿入を試行してよいか」を返す。
 */
fun InsertionAnimationSettings.shouldAttemptInsertion(
    loopCount: Int,
    lastInsertionLoop: Int?,
    random: Random = Random(System.currentTimeMillis()),
): Boolean {
    if (!enabled) return false
    val hasCooldown = cooldownLoops > 0 && lastInsertionLoop != null
    if (hasCooldown && (loopCount - lastInsertionLoop) < cooldownLoops) return false
    if (everyNLoops <= 0) return false
    if (loopCount % everyNLoops != 0) return false
    if (probabilityPercent == 0) return false
    if (probabilityPercent == 100) return true
    val roll = random.nextInt(100) // roll は 0..99
    if (roll >= probabilityPercent) return false
    return true
}

internal class LiveReplyPreparationPreference(context: Context) {
    private val store = context.applicationContext.dataStore
    private val key = booleanPreferencesKey("live_reply_preparation")

    val enabled: Flow<Boolean> = store.data.map { it[key] ?: false }.distinctUntilChanged()

    suspend fun setEnabled(value: Boolean) {
        store.edit { it[key] = value }
    }
}

internal class LiveHaasAsrPreference(context: Context) {
    private val appContext = context.applicationContext
    private val store = appContext.dataStore
    private val key = booleanPreferencesKey("live_haas_asr_enabled")

    val enabled: Flow<Boolean> = store.data.map { it[key] ?: LamiHaasAsr.enabledByDefault(appContext) }.distinctUntilChanged()

    suspend fun setEnabled(value: Boolean) {
        store.edit { it[key] = value }
    }
}

internal class LiveTurnComparisonPreferences(context: Context) {
    private val store = context.applicationContext.dataStore
    private val key = booleanPreferencesKey("live_turn_comparison")
    private val waitingKey = booleanPreferencesKey("live_smart_turn_waiting")
    private val earlyEndKey = booleanPreferencesKey("live_smart_turn_early_end")

    val enabled: Flow<Boolean> = store.data.map { it[key] ?: false }.distinctUntilChanged()
    val smartTurnWaiting: Flow<Boolean> = store.data.map { it[waitingKey] ?: true }.distinctUntilChanged()
    val smartTurnEarlyEnd: Flow<Boolean> = store.data.map { it[earlyEndKey] ?: false }.distinctUntilChanged()

    suspend fun setEnabled(value: Boolean) {
        store.edit { it[key] = value }
    }

    suspend fun setSmartTurnWaiting(value: Boolean) {
        store.edit { it[waitingKey] = value }
    }

    suspend fun setSmartTurnEarlyEnd(value: Boolean) {
        store.edit { it[earlyEndKey] = value }
    }
}
