package io.github.ninbyo02.lami.ui.screens.settings

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PackageManager.ComponentEnabledSetting

/** Names must remain stable across upgrades: launchers persist component identities. */
internal enum class LauncherIcon(val className: String, val manifestEnabled: Boolean) {
    OFFICIAL("io.github.ninbyo02.lami.LauncherOfficial", true),
    ORIGIN("io.github.ninbyo02.lami.LauncherOrigin", false);

    fun isEnabled(state: Int): Boolean = when (state) {
        PackageManager.COMPONENT_ENABLED_STATE_DEFAULT -> manifestEnabled
        PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
        else -> false
    }
}

internal data class LauncherIconState(val officialEnabled: Boolean, val originEnabled: Boolean) {
    val selected: LauncherIcon?
        get() = when {
            officialEnabled && !originEnabled -> LauncherIcon.OFFICIAL
            !officialEnabled && originEnabled -> LauncherIcon.ORIGIN
            else -> null
        }
}

internal interface LauncherIconBackend {
    fun state(): LauncherIconState
    fun setExclusive(icon: LauncherIcon)
}

/** PackageManager is the persistent source of truth, not a second preference store. */
internal class LauncherIconController(private val backend: LauncherIconBackend) {
    fun selected(): LauncherIcon? = backend.state().selected

    fun select(icon: LauncherIcon): LauncherIcon {
        if (selected() != icon) backend.setExclusive(icon)
        check(selected() == icon) { "Launcher component state did not match the selected icon." }
        return icon
    }

    companion object {
        fun forContext(context: Context): LauncherIconController =
            LauncherIconController(AndroidLauncherIconBackend(context.applicationContext))
    }
}

private class AndroidLauncherIconBackend(context: Context) : LauncherIconBackend {
    private val packageManager = context.packageManager
    // Use the runtime package ID so build flavors share this implementation.
    private val packageName = context.packageName

    private fun component(icon: LauncherIcon) = ComponentName(packageName, icon.className)
    private fun enabled(icon: LauncherIcon) =
        icon.isEnabled(packageManager.getComponentEnabledSetting(component(icon)))

    override fun state() = LauncherIconState(
        officialEnabled = enabled(LauncherIcon.OFFICIAL),
        originEnabled = enabled(LauncherIcon.ORIGIN),
    )

    override fun setExclusive(icon: LauncherIcon) {
        // minSdk 34 supports the atomic API (33+). Apply both changes in one transaction;
        // MainActivity itself is never disabled. Persist synchronously off the UI thread.
        val flags = PackageManager.DONT_KILL_APP or PackageManager.SYNCHRONOUS
        packageManager.setComponentEnabledSettings(
            LauncherIcon.entries.map { option ->
                ComponentEnabledSetting(
                    component(option),
                    if (option == icon) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                    flags,
                )
            }
        )
    }
}
