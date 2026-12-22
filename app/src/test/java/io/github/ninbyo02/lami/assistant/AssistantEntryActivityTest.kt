package io.github.ninbyo02.lami.assistant

import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import io.github.ninbyo02.lami.MainActivity
import io.github.ninbyo02.lami.asr.foundation.wake.WakeWordDetection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AssistantEntryActivityTest {
    @Test
    fun systemAssistStartsMainWithOneAuthorization() {
        val activity = Robolectric.buildActivity(
            AssistantEntryActivity::class.java, Intent(Intent.ACTION_ASSIST),
        ).create().get()

        val launch = checkNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(MainActivity::class.java.name, launch.component?.className)
        assertTrue(launch.flags and Intent.FLAG_ACTIVITY_CLEAR_TOP != 0)
        assertTrue(launch.flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
        assertTrue(launch.flags and Intent.FLAG_ACTIVITY_SINGLE_TOP != 0)
        assertNull(launch.extras)
        val duplicate = Intent(launch)
        assertEquals(true, AssistantLauncher.consumeLaunch(activity, launch)?.autoSubmit)
        assertNull(AssistantLauncher.consumeLaunch(activity, duplicate))
        assertTrue(activity.isFinishing)
    }

    @Test
    fun onlyAssistActionsDispatch() {
        val controller = Robolectric.buildActivity(
            AssistantEntryActivity::class.java, Intent(Intent.ACTION_VIEW),
        ).create()
        val activity = controller.get()
        assertNull(shadowOf(activity).nextStartedActivity)
        assertTrue(activity.isFinishing)

        controller.newIntent(Intent(Intent.ACTION_ASSIST))
        val launch = checkNotNull(shadowOf(activity).nextStartedActivity)
        assertEquals(true, AssistantLauncher.consumeLaunch(activity, launch)?.autoSubmit)
    }

    @Test
    fun restoredAssistDoesNotDispatchAgain() {
        val activity = Robolectric.buildActivity(
            AssistantEntryActivity::class.java, Intent(Intent.ACTION_ASSIST),
        ).create(Bundle()).get()

        assertNull(shadowOf(activity).nextStartedActivity)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun visibleKeyguardPreventsAssistFromOpeningChat() {
        val controller = Robolectric.buildActivity(
            AssistantEntryActivity::class.java, Intent(Intent.ACTION_ASSIST),
        )
        val activity = controller.get()
        shadowOf(activity.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)

        controller.create()

        assertNull(shadowOf(activity).nextStartedActivity)
        assertTrue(activity.isFinishing)
    }

    @Test
    fun clicksFromAppPreserveTheSubmissionModeAndReplaceOlderLaunches() {
        val context = RuntimeEnvironment.getApplication()
        AssistantLauncher.launchAssist(context)
        val old = checkNotNull(shadowOf(context).nextStartedActivity)
        AssistantLauncher.launchAssist(context, autoSubmit = false)
        val newest = checkNotNull(shadowOf(context).nextStartedActivity)

        assertNull(AssistantLauncher.consumeLaunch(context, old))
        assertEquals(false, AssistantLauncher.consumeLaunch(context, newest)?.autoSubmit)
    }

    @Test
    fun screenTicketStaysInsideTheSingleUseLaunchAuthorization() {
        val context = RuntimeEnvironment.getApplication()
        val ticket = AssistantScreenHandoff.issue(null)
        AssistantLauncher.launchAssist(context, screenTicket = ticket)
        val launch = checkNotNull(shadowOf(context).nextStartedActivity)
        val duplicate = Intent(launch)

        assertNull(launch.extras)
        assertEquals(ticket, AssistantLauncher.consumeLaunch(context, launch)?.screenTicket)
        assertNull(AssistantLauncher.consumeLaunch(context, duplicate))
        checkNotNull(AssistantScreenHandoff.consume(ticket))
        assertNull(AssistantScreenHandoff.consume(ticket))
    }

    @Test
    fun ordinaryMainIntentsCannotConsumeAnAuthorization() {
        val context = RuntimeEnvironment.getApplication()
        AssistantLauncher.launchAssist(context)
        val launch = checkNotNull(shadowOf(context).nextStartedActivity)
        val launcherIntent = Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
        assertNull(AssistantLauncher.consumeLaunch(context, launcherIntent))
        assertNull(AssistantLauncher.consumeLaunch(context, Intent(launcherIntent).apply { identifier = "unissued" }))
        assertEquals(true, AssistantLauncher.consumeLaunch(context, launch)?.autoSubmit)
    }

    @Test
    fun wakeSessionRequiresASingleUseDetectionTicket() {
        val context = RuntimeEnvironment.getApplication()
        AssistantLauncher.launchWakeWord(context, "external")
        assertNull(shadowOf(context).nextStartedActivity)

        val detection = WakeWordDetection("天気を教えて")
        val ticket = WakeWordStandby.issue(detection)
        AssistantLauncher.launchWakeWord(context, ticket)
        val launch = checkNotNull(shadowOf(context).nextStartedActivity)
        val duplicate = Intent(launch)
        val authorization = checkNotNull(AssistantLauncher.consumeLaunch(context, launch))
        assertTrue(authorization.autoSubmit)
        assertEquals(detection, authorization.wakeDetection)
        assertNull(AssistantLauncher.consumeLaunch(context, duplicate))
        AssistantLauncher.launchWakeWord(context, ticket)
        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun lockedDeviceCannotStartWakeCapture() {
        val context = RuntimeEnvironment.getApplication()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        val ticket = WakeWordStandby.issue(WakeWordDetection())
        keyguard.setIsDeviceLocked(true)
        AssistantLauncher.launchWakeWord(context, ticket)
        assertNull(shadowOf(context).nextStartedActivity)
        keyguard.setIsDeviceLocked(false)
        AssistantLauncher.launchWakeWord(context, ticket)
        assertNull(shadowOf(context).nextStartedActivity)
    }

    @Test
    fun deviceLockBeforeDeliveryDiscardsTheAuthorization() {
        val context = RuntimeEnvironment.getApplication()
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        AssistantLauncher.launchAssist(context)
        val launch = checkNotNull(shadowOf(context).nextStartedActivity)
        val duplicate = Intent(launch)
        keyguard.setIsDeviceLocked(true)

        assertNull(AssistantLauncher.consumeLaunch(context, launch))
        keyguard.setIsDeviceLocked(false)
        assertNull(AssistantLauncher.consumeLaunch(context, duplicate))
    }
}
