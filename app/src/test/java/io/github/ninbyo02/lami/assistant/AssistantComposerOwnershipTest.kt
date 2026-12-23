package io.github.ninbyo02.lami.assistant

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class AssistantComposerOwnershipTest {
    private val owner = AssistantComposerSnapshot(7, "", "LOCAL", "Nemotron", "/models/nemotron")
    private val text = "こんにちは、音声入力のテストです"
    private val submission = AssistantComposerSubmission(12, text, owner)
    private val recognized = owner.copy(draft = text)

    @Test
    fun unchangedEmptyComposerCanReceiveSpeechAndSubmitTheRecognizedText() {
        assertTrue(owner.acceptsTranscript(owner))
        assertTrue(submission.canSubmit(recognized, busy = false, latest = true))
    }

    @Test
    fun speechCannotOverwriteAnExistingOrNewlyTypedDraft() {
        assertFalse(owner.copy(draft = "先に書いた文章").acceptsTranscript(owner.copy(draft = "先に書いた文章")))
        assertFalse(owner.acceptsTranscript(owner.copy(draft = "入力中")))
    }

    @Test
    fun changingConversationOrModelInvalidatesCaptureAndSubmission() {
        val changed = listOf(owner.copy(chatId = 8), owner.copy(target = "SERVER"),
            owner.copy(model = "another"), owner.copy(localModelPath = "/models/another"))
        for (current in changed) {
            assertFalse(owner.acceptsTranscript(current))
            assertFalse(submission.canSubmit(current.copy(draft = text), busy = false, latest = true))
        }
    }

    @Test
    fun editedRecognitionIsNeverAutomaticallySent() {
        assertFalse(submission.canSubmit(recognized.copy(draft = "修正した文章"), busy = false, latest = true))
    }

    @Test
    fun screenSubmissionRequiresItsExactImageAndUnchangedDestination() {
        val screen = "content://lami.chat-camera/chat_camera/capture_screen_123.jpg"
        val screenSubmission = submission.copy(screenImageUri = screen)
        val current = recognized.copy(imageUris = listOf(screen))
        assertTrue(screenSubmission.canSubmit(current, busy = false, latest = true))
        assertTrue(screenSubmission.ownsScreenAttachment(listOf(screen), hasOtherMedia = false))
        assertFalse(screenSubmission.canSubmit(recognized, busy = false, latest = true))
        assertFalse(screenSubmission.canSubmit(current.copy(chatId = 8), busy = false, latest = true))
        assertFalse(screenSubmission.canSubmit(current.copy(imageUris = listOf("another")), busy = false, latest = true))
        assertFalse(screenSubmission.canSubmit(current.copy(hasOtherMedia = true), busy = false, latest = true))
        assertFalse(screenSubmission.ownsScreenAttachment(listOf(screen, "another"), hasOtherMedia = false))
        assertFalse(owner.acceptsTranscript(owner.copy(imageUris = listOf(screen))))
    }

    @Test
    fun newerOrCancelledInvocationCannotSendTheOldRecognition() {
        assertFalse(submission.canSubmit(recognized, busy = false, latest = false))
    }

    @Test
    fun automaticSendCannotStopAnAlreadyRunningRequest() {
        assertFalse(submission.canSubmit(recognized, busy = true, latest = true))
    }

    @Test
    fun blankRecognitionCannotSend() {
        assertFalse(AssistantComposerSubmission(12, " ", owner)
            .canSubmit(owner.copy(draft = " "), busy = false, latest = true))
    }

    @Test
    fun catalogLoadingRetainsRecognitionUntilSendingBecomesAvailable() {
        assertEquals(AssistantAutoSendDecision.WAIT,
            submission.autoSendDecision(recognized, false, true, catalogReady = false, sendAvailable = false))
        assertEquals(AssistantAutoSendDecision.SEND,
            submission.autoSendDecision(recognized, false, true, catalogReady = true, sendAvailable = true))
    }

    @Test
    fun temporaryBusyStateWaitsWithoutDiscardingRecognition() {
        assertEquals(AssistantAutoSendDecision.WAIT, submission.autoSendDecision(recognized, true, true, true, true))
        assertEquals(AssistantAutoSendDecision.SEND, submission.autoSendDecision(recognized, false, true, true, true))
    }

    @Test
    fun cancellationWhileWaitingInvalidatesThePendingAutomaticSend() {
        assertEquals(AssistantAutoSendDecision.OBSOLETE, submission.autoSendDecision(recognized, true, false, false, false))
    }

    @Test
    fun draftEditsWhileWaitingTakePriorityOverAutomaticSending() {
        assertEquals(AssistantAutoSendDecision.KEEP_DRAFT,
            submission.autoSendDecision(recognized.copy(draft = "別の文章"), true, true, false, false))
    }

    @Test
    fun missingModelAfterPreparationLeavesTheTextAsADraft() {
        assertEquals(AssistantAutoSendDecision.KEEP_DRAFT, submission.autoSendDecision(recognized, false, true, true, false))
    }
}
