package io.github.ninbyo02.lami.ui.screens.home

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NpuKotlinConversationProductRouteSourceContractTest {
    private val root = generateSequence(File(requireNotNull(System.getProperty("user.dir")))) { it.parentFile }
        .first { File(it, "app/src").isDirectory }

    @Test
    fun `product candidate uses model owned Kotlin Conversation API on NPU`() {
        val source = File(
            root,
            "app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/NpuKotlinConversationProductRoute.kt",
        ).readText()

        assertTrue(source.contains("Backend.NPU(context.applicationInfo.nativeLibraryDir)"))
        assertTrue(source.contains("activeEngine.createConversation("))
        assertTrue(source.contains("activeConversation.sendMessageAsync("))
        assertTrue(source.contains("activeConversation.sendMessage("))
        assertTrue(source.contains("appendMarkdownStreamingChunk("))
        assertTrue(source.contains("evaluateNpuStandardRouteQualityCandidate("))
        assertTrue(source.contains("nativeStreamingChunkCount"))
        assertTrue(source.contains("timeToFirstNativeChunkMs"))
        assertTrue(source.contains("timeToFirstChunkMs"))
        assertTrue(source.contains("currentCoroutineContext().ensureActive()"))
        assertTrue(source.contains("activeConversation.cancelProcess()"))
        assertTrue(source.contains("catch (cancelled: CancellationException)"))
        assertTrue(source.contains("LocalConversationPolicy.conversationConfig(initialTurns, systemInstruction = instruction)"))
        assertTrue(source.contains("conversationInstruction != instruction"))
        assertTrue(source.contains("conversationInstruction = instruction"))
        assertTrue(source.contains("conversation_style_changed"))
        assertTrue(source.contains("if (!retainConversation) {\n                    closeConversationLocked(\"turn-context-discarded\", trace)"))
        assertTrue(source.contains("conversationApiUsed = true"))
        assertTrue(source.contains("appTemplateUsed = false"))
        assertFalse(source.contains("renderForNativeAdapter"))
        assertFalse(source.contains("<|turn>"))
    }

    @Test
    fun `ChatScreen does not mix Kotlin Conversation and legacy NPU adapter in one request`() {
        val chat = File(
            root,
            "app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/ChatScreen.kt",
        ).readText()
        val kotlinRouteIndex = chat.indexOf("NpuKotlinConversationProductRoute.run(")
        assertTrue(kotlinRouteIndex >= 0)
        assertTrue(chat.contains("if (NpuKotlinConversationProductRoute.enabled)"))
        assertTrue(chat.contains("npu_product_route=KOTLIN_CONVERSATION_API"))
        assertTrue(chat.contains("retainConversation = replyContext == null"))
        assertTrue(chat.contains("KOTLIN_CONVERSATION_API_FALLBACK_LOCAL"))
        assertFalse(chat.contains("KOTLIN_CONVERSATION_API_FALLBACK_NATIVE"))
        assertTrue(chat.contains("adapter_failure:kotlin_conversation_product_route:"))
        assertTrue(chat.contains("onPartial = { partial ->"))
        assertTrue(chat.contains("STREAM room checkpoint"))
        assertTrue(chat.contains("source=in-memory"))
        assertTrue(chat.contains("LOCAL_STREAMING_ROOM_CHECKPOINT_INTERVAL_MS"))
        // Speech consumes the same in-memory response before display batching can delay it.
        assertTrue(chat.contains("?: streamingResponseText ?: return@LaunchedEffect"))
        assertTrue(chat.contains("npuStandardRouteNativeStreamingUsed"))
        assertTrue(chat.contains("phase8_native_streaming_pending_db"))
    }

    @Test
    fun `resident NPU route is connected to app lifecycle`() {
        val route = File(
            root,
            "app/src/main/java/io/github/ninbyo02/lami/ui/screens/home/NpuKotlinConversationProductRoute.kt",
        ).readText()
        val bridge = File(
            root,
            "app/src/main/java/io/github/ninbyo02/lami/HeldEngineLifecycleBridge.kt",
        ).readText()

        assertTrue(route.contains(": NpuConversationLifecycle"))
        assertTrue(route.contains("notifyAppForegrounded"))
        assertTrue(route.contains("notifyAppBackgrounded"))
        assertTrue(route.contains("notifyLowMemory"))
        assertTrue(route.contains("scheduleBackgroundReleaseLocked"))
        assertTrue(route.contains("background-timeout"))
        assertTrue(route.contains("idle-timeout"))
        assertTrue(bridge.contains("NpuKotlinConversationProductRoute"))
        assertTrue(bridge.contains("npuLifecycle.notifyAppForegrounded"))
        assertTrue(bridge.contains("npuLifecycle.notifyAppBackgrounded"))
        assertTrue(bridge.contains("npuLifecycle.notifyLowMemory"))
    }

    @Test
    fun `Standard NPU packaging requires sampler aligned stock JNI`() {
        val build = File(root, "app/build.gradle.kts").readText()
        val nativeBuild = File(root, "scripts/rebuild_qairt250_standard_native_stack.sh").readText()
        val stage = File(root, "scripts/stage_standard_qairt250.py").readText()

        assertTrue(build.contains("rootProject.file(\"scripts/stage_standard_qairt250.py\")"))
        assertTrue(nativeBuild.contains("qairt244_litertlm_kotlin_npu_conversation_sampler"))
        assertTrue(nativeBuild.contains("//kotlin/java/com/google/ai/edge/litertlm/jni:litertlm_jni"))
        assertTrue(stage.contains("qairt244_kotlin_npu_conversation_sampler_v1"))
    }
}
