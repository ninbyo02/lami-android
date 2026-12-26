package io.github.ninbyo02.lami.conversation

import io.github.ninbyo02.lami.ui.screens.home.*
import io.github.ninbyo02.lami.geniex.GenieXTurn
import io.github.ninbyo02.lami.geniex.GenieXModel
import io.github.ninbyo02.lami.ui.screens.settings.LocalModelRoutingSettings
import io.github.ninbyo02.lami.ui.screens.settings.conversationStyleLocalTargets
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

    @Test fun registeredIdentityWinsWithoutDeletingOldManualOverride() {
        val a = requireNotNull(ConversationStyleSettings.remoteIdentity("same:model", "profile:a"))
        val b = requireNotNull(ConversationStyleSettings.remoteIdentity("same:model", "profile:b"))
        assertNotEquals(a.key, b.key)
        assertEquals(a.legacyKey, b.legacyKey)
        val legacy = custom.copy(modelOverrides = mapOf(a.legacyKey!! to MODEL_STANDARD_STYLE))
        val target = ConversationStyleModelTarget(a, "サーバーA", "same:model", false)
        val scoped = legacy.withModelOverride(target, INHERIT_STYLE).validate()
        assertEquals(preset.id, scoped.resolveForModel(a).id)
        assertEquals(MODEL_STANDARD_STYLE, scoped.resolveForModel(b).id)
        assertEquals(scoped, ConversationStyleCodec.decode(ConversationStyleCodec.encode(scoped)))
        assertEquals(legacy, scoped.clearModelOverride(a.key))
        assertEquals(emptyMap<String, String>(), scoped.clearModelOverride(a.key).modelLabels)
    }

    @Test fun versionOneImportKeepsLegacyAndNewVersionStoresLabels() {
        val old = """{"version":1,"selected":"neutral","presets":[],"modelOverrides":{"remote:example":"model_standard"}}"""
        val decoded = ConversationStyleCodec.decode(old)
        val identity = requireNotNull(ConversationStyleSettings.remoteIdentity("example", "profile:a"))
        assertEquals(MODEL_STANDARD_STYLE, decoded.resolveForModel(identity).id)
        assertEquals(decoded, ConversationStyleCodec.decode(ConversationStyleCodec.encode(decoded)))
        assertTrue(runCatching { decoded.copy(selected = INHERIT_STYLE).validate() }.isFailure)
    }

    @Test fun localCatalogUsesRegistryIdentityNotDisplayNameAndDeduplicates() {
        val name = "a".repeat(64) + ".gguf"
        val a = GenieXModel("表示名", "/a/$name", false)
        val b = GenieXModel("別名", "/b/$name", false)
        val first = requireNotNull(ConversationStyleSettings.localIdentity("/a/model.litertlm"))
        val second = requireNotNull(ConversationStyleSettings.localIdentity("/b/model.litertlm"))
        assertNotEquals(first.key, second.key)
        assertEquals(first.legacyKey, second.legacyKey)
        assertEquals(ConversationStyleSettings.localIdentity(a.path)?.key, ConversationStyleSettings.localIdentity(b.path)?.key)
        val targets = conversationStyleLocalTargets(listOf(a, b), LocalModelRoutingSettings(
            npuModelPath = "/a/model.litertlm", npuModelDisplayName = "NPU",
            genericModelPath = "/b/model.litertlm", genericModelDisplayName = "CPU",
        ))
        assertEquals(3, targets.size)
        assertEquals(setOf("表示名", "NPU", "CPU"), targets.map { it.label }.toSet())
        assertTrue(targets.all { it.local })
        val sameNames = conversationStyleLocalTargets(emptyList(), LocalModelRoutingSettings(
            npuModelPath = "/a/model.litertlm", npuModelDisplayName = "同名",
            genericModelPath = "/b/model.litertlm", genericModelDisplayName = "同名",
        ))
        assertEquals(2, sameNames.map { it.label }.distinct().size)
        assertTrue(sameNames.all { it.label.startsWith("同名 [") })
    }

    @Test fun acceptedStyleSnapshotResolvesActualReroutedLocalModel() = runBlocking {
        val a = "/a/model.litertlm"
        val b = "/b/model.litertlm"
        val target = ConversationStyleModelTarget(requireNotNull(ConversationStyleSettings.localIdentity(b)), "fallback", "CPU", true)
        val settings = custom.copy(selected = NEUTRAL_STYLE).withModelOverride(target, preset.id)
        LocalConversationPolicy.withAnswerStyles(settings, a, false) {
            assertEquals(LocalConversationPolicy.SYSTEM_INSTRUCTION, LocalConversationPolicy.currentSystemInstruction())
            withContext(Dispatchers.IO) {
                assertTrue(LocalConversationPolicy.currentSystemInstruction(b).startsWith("短く。"))
                assertEquals(LocalConversationPolicy.SYSTEM_INSTRUCTION, LocalConversationPolicy.currentSystemInstruction(a))
            }
        }
        assertEquals(LocalConversationPolicy.SYSTEM_INSTRUCTION, LocalConversationPolicy.currentSystemInstruction(b))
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
