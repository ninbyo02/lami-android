package io.github.ninbyo02.lami.tts

import android.os.Bundle
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.io.File
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowTextToSpeech

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, shadows = [ControlledTextToSpeechShadow::class])
@LooperMode(LooperMode.Mode.PAUSED)
class AndroidTtsControllerTest {
    private lateinit var controller: AndroidTtsController
    private lateinit var engine: ControlledTextToSpeechShadow
    private lateinit var playback: LiveVoicePlayback

    @Before
    fun setUp() {
        playback = LiveVoicePlayback()
        controller = AndroidTtsController(RuntimeEnvironment.getApplication(), requireOfflineJapanese = false, playback = playback)
        engine = shadowOf(ShadowTextToSpeech.getLastTextToSpeechInstance()) as ControlledTextToSpeechShadow
    }

    @After
    fun tearDown() {
        controller.shutdown()
        drainMain()
    }

    @Test
    fun `passes the contextual postal reading to Android speech synthesis`() {
        LamiPostalPronunciation.prepare()
        initialize()
        controller.speak("大阪市浪速区日本橋です。")
        drainMain()
        assertEquals("おおさかしなにわくにっぽんばしです。", engine.lastSpokenText)
    }

    @Test
    fun `next sentence reaches native TTS before current sentence finishes`() {
        initialize()
        controller.speakQueued("最初です。")
        drainMain()
        assertEquals(TextToSpeech.QUEUE_FLUSH, engine.requests.single().queueMode)
        val firstId = engine.requests.single().id

        controller.speakQueued("次です。")
        controller.speakQueued("最後です。")
        drainMain()

        assertEquals(listOf("最初です。", "次です。"), engine.spokenTextList.toList())
        assertEquals(TextToSpeech.QUEUE_ADD, engine.requests.last().queueMode)
        val secondId = engine.requests.last().id
        assertTrue(controller.isSpeaking.value)

        engine.utteranceProgressListener.onDone(firstId)
        drainMain()
        assertEquals(listOf("最初です。", "次です。", "最後です。"), engine.spokenTextList.toList())
        assertEquals(TextToSpeech.QUEUE_ADD, engine.requests.last().queueMode)
        val thirdId = engine.requests.last().id
        assertTrue(controller.isSpeaking.value)

        // A duplicate callback must not consume the following sentence's slot.
        engine.utteranceProgressListener.onDone(firstId)
        drainMain()
        assertEquals(3, engine.requests.size)
        assertTrue(controller.isSpeaking.value)

        engine.utteranceProgressListener.onDone(secondId)
        drainMain()
        assertTrue(controller.isSpeaking.value)
        engine.utteranceProgressListener.onDone(thirdId)
        drainMain()
        assertFalse(controller.isSpeaking.value)
    }

    @Test
    fun `a reply rests between sentences without releasing the speech queue`() {
        initialize()
        controller.speak("はい、聞こえます。次の文です。最後の文です。")
        drainMain()
        assertEquals(listOf("はい、聞こえます。", "次の文です。"), engine.spokenTextList.toList())
        val (first, second) = engine.requests
        val callbacks = engine.utteranceProgressListener
        val speaking = LiveVoicePlaybackState(LiveVoiceOutput.ANDROID_REPLY, LiveVoiceMouth.SMALL)
        val ready = LiveVoicePlaybackState(LiveVoiceOutput.ANDROID_REPLY, LiveVoiceMouth.CLOSED, isSentencePause = true)

        callbacks.onStart(first.id)
        drainMain()
        assertEquals(speaking, playback.state.value)
        callbacks.onDone(first.id)
        callbacks.onStart(second.id)
        drainMain()
        assertEquals(listOf("はい、聞こえます。", "次の文です。", "最後の文です。"), engine.spokenTextList.toList())
        assertEquals(ready, playback.state.value)
        assertTrue(controller.isSpeaking.value)

        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofMillis(ANDROID_SENTENCE_POSE_MS))
        assertEquals(speaking, playback.state.value)

        callbacks.onDone(second.id)
        callbacks.onStart(engine.requests.last().id)
        drainMain()
        assertEquals(ready, playback.state.value)
        controller.stop()
        main.idleFor(Duration.ofMillis(ANDROID_SENTENCE_POSE_MS))
        assertEquals(LiveVoicePlaybackState(), playback.state.value)
        assertFalse(controller.isSpeaking.value)
    }

    @Test
    fun `initialization preserves sentence boundaries and prefetch limit`() {
        controller.speakQueued("準備中の最初です。")
        controller.speakQueued("準備中の次です。")
        controller.speakQueued("準備中の最後です。")
        drainMain()
        assertTrue(engine.spokenTextList.isEmpty())

        initialize()

        assertEquals(listOf("準備中の最初です。", "準備中の次です。"), engine.spokenTextList.toList())
        assertEquals(listOf(TextToSpeech.QUEUE_FLUSH, TextToSpeech.QUEUE_ADD), engine.requests.map { it.queueMode })
        engine.utteranceProgressListener.onDone(engine.requests.first().id)
        drainMain()
        assertEquals(
            listOf("準備中の最初です。", "準備中の次です。", "準備中の最後です。"),
            engine.spokenTextList.toList(),
        )
    }

    @Test
    fun `stop discards buffered sentences and ignores every late callback`() {
        initialize()
        controller.speakQueued("最初です。")
        controller.speakQueued("先読みです。")
        controller.speakQueued("停止後は読みません。")
        drainMain()
        val stoppedIds = engine.requests.map { it.id }

        controller.stop()
        drainMain()
        for (id in stoppedIds) {
            engine.utteranceProgressListener.onStart(id)
            engine.utteranceProgressListener.onDone(id)
            engine.utteranceProgressListener.onError(id, TextToSpeech.ERROR_SYNTHESIS)
            engine.utteranceProgressListener.onStop(id, true)
        }
        drainMain()

        assertTrue(engine.isStopped)
        assertFalse(controller.isSpeaking.value)
        assertEquals(listOf("最初です。", "先読みです。"), engine.spokenTextList.toList())

        controller.speakQueued("再開します。")
        drainMain()
        assertEquals("再開します。", engine.lastSpokenText)
        assertEquals(TextToSpeech.QUEUE_FLUSH, engine.requests.last().queueMode)
        assertTrue(controller.isSpeaking.value)
    }

    @Test
    fun `stop before initialization discards pending sentences`() {
        controller.speakQueued("まだ準備中です。")
        controller.speakQueued("こちらも読みません。")
        controller.stop()
        drainMain()

        initialize()

        assertTrue(engine.spokenTextList.isEmpty())
        assertFalse(controller.isSpeaking.value)
    }

    @Test
    fun `replacement ignores old callbacks and discards old buffered tail`() {
        initialize()
        controller.speakQueued("古い最初です。")
        controller.speakQueued("古い先読みです。")
        controller.speakQueued("古い末尾です。")
        drainMain()
        val replacedIds = engine.requests.map { it.id }

        controller.speak("新しい回答です。")
        drainMain()
        val replacementId = engine.requests.last().id
        assertEquals(TextToSpeech.QUEUE_FLUSH, engine.requests.last().queueMode)
        assertFalse(replacedIds.contains(replacementId))

        for (id in replacedIds) {
            engine.utteranceProgressListener.onStart(id)
            engine.utteranceProgressListener.onStop(id, true)
            engine.utteranceProgressListener.onDone(id)
            engine.utteranceProgressListener.onError(id, TextToSpeech.ERROR_SYNTHESIS)
        }
        drainMain()

        assertEquals(listOf("古い最初です。", "古い先読みです。", "新しい回答です。"), engine.spokenTextList.toList())
        assertTrue(controller.isSpeaking.value)

        engine.utteranceProgressListener.onDone(replacementId)
        drainMain()
        assertFalse(controller.isSpeaking.value)
    }

    @Test
    fun `replacement before initialization keeps only latest speech`() {
        controller.speakQueued("古い回答です。")
        controller.speak("新しい回答です。")
        controller.speakQueued("新しい続きです。")
        drainMain()

        initialize()

        assertEquals(listOf("新しい回答です。", "新しい続きです。"), engine.spokenTextList.toList())
        assertEquals(listOf(TextToSpeech.QUEUE_FLUSH, TextToSpeech.QUEUE_ADD), engine.requests.map { it.queueMode })
    }

    @Test
    fun `initialization failure clears busy state and rejects later requests`() {
        controller.speakQueued("準備ができたら読み上げます。")
        drainMain()
        assertTrue(controller.isSpeaking.value)

        engine.onInitListener.onInit(TextToSpeech.ERROR)
        drainMain()

        assertFalse(controller.isSpeaking.value)
        assertTrue(engine.requests.isEmpty())

        controller.speakQueued("初期化に失敗したので読みません。")
        controller.speak("こちらも読みません。")
        drainMain()

        assertFalse(controller.isSpeaking.value)
        assertTrue(engine.requests.isEmpty())
    }

    @Test
    fun `shutdown before initialization ignores late initialization success`() {
        controller.speakQueued("終了後は読みません。")
        drainMain()
        val initializationListener = engine.onInitListener

        controller.shutdown()
        drainMain()
        initializationListener.onInit(TextToSpeech.SUCCESS)
        controller.speakQueued("遅い初期化でも再開しません。")
        drainMain()

        assertTrue(engine.isShutdown)
        assertTrue(engine.isStopped)
        assertTrue(engine.requests.isEmpty())
        assertFalse(controller.isSpeaking.value)
    }

    @Test
    fun `interrupted current utterance cancels native lookahead and pending tail`() {
        initialize()
        controller.speakQueued("最初です。")
        controller.speakQueued("先読みです。")
        controller.speakQueued("割り込み後は読みません。")
        drainMain()
        val interruptedIds = engine.requests.map { it.id }

        engine.utteranceProgressListener.onStop(interruptedIds.first(), true)
        drainMain()

        assertTrue(engine.isStopped)
        assertFalse(controller.isSpeaking.value)
        assertEquals(listOf("最初です。", "先読みです。"), engine.spokenTextList.toList())

        interruptedIds.forEach { id ->
            engine.utteranceProgressListener.onStart(id)
            engine.utteranceProgressListener.onDone(id)
        }
        drainMain()
        assertFalse(controller.isSpeaking.value)
        assertEquals(2, engine.requests.size)
    }

    @Test
    fun `stop suppresses queued stale speaking notification`() {
        initialize()
        val states = mutableListOf<Boolean>()
        controller.setOnPlaybackStateChanged(states::add)

        controller.speakQueued("すぐに停止します。")
        controller.stop()
        drainMain()

        assertEquals(listOf(false), states)
        assertFalse(controller.isSpeaking.value)
    }

    @Test
    fun `rejected replacement stops previous native audio and ignores old callbacks`() {
        initialize()
        controller.speakQueued("古い最初です。")
        controller.speakQueued("古い先読みです。")
        controller.speakQueued("古い末尾です。")
        drainMain()
        val replacedIds = engine.requests.map { it.id }
        assertFalse(engine.isStopped)
        engine.rejectedText = "拒否される回答です。"

        controller.speak("拒否される回答です。")
        drainMain()

        assertTrue(engine.isStopped)
        assertFalse(controller.isSpeaking.value)
        assertEquals(TextToSpeech.QUEUE_FLUSH, engine.requests.last().queueMode)
        assertEquals(listOf("古い最初です。", "古い先読みです。"), engine.spokenTextList.toList())

        (replacedIds + engine.requests.last().id).forEach { id ->
            engine.utteranceProgressListener.onStart(id)
            engine.utteranceProgressListener.onDone(id)
        }
        drainMain()
        assertFalse(controller.isSpeaking.value)
        assertEquals(3, engine.requests.size)

        controller.speakQueued("次の回答です。")
        drainMain()
        assertEquals("次の回答です。", engine.lastSpokenText)
        assertEquals(TextToSpeech.QUEUE_FLUSH, engine.requests.last().queueMode)
        assertTrue(controller.isSpeaking.value)
    }

    @Test
    fun `rejected lookahead preserves current audio and allows following sentence`() {
        initialize()
        controller.speakQueued("最初です。")
        drainMain()
        val firstId = engine.requests.single().id
        engine.rejectedText = "拒否される先読みです。"

        controller.speakQueued("拒否される先読みです。")
        drainMain()
        val rejectedId = engine.requests.last().id
        assertEquals(TextToSpeech.QUEUE_ADD, engine.requests.last().queueMode)
        assertFalse(engine.isStopped)
        assertTrue(controller.isSpeaking.value)

        controller.speakQueued("次は読めます。")
        drainMain()
        val nextId = engine.requests.last().id
        assertEquals(listOf("最初です。", "次は読めます。"), engine.spokenTextList.toList())
        assertEquals(TextToSpeech.QUEUE_ADD, engine.requests.last().queueMode)

        engine.utteranceProgressListener.onDone(rejectedId)
        engine.utteranceProgressListener.onDone(firstId)
        drainMain()
        assertTrue(controller.isSpeaking.value)
        engine.utteranceProgressListener.onDone(nextId)
        drainMain()
        assertFalse(controller.isSpeaking.value)
    }

    private fun initialize() {
        engine.onInitListener.onInit(TextToSpeech.SUCCESS)
        drainMain()
    }

    private fun drainMain() {
        shadowOf(Looper.getMainLooper()).idle()
    }
}

/** Keep native submission observable while callbacks remain under each test's control. */
@Implements(TextToSpeech::class)
class ControlledTextToSpeechShadow : ShadowTextToSpeech() {
    data class Request(val id: String, val queueMode: Int)
    data class FileRequest(val text: String, val file: File, val id: String)

    val requests = mutableListOf<Request>()
    val fileRequests = mutableListOf<FileRequest>()
    var rejectedText: String? = null

    @Implementation
    public override fun speak(text: CharSequence, queueMode: Int, params: Bundle?, utteranceId: String?): Int {
        requests += Request(requireNotNull(utteranceId), queueMode)
        if (text.toString() == rejectedText) return TextToSpeech.ERROR
        // The standard shadow automatically completes non-null utterance IDs on the
        // main looper. Retain its recording without synthesizing those callbacks.
        return super.speak(text, queueMode, params, null)
    }

    @Implementation
    public override fun synthesizeToFile(text: CharSequence, params: Bundle?, file: File, utteranceId: String): Int {
        fileRequests += FileRequest(text.toString(), file, utteranceId)
        return TextToSpeech.SUCCESS
    }
}
