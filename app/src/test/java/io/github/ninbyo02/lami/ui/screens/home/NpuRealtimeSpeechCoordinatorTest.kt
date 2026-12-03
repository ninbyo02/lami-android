package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class NpuRealtimeSpeechCoordinatorTest {
    private val first = "動きやすい服装を選んでから出かけましょう。"
    private class Harness(
        eligible: Boolean = true,
        shortPhrases: Boolean = false,
        sanitize: (String) -> String = { it.trimStart() },
    ) {
        val id = NpuRealtimeSpeechIdentity(101, 7, 19)
        var current: NpuRealtimeSpeechIdentity? = id
        var allowed = true
        val spoken = mutableListOf<String>()
        val starts = mutableListOf<Int>()
        val stops = mutableListOf<Int>()
        var closes = 0
        var blocks = 0
        val coordinator = NpuRealtimeSpeechCoordinator(
            eligible, { current }, { allowed }, sanitize,
            { starts += it }, { _, text -> spoken += text }, { closes++ },
            { stops += it }, { blocks++ }, {}, "test", shortPhrases,
        )
        init { coordinator.claim(id) }
    }

    @Test fun fencedCodeDoesNotStopOrReplaceItsSurroundingProseAtAnyStreamingPartition() {
        val first = "これから手順を分かりやすく説明します。"
        val last = "ここから後半の説明です。最後まで読み上げます。"
        val source = "$first\n```python\n読まないコードです。\n```\n$last"
        for (short in listOf(false, true)) for (size in listOf(1, 2, 3, 7, 31, source.length)) {
            val h = Harness(shortPhrases = short, sanitize = { sanitizeAssistantTextForTts(it, preserveLayout = short) })
            var partial = ""
            for (delta in source.chunked(size)) { partial += delta; h.coordinator.append(partial) }
            h.coordinator.prepareFinal(true)
            assertTrue("partition=$size; short=$short", h.coordinator.finish(source))
            h.coordinator.closeGeneration()
            assertEquals(first + last, h.spoken.joinToString("").filterNot(Char::isWhitespace))
            assertFalse(h.coordinator.cancelled)
            assertTrue(h.stops.isEmpty())
            assertEquals(1, h.closes)
        }
    }

    @Test fun semanticSpansKeepTheNpuPrefixStableWithoutReadingCodeOrDroppingUnits() {
        val source = "手順を説明します。\n```text\n- ```\n読まないコードです。\n```\n" +
            "重さは5㎏です。設定は`some_very_long_variable_name_that_exceeds_thirtytwo_characters`です。"
        val expected = "手順を説明します。重さは5キログラムです。設定はコードです。"
        for (short in listOf(false, true)) for (size in listOf(1, 2, 3, 7, 31, source.length)) {
            val h = Harness(shortPhrases = short, sanitize = { sanitizeAssistantTextForTts(it, preserveLayout = short) })
            var partial = ""
            for (delta in source.chunked(size)) { partial += delta; h.coordinator.append(partial) }
            h.coordinator.prepareFinal(true)
            assertTrue(h.coordinator.finish(source))
            h.coordinator.closeGeneration()
            assertEquals("partition=$size; short=$short", expected, h.spoken.joinToString("").filterNot(Char::isWhitespace))
            assertFalse(h.coordinator.cancelled)
            assertTrue(h.stops.isEmpty())
            assertEquals(1, h.closes)
        }
    }

    @Test fun partialAndFinalTailAreDeliveredOnceAndSuccessfulDrainIsNotStopped() {
        val h = Harness()
        h.coordinator.append("\n" + first)
        h.coordinator.prepareFinal(true)
        assertTrue(h.coordinator.finish(first + "最後の説明"))
        h.coordinator.closeGeneration()
        assertEquals(first + "最後の説明", h.spoken.joinToString(""))
        assertEquals(1, h.closes)
        assertTrue(h.stops.isEmpty())
        assertEquals(listOf(19, 19), h.starts)
    }

    @Test fun citationDestinationIsNeverQueuedAsSpeech() {
        val h = Harness()
        val partialLink = "[気象庁](https://www.jma.go.jp/bosai/forecast/#area_type=offices&area_code=130000"
        h.coordinator.append(first + "出典: " + partialLink)
        assertEquals(first, h.spoken.joinToString(""))

        val completeText = first + "出典: " + partialLink + ")の予報を要約。"
        h.coordinator.append(completeText)
        h.coordinator.prepareFinal(true)

        assertTrue(h.coordinator.finish(sanitizeAssistantTextForTts(completeText)))
        assertEquals(first + "出典: 気象庁の予報を要約。", h.spoken.joinToString(""))
        assertTrue(h.stops.isEmpty())
    }

    @Test fun revisionStopsItsPlaybackAndBlocksWholeFallback() {
        val h = Harness()
        h.coordinator.append(first)
        h.coordinator.append("別の内容に変更しました。")
        h.coordinator.prepareFinal(true)
        assertTrue(h.coordinator.hasOwner)
        assertTrue(h.coordinator.cancelled)
        assertTrue(h.coordinator.suppressFallback)
        assertFalse(h.coordinator.finish("別の内容に変更しました。"))
        assertEquals(listOf(19), h.stops)
        assertEquals(listOf(first), h.spoken)
        assertTrue(h.blocks > 0)
    }

    @Test fun lateCallbackAfterChatSwitchCannotTouchNewPlayback() {
        val h = Harness()
        h.coordinator.append(first)
        h.current = h.id.copy(requestId = 102, chatId = 8)
        h.coordinator.append(first + "追加の案内です。")
        h.coordinator.closeGeneration()
        assertEquals(listOf(first), h.spoken)
        assertTrue(h.stops.isEmpty())
        assertEquals(0, h.closes)
        assertEquals(0, h.blocks)
    }

    @Test fun OnlyValidatedEmptyOwnerCanHandOffAndUserStopRemainsEffective() {
        val h = Harness()
        h.coordinator.cancel("temporary_delivery_unavailable")
        h.coordinator.prepareFinal(false)
        assertTrue(h.coordinator.hasOwner)
        h.allowed = false
        h.coordinator.prepareFinal(true)
        assertTrue(h.coordinator.hasOwner)
        h.allowed = true
        h.coordinator.prepareFinal(true)
        assertFalse(h.coordinator.hasOwner)
        assertFalse(h.coordinator.suppressFallback)
        assertTrue(h.spoken.isEmpty())
    }

    @Test fun IneligibleRouteNeverClaimsOrEmitsSpeech() {
        val h = Harness(eligible = false)
        h.coordinator.append(first)
        h.coordinator.prepareFinal(true)
        assertFalse(h.coordinator.finish(first))
        assertFalse(h.coordinator.hasOwner)
        assertTrue(h.spoken.isEmpty())
        assertTrue(h.starts.isEmpty())
    }
}
