package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.ui.components.InferenceTarget
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalImageHistoryReadinessTest {
    private fun availability(target: InferenceTarget = InferenceTarget.LOCAL, ready: Boolean, running: Boolean = false) =
        resolveChatSendAvailability(target, "remote", "/model.litertlm", "http://localhost:11434", true, false, running,
            localChatHistoryReady = ready)

    @Test fun localFollowupWaitsForPersistedHistory() {
        val result = availability(ready = false)
        assertFalse(result.enabled)
        assertEquals(ChatSendBlockedReason.LOCAL_HISTORY_LOADING, result.blockedReason)
    }

    @Test fun loadedLocalHistoryAllowsSending() {
        assertTrue(availability(ready = true).enabled)
    }

    @Test fun stopRemainsAvailableWhileHistoryLoads() {
        assertTrue(availability(ready = false, running = true).enabled)
    }

    @Test fun serverSendingDoesNotDependOnLocalHistory() {
        assertTrue(availability(InferenceTarget.SERVER, ready = false).enabled)
    }

    private val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "app/src").isDirectory }
    private fun source(name: String) = File(root, "app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/$name.kt").readText()

    @Test fun chatCollectionRestartsWithEmptyLoadingStateForEachChat() {
        val chat = source("ChatScreen")
        val collection = chat.substringAfter("val messageHistory = effectiveChatId?.let {", "")
            .substringBefore("val allChatsOrNull")
        assertTrue(collection.contains("key(it)"))
        assertTrue(collection.contains("remember(viewModel, it)"))
        assertTrue(collection.contains("collectAsStateWithLifecycle(initialValue = null)"))
        assertTrue(chat.contains("val localChatHistoryReady = effectiveChatId == null || localHistoryForInference != null"))
        assertEquals(3, Regex("localChatHistoryReady = localChatHistoryReady").findAll(chat).count())
    }

    @Test fun firstSubmissionResolvesItsChatBeforeStartingTheDurableAssistantRow() {
        val chat = source("ChatScreen")
        val chatCreation = chat.substringAfter("LaunchedEffect(chatId, effectiveChatId) {", "")
            .substringBefore("LaunchedEffect(sortedChats) {")
        val create = chatCreation.indexOf("viewModel.insertChatAndReturnId(")
        val effective = chatCreation.indexOf("effectiveChatId = newChatId", create.coerceAtLeast(0))
        val displayed = chatCreation.indexOf("displayedChatId = newChatId", effective.coerceAtLeast(0))
        assertTrue(create >= 0 && effective > create && displayed > effective)
        assertTrue(chatCreation.contains("listOfNotNull(chatId, effectiveChatId).distinct().firstOrNull"))
        assertTrue(chatCreation.contains("viewModel.retainDisplayedChat(displayedChatOwner, candidateId)"))
        assertTrue(chatCreation.contains("effectiveChatId = retainedChatId"))
        assertTrue(chatCreation.contains("displayedChatId = retainedChatId"))

        val destination = chat.substringAfter("fun currentLocalSendDestination()", "")
            .substringBefore("fun isCurrentLocalSend(")
        assertTrue(destination.contains("val currentChatId = effectiveChatId ?: return null"))
        assertTrue(destination.contains("displayedChatId != currentChatId || isCreatingChat"))
        assertTrue(destination.contains("return LocalSendDestination(currentChatId, currentLocalSendModel)"))

        val acceptance = chat.substringAfter("val destination = currentLocalSendDestination()", "")
            .substringBefore("if (!localSendOwner.reserve(localSendRequest)) return@send", "")
        assertTrue(acceptance.contains("it.chatId == composerChatId"))
        assertTrue(acceptance.contains("destination = destination,"))

        val genericSend = chat.substringAfter("genericSend@ {", "")
        val startLifecycle = "val lifecycle = startStreamingAssistantLifecycleSerialized("
        val setup = genericSend.substringBefore(startLifecycle, "")
        val assistantRow = genericSend.substringAfter(startLifecycle, "")
            .substringBefore("startFailureMessage = \"Failed to start local generation\"", "")
        assertTrue(setup.contains("val currentChatId = localSendRequest.chatId"))
        assertTrue(assistantRow.contains("chatId = currentChatId,"))
    }

    @Test fun npuRechecksCancellationAfterSynchronousImagePrefillBeforeSending() {
        val afterCreate = source("NpuKotlinConversationProductRoute")
            .substringAfter("conversation = activeEngine.createConversation(")
            .substringBefore("activeConversation.sendMessageAsync(")
        assertTrue(afterCreate.contains("currentCoroutineContext().ensureActive()"))
    }

    @Test fun comparisonOnlyHistoryAndSamplerAreExplicitlyRecorded() {
        val benchmark = File(root,
            "app/src/androidTest/java/io/github/ninbyo02/lami/ui/screens/home/LocalMultiImageBenchmarkInstrumentedTest.kt").readText()
        assertTrue(benchmark.contains("getString(\"imageHistoryMode\", \"product\")"))
        assertTrue(benchmark.contains("if (historyMode == \"fixed\")"))
        assertTrue(benchmark.contains("put(\"restored_history_model_text\", historyReply)"))
        assertTrue(benchmark.contains("put(\"seed\", LocalConversationPolicy.SAMPLER_SEED)"))
        assertTrue(benchmark.contains("put(\"native_per_generation_output_cap_enforced\", false)"))
        assertTrue(benchmark.contains("put(\"trial\", trial)"))
    }
}
