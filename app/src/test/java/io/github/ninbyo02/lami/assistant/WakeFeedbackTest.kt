package io.github.ninbyo02.lami.assistant

import android.os.VibrationAttributes
import android.os.VibratorManager
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class WakeFeedbackTest {
    @Test
    fun wakeConfirmationUsesNotificationVibrationEvenWhenTouchFeedbackIsOff() {
        val context = RuntimeEnvironment.getApplication()
        Settings.System.putInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 0)
        val vibrator = context.getSystemService(VibratorManager::class.java).defaultVibrator
        val shadow = shadowOf(vibrator)
        shadow.setHasVibrator(true)

        assertTrue(requestWakeHaptic(context))
        assertTrue(shadow.isVibrating)
        assertEquals(70L, shadow.milliseconds)
        assertEquals(VibrationAttributes.USAGE_NOTIFICATION,
            (shadow.vibrationAttributesFromLastVibration as VibrationAttributes).usage)
        assertEquals(0, Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED))
    }

    @Test
    fun missingVibratorDoesNotPreventWakeHandling() {
        val context = RuntimeEnvironment.getApplication()
        shadowOf(context.getSystemService(VibratorManager::class.java).defaultVibrator).setHasVibrator(false)

        assertFalse(requestWakeHaptic(context))
    }

    @Test
    fun scoGainCorrectionIsBoundedByExistingMediaVolume() {
        assertEquals(4, wakeReplyScoVolumeTarget(1, 1, 10, 10, 15))
        assertEquals(2, wakeReplyScoVolumeTarget(1, 1, 10, 3, 15))
        assertEquals(4, wakeReplyScoVolumeTarget(1, 1, 10, 15, 15))
    }

    @Test
    fun scoGainCorrectionPreservesNormalAndQuietVolumeChoices() {
        assertNull(wakeReplyScoVolumeTarget(2, 1, 10, 10, 15))
        assertNull(wakeReplyScoVolumeTarget(1, 1, 10, 0, 15))
        assertNull(wakeReplyScoVolumeTarget(1, 1, 10, 1, 15))
        assertNull(wakeReplyScoVolumeTarget(1, 1, 10, 10, 0))
    }
}
