package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import android.os.SystemClock
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.SamplerConfig
import io.github.ninbyo02.lami.BuildConfig
import io.github.ninbyo02.lami.ui.screens.settings.PreferredBackendDryRunSetting
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference































// The pinned provider is packaged only for arm64; other ABIs keep their existing route.
internal fun isVerifiedStandardGpuOpenClRuntime(): Boolean =
    BuildConfig.STANDARD_GPU_OPENCL_RUNTIME &&
        android.os.Process.is64Bit() &&
        android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

internal fun isGpuNormalRouteUseCallbackStreamingRequestedForDebug(
    preferredBackend: PreferredBackendDryRunSetting,
    propertyReader: (String) -> String? = ::readGpuPrefillProbeDebugProperty,
    verifiedOpenClRuntime: Boolean = false,
): Boolean {
    if (verifiedOpenClRuntime) return preferredBackend == PreferredBackendDryRunSetting.GPU
    if (!BuildConfig.DEBUG) return false
    if (preferredBackend != PreferredBackendDryRunSetting.GPU) return false
    val enabled = propertyReader("debug.lami.gpu_normal_route_use_callback_streaming")
        ?: propertyReader("lami.gpu_normal_route_use_callback_streaming")
    if (enabled != null) {
        return enabled.equals("true", ignoreCase = true) || enabled == "1"
    }
    return BuildConfig.CURRENT_FLAVOR == "standard"
}
