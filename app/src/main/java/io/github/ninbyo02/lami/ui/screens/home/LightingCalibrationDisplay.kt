package io.github.ninbyo02.lami.ui.screens.home

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalView

/** Keep automatic screen dimming from feeding back into the light measurement; restore on every exit. */
@Composable
internal fun LightingCalibrationDisplay() {
    val view = LocalView.current
    val window = lightingCalibrationActivity(view.context)?.window
    DisposableEffect(view, window) {
        val previousKeepAwake = view.keepScreenOn
        val previousBrightness = window?.attributes?.screenBrightness
        view.keepScreenOn = true
        if (window != null) window.attributes = window.attributes.apply { screenBrightness = 0.12f }
        onDispose {
            view.keepScreenOn = previousKeepAwake
            if (window != null && previousBrightness != null) window.attributes = window.attributes.apply { screenBrightness = previousBrightness }
        }
    }
}

private tailrec fun lightingCalibrationActivity(context: Context): Activity? = when (context) {
    is Activity -> context
    is ContextWrapper -> lightingCalibrationActivity(context.baseContext)
    else -> null
}
