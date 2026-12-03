package io.github.ninbyo02.lami.ui.startup

internal enum class StartupBackend {
    CPU,
    GPU,
    NPU,
    SET,
}

internal enum class StartupBackendStatus(val accessibilityLabel: String) {
    CHECKING("確認中"),
    AVAILABLE("簡易確認済み"),
    UNAVAILABLE("この構成では利用できません"),
}

internal class StartupCheckPlan private constructor(
    val title: String,
    val rows: List<Pair<StartupBackend, Boolean>>,
) {
    companion object {
        fun local(
            title: String,
            cpuAvailable: Boolean,
            gpuAvailable: Boolean,
            npuAvailable: Boolean,
        ): StartupCheckPlan = StartupCheckPlan(
            title = title,
            rows = listOf(
                StartupBackend.CPU to cpuAvailable,
                StartupBackend.GPU to gpuAvailable,
                StartupBackend.NPU to npuAvailable,
            ),
        )

        fun server(title: String, configured: Boolean): StartupCheckPlan = StartupCheckPlan(
            title = title,
            rows = listOf(StartupBackend.SET to configured),
        )
    }
}

internal data class StartupBackendCheckItem(
    val backend: StartupBackend,
    val status: StartupBackendStatus = StartupBackendStatus.CHECKING,
)

internal data class StartupBackendCheckSequence(
    val title: String? = null,
    val items: List<StartupBackendCheckItem> = emptyList(),
    val visibleCount: Int = 0,
) {
    fun resolve(backend: StartupBackend, available: Boolean): StartupBackendCheckSequence {
        val status = if (available) StartupBackendStatus.AVAILABLE else StartupBackendStatus.UNAVAILABLE
        return copy(items = items.map { if (it.backend == backend) it.copy(status = status) else it })
    }
}
