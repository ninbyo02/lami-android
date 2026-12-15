package io.github.ninbyo02.lami.ui.screens.settings

import androidx.room.withTransaction
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.util.normalizeServerBaseUrl
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import kotlinx.coroutines.flow.first

internal suspend fun migrateLegacyCodexConnection(db: AppDatabase, settings: SettingsPreferences) {
    if (settings.remoteProviderFlow.first() != RemoteProvider.CODEX) return
    val codex = settings.codexExecutionSettingsFlow.first()
    val strata = settings.strataConnectionSettingsFlow.first()
    val servers = db.baseUrlDao().getAll()
    val bridgeUrl = codex.connection.baseUrl.trimEnd('/')
    val active = servers.singleOrNull { it.isActive }
        ?.takeIf { it.url.trimEnd('/') != bridgeUrl && normalizeServerBaseUrl(it.url) != null }
    val existing = active ?: servers.firstOrNull { strata.matches(it.url) && it.url.trimEnd('/') != bridgeUrl }
        ?: servers.firstOrNull { it.url.trimEnd('/') != bridgeUrl && ":13305" in it.url }
        ?: servers.firstOrNull { it.url.trimEnd('/') != bridgeUrl && ":11434" in it.url }
    val target = existing ?: strata.baseUrl.takeIf { it.isNotBlank() && it.trimEnd('/') != bridgeUrl }
        ?.let { BaseUrl(url = it) }
    db.withTransaction {
        if (existing == null && target != null) {
            db.baseUrlDao().insert(target)
        }
        // Retire only the old execution endpoint; keep inference servers and their model choices.
        servers.filter { it.url.trimEnd('/') == bridgeUrl }.forEach {
            db.baseUrlDao().deleteById(it.id)
            db.modelPreferenceDao().deleteByBaseUrl(it.url)
        }
    }
    settings.saveRemoteProvider(when {
        target == null -> RemoteProvider.OLLAMA
        strata.matches(target.url) -> RemoteProvider.STRATA
        ":11434" in target.url -> RemoteProvider.OLLAMA
        else -> RemoteProvider.LEMONADE
    })
    settings.saveCodexEnabled(active != null && codex.isConfigured)
}
