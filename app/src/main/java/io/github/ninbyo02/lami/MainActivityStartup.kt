package io.github.ninbyo02.lami

import android.content.Context
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.repository.BaseUrlRepository
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.spaces.SpaceStore
import io.github.ninbyo02.lami.task.TaskRuntime
import io.github.ninbyo02.lami.task.readTaskRuntimeStatus
import io.github.ninbyo02.lami.ui.screens.settings.ServerProfiles
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.migrateLegacyCodexConnection
import io.github.ninbyo02.lami.viewmodels.OllamaViewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class MainActivityStartup(
    val settingsPreferences: SettingsPreferences,
    val serverProfiles: ServerProfiles,
    val resolvedBaseUrl: String,
    val initialChatLamiAvatarSizeDp: Int,
    val taskRuntime: TaskRuntime,
    val viewModelFactory: OllamaViewModelFactory,
)

// An Activity can be recreated while its predecessor is still initializing.
private val startupMutex = Mutex()

internal suspend fun loadMainActivityStartup(context: Context): MainActivityStartup = withContext(Dispatchers.IO) {
    startupMutex.withLock {
        val app = context.applicationContext
        val database = ChatDatabase.getDatabase(app)
        // Open and migrate the chat DB here, before ViewModel collectors start reading it.
        database.openHelper.writableDatabase
        val repository = ChatRepository(database, SpaceStore.get(app)::chatsWithDrafts)
        val appDatabase = AppDatabase.getDatabase(app)
        val modelPreferenceRepository = ModelPreferenceRepository(appDatabase.modelPreferenceDao())
        val baseUrlRepository = BaseUrlRepository(appDatabase.baseUrlDao())
        val settingsPreferences = SettingsPreferences(app)
        val serverProfiles = ServerProfiles(appDatabase)

        // The legacy migration updates both Room and DataStore. Let it finish if the
        // Activity is destroyed during the migration, before another startup begins.
        withContext(NonCancellable) {
            migrateLegacyCodexConnection(appDatabase, settingsPreferences)
        }
        serverProfiles.importLegacy(settingsPreferences.legacyServerSettings())
        val resolvedBaseUrl = withContext(NonCancellable) {
            val state = RetrofitClient.initialize(baseUrlRepository, modelPreferenceRepository)
            state.baseUrl.trimEnd('/').also(baseUrlRepository::updateActiveBaseUrl)
        }
        val selectedModel = resolvedBaseUrl.takeIf { it.isNotBlank() }
            ?.let { modelPreferenceRepository.getSelectedModel(it) }
        val avatarSize = settingsPreferences.chatLamiAvatarSizeDpFlow.first()
        val taskRuntime = TaskRuntime.get(app, database) { settingsPreferences.readTaskRuntimeStatus() }

        MainActivityStartup(
            settingsPreferences = settingsPreferences,
            serverProfiles = serverProfiles,
            resolvedBaseUrl = resolvedBaseUrl,
            initialChatLamiAvatarSizeDp = avatarSize,
            taskRuntime = taskRuntime,
            viewModelFactory = OllamaViewModelFactory(
                repository,
                modelPreferenceRepository,
                settingsPreferences,
                selectedModel,
                baseUrlRepository.activeBaseUrl,
                initialChatLamiAvatarSizeDp = avatarSize,
            ),
        )
    }
}
