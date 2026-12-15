package io.github.ninbyo02.lami.ui.screens.home

import org.junit.Assert.*
import org.junit.Test

class LiveConversationAudioMemoryTest {
    private val scope = LiveMemoryScope(1, 2, "voice-model")
    private val frames = listOf(ChatLiveCameraFrame(byteArrayOf(1), 1_000))

    @Test fun anAudioOnlyExplanationCanBeInterruptedAndContinuedWithoutAnImage() {
        val memory = LiveConversationMemory { 1_000L }
        val first = memory.prepare(scope, "散歩の楽しさを説明して", emptyList(), allowImages = false)
        memory.interrupt(first.turn, emptyList())
        val next = memory.prepare(scope, "さっきの説明の続きをお願い", emptyList(), allowImages = false)
        assertNull(next.clarification); assertTrue(next.frames.isEmpty())
        assertTrue(next.turn!!.context.contains("散歩の楽しさ"))
    }

    @Test fun turningCameraOffKeepsTextButCannotReuseTheInterruptedImage() {
        val memory = LiveConversationMemory { 1_000L }
        val first = memory.prepare(scope, "この機械について説明して", frames)
        memory.interrupt(first.turn, frames)
        memory.discardImages()
        val next = memory.prepare(scope, "さっきの説明の続きをお願い", emptyList(), allowImages = false)
        assertNull(next.clarification); assertTrue(next.frames.isEmpty())
        assertTrue(next.turn!!.context.contains("この機械"))
    }

    @Test fun audioOnlyFollowUpsCannotRestoreAnOldSearchImage() {
        val memory = LiveConversationMemory { 1_000L }
        val first = memory.prepare(scope, "この照明の候補を探して", frames)
        memory.rememberSearch(first.turn, LiveVisualSearchSeed("この照明の候補を探して",
            observation = LiveVisualSearchObservation("照明", listOf("丸い"), emptyList())), frames)
        memory.complete(first.turn, "照明の候補です。")
        val next = memory.prepare(scope, "さっきの候補、もっと安いものを探して", emptyList(), allowImages = false)
        assertTrue(next.frames.isEmpty()); assertNull(next.search); assertNotNull(next.clarification)
    }

    @Test fun aNamedTopicResumesItsLatestConditionsAfterAnUnrelatedSearchAndAnExtendedConversation() {
        var now = 1_000L
        val memory = LiveConversationMemory { now }
        val yokohama = "今週末、横浜で子ども向けのイベントをネットで調べて"
        val first = search(memory, yokohama, "横浜 子ども向け イベント")
        val indoors = liveSearchConditionUpdates("屋内だけで")!!
        memory.rememberSearch(first.turn, first.search!!.copy(
            textSubject = "横浜 子ども向け イベント",
            conditions = mergeLiveSearchConditions(first.search.conditions, indoors),
        ), emptyList())
        memory.complete(first.turn, "横浜のイベントが見つかりました。")

        now += 2_000
        val other = search(memory, "無料の京都の博物館をネットで調べて", "京都 博物館")
        memory.complete(other.turn, "京都の博物館を案内します。")
        repeat(10) { index -> complete(memory, "別の話題${index + 1}を話して") }
        now += LiveConversationMemory.RETENTION_MS + 1

        val returned = memory.prepare(scope, "横浜のイベントの話に戻って、日曜だけで探して", emptyList(), allowImages = false)
        val resumed = requireNotNull(returned.search)
        assertEquals("横浜 子ども向け イベント", resumed.textSubject)
        assertNull(resumed.previousTopic)
        assertEquals(listOf("日曜", "屋内"), resumed.conditions.map { it.text })
        val context = requireNotNull(returned.turn).context
        assertFalse(context.contains("京都"))
        assertFalse(context.contains("今週末"))
        assertFalse(context.contains("別の話題"))
    }

    @Test fun returningToATopicRestoresFocusWithoutStartingASearchAndKeepsRemovedFilters() {
        val memory = LiveConversationMemory { 1_000L }
        val event = search(memory, "屋内の横浜のイベントをネットで調べて", "横浜 イベント")
        memory.complete(event.turn, "候補があります。")
        val removed = memory.prepare(scope, "会場は指定しない", emptyList(), allowImages = false)
        memory.complete(removed.turn, "会場の条件を外しました。")
        val other = search(memory, "京都の図書館をネットで調べて", "京都 図書館")
        memory.complete(other.turn, "京都の図書館です。")

        val returned = memory.prepare(scope, "横浜のイベントの話に戻って", emptyList(), allowImages = false)
        assertNull(returned.clarification)
        assertNull(returned.search)
        assertTrue(returned.turn!!.context.contains("指定を外した種類：屋内・屋外"))
        memory.complete(returned.turn, "横浜のイベントの話ですね。")

        val next = memory.prepare(scope, "日曜日だけで探して", emptyList(), allowImages = false)
        assertEquals("横浜 イベント", next.search!!.textSubject)
        assertEquals(listOf("日曜日"), next.search.conditions.map { it.text })
        assertEquals(setOf(LiveSearchConditionKind.VENUE), next.search.removedConditions)
    }

    @Test fun backgroundSearchKeepsItsLatestConditionsAndDoesNotReplaceAnInterveningAnswer() {
        val memory = LiveConversationMemory { 1_000L }
        val lookup = search(memory, "今週末、横浜で子ども向けのイベントをネットで調べて", "横浜 イベント")
        assertTrue(memory.deferSearch(lookup.turn))

        val foreground = memory.prepare(scope, "お弁当の持ち物を教えて", emptyList(), allowImages = false)
        val filter = requireNotNull(liveSearchConditionUpdates("日曜だけで探して"))
        memory.rememberSearch(lookup.turn, requireNotNull(lookup.search).copy(conditions = filter), emptyList())
        assertSame(foreground.turn, memory.complete(foreground.turn, "飲み物を持っていくと便利です。"))

        assertTrue(memory.resumeSearch(lookup.turn))
        memory.complete(lookup.turn, "横浜の候補です。")
        val later = memory.prepare(scope, "横浜のイベントの話に戻って、屋内だけで探して", emptyList(), allowImages = false)
        assertEquals(listOf("日曜", "屋内"), requireNotNull(later.search).conditions.map { it.text })
    }

    @Test fun discardedBackgroundSearchCannotResumeOrChangeNewerConditions() {
        val memory = LiveConversationMemory { 1_000L }
        val lookup = search(memory, "横浜のイベントをネットで調べて", "横浜 イベント")
        assertTrue(memory.deferSearch(lookup.turn))
        memory.discardDeferredSearch(lookup.turn)
        val next = search(memory, "京都の図書館をネットで調べて", "京都 図書館")
        memory.rememberSearch(lookup.turn, requireNotNull(lookup.search).copy(textSubject = "古い検索"), emptyList())
        assertFalse(memory.resumeSearch(lookup.turn))
        memory.complete(next.turn, "京都の候補です。")
        assertTrue(memory.summary().orEmpty().contains("京都 図書館"))
        assertFalse(memory.summary().orEmpty().contains("古い検索"))
    }

    @Test fun observingAnImageAllowsDeferralWithoutLosingItsFrameOrLatestConditions() {
        val memory = LiveConversationMemory { 1_000L }
        val lookup = memory.prepare(scope, "この写真に似た照明の候補を探して", frames)
        assertFalse(memory.deferSearch(lookup.turn))
        val observed = requireNotNull(lookup.search).copy(
            observation = LiveVisualSearchObservation("照明", listOf("丸型"), emptyList()),
        )
        memory.rememberSearch(lookup.turn, observed, frames)
        assertTrue(memory.deferSearch(lookup.turn))

        val otherFrame = listOf(ChatLiveCameraFrame(byteArrayOf(2), 1_100))
        val aside = memory.prepare(scope, "LEDと蛍光灯の違いは？", otherFrame)
        assertNull(aside.search)
        assertFalse(memory.resumeSearch(lookup.turn))
        val conditions = requireNotNull(liveSearchConditionUpdates("予算は五千円まで"))
        memory.rememberSearch(lookup.turn, observed.copy(conditions = conditions), lookup.frames)
        assertSame(aside.turn, memory.complete(aside.turn, "LEDについての説明です。"))

        assertTrue(memory.resumeSearch(lookup.turn))
        memory.complete(lookup.turn, "元の照明の候補です。")
        val followUp = memory.prepare(scope, "同じ条件で別の候補を探して", otherFrame)
        assertArrayEquals(byteArrayOf(1), followUp.frames.single().jpeg)
        assertEquals(observed.observation, followUp.search?.observation)
        assertEquals(conditions, followUp.search?.conditions)
    }

    @Test fun turningOffTheCameraRevokesTheDeferredImageSearch() {
        val memory = LiveConversationMemory { 1_000L }
        val lookup = memory.prepare(scope, "この写真に似た照明の候補を探して", frames)
        val observed = requireNotNull(lookup.search).copy(
            observation = LiveVisualSearchObservation("照明", listOf("丸型"), emptyList()),
        )
        memory.rememberSearch(lookup.turn, observed, frames)
        assertTrue(memory.deferSearch(lookup.turn))
        memory.discardImages()
        memory.rememberSearch(lookup.turn, observed, frames)
        assertFalse(memory.ownsDeferredSearch(lookup.turn))
        assertFalse(memory.resumeSearch(lookup.turn))
        assertNull(memory.summary())
    }

    @Test fun anAmbiguousTopicRequiresANameAndDiscardedSummariesCannotBeRetrieved() {
        val memory = LiveConversationMemory { 1_000L }
        val first = search(memory, "横浜のイベントをネットで調べて", "横浜 イベント")
        memory.complete(first.turn, "横浜の候補です。")
        val second = search(memory, "京都のイベントをネットで調べて", "京都 イベント")
        memory.complete(second.turn, "京都の候補です。")
        val ambiguous = memory.prepare(scope, "イベントの話に戻って、探して", emptyList(), allowImages = false)
        assertNull(ambiguous.search)
        val clarification = requireNotNull(ambiguous.clarification)
        assertTrue(clarification.contains("横浜"))
        assertTrue(clarification.contains("京都"))

        val next = search(memory, "金沢のイベントをネットで調べて", "金沢 イベント")
        memory.prepare(scope, "この会話の記憶を消して", emptyList(), allowImages = false)
        memory.rememberSearch(next.turn, next.search!!, emptyList())
        val gone = memory.prepare(scope, "横浜のイベントの話に戻って、探して", emptyList(), allowImages = false)
        assertNull(gone.search)
        assertTrue(gone.clarification!!.contains("残っていません"))
        assertNull(memory.summary())
    }

    @Test fun aPreviousDiscussionCanBeSummarizedWithoutReplayingTheInterveningTurns() {
        val memory = LiveConversationMemory { 1_000L }
        complete(memory, "コーヒーの淹れ方を説明して", "蒸らしてから残りのお湯を注ぎます。")
        repeat(4) { index -> complete(memory, "寄り道の話題${index + 1}") }

        val returned = memory.prepare(scope, "コーヒーの話に戻って、手順をおさらいして", emptyList(), allowImages = false)
        assertNull(returned.search)
        assertTrue(returned.turn!!.context.contains("蒸らしてから"))
        assertFalse(returned.turn.context.contains("寄り道"))
    }

    @Test fun aLongConversationRetainsTheLatestDecisionAndPendingItemsByTopic() {
        var now = 1_000L
        val memory = LiveConversationMemory { now }
        complete(memory, "旅行の日程は土曜日に決めました")
        complete(memory, "帰りの時間はまだ未定です")
        complete(memory, "旅行の件、日曜日に変更")
        complete(memory, "会議は9時からです")
        complete(memory, "同窓会の日程は金曜日に決めました")
        repeat(25) {
            now += 45_000
            complete(memory, "別の話題${it + 1}を説明して", "一つ目の説明です。")
        }

        val review = memory.prepare(scope, "旅行の件、どこまで決めた？", emptyList(), allowImages = false)
        assertNull(review.search)
        assertNull(review.turn)
        assertEquals("日程は日曜日です。帰りの時間は未定です。", review.topicReviewReply)
        assertTrue(memory.summary().orEmpty().contains("会話メモ"))

        val returned = memory.prepare(scope, "旅行の話に戻って、帰りの候補を考えて", emptyList(), allowImages = false)
        val context = requireNotNull(returned.turn).context
        assertTrue(context.contains("日程は日曜日"))
        assertTrue(context.contains("帰りの時間はまだ未定"))
        assertFalse(context.contains("土曜"))
        assertFalse(context.contains("金曜"))
    }

    @Test fun correctionsToAReopenedTopicDoNotChangeAnotherTopicsFields() {
        val memory = LiveConversationMemory { 1_000L }
        complete(memory, "京都旅行の日程は土曜日に決めました。帰りの時間は保留です。")
        complete(memory, "大阪旅行の件、日程は月曜に決めました")
        val ambiguous = memory.prepare(scope, "旅行の件、どこまで決めた？", emptyList(), allowImages = false)
        assertTrue(ambiguous.topicReviewReply.orEmpty().contains("京都旅行"))
        assertTrue(ambiguous.topicReviewReply.orEmpty().contains("大阪旅行"))

        complete(memory, "京都旅行の話に戻って、日程は日曜に変更、帰りの時間は18時です")
        val kyoto = memory.prepare(scope, "京都旅行の件どこまで決まりましたか", emptyList(), allowImages = false)
        val osaka = memory.prepare(scope, "大阪旅行の件、どこまで決めた？", emptyList(), allowImages = false)
        assertEquals("日程は日曜です。帰りの時間は18時です。", kyoto.topicReviewReply)
        assertEquals("日程は月曜です。", osaka.topicReviewReply)
    }

    @Test fun incompleteAndUncertainUpdatesCannotBecomeTopicDecisions() {
        val memory = LiveConversationMemory { 1_000L }
        complete(memory, "旅行の日程は土曜に決めました")
        complete(memory, "旅行の件、日程は日曜に変更ですか？", "日曜に変更しました。")
        val update = memory.prepare(scope, "旅行の件、日程は月曜に変更", emptyList(), allowImages = false)
        memory.interrupt(update.turn)
        memory.complete(update.turn, "月曜に変更しました。")
        val action = memory.prepare(scope, "旅行の件、日程は水曜に変更", emptyList(), allowImages = false)
        memory.markRemote(action.turn)
        memory.complete(action.turn, "操作の依頼を受け付けました。")
        val review = memory.prepare(scope, "旅行の件、どこまで決めた？", emptyList(), allowImages = false)
        assertEquals("日程は土曜です。", review.topicReviewReply)

        val late = memory.prepare(scope, "旅行の件、日程は火曜に変更", emptyList(), allowImages = false)
        memory.prepare(scope, "この会話の記憶を消して", emptyList(), allowImages = false)
        memory.complete(late.turn, "火曜に変更しました。")
        val cleared = memory.prepare(scope, "旅行の件、どこまで決めた？", emptyList(), allowImages = false)
        assertTrue(cleared.topicReviewReply.orEmpty().contains("ありません"))
    }

    private fun search(memory: LiveConversationMemory, question: String, subject: String): LiveMemoryRequest {
        val request = memory.prepare(scope, question, emptyList(), allowImages = false,
            textSearchSubject = liveTextSearchSubject(question, cameraEnabled = false))
        memory.rememberSearch(request.turn, requireNotNull(request.search).copy(textSubject = subject, previousTopic = null), emptyList())
        return request
    }

    private fun complete(memory: LiveConversationMemory, text: String, reply: String = "分かりました。") {
        val turn = memory.prepare(scope, text, emptyList(), allowImages = false)
        memory.complete(turn.turn, reply)
    }
}
