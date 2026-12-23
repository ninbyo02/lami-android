package io.github.ninbyo02.lami.ui.screens.home

import io.github.ninbyo02.lami.asr.foundation.vad.VadEvent
import kotlinx.coroutines.*
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class LiveConversationSpeechCaptureTest {
    private class Fixture(
        enableFollowUp: Boolean = false,
        val enableRetry: Boolean = false,
        screenSharing: Boolean = false,
        speakerDuplexEnabled: Boolean = true,
        headsetConnected: Boolean = false,
    ) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val final = CompletableDeferred<ChatLiveSpeechResult>()
        lateinit var callbacks: ChatLiveSpeechCallbacks
        var reply = LiveSpeechReplyState(true, true, "京都なら嵐山がおすすめです。")
        var stops = 0
        var now = 100L
        val followUp = if (enableFollowUp) LiveConversationFollowUp({ now }) else null
        var embedding: FloatArray? = floatArrayOf(1f, 0f)
        var reference: FloatArray? = null
        var echoReady = false
        var requireAddress = false
        var continuation: LiveSpeechContinuation? = null
        var cameraControls = false
        var overlap = false
        var unclearTranscript: Boolean? = null
        var retryCalls = 0
        val isolated = FloatArray(7_680) { 0.04f }
        var decode: suspend (FloatArray) -> ChatLiveSpeechResult = {
            ChatLiveSpeechResult.Recognized("もう少し短く")
        }
        val phases = mutableListOf<LiveSpeechCapturePhase>()
        val frames = listOf(ChatLiveCameraFrame(byteArrayOf(1), 100))
        val backchannels = LiveConversationBackchannelController(scope, { now }, { null }, {}, {})
        val verification = object : LiveSpeakerVerification {
            override val canSeparate: Boolean get() = enableRetry && reference != null

            override suspend fun replaceReference(waveform: FloatArray?) {
                replaceSpeaker(waveform?.let { embedding?.copyOf() })
            }

            override suspend fun match(waveform: FloatArray?): LiveSpeakerMatch =
                liveSpeakerDecision(liveSpeakerSimilarity(reference, waveform?.let { embedding }))

            override suspend fun checkFollowUp(
                waveform: FloatArray?,
                unclearTranscript: Boolean,
                retry: (suspend (FloatArray) -> ChatLiveSpeechResult?)?,
            ): LiveFollowUpSpeakerCheck {
                this@Fixture.unclearTranscript = unclearTranscript
                val match = match(waveform)
                val recovered = if (overlap && unclearTranscript && match == LiveSpeakerMatch.SAME) retry?.invoke(isolated)
                    else null
                return LiveFollowUpSpeakerCheck(match, overlap, recovered)
            }
        }
        val capture = LiveConversationSpeechCapture(
            recognition = ChatLiveSpeechRecognition { callbacks = it; final.await() },
            current = { reply },
            interrupt = { stops++; reply = reply.copy(busy = false, speaking = false, readingReply = false); true },
            framesAt = { _, _ -> frames }, backchannels = backchannels, backchannelEnabled = false,
            headset = { headsetConnected }, requireAddress = { requireAddress }, clock = { now },
            status = { phases += it }, echoReady = { echoReady = it },
            continuation = { continuation },
            appControl = { cameraControls && (!requireAddress || liveSpeechHasAddress(it)) &&
                liveCameraVoiceCommand(it)?.enabled != null },
            followUp = followUp,
            speakerVerification = verification.takeIf { enableFollowUp },
            recognizeSeparated = if (enableRetry) { waveform -> retryCalls++; decode(waveform) } else null,
            includeFollowUpFrames = screenSharing,
            speakerDuplexEnabled = speakerDuplexEnabled,
        )
        suspend fun begin(safe: Boolean = true) {
            callbacks.audioFeedback.onEchoCancellationReady(safe)
            callbacks.onSpeechStart()
        }
        suspend fun speechActivity(speaking: Boolean) {
            callbacks.audioFeedback.onSpeechActivity(LiveSpeechActivity(speaking))
        }
        fun captureVoice(frames: Int = 42) {
            val voicedFrame = ByteArray(640) { if (it % 2 == 0) 0 else 12 }
            ChatLiveSpeechActivityDetector(callbacks.audioFeedback.speakerAudio).use { detector ->
                repeat(frames) { detector.accept(voicedFrame, voicedFrame.size) }
            }
        }
        fun allowFollowUp() {
            requireAddress = true
            reply = LiveSpeechReplyState(false, false, "先ほどの説明です。")
            replaceSpeaker(floatArrayOf(1f, 0f))
            checkNotNull(followUp).observe(LiveMemoryTurn(""), ready = true)
        }
        fun finish(text: String) {
            callbacks.onPartialTranscript(text)
            now = maxOf(now, 500)
            callbacks.onSpeechEnd()
            final.complete(ChatLiveSpeechResult.Recognized(text))
        }
        fun replaceSpeaker(sample: FloatArray?) {
            reference?.fill(0f)
            reference = sample
        }
        override fun close() { replaceSpeaker(null); backchannels.close(); scope.cancel() }
    }

    @Test fun anUnusablePrimaryTranscriptUsesSeparatedPcmOnceAndKeepsTheOriginalBoundary() = runBlocking {
        Fixture(enableFollowUp = true, enableRetry = true).use { f ->
            f.allowFollowUp()
            f.overlap = true
            f.decode = { samples ->
                assertSame(f.isolated, samples)
                ChatLiveSpeechResult.Recognized("もう少し短く。")
            }
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            assertTrue(f.callbacks.audioFeedback.canRetryFollowUp())
            f.captureVoice()
            f.callbacks.onSpeechEnd()
            f.final.complete(ChatLiveSpeechResult.Recognized("明日のニュースです", microphonePauseAt = 80L))
            val result = task.await()
            assertEquals(1, f.retryCalls)
            assertEquals(LiveSpeechAddress.FOLLOW_UP, result.decision?.address)
            assertEquals(80L, result.timing.microphonePauseAt)
            assertEquals(100L, result.timing.boundaryAt)
            assertTrue(result.frames.isEmpty())
            assertEquals(LiveFollowUpRecognitionEvent(LiveFollowUpRecognitionOutcome.RECOVERED, retried = true),
                result.followUpRecognition)
            assertEquals(LiveSpeechCapturePhase.RECOGNIZING_AGAIN, f.phases.last())
        }
    }

    @Test fun screenSharingKeepsTheSpeechBoundaryFramesForFollowUpRequests() = runBlocking {
        Fixture(enableFollowUp = true, screenSharing = true).use { f ->
            f.allowFollowUp()
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.captureVoice()
            f.finish("もう少し短く")
            val result = task.await()
            assertEquals(LiveSpeechAddress.FOLLOW_UP, result.decision?.address)
            assertEquals(f.frames, result.frames)
        }
    }

    @Test fun anEmptyPrimaryResultCanRecoverButATransportFailureCannot() = runBlocking {
        for (failure in listOf(ChatLiveSpeechResult.NoSpeech, ChatLiveSpeechResult.Unavailable,
            ChatLiveSpeechResult.Failed("サービス切断"))
        ) {
            Fixture(enableFollowUp = true, enableRetry = true).use { f ->
                f.allowFollowUp()
                f.overlap = true
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.captureVoice()
                f.final.complete(failure)
                val result = task.await()
                if (failure == ChatLiveSpeechResult.NoSpeech) {
                    assertEquals(1, f.retryCalls)
                    assertEquals(LiveSpeechAddress.FOLLOW_UP, result.decision?.address)
                } else {
                    assertEquals(0, f.retryCalls)
                    assertSame(failure, result.speech)
                }
            }
        }
    }

    @Test fun diagnosticCountsDistinguishWordsSpeakerAndDecoder() = runBlocking {
        var stats = LiveFollowUpRecognitionStats()
        val attempts = listOf(
            ChatLiveSpeechResult.Recognized("明日のニュースです") to LiveFollowUpRecognitionOutcome.TRANSCRIPT_MISSED,
            ChatLiveSpeechResult.Unavailable to LiveFollowUpRecognitionOutcome.RETRY_UNAVAILABLE,
            null to LiveFollowUpRecognitionOutcome.SPEAKER_MISSED,
        )
        for ((decoded, expected) in attempts) {
            Fixture(enableFollowUp = true, enableRetry = true).use { f ->
                f.allowFollowUp()
                f.overlap = true
                if (decoded == null) f.embedding = null else f.decode = { decoded }
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.captureVoice()
                f.callbacks.audioFeedback.onFinalConfidence(0.30f)
                f.finish("もう少し短く")
                val result = task.await()
                assertEquals(true, f.unclearTranscript)
                assertEquals(LiveSpeechIntent.IGNORE, result.decision?.intent)
                assertTrue(result.needsAddress)
                val event = checkNotNull(result.followUpRecognition)
                assertEquals(expected, event.outcome)
                assertEquals(if (decoded == null) 0 else 1, f.retryCalls)
                stats = stats.record(event)
            }
        }
        assertEquals(LiveFollowUpRecognitionStats(retries = 2, transcriptMisses = 1, speakerMisses = 1,
            unavailable = 1, last = LiveFollowUpRecognitionOutcome.SPEAKER_MISSED), stats)
    }

    @Test fun aVerifiedRetryCanConfirmThePrimaryRequestAfterLosingItsLeadIn() = runBlocking {
        Fixture(enableFollowUp = true, enableRetry = true).use { f ->
            f.allowFollowUp()
            f.overlap = true
            f.decode = { ChatLiveSpeechResult.Recognized("わかりやすくして。") }
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.captureVoice()
            f.callbacks.audioFeedback.onFinalConfidence(0.30f)
            f.finish("もう少し分かりやすくして")
            val captured = task.await()
            assertEquals("もう少し分かりやすくして", captured.decision?.text)
            assertEquals(LiveSpeechAddress.FOLLOW_UP, captured.decision?.address)
            assertEquals(LiveFollowUpRecognitionOutcome.RECOVERED, captured.followUpRecognition?.outcome)
            assertEquals(1, f.retryCalls)
            assertTrue(captured.frames.isEmpty())
        }
    }

    @Test fun aPartialRetryCannotSupplyAnUnconfirmedOrConflictingRevision() = runBlocking {
        for ((text, decoded) in listOf(
            "明日のニュースです" to "詳しく",
            "もう少し短く" to "分かりやすくして",
            "もう少し詳しく説明して" to "詳しく説明して。テレビをつけて",
            "もう少し詳しく説明して" to "ラミィ、詳しく説明して",
        )) {
            Fixture(enableFollowUp = true, enableRetry = true).use { f ->
                f.allowFollowUp()
                f.overlap = true
                f.decode = { ChatLiveSpeechResult.Recognized(decoded) }
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.captureVoice()
                f.callbacks.audioFeedback.onFinalConfidence(0.30f)
                f.finish(text)
                val captured = task.await()
                assertEquals(text, LiveSpeechIntent.IGNORE, captured.decision?.intent)
                assertEquals(LiveFollowUpRecognitionOutcome.TRANSCRIPT_MISSED, captured.followUpRecognition?.outcome)
                assertEquals(1, f.retryCalls)
            }
        }
    }

    @Test fun aVerifiedSeparatedDirectiveCanRecoverAPrecedingUnusableTranscript() = runBlocking {
        Fixture(enableFollowUp = true, enableRetry = true).use { f ->
            f.allowFollowUp()
            f.overlap = true
            f.decode = { ChatLiveSpeechResult.Recognized("詳しく説明して。") }
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.captureVoice()
            f.finish("明日のニュースです")
            val captured = task.await()
            assertEquals("詳しく説明して", captured.decision?.text)
            assertEquals(LiveSpeechAddress.FOLLOW_UP, captured.decision?.address)
            assertEquals(LiveFollowUpRecognitionOutcome.RECOVERED, captured.followUpRecognition?.outcome)
            assertEquals(1, f.retryCalls)
        }
    }

    @Test fun anAcknowledgmentCanHideLongerSpeechWithoutMakingShortAcknowledgmentsRequests() = runBlocking {
        for ((frames, decoded, expected) in listOf(
            Triple(42, "もっと詳しくせえ", LiveSpeechIntent.IGNORE),
            Triple(60, "もっと詳しくせえ", LiveSpeechIntent.REQUEST),
            Triple(60, "うん", LiveSpeechIntent.IGNORE),
        )) {
            Fixture(enableFollowUp = true, enableRetry = true).use { f ->
                f.allowFollowUp()
                val slot = checkNotNull(f.followUp).atSpeechStart()
                f.overlap = true
                f.decode = { ChatLiveSpeechResult.Recognized(decoded) }
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.captureVoice(frames)
                f.finish("そうですね")
                val captured = task.await()
                assertEquals(expected, captured.decision?.intent)
                assertEquals(if (frames >= 60) 1 else 0, f.retryCalls)
                assertFalse(captured.needsAddress)
                assertTrue(f.followUp.accepts(slot))
            }
        }
    }

    @Test fun recoveredSpeechCannotActuateDevicesChangeCameraOrOpenAnAddressedRequest() = runBlocking {
        for (text in listOf("テレビをつけて", "カメラをオンにして", "ラミィ、照明を消して",
            "待って", "もう少し短く。テレビをつけて")
        ) {
            Fixture(enableFollowUp = true, enableRetry = true).use { f ->
                f.allowFollowUp()
                f.overlap = true
                f.decode = { ChatLiveSpeechResult.Recognized(text) }
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.captureVoice()
                f.finish("明日のニュースです")
                val captured = task.await()
                assertEquals(LiveSpeechIntent.IGNORE, captured.decision?.intent)
                assertEquals(LiveFollowUpRecognitionOutcome.TRANSCRIPT_MISSED, captured.followUpRecognition?.outcome)
                assertEquals(0, f.stops)
            }
        }
    }

    @Test fun aClearFollowUpAndAnAddressedCommandUseTheirPrimaryTranscript() = runBlocking {
        for ((text, address) in listOf("もう少し短く" to LiveSpeechAddress.FOLLOW_UP,
            "ラミィ、テレビをつけて" to LiveSpeechAddress.EXPLICIT)
        ) {
            Fixture(enableFollowUp = true, enableRetry = true).use { f ->
                f.allowFollowUp()
                f.overlap = true
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.captureVoice()
                f.finish(text)
                val result = task.await()
                assertEquals(address, result.decision?.address)
                assertNull(result.followUpRecognition)
                assertEquals(0, f.retryCalls)
            }
        }
    }

    @Test fun anUnaddressedControlDoesNotSpendTheCallersFollowUpSlot() = runBlocking {
        for (text in listOf("テレビをつけて", "エアコンをオンにして", "カメラをオンにして",
            "検索をやめて", "予定の確認をやめて", "待って")
        ) {
            Fixture(enableFollowUp = true, enableRetry = true).use { f ->
                f.allowFollowUp()
                f.overlap = true
                val followUp = checkNotNull(f.followUp)
                val slot = followUp.atSpeechStart()
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.captureVoice()
                f.finish(text)
                val result = task.await()
                assertEquals(text, LiveSpeechIntent.IGNORE, result.decision?.intent)
                assertNull(text, result.followUpRecognition)
                assertEquals(text, 0, f.retryCalls)
                assertTrue(text, followUp.accepts(slot))
            }
        }
    }

    @Test fun aRetryCannotDeliverToAClosedFollowUpSlot() = runBlocking {
        Fixture(enableFollowUp = true, enableRetry = true).use { f ->
            f.allowFollowUp()
            f.overlap = true
            f.decode = {
                checkNotNull(f.followUp).close()
                ChatLiveSpeechResult.Recognized("もう少し短く")
            }
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.captureVoice()
            f.finish("明日のニュースです")
            val result = task.await()
            assertEquals(1, f.retryCalls)
            assertEquals(LiveSpeechIntent.IGNORE, result.decision?.intent)
            assertNull(result.followUpRecognition)
        }
    }

    @Test fun addressedCameraControlsBypassPartialInterruptionAndKeepTheirFinalText() = runBlocking {
        val f = Fixture(); f.cameraControls = true; f.requireAddress = true
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.callbacks.onPartialTranscript("ラミィ、カメラを切って")
            assertEquals(0, f.stops)
            f.finish("ラミィ、カメラを切って")
            val result = task.await()
            assertEquals(0, f.stops); assertEquals(LiveSpeechIntent.REQUEST, result.decision!!.intent)
            assertEquals("カメラを切って", result.decision.text); assertTrue(result.frames.isEmpty())
        } finally { f.close() }
    }

    @Test fun speakerEchoCannotCreateAQuestionWhenTheRecognizerCannotReliablyCancelIt() = runBlocking {
        Fixture(screenSharing = true, speakerDuplexEnabled = false).use { f ->
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin(safe = true)
            f.finish("この画面の表示設定について説明して")
            val result = task.await()
            assertFalse(f.echoReady)
            assertEquals(LiveSpeechIntent.IGNORE, result.decision?.intent)
            assertEquals(0, f.stops)
        }
    }

    @Test fun aHeadsetStillAllowsInterruptionDuringTheReply() = runBlocking {
        Fixture(screenSharing = true, speakerDuplexEnabled = false, headsetConnected = true).use { f ->
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin(safe = false)
            f.finish("この画面の表示設定について説明して")
            val result = task.await()
            assertEquals(LiveSpeechIntent.REQUEST, result.decision?.intent)
            assertEquals(1, f.stops)
        }
    }

    @Test fun aFollowUpRemembersTheDeadlineAtSpeechOnsetAndCarriesNoImages() = runBlocking {
        val f = Fixture(enableFollowUp = true)
        try {
            f.requireAddress = true
            f.reply = LiveSpeechReplyState(false, false, "先ほどの説明です。")
            f.replaceSpeaker(floatArrayOf(1f, 0f))
            f.followUp!!.observe(LiveMemoryTurn(""), ready = true)
            f.now += LIVE_CONVERSATION_FOLLOW_UP_MS - 1
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.captureVoice()
            assertTrue(f.callbacks.audioFeedback.canEndFollowUp("もう少し短く"))
            assertFalse(f.callbacks.audioFeedback.canEndFollowUp("テレビをつけて"))
            f.now += 900
            f.finish("もう少し短く")
            val captured = task.await()
            assertEquals(LiveSpeechAddress.FOLLOW_UP, captured.decision!!.address)
            assertTrue(captured.frames.isEmpty())
            assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun anotherSpeakerIsIgnoredAndLeavesTimeForTheCaller() = runBlocking {
        Fixture(enableFollowUp = true).use { f ->
            f.requireAddress = true
            f.reply = LiveSpeechReplyState(false, false, "先ほどの説明です。")
            val window = checkNotNull(f.followUp)
            val reply = LiveMemoryTurn("")
            f.replaceSpeaker(floatArrayOf(1f, 0f))
            window.observe(reply, ready = true)
            f.embedding = floatArrayOf(0f, 1f)
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.captureVoice()
            f.finish("もう少し短く")
            val captured = task.await()
            assertEquals(LiveSpeechIntent.IGNORE, captured.decision!!.intent)
            assertFalse(captured.needsAddress)
            assertTrue(window.accepts(reply))
            assertEquals(0, f.stops)
        }
    }

    @Test fun theSpeakerSampleKeepsTheUtteranceWhenBackgroundAudioExtendsTheCapture() {
        val audio = LiveSpeakerAudio()
        val utterance = ShortArray(320) { 4_096 }
        val background = ShortArray(320) { -4_096 }
        audio.accept(utterance, VadEvent.Silence)
        audio.accept(utterance, VadEvent.SpeechStarted)
        repeat(157) { audio.accept(utterance, VadEvent.Speech) }
        audio.endNear(audio.position())
        repeat(60) { audio.accept(background, VadEvent.Speech) }
        val waveform = checkNotNull(audio.waveform())
        assertEquals(51_200, waveform.size)
        assertEquals(4_800, waveform.count { it < 0f })
        assertEquals(46_400, waveform.count { it > 0f })
        audio.clear()
        assertNull(audio.waveform())
    }

    @Test fun aBriefFollowUpCanUseASampleThatIsTooShortToSetTheReference() {
        val audio = LiveSpeakerAudio()
        val frame = ShortArray(320) { 4_096 }
        audio.accept(frame, VadEvent.Silence)
        audio.accept(frame, VadEvent.SpeechStarted)
        repeat(22) { audio.accept(frame, VadEvent.Speech) }
        assertNull(audio.waveform())
        assertEquals(7_680, audio.followUpWaveform()?.size)
    }

    @Test fun ambiguousOrMissingAudioAsksForAnotherCallAndClearsTheReference() = runBlocking {
        for (embedding in listOf(floatArrayOf(0.4f, 0.92f), null)) {
            Fixture(enableFollowUp = true).use { f ->
                f.requireAddress = true
                f.reply = LiveSpeechReplyState(false, false, "先ほどの説明です。")
                val window = checkNotNull(f.followUp)
                val reply = LiveMemoryTurn("")
                val reference = floatArrayOf(1f, 0f)
                f.replaceSpeaker(reference)
                window.observe(reply, ready = true)
                if (embedding != null) f.embedding = embedding
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                if (embedding != null) f.captureVoice()
                f.finish("もう少し短く")
                val captured = task.await()
                assertEquals(LiveSpeechIntent.IGNORE, captured.decision!!.intent)
                assertTrue(captured.needsAddress)
                assertFalse(window.accepts(reply))
                assertArrayEquals(floatArrayOf(0f, 0f), reference, 0f)
            }
        }
    }

    @Test fun aNewAddressReplacesTheReferenceAndKeepsTheApplianceRequestExplicit() = runBlocking {
        Fixture(enableFollowUp = true).use { f ->
            f.requireAddress = true
            f.reply = LiveSpeechReplyState(false, false, null)
            val reference = floatArrayOf(0f, 1f)
            f.replaceSpeaker(reference)
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.captureVoice()
            f.finish("ラミィ、テレビをつけて")
            val captured = task.await()
            assertEquals(LiveSpeechAddress.EXPLICIT, captured.decision!!.address)
            assertEquals("テレビをつけて", captured.decision.text)
            assertArrayEquals(floatArrayOf(1f, 0f), f.reference, 0f)
            assertArrayEquals(floatArrayOf(0f, 0f), reference, 0f)
        }
    }

    @Test fun isolationCanConfirmAnOverlapWhenTheMatchingVoiceRemainsAudible() {
        assertEquals(LiveSpeakerMatch.UNCERTAIN, liveSpeakerDecision(0.42))
        assertEquals(LiveSpeakerMatch.SAME, liveSpeakerDecision(0.42, isolatedScore = 0.53, retainedLevel = 0.70))
        assertEquals(LiveSpeakerMatch.UNCERTAIN, liveSpeakerDecision(0.42, isolatedScore = 0.53, retainedLevel = 0.25))
        assertEquals(LiveSpeakerMatch.DIFFERENT, liveSpeakerDecision(0.26, isolatedScore = 0.56, retainedLevel = 0.18))
        assertEquals(LiveSpeakerMatch.DIFFERENT, liveSpeakerDecision(0.09, isolatedScore = 0.59, retainedLevel = 0.85))
    }

    @Test fun aQuieterCallerCanRetryOnlyWhenSeparationAddsStrongVoiceEvidence() {
        assertFalse(liveSpeakerDecision(0.08, isolatedScore = 0.54, retainedLevel = 0.43,
            backgroundScore = 0.10) == LiveSpeakerMatch.SAME)
        assertTrue(liveSeparatedFollowUpMatches(0.08, isolatedScore = 0.54, retainedLevel = 0.43, backgroundScore = 0.10))
        assertFalse(liveSeparatedFollowUpMatches(0.08, isolatedScore = 0.54, retainedLevel = 0.34, backgroundScore = 0.10))
        assertFalse(liveSeparatedFollowUpMatches(0.08, isolatedScore = 0.49, retainedLevel = 0.43, backgroundScore = 0.10))
        assertFalse(liveSeparatedFollowUpMatches(0.08, isolatedScore = 0.54, retainedLevel = 0.43, backgroundScore = 0.36))
        assertFalse(liveSeparatedFollowUpMatches(0.45, isolatedScore = 0.54, retainedLevel = 0.43, backgroundScore = 0.10))
        assertFalse(liveSeparatedFollowUpMatches(0.08, isolatedScore = 0.54, retainedLevel = 0.43, backgroundScore = null))
        assertFalse(liveSeparatedFollowUpMatches(0.08, isolatedScore = 0.54, retainedLevel = 0.52, backgroundScore = 0.10))
    }

    @Test fun dominantBackgroundMustBePresentForTheLowerEnergyRetry() {
        assertTrue(liveSeparatedFollowUpMatches(0.10, 0.46, 0.42, 0.13, backgroundLevel = 0.80))
        assertFalse(liveSeparatedFollowUpMatches(0.10, 0.46, 0.42, 0.13, backgroundLevel = 0.65))
        assertFalse(liveSeparatedFollowUpMatches(0.36, 0.46, 0.42, 0.13, backgroundLevel = 0.80))
        assertFalse(liveSeparatedFollowUpMatches(0.10, 0.46, 0.42, 0.30, backgroundLevel = 0.80))
    }

    @Test fun theFocusedWindowKeepsTheSustainedCallerAndAvoidsEarlyBackground() {
        val voice = FloatArray(64 * 320) { if (it < 20 * 320) 0.02f else 0.11f }
        val background = FloatArray(64 * 320) { if (it < 20 * 320) 0.24f else 0.02f }
        val focus = checkNotNull(liveCallerFocusRange(voice, background))
        assertTrue(focus.first >= 20 * 320)
        assertEquals(40 * 320, focus.last - focus.first + 1)
        assertNull(liveCallerFocusRange(FloatArray(64 * 320), background))
        assertNull(liveCallerFocusRange(FloatArray(20 * 320), FloatArray(20 * 320)))
    }

    @Test fun anOverlapCanBeAcceptedWhenTheRetainedVoiceMatchesBetterThanTheCompetingVoice() {
        assertEquals(LiveSpeakerMatch.UNCERTAIN, liveSpeakerDecision(0.39, isolatedScore = 0.42, retainedLevel = 0.68))
        assertEquals(LiveSpeakerMatch.SAME, liveSpeakerDecision(0.39, 0.42, 0.68, backgroundScore = 0.22))
        assertEquals(LiveSpeakerMatch.UNCERTAIN, liveSpeakerDecision(0.39, 0.42, 0.68, backgroundScore = 0.36))
        assertEquals(LiveSpeakerMatch.UNCERTAIN, liveSpeakerDecision(0.27, 0.42, 0.68, backgroundScore = 0.22))
    }

    @Test fun comparingTheBackgroundCompensatesForTheChangeInVoiceLevel() {
        val retained = floatArrayOf(0.5f, -0.5f, 0f, 0f)
        val mixed = floatArrayOf(1f, -1f, 0.75f, -0.75f)
        assertArrayEquals(floatArrayOf(0f, 0f, 0.75f, -0.75f), liveSpeakerBackground(mixed, retained), 0.00001f)
        assertNull(liveSpeakerBackground(mixed, mixed))
    }

    @Test fun aReplacementReplyCannotAuthorizeAnEarlierVoiceCapture() = runBlocking {
        val f = Fixture(enableFollowUp = true)
        try {
            f.requireAddress = true
            f.reply = LiveSpeechReplyState(false, false, "先ほどの説明です。")
            f.followUp!!.observe(LiveMemoryTurn(""), ready = true)
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.followUp.observe(LiveMemoryTurn("新しい説明"), ready = true)
            f.finish("もう少し短く")
            assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
            assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun aCameraControlStillNeedsTheRequiredAddressAndEchoProtection() = runBlocking {
        val f = Fixture(); f.cameraControls = true; f.requireAddress = true
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin(); f.finish("カメラをつけて")
            assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent); assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun explicitCameraOffWorksDuringUnsafeSpeakerPlaybackWithoutStoppingTheReply() = runBlocking {
        val f = Fixture(); f.cameraControls = true; f.requireAddress = true
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin(safe = false); f.finish("ラミィ、カメラをオフにして")
            val result = task.await()
            assertEquals(LiveSpeechIntent.REQUEST, result.decision!!.intent)
            assertEquals(false, liveCameraVoiceCommand(result.decision.text)?.enabled)
            assertTrue(result.frames.isEmpty()); assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun cameraOnStillRequiresEchoProtectionAndOffStillRequiresTheConfiguredAddress() = runBlocking {
        for (text in listOf("ラミィ、カメラをオンにして", "カメラをオフにして", "ラミィ、『カメラをオフにして』と言って")) {
            val f = Fixture(); f.cameraControls = true; f.requireAddress = true
            try {
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin(safe = false); f.finish(text)
                assertEquals(text, LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
                assertEquals(0, f.stops)
            } finally { f.close() }
        }
    }

    @Test fun aBackchannelDoesNotStopPlaybackEvenWhenTheFinalArrivesAfterPlaybackEnded() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.callbacks.onPartialTranscript("うん")
            f.reply = f.reply.copy(busy = false, speaking = false, readingReply = false)
            f.finish("うん。")
            val captured = task.await()
            assertEquals(0, f.stops)
            assertEquals(LiveSpeechIntent.BACKCHANNEL, captured.decision!!.intent)
            assertTrue(captured.frames.isEmpty())
        } finally { f.close() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aStableInterimQuestionMakesRoomForTheFinalQuestion() = runTest {
        Fixture().use { f ->
            val capture = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.speechActivity(true)
            f.callbacks.onPartialTranscript("具体例を一つ")
            advanceTimeBy(250)
            assertEquals(0, f.stops)
            f.callbacks.onPartialTranscript("具体例を一つ教えて")
            runCurrent()
            advanceTimeBy(LIVE_INTERIM_QUESTION_STABILITY_MS - 1)
            f.callbacks.onPartialTranscript("具体例を一つ教えて。")
            assertEquals(0, f.stops)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, f.stops)
            assertFalse(capture.isCompleted)

            val finalText = "具体例を二つ教えてください。"
            f.finish(finalText)
            val result = capture.await()
            assertEquals(LiveSpeechIntent.REQUEST, result.decision?.intent)
            assertEquals(finalText, result.decision?.text)
            assertSame(f.frames, result.frames)
            assertEquals(1, f.stops)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aRevisedQuestionOrResumedSpeechRevokesThePendingStop() = runTest {
        for (revise in listOf(true, false)) {
            Fixture().use { f ->
                val capture = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.speechActivity(true)
                f.callbacks.onPartialTranscript("その理由は何ですか")
                advanceTimeBy(100)
                if (revise) {
                    f.callbacks.onPartialTranscript("なるほど")
                } else {
                    f.speechActivity(false)
                    f.speechActivity(true)
                }
                advanceTimeBy(250)
                assertEquals(0, f.stops)
                f.finish("なるほど。")
                assertEquals(LiveSpeechIntent.BACKCHANNEL, capture.await().decision?.intent)
                assertEquals(0, f.stops)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aCompletedOrCancelledCaptureCannotInterruptFromItsOldPartial() = runTest {
        for (cancel in listOf(true, false)) {
            Fixture().use { f ->
                val capture = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.speechActivity(true)
                val text = "もう少し短く説明して"
                f.callbacks.onPartialTranscript(text)
                advanceTimeBy(100)
                if (cancel) capture.cancelAndJoin() else f.callbacks.onSpeechEnd()
                advanceTimeBy(250)
                assertEquals(0, f.stops)
                if (!cancel) {
                    f.final.complete(ChatLiveSpeechResult.Recognized(text))
                    assertEquals(text, capture.await().decision?.text)
                    assertEquals(1, f.stops)
                }
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aPartialCannotInterruptACueUnsafePlaybackOrAnActiveSearch() = runTest {
        for (configure in listOf<(Fixture) -> Unit>(
            { it.reply = it.reply.copy(readingReply = false) },
            { it.requireAddress = true },
            { it.continuation = LiveSpeechContinuation({ true }, { true }) },
        )) {
            Fixture().use { f ->
                configure(f)
                val capture = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.speechActivity(true)
                f.callbacks.onPartialTranscript("それはどういう意味")
                advanceTimeBy(250)
                assertEquals(0, f.stops)
                capture.cancelAndJoin()
            }
        }
        Fixture().use { f ->
            val capture = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.speechActivity(true)
            f.callbacks.onPartialTranscript("それはどういう意味")
            advanceTimeBy(100)
            f.callbacks.audioFeedback.onEchoCancellationReady(false)
            advanceTimeBy(250)
            assertEquals(0, f.stops)
            f.finish("それはどういう意味")
            assertEquals(LiveSpeechIntent.IGNORE, capture.await().decision?.intent)
            assertEquals(0, f.stops)
        }
    }

    @Test fun aPartialStopsImmediatelyAndTheFullCorrectionIsReturnedOnceWithItsFrames() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.callbacks.onPartialTranscript("待って")
            assertEquals(1, f.stops)
            assertFalse(task.isCompleted)
            f.callbacks.onPartialTranscript("待って、違う")
            f.finish("待って、違う、25度にして。")
            val captured = task.await()
            assertEquals(1, f.stops)
            assertEquals("違う、25度にして。", captured.decision!!.text)
            assertSame(f.frames, captured.frames)
            assertEquals(500L, captured.speechEndedAt)
            // Results from the finished recognition session no longer own any response.
            f.reply = LiveSpeechReplyState(true, true, "別の回答です。")
            f.callbacks.onPartialTranscript("待って")
            assertEquals(1, f.stops)
        } finally { f.close() }
    }

    @Test fun cancellationRevokesPartialAndAudioFeedbackCallbacks() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            task.cancelAndJoin()
            val phasesBeforeOldCallbacks = f.phases.toList()
            f.callbacks.onListening()
            f.callbacks.onSpeechStart()
            f.callbacks.onSpeechEnd()
            f.callbacks.onPartialTranscript("待って")
            f.callbacks.audioFeedback.onEchoCancellationReady(false)
            assertEquals(0, f.stops)
            assertTrue(f.echoReady)
            assertEquals(phasesBeforeOldCallbacks, f.phases)
        } finally { f.close() }
    }

    @Test fun captureReportsTypedListeningHearingAndTranscribingStagesInOrder() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.callbacks.onListening()
            f.begin()
            f.finish("今日の天気を教えて")
            task.await()
            assertEquals(listOf(LiveSpeechCapturePhase.WAITING, LiveSpeechCapturePhase.HEARING,
                LiveSpeechCapturePhase.TRANSCRIBING), f.phases)
        } finally { f.close() }
    }

    @Test fun unsafeSpeakerOverlapNeverReturnsARequestOrStopsPlayback() = runBlocking {
        val f = Fixture()
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin(safe = false)
            f.finish("ラミィ、エアコンをオンにして")
            val result = task.await()
            assertEquals(LiveSpeechIntent.IGNORE, result.decision!!.intent)
            assertEquals(0, f.stops)
            assertTrue(result.frames.isEmpty())
        } finally { f.close() }
    }

    @Test fun addressedModeIgnoresAnUnaddressedCompleteCommand() = runBlocking {
        val f = Fixture()
        try {
            f.requireAddress = true
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.finish("エアコンを25度にして")
            assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
            assertEquals(0, f.stops)
        } finally { f.close() }
    }

    @Test fun anAddressedSearchFilterWaitsForTheFinalWithoutInterruptingTheTask() = runBlocking {
        val f = Fixture()
        val accepted = mutableListOf<String>()
        var released = 0
        f.continuation = LiveSpeechContinuation({ true }, { accepted += it; true }, { released++ })
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            f.callbacks.onPartialTranscript("ラミィ、予算は")
            assertEquals(0, f.stops)
            assertTrue(accepted.isEmpty())
            f.finish("ラミィ、予算は1万円まで")
            val result = task.await()
            assertTrue(result.continued)
            assertTrue(result.frames.isEmpty())
            assertEquals(listOf("予算は1万円まで"), accepted)
            assertEquals(0, f.stops)
            assertEquals(1, released)
        } finally { f.close() }
    }

    @Test fun anUnrelatedRequestInterruptsAtTheFinalAndAnExplicitStopDoesNotWait() = runBlocking {
        for (text in listOf("ラミィ、エアコンを25度にして", "検索をやめて")) {
            val f = Fixture()
            f.continuation = LiveSpeechContinuation({ true }, { false })
            try {
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin()
                f.callbacks.onPartialTranscript(text)
                assertEquals(if (text == "検索をやめて") 1 else 0, f.stops)
                f.finish(text)
                assertFalse(task.await().continued)
                assertEquals(1, f.stops)
            } finally { f.close() }
        }
    }

    @Test fun addressedModeAndEchoChecksRunBeforeAnyFilterIsAccepted() = runBlocking {
        for (safe in listOf(true, false)) {
            val f = Fixture()
            f.requireAddress = true
            f.continuation = LiveSpeechContinuation({ true }, { error("Must not update a search") })
            try {
                val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
                f.begin(safe)
                f.finish(if (safe) "予算は1万円まで" else "ラミィ、予算は1万円まで")
                assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
                assertEquals(0, f.stops)
            } finally { f.close() }
        }
    }

    @Test fun aCancelledRecognitionReleasesItsPendingSpeechReservation() = runBlocking {
        val f = Fixture()
        var released = 0
        f.continuation = LiveSpeechContinuation({ true }, { true }, { released++ })
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            task.cancelAndJoin()
            assertEquals(1, released)
        } finally { f.close() }
    }

    @Test fun speechBelongingToAReplacedSearchCannotInterruptTheNewTask() = runBlocking {
        val f = Fixture()
        var current = true
        f.continuation = LiveSpeechContinuation({ current }, { error("Old search token") })
        try {
            val task = async(start = CoroutineStart.UNDISPATCHED) { f.capture.recognize() }
            f.begin()
            current = false
            f.reply = LiveSpeechReplyState(true, true, "新しい依頼の返答です。")
            f.finish("ラミィ、予算は1万円まで")
            assertEquals(LiveSpeechIntent.IGNORE, task.await().decision!!.intent)
            assertEquals(0, f.stops)
        } finally { f.close() }
    }
}
