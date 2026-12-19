package io.github.ninbyo02.lami.ui.components

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.RemoteException
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.ninbyo02.lami.geniex.GenieXService
import io.github.ninbyo02.lami.geniex.IGenieXService
import io.github.ninbyo02.lami.geniex.isGgufModelName
import io.github.ninbyo02.lami.local.LoadedLocalContext
import io.github.ninbyo02.lami.local.LocalLiteRtContexts
import java.io.Closeable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

internal data class LocalDeviceResources(
    val availableRamBytes: Long? = null,
    val totalRamBytes: Long? = null,
    val loadedContext: LoadedLocalContext? = null,
)

@Composable
internal fun rememberLocalDeviceResources(modelPath: String?): State<LocalDeviceResources> = key(modelPath) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    produceState(LocalDeviceResources(), context, modelPath, lifecycle) {
        value = LocalDeviceResources()
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val genieX = if (isGgufModelName(modelPath)) ExistingGenieXConnection(context) else null
            val activityManager = context.getSystemService(ActivityManager::class.java)
            try {
                while (true) {
                    genieX?.ensureBound()
                    value = withContext(Dispatchers.IO) {
                        val memory = ActivityManager.MemoryInfo().also { activityManager?.getMemoryInfo(it) }
                        val total = memory.totalMem.takeIf { it > 0 }
                        val loaded = modelPath?.let { path ->
                            if (genieX == null) LocalLiteRtContexts.loadedContext(path) else genieX.loadedContext(path)
                        }
                        LocalDeviceResources(
                            availableRamBytes = total?.let { memory.availMem.coerceIn(0, it) },
                            totalRamBytes = total,
                            loadedContext = loaded,
                        )
                    }
                    delay(1_000)
                }
            } finally {
                genieX?.close()
            }
        }
    }
}

private class ExistingGenieXConnection(private val context: Context) : Closeable {
    @Volatile
    private var service: IGenieXService? = null
    @Volatile
    private var closed = false
    private var bindingRegistered = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!closed) service = IGenieXService.Stub.asInterface(binder)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            service = null
        }

        override fun onBindingDied(name: ComponentName) {
            releaseBinding()
        }

        override fun onNullBinding(name: ComponentName) {
            releaseBinding()
        }
    }

    // Observing a model should never start the inference service or keep it resident.
    fun ensureBound() {
        if (closed || bindingRegistered) return
        bindingRegistered = true
        val bound = try {
            context.bindService(
                Intent(context, GenieXService::class.java), connection, Context.BIND_WAIVE_PRIORITY,
            )
        } catch (_: SecurityException) {
            false
        }
        if (!bound) releaseBinding()
    }

    fun loadedContext(modelPath: String): LoadedLocalContext? = try {
        service?.getLoadedContextTokens(modelPath)?.takeIf { it > 0 }?.let(::LoadedLocalContext)
    } catch (_: RemoteException) {
        null
    }

    override fun close() {
        if (closed) return
        closed = true
        releaseBinding()
    }

    private fun releaseBinding() {
        service = null
        if (!bindingRegistered) return
        bindingRegistered = false
        try {
            // Android also tracks failed binding attempts until unbindService is called.
            context.unbindService(connection)
        } catch (_: IllegalArgumentException) {
            // A rejected binding may already have been removed by the framework.
        }
    }
}
