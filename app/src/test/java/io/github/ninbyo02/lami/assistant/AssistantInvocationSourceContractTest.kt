package io.github.ninbyo02.lami.assistant

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Checks the integrated assistant's actual foreground and ownership wiring. */
class AssistantInvocationSourceContractTest {
    private fun main() = File("src/main/java/io/github/ninbyo02/lami/MainActivity.kt").readText()
    private fun capture() = File("src/main/java/io/github/ninbyo02/lami/assistant/AssistantCaptureEffect.kt").readText()
    @Test fun replacementWaitsForOldCaptureBeforeStartingTheNext() {
        val body = capture().substringAfter("private suspend fun captureOnce(")
        assertTrue(body.indexOf("integratedAssistantCaptureMutex.withLock") < body.indexOf("ChatLiveConversationAudioRoute.open"))
        assertTrue(body.contains("finally"))
        assertTrue(body.contains("route.close()"))
        assertTrue(capture().contains("IntegratedAssistantRequests.claim(current.id, destinationId)"))
        assertTrue(capture().contains("IntegratedAssistantRequests.isLatest(owned.id)"))
    }
    @Test fun readinessComesFromRecognizerWithoutOverridingHapticSettings() {
        val body = capture().substringAfter("onListening = {").substringBefore("onSpeechStart =")
        assertTrue(body.contains("話しかけてください"))
        assertFalse(main().contains("FLAG_IGNORE_GLOBAL_SETTING"))
        assertFalse(File("src/main/AndroidManifest.xml").readText().contains("android.permission.VIBRATE"))
    }
    @Test fun microphoneWaitsForPlaybackCleanupAndOtherCaptureMustBeIdle() {
        val source = File("src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt").readText()
        val preparation = source.substringAfter("prepareCapture = {").substringBefore("onTranscript =")
        assertTrue(preparation.contains("stopTtsWithCleanup("))
        assertTrue(preparation.contains("keepIdleVoice = true"))
        assertTrue(preparation.contains("ttsController.stopForVoiceInput()"))
        val body = capture().substringAfter("val owned = IntegratedAssistantRequests.claim")
        assertTrue(body.indexOf("latestPrepareCapture()") < body.indexOf("captureOnce(context"))
        assertTrue(capture().indexOf("if (busy)") < capture().indexOf("val owned = IntegratedAssistantRequests.claim"))
        val busy = source.substringAfter("val assistantExternalBusy =").substringBefore("val assistantComposer =")
        for (state in listOf("attachSheetOpen", "driveLiteVerificationOpen", "expandDialogOpen", "hasComposerMedia")) {
            assertTrue("$state should block assistant capture", busy.contains(state))
        }
    }
    @Test fun ordinaryLauncherCannotStartRecognitionAndExplicitAutoSendDecisionIsPreserved() {
        val body = main().substringAfter("private fun acceptAssistantIntent(").substringBefore("override fun onStart")
        assertTrue(body.indexOf("if (!request.getBooleanExtra(EXTRA_ASSISTANT_START_LISTENING, false)) return") < body.indexOf("IntegratedAssistantRequests.request(autoSubmit)"))
        assertTrue(body.indexOf("request.removeExtra(EXTRA_ASSISTANT_START_LISTENING)") < body.indexOf("IntegratedAssistantRequests.request(autoSubmit)"))
        val entry = File("src/main/java/io/github/ninbyo02/lami/assistant/AssistantEntryActivity.kt").readText()
        assertTrue(entry.contains("request.getBooleanExtra(EXTRA_ASSISTANT_AUTO_SUBMIT, request.action == Intent.ACTION_ASSIST)"))
    }
}
