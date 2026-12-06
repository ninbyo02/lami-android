package io.github.ninbyo02.lami.ui.screens.home

import com.google.ai.edge.litertlm.Content
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NpuImageInputPolicyTest {
    @Test
    fun `confirmed SM8750 bundle aliases and imported timestamps allow images`() {
        assertTrue(NpuImageInputPolicy.isSm8750Package("/models/ninbyo02-gemma-4-E2B-it-SM8750-NPU.litertlm"))
        assertTrue(NpuImageInputPolicy.isSm8750Package("/models/gemma-4-E2B-it_qualcomm_sm8750.litertlm"))
        assertTrue(NpuImageInputPolicy.isSm8750Package("/models/12345_gemma-4-E2B-it_qualcomm_sm8750.litertlm"))
        assertFalse(NpuImageInputPolicy.isSm8750Package("/models/gemma-4-E2B-it.litertlm"))
        assertFalse(NpuImageInputPolicy.isSm8750Package("/models/model-e2b-qat-128-1280-sm8750-qairt247.litertlm"))
        assertFalse(NpuImageInputPolicy.isSm8750Package(null))
    }

    @Test
    fun `images are sent as actual content in selection order and image only gets default prompt`() {
        val first = File.createTempFile("image_first", ".jpg").apply { writeBytes(byteArrayOf(1)) }
        val second = File.createTempFile("image_second", ".jpg").apply { writeBytes(byteArrayOf(2)) }
        try {
            val contents = NpuImageInputPolicy.contents("", listOf(first.absolutePath, second.absolutePath)).contents
            assertEquals(NpuImageInputPolicy.DEFAULT_PROMPT, (contents[0] as Content.Text).text)
            assertEquals(first.absolutePath, (contents[1] as Content.ImageFile).absolutePath)
            assertEquals(second.absolutePath, (contents[2] as Content.ImageFile).absolutePath)
            assertEquals("look", (NpuImageInputPolicy.contents(" look ", emptyList()).contents.single() as Content.Text).text)
        } finally {
            first.delete()
            second.delete()
        }
    }

    @Test
    fun `audio is sent as file content with or without images`() {
        val directory = Files.createTempDirectory("npu-media-test").toFile()
        try {
            val audio = directory.resolve("audio.wav").apply { writeBytes(byteArrayOf(1)) }
            val image = directory.resolve("image.jpg").apply { writeBytes(byteArrayOf(2)) }

            val audioOnly = NpuImageInputPolicy.contents("", emptyList(), audio.absolutePath).contents
            assertEquals("この音声の内容を教えてください。", (audioOnly[0] as Content.Text).text)
            assertEquals(audio.absolutePath, (audioOnly[1] as Content.AudioFile).absolutePath)

            val mixed = NpuImageInputPolicy.contents("", listOf(image.absolutePath), audio.absolutePath).contents
            assertEquals("添付した画像と音声の内容を説明してください。", (mixed[0] as Content.Text).text)
            assertEquals(image.absolutePath, (mixed[1] as Content.ImageFile).absolutePath)
            assertEquals(audio.absolutePath, (mixed[2] as Content.AudioFile).absolutePath)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun `unreadable audio never turns into a text only request`() {
        NpuImageInputPolicy.contents("listen", emptyList(), "/missing/audio.wav")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `unreadable image never turns into a text only request`() {
        NpuImageInputPolicy.contents("look", listOf("/missing/image.jpg"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `too many images are rejected rather than truncated`() {
        NpuImageInputPolicy.contents("look", List(NpuImageInputPolicy.MAX_IMAGES + 1) { "/missing/image.jpg" })
    }

    @Test
    fun `restored images go in the current message with text only in the preface`() {
        val image = File.createTempFile("history_image", ".jpg").apply { writeBytes(byteArrayOf(1)) }
        try {
            val turns = listOf(
                LocalConversationTurn(LocalConversationRole.USER, "", listOf(image.absolutePath)),
                LocalConversationTurn(LocalConversationRole.MODEL, "description"),
            )
            val config = LocalConversationPolicy.conversationConfig(turns)
            val restored = config.initialMessages.first().contents.contents
            assertEquals(NpuImageInputPolicy.DEFAULT_PROMPT, (restored.single() as Content.Text).text)
            val followUp = NpuImageInputPolicy.contents("follow up", emptyList(), restoredTurns = turns).contents
            assertEquals(image.absolutePath, followUp.filterIsInstance<Content.ImageFile>().single().absolutePath)
            assertEquals(2, NpuConversationPrefacePlanner.plan(turns, "follow up").initialTurns.size)
        } finally {
            image.delete()
        }
    }

    @Test
    fun `image route requires both normal NPU gate and image capability`() {
        assertTrue(shouldEnterNpuStandardRouteS1(true, InferenceTarget.LOCAL, true, "look", mediaInputSupported = true))
        assertFalse(shouldEnterNpuStandardRouteS1(false, InferenceTarget.LOCAL, true, "look", mediaInputSupported = true))
        assertFalse(shouldEnterNpuStandardRouteS1(true, InferenceTarget.SERVER, true, "look", mediaInputSupported = true))
        assertFalse(shouldEnterNpuStandardRouteS1(true, InferenceTarget.LOCAL, true, "look"))
        assertFalse(shouldEnterLocalLiteRtRouteAfterNpuS1Decision(false, InferenceTarget.LOCAL, true, "look"))
    }
}
