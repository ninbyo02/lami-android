package io.github.ninbyo02.lami.conversation

import io.github.ninbyo02.lami.ui.screens.home.*
import io.github.ninbyo02.lami.geniex.GenieXTurn
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ConversationStyleSettingsTest {
    private val preset = ConversationStylePreset("custom:test", "短い返答", "短く話す。", "短く。")
    private val custom = ConversationStyleSettings(preset.id, listOf(preset))
    private val style = custom.resolve()

    @Test fun defaultAndModelSpecificSelection() {
        assertEquals(NEUTRAL_STYLE, ConversationStyleSettings().resolve().id)
        val remote = ConversationStyleSettings.remoteModelKey("example:4b")!!
        val local = ConversationStyleSettings.localModelKey("/tmp/model.gguf")!!
        val s = custom.copy(modelOverrides = mapOf(remote to MODEL_STANDARD_STYLE, local to NEUTRAL_STYLE)).validate()
        assertEquals(MODEL_STANDARD_STYLE, s.resolve(remote).id)
        assertEquals(NEUTRAL_STYLE, s.resolve(local).id)
        assertEquals(preset.id, s.resolve("remote:other").id)
        assertEquals("local:model.gguf", local)
    }

    @Test fun codecRoundTripAndDeletion() {
        val withOverride = custom.copy(modelOverrides = mapOf("remote:abc" to preset.id))
        assertEquals(withOverride, ConversationStyleCodec.decode(ConversationStyleCodec.encode(withOverride)))
        assertEquals(ConversationStyleSettings(), withOverride.remove(preset.id))
        assertEquals(ConversationStyleSettings(), ConversationStyleCodec.stored("corrupted"))
        assertTrue(runCatching { ConversationStyleCodec.decode("""{"version":2}""") }.isFailure)
        assertTrue(runCatching { ConversationStyleCodec.encode(custom.copy(selected = "absent")) }.isFailure)
    }

    @Test fun validatesLocalBudgetAndDoesNotSilentlyTruncate() {
        assertTrue(runCatching { custom.copy(presets = listOf(preset.copy(prompt = "a".repeat(481), localPrompt = ""))).validate() }.isFailure)
        assertTrue(runCatching { custom.copy(presets = listOf(preset.copy(prompt = "<|system|>"))).validate() }.isFailure)
        val long = preset.copy(prompt = "a".repeat(4000))
        custom.copy(presets = listOf(long)).validate()
        assertEquals("短く。", long.instruction(true))
        assertEquals(4000, long.instruction(false).length)
    }

    @Test fun neutralIsUnchangedAndOtherStylesKeepGrounding() {
        assertEquals(NaturalConversationPolicy.LOCAL_INSTRUCTIONS, NaturalConversationPolicy.forLocalPersistent(ConversationStyleSelection.Neutral))
        val off = ConversationStyleSelection(MODEL_STANDARD_STYLE)
        assertEquals(NaturalConversationPolicy.COMMON_GROUNDING, NaturalConversationPolicy.forLocalChat("ただいま", off))
        assertEquals(NaturalConversationPolicy.COMMON_GROUNDING, NaturalConversationPolicy.forRemote(null, false, "おはよう", style = off))
        assertTrue(NaturalConversationPolicy.forLocalChat("おはよう", style).startsWith("短く。"))
        assertTrue(NaturalConversationPolicy.forRemote(null, false, "おはよう", style = style)!!.startsWith("短く話す。"))
        assertTrue(NaturalConversationPolicy.forRemote(null, false, style = style)!!.endsWith(NaturalConversationPolicy.COMMON_GROUNDING))
        assertEquals("専用の権限確認", NaturalConversationPolicy.forRemote("専用の権限確認", false, style = style))
        assertNull(NaturalConversationPolicy.forRemote(null, true, style = style))
        assertNull(NaturalConversationPolicy.forRemote(null, false, hasMediaOrContext = true, style = style))
        assertEquals(LIVE_CONVERSATION_INSTRUCTIONS, liveConversationInstructions(ConversationStyleSelection.Neutral, true))
        assertTrue(liveConversationInstructions(style, true).contains("短く。"))
    }

    @Test fun geniesSystemRoleAndUserText() {
        val turn = GenieXTurn("user", "おはよう")
        val turns = buildGenieXProductConversation(emptyList(), turn, false, false, turn.text, false, style)
        assertEquals(listOf("system","user"), turns.map { it.role })
        assertEquals(turn, turns.last())
        assertTrue(turns.first().text.startsWith("短く。"))
        val specialized = buildGenieXProductConversation(emptyList(), turn, false, false, null, false, style)
        assertEquals(listOf(turn), specialized)
    }

    @Test fun scopedInstructionDoesNotLeakAndRestoresOnCancellation() = runBlocking {
        val default = LocalConversationPolicy.SYSTEM_INSTRUCTION
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            LocalConversationPolicy.withAnswerInstruction("custom user answer") {
                assertEquals("custom user answer", LocalConversationPolicy.currentSystemInstruction())
                withContext(Dispatchers.IO) {
                    assertEquals("custom user answer", LocalConversationPolicy.currentSystemInstruction())
                    entered.complete(Unit)
                    release.await()
                }
            }
        }
        entered.await()
        assertEquals(default, LocalConversationPolicy.currentSystemInstruction())
        withContext(Dispatchers.IO) { assertEquals(default, LocalConversationPolicy.currentSystemInstruction()) }
        job.cancelAndJoin()
        assertEquals(default, LocalConversationPolicy.currentSystemInstruction())
    }
}

