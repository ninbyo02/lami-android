package io.github.ninbyo02.lami.spaces

import android.content.Context
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

internal suspend fun resumeSpaceDeletions(context: Context, store: SpaceStore) {
    for (id in store.pendingDeletions()) {
        try {
            finishSpaceDeletion(context, store, id, store.delete(id))
        } catch (_: IOException) {
            // A later visit will retry the tombstone.
        }
    }
}

internal suspend fun finishSpaceDeletion(context: Context, store: SpaceStore, id: String, filesCleaned: Boolean): Boolean {
    val connectionsCleaned = clearSpaceConnections(context, id)
    if (!filesCleaned || !connectionsCleaned) return false
    return try {
        store.completeDeletion(id)
        true
    } catch (_: IOException) {
        false
    }
}

private suspend fun clearSpaceConnections(context: Context, id: String): Boolean = coroutineScope {
    val operations: List<suspend () -> Unit> = listOf(
        { SpaceMailRepository.get(context, SpaceMailProvider.GMAIL).disconnect(id) },
        { SpaceMailRepository.get(context, SpaceMailProvider.HOTMAIL).disconnect(id) },
        { SpaceDriveRepository.get(context).disconnect(id) },
        { SpaceTasksRepository.get(context).disconnect(id) },
        {
            if (!clearSpacePlayerStorage(context, id)) throw IOException("Could not clear the space's browser storage")
        },
    )
    operations.map { cleanup ->
        async {
            try {
                cleanup()
                true
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                false
            } catch (_: RuntimeException) {
                false
            }
        }
    }.awaitAll().all { it }
}
