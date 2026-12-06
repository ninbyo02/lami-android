package io.github.ninbyo02.lami.assistant

/** The integrated app exposes assistant entry in both debug and release builds. */
internal object AssistantPackagePolicy {
    fun enabled(packageName: String, debug: Boolean): Boolean =
        packageName == "io.github.ninbyo02.lami" ||
            (debug && (packageName.endsWith(".assistantprobe") ||
                packageName == "io.github.ninbyo02.lami.voiceintegrationtrial"))
}
