package io.github.ninbyo02.lami.assistant

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test

class AssistantSubmissionWiringTest {
    private val main = File("src/main/java/io/github/ninbyo02/lami/MainActivity.kt").readText()
    private val chat = File("src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt").readText()
    @Test fun exportedAssistTrampolineRequiresSystemPermissionAndCannotShowOverTheLockscreen() {
        val xml = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(File("src/main/AndroidManifest.xml"))
        val ns = "http://schemas.android.com/apk/res/android"
        val activities = xml.getElementsByTagName("activity")
        val entry = (0 until activities.length).map { activities.item(it) as org.w3c.dom.Element }
            .single { it.getAttributeNS(ns, "name") == ".assistant.AssistantEntryActivity" }
        assertTrue(entry.hasAttributeNS(ns, "taskAffinity"))
        assertEquals("", entry.getAttributeNS(ns, "taskAffinity"))
        assertEquals("true", entry.getAttributeNS(ns, "excludeFromRecents"))
        assertEquals("android.permission.STATUS_BAR_SERVICE", entry.getAttributeNS(ns, "permission"))
        assertFalse(entry.hasAttributeNS(ns, "showWhenLocked"))
        assertFalse(entry.hasAttributeNS(ns, "turnScreenOn"))
        assertFalse(main.contains("setShowWhenLocked("))
        assertFalse(main.contains("setTurnScreenOn("))
    }
    @Test fun voiceInteractionServicesAreRestrictedToAndroidAndKeyguardLaunchIsDisabled() {
        val parser = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        val manifest = parser.parse(File("src/main/AndroidManifest.xml"))
        val ns = "http://schemas.android.com/apk/res/android"
        val services = manifest.getElementsByTagName("service")
        val names = setOf(".assistant.LamiVoiceInteractionService", ".assistant.LamiVoiceInteractionSessionService")
        val protectedServices = (0 until services.length).map { services.item(it) as org.w3c.dom.Element }
            .filter { it.getAttributeNS(ns, "name") in names }
        assertEquals(names, protectedServices.map { it.getAttributeNS(ns, "name") }.toSet())
        assertTrue(protectedServices.all { it.getAttributeNS(ns, "permission") == "android.permission.BIND_VOICE_INTERACTION" })
        val metadata = parser.parse(File("src/main/res/xml/lami_voice_interaction_service.xml")).documentElement
        assertEquals("false", metadata.getAttributeNS(ns, "supportsLaunchVoiceAssistFromKeyguard"))
    }
    @Test fun eachCaptureOwnsAnIdAndItsExplicitAutoSendDecision() {
        val entry = main.substringAfter("private fun acceptAssistantIntent(").substringBefore("override fun onStart")
        val authorization = entry.indexOf("AssistantLauncher.consumeLaunch(this, request) ?: return")
        assertTrue(authorization in 0 until entry.indexOf("AssistantScreenHandoff::consume"))
        assertTrue(authorization in 0 until entry.indexOf("IntegratedAssistantRequests.request(launch.autoSubmit, screen)"))
        assertTrue(authorization in 0 until entry.indexOf("IntegratedAssistantRequests.requestFromWakeWord("))
        val capture = File("src/main/java/io/github/ninbyo02/lami/assistant/AssistantCaptureEffect.kt").readText()
        assertTrue(capture.contains("IntegratedAssistantRequests.claim(current.id, destinationId)"))
        assertTrue(capture.contains("latestOnTranscript(result.text, owned.autoSubmit, owned.id, screenImage, screenText)"))
        assertTrue(capture.contains("!IntegratedAssistantRequests.finish(owned.id)"))
    }
    @Test fun delayedSubmissionChecksLatestRequestAndUnchangedComposer() {
        val collector = chat.substringAfter("onTranscript = { text, autoSubmit, id, screenImage, screenText ->").substringBefore("onFailure =")
        assertTrue(collector.indexOf("IntegratedAssistantRequests.isLatest(id)") < collector.indexOf("userPrompt = text"))
        assertTrue(collector.contains("captureOwner.acceptsTranscript(currentAssistantComposer())"))
        assertTrue(chat.contains("IntegratedAssistantRequests.isLatest(submission.requestId)"))
        assertTrue(chat.contains("submission.autoSendDecision(currentComposer, assistantExternalBusy,"))
        assertTrue(chat.indexOf("submission.autoSendDecision(") < chat.indexOf("pendingAssistantSubmission = null", chat.indexOf("submission.autoSendDecision(")))
        val send = chat.substringAfter("if (decision == AssistantAutoSendDecision.SEND)")
        assertTrue(send.indexOf("!isAssistantInputUnlocked(context)") in 0 until send.indexOf("sendComposer(null)"))
    }
}
