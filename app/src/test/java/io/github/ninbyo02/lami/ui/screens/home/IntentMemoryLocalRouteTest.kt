package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.memory.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class IntentMemoryLocalRouteTest {
    @Test fun managementAndContextReviewNeverReachClassifierOrDeviceDispatcher() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val candidate = intentCandidate(IntentMemoryKind.PC_ALIAS, "メイン機", IntentMemoryTarget.PC_WAKE, "r1")!!
        val draft = IntentMemoryDraft.Save(candidate)
        var reviewed: IntentMemoryDraft? = null
        val command = LayaLocalDeviceCommand.ManageMemory(draft)
        assertTrue(command.privateMemoryReview)
        assertNull(layaLocalDeviceCommand("「メイン機」をPCの別名として覚えて"))
        assertNull(layaLocalDeviceCommand("それを消して"))
        val reply = runLayaLocalDevice(context, command, { error("must not classify") },
            onMemoryDraft = { reviewed = it }, onPhoneObservation = { error("must not observe") }) { true }
        assertEquals(draft, reviewed)
        assertTrue(reply!!.contains("承認するまで保存しません"))
        reviewed = null
        assertNull(runLayaLocalDevice(context, command, { error("must not classify") },
            onMemoryDraft = { reviewed = it }) { false })
        assertNull(reviewed)
        assertTrue(runLayaLocalDevice(context, command, { error("must not classify") }) { true }!!
            .contains("保存も機器操作もしていません"))
        val contextual = LayaLocalDeviceCommand.ReviewContext("再指示してください。機器操作はしていません。")
        assertTrue(contextual.privateMemoryReview)
        assertEquals(contextual.reply, runLayaLocalDevice(context, contextual, { error("must not classify") },
            onMemoryDraft = { error("must not save") }, onPhoneObservation = { error("must not observe") }) { true })
        assertNull(runLayaLocalDevice(context, contextual, { error("must not classify") }) { false })
    }
}
