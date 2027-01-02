package io.github.ninbyo02.lami.branding

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PackageManager.ComponentEnabledSetting
import androidx.annotation.DrawableRes
import io.github.ninbyo02.lami.R

/** Names must remain stable across upgrades: launchers persist component identities. */
internal enum class LauncherIcon(
    val className: String,
    val manifestEnabled: Boolean,
    @DrawableRes val notificationSmallIcon: Int,
) {
    OFFICIAL("io.github.ninbyo02.lami.LauncherOfficial", true, R.drawable.ic_notification_lami),
    ORIGIN("io.github.ninbyo02.lami.LauncherOrigin", false, R.drawable.ic_notification_lami_origin);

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
internal class LauncherIconController(
    private val backend: LauncherIconBackend,
    private val onSelectionApplied: (LauncherIcon) -> Unit = {},
) {
    fun selected(): LauncherIcon? = backend.state().selected

    fun select(icon: LauncherIcon): LauncherIcon = synchronized(selectionLock) {
        if (selected() != icon) backend.setExclusive(icon)
        check(selected() == icon) { "Launcher component state did not match the selected icon." }
        // Update already-posted notifications only after Android confirms the persistent selection.
        onSelectionApplied(icon)
        icon
    }

    companion object {
        private val selectionLock = Any()

        fun forContext(context: Context): LauncherIconController {
            val app = context.applicationContext ?: context
            return LauncherIconController(AndroidLauncherIconBackend(app)) { icon ->
                LamiNotificationIcons.refreshActive(app, icon)
            }
        }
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
