package io.github.ninbyo02.lami.ui.screens.settings

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import io.github.ninbyo02.lami.geniex.ComputeTarget
import io.github.ninbyo02.lami.geniex.GENIEX_NPU_COMPATIBILITY_REVISION
import io.github.ninbyo02.lami.geniex.GgufModelPolicy
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Upgrade cached compatibility flags for GGUFs imported before K-quant support was enabled. */
internal class GenieXNpuCompatibilityMigration(context: Context) : DataMigration<Preferences> {
    private val modelRoot = context.filesDir.resolve("local_models/geniex").canonicalFile
    private val modelsKey = stringPreferencesKey("geniex_models")
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val models = readModels(currentData) ?: return false
        return models.keys().asSequence().any { path ->
            models.optJSONObject(path)?.needsCompatibilityRefresh() == true
        }
    }

    private fun readModels(data: Preferences): JSONObject? =
        data[modelsKey]?.let { runCatching { JSONObject(it) }.getOrNull() }

    private fun JSONObject.needsCompatibilityRefresh(): Boolean =
        optInt("npuCompatibilityRevision") < GENIEX_NPU_COMPATIBILITY_REVISION

    override suspend fun migrate(currentData: Preferences): Preferences = withContext(Dispatchers.IO) {
        val result = currentData.toMutablePreferences()
        val models = readModels(currentData)
        if (models != null) {
            var changed = false
            for (path in models.keys()) {
                ensureActive()
                val entry = models.optJSONObject(path) ?: continue
                if (!entry.needsCompatibilityRefresh()) continue
                if (!entry.optBoolean("canRequestNpu")) {
                    val compatible = runCatching {
                        val file = File(path).canonicalFile
                        file.toPath().startsWith(modelRoot.toPath()) && file.isFile &&
                            GgufModelPolicy.requireUsableModel(file, ComputeTarget.CPU)
                    }.getOrElse { failure ->
                        if (failure is CancellationException) throw failure
                        false
                    }
                    entry.put("canRequestNpu", compatible)
                }
                entry.put("npuCompatibilityRevision", GENIEX_NPU_COMPATIBILITY_REVISION)
                changed = true
            }
            if (changed) result[modelsKey] = models.toString()
        }
        result
    }

    override suspend fun cleanUp() = Unit
}
