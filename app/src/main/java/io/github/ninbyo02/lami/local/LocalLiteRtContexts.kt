package io.github.ninbyo02.lami.local

import com.google.ai.edge.litertlm.Engine
import java.lang.ref.WeakReference

internal data class LoadedLocalContext(val limitTokens: Int?)

/** Observes already-initialized engines without taking ownership of their lifetime. */
internal object LocalLiteRtContexts {
    private val engines = mutableListOf<WeakReference<Engine>>()

    @Synchronized
    fun track(engine: Engine) {
        if (!engine.isInitialized()) return
        untrack(engine)
        engines.add(WeakReference(engine))
    }

    @Synchronized
    fun untrack(engine: Engine?) {
        engines.removeAll { reference ->
            val tracked = reference.get()
            tracked == null || tracked === engine
        }
    }

    @Synchronized
    fun loadedContext(modelPath: String): LoadedLocalContext? = engines.asReversed().firstNotNullOfOrNull { reference ->
        val engine = reference.get() ?: return@firstNotNullOfOrNull null
        val config = engine.engineConfig
        if (config.modelPath != modelPath || !engine.isInitialized()) return@firstNotNullOfOrNull null
        LoadedLocalContext(config.maxNumTokens?.takeIf { it > 0 })
    }
}
