package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatScreenTtsOrderingSourceTest {
    @Test
    fun `NPU phase speech and diagnostics use the same finalized weather reply`() {
        val source = File("src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt").readText()
        val phaseSpeech = source.substringAfter("val npuStandardRouteTtsInputSource", "")
            .substringBefore("val npuStandardRouteExecutionDiagnosticsText")

        assertTrue(phaseSpeech.contains("npuStandardRouteAssistantTextForPersist"))
        assertTrue(phaseSpeech.contains("tts_text_code_points=\${npuStandardRouteTtsInput.codePointCount("))
        assertTrue(phaseSpeech.contains("finalAssistantText = npuStandardRouteTtsInput,"))
        val bindMessage = phaseSpeech.indexOf("streamingSpeechState.stopButtonOwnerAssistantMessageId = messageId")
        val speak = phaseSpeech.indexOf("streamingSpeechState.speakReply(")
        assertTrue("Bind the saved weather message to the stop button before speech", bindMessage in 0 until speak)
    }

    @Test
    fun `normal success path queues TTS before resetting UiState`() {
        val source = File("src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt").readText()
        val successBranchStart = source.indexOf("is UiState.Success ->")
        assertTrue("Success branch must exist", successBranchStart >= 0)
        val errorBranchStart = source.indexOf("is UiState.Error ->", successBranchStart)
        assertTrue("Error branch must follow Success branch", errorBranchStart > successBranchStart)
        val successBranch = source.substring(successBranchStart, errorBranchStart)

        val normalPathStart = successBranch.indexOf("val response =")
        assertTrue("Normal success path must exist", normalPathStart >= 0)
        val normalPath = successBranch.substring(normalPathStart)

        val speechTailIndex = normalPath.indexOf("speakStreamingTailIfNeeded(")
        val speechFullIndex = normalPath.indexOf("streamingSpeechState.speakReply(ttsController, assistantId, speechText)")
        val resetIndex = normalPath.indexOf("viewModel.resetUiState()")
        val declarationCount = Regex("var streamingSpeechStateResetForQueuedTail = false").findAll(normalPath).count()

        assertTrue("Streaming final-tail TTS should be queued in normal Success path", speechTailIndex >= 0)
        assertTrue("Full response TTS should be queued in normal Success path", speechFullIndex >= 0)
        assertTrue("UiState reset should happen in normal Success path", resetIndex >= 0)
        assertTrue("Streaming final-tail TTS must be queued before resetUiState", speechTailIndex < resetIndex)
        assertTrue("Full response TTS must be queued before resetUiState", speechFullIndex < resetIndex)
        assertTrue("streamingSpeechStateResetForQueuedTail must be declared once", declarationCount == 1)
    }

    @Test
    fun `normal success path has no yield before TTS scheduling`() {
        val source = File("src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt").readText()
        val successBranchStart = source.indexOf("is UiState.Success ->")
        assertTrue("Success branch must exist", successBranchStart >= 0)
        val errorBranchStart = source.indexOf("is UiState.Error ->", successBranchStart)
        assertTrue("Error branch must follow Success branch", errorBranchStart > successBranchStart)
        val successBranch = source.substring(successBranchStart, errorBranchStart)

        val normalPathStart = successBranch.indexOf("val response =")
        assertTrue("Normal success path must exist", normalPathStart >= 0)
        val normalPath = successBranch.substring(normalPathStart)

        val speechTailIndex = normalPath.indexOf("speakStreamingTailIfNeeded(")
        val resetIndex = normalPath.indexOf("viewModel.resetUiState()")
        val yieldIndex = normalPath.indexOf("yield()")

        assertTrue("Streaming final-tail TTS should be queued in normal Success path", speechTailIndex >= 0)
        assertTrue("UiState reset should happen in normal Success path", resetIndex >= 0)
        assertTrue(
            "yield() must not run before TTS scheduling in the normal Success path",
            yieldIndex < 0 || yieldIndex > resetIndex || yieldIndex > speechTailIndex,
        )
    }

    @Test
    fun `local media completion queues only the unread text when streaming speech is enabled`() {
        val source = File("src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt").readText()
        val mediaStart = source.indexOf("    fun sendLocalMedia(")
        assertTrue("Local media send path must exist", mediaStart >= 0)
        val mediaEnd = source.indexOf("\n    }", mediaStart)
        assertTrue("Local media send path must end", mediaEnd > mediaStart)
        val media = source.substring(mediaStart, mediaEnd)

        val speechMode = Regex(
            "if \\([^\\n]+\\) \\{[^{}]*speakStreamingTailIfNeeded\\(reply\\)[^{}]*}\\s*else",
        ).find(media)
        assertTrue("Local media must only read the tail in its streaming branch", speechMode != null)
        val fullSpeech = media.indexOf("streamingSpeechState.speakReply(ttsController, replyId, speech)")
        assertTrue("Local media must still read the full reply with streaming disabled", fullSpeech >= 0)
        assertTrue("The full reply must be queued in the fallback branch", fullSpeech > requireNotNull(speechMode).range.last)
    }

    @Test
    fun `streaming speech consumes raw inference updates without falling back to rendered text`() {
        val source = File("src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt").readText()
        val consumeIndex = source.indexOf("consumeStreamingSentenceAndSpeak(fullText,")
        assertTrue("The streaming observer must deliver raw updates to speech", consumeIndex >= 0)
        val effectStart = source.lastIndexOf("LaunchedEffect(", consumeIndex)
        assertTrue("The streaming speech observer must exist", effectStart >= 0)
        val effect = source.substring(effectStart, consumeIndex)

        assertTrue("Speech must observe raw inference text", effect.contains("streamingResponseText"))
        assertFalse("Rendered text can survive after the raw inference stream closes", effect.contains("streamingResponseTextForRender"))
        val consumeCall = source.substring(consumeIndex).substringBefore('\n')
        assertTrue("Codex progress should queue finite utterances", consumeCall.contains("completeUtterances = codexStreamingSpeechText != null"))
    }

    @Test
    fun `live conversation shows only its active local or server stream and prioritizes the final answer`() {
        val source = File("src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt").readText()
        val liveDialog = source.substringAfter("liveConversation.sessionId?.let { sessionId ->", "")
            .substringBefore("if (remoteControlChatOpen)")
        val answer = liveDialog.substringAfter("answer = ", "").substringBefore("speaking =")

        assertTrue("The camera dialog must have a live turn", liveDialog.contains("val liveTurn = liveConversation.turn"))
        val cardReplacement = "if (sesameResultContent != null) null else "
        assertTrue("A live SESAME card replaces its duplicate answer text", answer.startsWith(cardReplacement))
        assertTrue("The final answer must take priority over the partial reply",
            Regex("""^liveConversation\.answer\s*\?:""").containsMatchIn(answer.removePrefix(cardReplacement)))
        assertTrue("The foreground dialog must display the raw local stream",
            answer.contains("localStreamingResponseText"))
        assertTrue("A server live turn must use its raw server stream before applying the same ownership guard",
            answer.contains("liveTurn?.server == true") && answer.contains("remoteStreamingResponseText") && answer.contains("?.takeIf"))
        assertTrue("The partial reply must belong to the current live session",
            answer.contains("liveTurn.conversationSessionId == sessionId"))
        assertTrue("The partial reply must belong to the current chat",
            answer.contains("liveTurn.chatId == effectiveChatId"))
        assertTrue("A stopped turn must not display partial text", answer.contains("!localStopRequested"))

        val mediaFinalization = source.substringAfter("fun sendLocalMedia(", "")
            .substringAfter("assistantGenerationSessionController.beginFinalizing()", "")
            .substringBefore("val replyId = finalizeStreamingAssistantMessageSerialized(")
        assertTrue("Keep the live partial visible until final publication finishes",
            mediaFinalization.trim() == "if (voiceQuestion?.conversationSessionId == null) localStreamingResponseText = null")
    }
}
