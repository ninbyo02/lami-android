package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.content.SharedPreferences
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.RemoteVideoProbeFailure
import io.github.ninbyo02.lami.viewmodels.RemoteVideoProbeResult
import io.github.ninbyo02.lami.viewmodels.RemoteVideoSupport
import io.github.ninbyo02.lami.viewmodels.ToolProbeResult
import io.github.ninbyo02.lami.viewmodels.remoteToolProbeUrl
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

internal enum class ModelCheckFeature(val label: String) {
    IMAGE("画像"), VIDEO("動画の映像"), VIDEO_AUDIO("動画の音声トラック"), TOOLS("関数呼び出し"),
}

internal enum class ModelCheckOutcome(val label: String) {
    PASSED("成功"), FAILED("失敗"), UNSUPPORTED("利用不可"),
}

internal data class ModelCheckSubject(
    val modelId: String,
    val displayName: String,
    val environment: String,
    val configurationKey: String?,
    val provider: RemoteProvider? = null,
    val endpoint: String? = null,
) {
    val key: String get() = historyHash(listOf(provider?.storageValue ?: "local", endpoint.orEmpty(), modelId).joinToString("\u0000"))

    companion object {
        fun remote(provider: RemoteProvider, endpoint: String, model: String, configuration: String?): ModelCheckSubject {
            val url = endpoint.toHttpUrlOrNull()
            return ModelCheckSubject(model, model, listOfNotNull(provider.displayName, url?.let { "${it.host}:${it.port}" })
                .joinToString(" · "), configuration, provider, endpoint.trimEnd('/'))
        }

        fun local(path: String, name: String, environment: String, configuration: String? = null) =
            ModelCheckSubject(path, name, environment, configuration)
    }
}

internal data class ModelCheckHistoryEntry(
    val id: String = UUID.randomUUID().toString(),
    val feature: ModelCheckFeature,
    val outcome: ModelCheckOutcome,
    val checkedAtMs: Long? = System.currentTimeMillis(),
    val detail: String? = null,
    val resultCode: String? = null,
    val configurationKey: String? = null,
    val environment: String = "",
    val source: String = "アプリ内チェック",
)

/** A separate journal: old verification badges keep their existing validity rules. */
internal class ModelCheckHistoryStore(context: Context) {
    private val context = context.applicationContext
    private val preferences = this.context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun read(subject: ModelCheckSubject): List<ModelCheckHistoryEntry> = synchronized(lock) {
        migrate(subject)
        decode(preferences.getString(subject.key, null))
    }

    fun record(subject: ModelCheckSubject, entry: ModelCheckHistoryEntry): Boolean = synchronized(lock) {
        migrate(subject)
        val entries = decode(preferences.getString(subject.key, null))
        // Explicit IDs make imports repeatable without inflating success counts.
        if (entries.any { it.id == entry.id }) return@synchronized true
        write(subject, entries + entry.copy(
            configurationKey = entry.configurationKey ?: subject.configurationKey,
            environment = entry.environment.ifBlank { subject.environment },
            detail = entry.detail?.take(1_000),
            source = entry.source.take(100),
        ))
    }

    fun seedLegacy(subject: ModelCheckSubject, feature: ModelCheckFeature, outcome: ModelCheckOutcome,
                   legacyKey: String, resultCode: String? = null, detail: String? = null) = synchronized(lock) {
        if (read(subject).any { it.feature == feature && it.configurationKey == subject.configurationKey }) return@synchronized true
        record(subject, ModelCheckHistoryEntry(id = "legacy:${historyHash(legacyKey)}", feature = feature,
            outcome = outcome, checkedAtMs = null, detail = detail, resultCode = resultCode,
            source = "旧バージョンの記録"))
    }

    fun observe(subject: ModelCheckSubject): Flow<List<ModelCheckHistoryEntry>> = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == subject.key) trySend(Unit)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().map { read(subject) }.flowOn(Dispatchers.IO)

    private fun migrate(subject: ModelCheckSubject) {
        val marker = "${subject.key}:legacy-imported"
        if (preferences.getBoolean(marker, false)) return
        val entries = decode(preferences.getString(subject.key, null)).toMutableList()
        val provider = subject.provider
        if (provider != null) {
            val old = context.getSharedPreferences("remote_video_configuration_verification", Context.MODE_PRIVATE)
            for ((key, value) in old.all) {
                val fields = key.split('\n')
                if (fields.size !in 4..5 || fields[0] != provider.storageValue || fields[2] != subject.modelId ||
                    remoteToolProbeUrl(provider, fields[1])?.toString()?.trimEnd('/') != subject.endpoint) continue
                val stored = (value as? String)?.split('\n', limit = 2) ?: continue
                val timestamp = stored.firstOrNull()?.toLongOrNull()?.takeIf { it > 0 } ?: continue
                val status = stored.getOrNull(1) ?: continue
                val audio = ":audio-v1:" in fields[3]
                val feature = if (audio) ModelCheckFeature.VIDEO_AUDIO else ModelCheckFeature.VIDEO
                val outcome = when {
                    fields.last() == "last_failure" -> ModelCheckOutcome.FAILED
                    status == "supported" -> ModelCheckOutcome.PASSED
                    status == "unsupported" -> ModelCheckOutcome.UNSUPPORTED
                    else -> continue
                }
                val failure = status.substringBefore(':').let { name -> RemoteVideoProbeFailure.entries.firstOrNull { it.name == name } }
                if (failure == RemoteVideoProbeFailure.DEFERRED) continue
                val detail = if (failure == null) null else RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE,
                    failure, status.substringAfter(':', "").toIntOrNull()).failureMessage(audio)
                entries += ModelCheckHistoryEntry(id = "legacy:${historyHash(key + "\u0000" + status)}", feature = feature,
                    outcome = outcome, checkedAtMs = timestamp, detail = detail, resultCode = status,
                    configurationKey = fields[3].substringBefore(":audio-v1:"), environment = subject.environment,
                    source = "旧バージョンの記録")
            }
            val toolKey = ModelToolCheckConfiguration(listOf(provider.storageValue, requireNotNull(subject.endpoint),
                subject.modelId, subject.configurationKey.orEmpty())).storageKey()
            val previous = context.getSharedPreferences("model_tool_checks", Context.MODE_PRIVATE).getString(toolKey, null)
            ToolProbeResult.entries.firstOrNull { it.name == previous }?.let { result ->
                entries += ModelCheckHistoryEntry(id = "legacy-tool:$toolKey", feature = ModelCheckFeature.TOOLS,
                    outcome = result.historyOutcome(), checkedAtMs = null, detail = result.failureMessage(), resultCode = result.name,
                    configurationKey = subject.configurationKey, environment = subject.environment, source = "旧バージョンの記録")
            }
        }
        write(subject, entries, marker)
    }

    private fun write(subject: ModelCheckSubject, entries: List<ModelCheckHistoryEntry>, migrationMarker: String? = null): Boolean {
        val retained = entries.distinctBy { it.id }.groupBy { it.feature }.values.flatMap { group ->
            group.sortedBy { it.checkedAtMs ?: 0L }.takeLast(MAX_PER_FEATURE)
        }.sortedBy { it.checkedAtMs ?: 0L }
        val json = JSONArray()
        retained.forEach { entry ->
            json.put(JSONObject().put("id", entry.id).put("feature", entry.feature.name).put("outcome", entry.outcome.name)
                .put("checkedAtMs", entry.checkedAtMs ?: JSONObject.NULL).put("detail", entry.detail ?: JSONObject.NULL)
                .put("resultCode", entry.resultCode ?: JSONObject.NULL).put("configurationKey", entry.configurationKey ?: JSONObject.NULL)
                .put("environment", entry.environment).put("source", entry.source))
        }
        val editor = preferences.edit().putString(subject.key, json.toString())
        migrationMarker?.let { editor.putBoolean(it, true) }
        return editor.commit()
    }

    private fun decode(value: String?): List<ModelCheckHistoryEntry> {
        val json = runCatching { JSONArray(value ?: "[]") }.getOrNull() ?: return emptyList()
        return (0 until json.length()).mapNotNull { index -> runCatching {
            val row = json.getJSONObject(index)
            ModelCheckHistoryEntry(id = row.getString("id"), feature = ModelCheckFeature.valueOf(row.getString("feature")),
                outcome = ModelCheckOutcome.valueOf(row.getString("outcome")),
                checkedAtMs = (row.opt("checkedAtMs") as? Number)?.toLong()?.takeIf { it > 0 },
                detail = row.opt("detail") as? String, resultCode = row.opt("resultCode") as? String,
                configurationKey = row.opt("configurationKey") as? String,
                environment = row.optString("environment"), source = row.optString("source", "アプリ内チェック"))
        }.getOrNull() }
    }

    companion object {
        const val PREFERENCES = "model_check_history_v1"
        const val MAX_PER_FEATURE = 50
        private val lock = Any()
    }
}

private fun historyHash(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun ToolProbeResult.historyOutcome(): ModelCheckOutcome = when (this) {
    ToolProbeResult.VERIFIED -> ModelCheckOutcome.PASSED
    ToolProbeResult.NOT_SUPPORTED -> ModelCheckOutcome.UNSUPPORTED
    else -> ModelCheckOutcome.FAILED
}

internal fun ToolProbeResult.failureMessage(): String? = when (this) {
    ToolProbeResult.VERIFIED -> null
    ToolProbeResult.NOT_SUPPORTED -> "この実行環境で関数呼び出しを利用できません。"
    ToolProbeResult.NO_CALL -> "モデルから関数の呼び出しが返りませんでした。"
    ToolProbeResult.INVALID_CALL -> "関数名または引数がテストの指定と一致しませんでした。"
    ToolProbeResult.RESULT_NOT_USED -> "モデルが関数の戻り値を回答に使えませんでした。"
    ToolProbeResult.TIMEOUT -> "確認がタイムアウトしました。"
    ToolProbeResult.ERROR -> "モデルの応答を取得できませんでした。"
}

internal fun ModelToolCheckConfiguration.historySubject(storageKey: String, displayName: String? = null): ModelCheckSubject =
    if (modelFile != null) ModelCheckSubject.local(modelFile.absolutePath, displayName ?: modelFile.name,
        (identity + listOfNotNull(liteRtBackend?.name)).joinToString(" · "), storageKey)
    else ModelCheckSubject.remote(RemoteProvider.fromStorage(identity[0]), identity[1], identity[2], identity.getOrNull(3))
