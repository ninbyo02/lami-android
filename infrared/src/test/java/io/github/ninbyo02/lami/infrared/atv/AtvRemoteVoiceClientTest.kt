package io.github.ninbyo02.lami.infrared.atv

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

/** All data is in memory. No socket, TV key, microphone, or platform permission is used. */
class AtvRemoteVoiceClientTest {
    @Test
    fun negotiationVoiceEchoPcmChunksPingAndSingleEndFollowTheReferenceWireFormat() = harness { h ->
        h.connectReady()
        assertFalse(h.client.isVoiceActive)
        val beginning = h.async { h.client.beginVoice() }
        h.assertSearch()
        h.server(AtvWire.nested(30, AtvWire.int(1, 42)))
        assertEquals(42, h.message().message(30)!!.int(1))
        beginning.get(2, TimeUnit.SECONDS)
        assertTrue(h.client.isVoiceActive)

        val pcm = ByteArray(20 * 1024 + 2) { (it % 127).toByte() }
        h.client.sendAudio(pcm)
        val first = h.message().message(31)!!
        val second = h.message().message(31)!!
        assertEquals(42, first.int(1)); assertEquals(42, second.int(1))
        assertArrayEquals(pcm.copyOfRange(0, 20 * 1024), first.bytes(2))
        val tail = second.bytes(2)!!
        assertEquals(20 * 1024, tail.size)
        assertArrayEquals(pcm.copyOfRange(20 * 1024, pcm.size), tail.copyOfRange(0, 2))
        assertTrue(tail.drop(2).all { it == 0.toByte() })
        h.server(AtvWire.nested(8, AtvWire.int(1, 337), AtvWire.int(2, 1)))
        assertEquals(337, h.message().message(9)!!.int(1))

        h.client.endVoice()
        assertEquals(42, h.message().message(32)!!.int(1))
        h.client.endVoice()
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
        assertFalse(h.client.isVoiceActive)
        assertNull(h.client.failure)
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(8192)) }
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
    }

    @Test
    fun omittedProto3SessionZeroIsAcceptedAndRemoteEndIsANormalStop() = harness { h ->
        h.connectReady()
        h.server(AtvWire.nested(30, AtvWire.int(1, 77))) // Nobody requested this session.
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
        assertFalse(h.client.isVoiceActive)
        val beginning = h.async { h.client.beginVoice() }
        h.assertSearch()
        h.server(AtvWire.nested(30))
        assertEquals(0, h.message().message(30)!!.int(1))
        beginning.get(2, TimeUnit.SECONDS)
        assertTrue(h.client.isVoiceActive)
        h.server(AtvWire.nested(32))
        waitUntil { !h.client.isVoiceActive }
        assertNull(h.client.failure)
        h.client.endVoice()
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
    }

    @Test
    fun trailingPcmAfterMatchingRemoteEndIsDiscardedButAudioBeforeBeginRemainsInvalid() = harness { h ->
        h.connectReady()
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(8192)) }
        assertNull(h.client.failure)
        assertNull(h.output.poll(50, TimeUnit.MILLISECONDS))

        h.beginReady(24)
        h.server(AtvWire.nested(32, AtvWire.int(1, 24)))
        waitUntil { !h.client.isVoiceActive }
        h.client.sendAudio(ByteArray(8192))
        h.client.endVoice()
        assertNull(h.client.failure)
        assertFalse(h.channel.closed.get())
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))

        // A fresh request clears the previous normal end. It must await its own acceptance.
        val beginning = h.async { h.client.beginVoice() }
        h.assertSearch()
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(8192)) }
        h.server(AtvWire.nested(30, AtvWire.int(1, 25)))
        assertEquals(25, h.message().message(30)!!.int(1))
        beginning.get(2, TimeUnit.SECONDS)
        h.client.sendAudio(ByteArray(8192))
        assertEquals(25, h.message().message(31)!!.int(1))
        assertNull(h.client.failure)
    }

    @Test
    fun normalRemoteEndWhileCapturedPcmWaitsForTheWriterDoesNotFailTheConnection() = harness { h ->
        h.connectReady(); h.beginReady(26)
        // Gate the serialized writer so the end falls between sendAudio's entry and validator.
        val writeLock = AtvRemoteVoiceClient::class.java.getDeclaredField("writeLock").apply {
            isAccessible = true
        }.get(h.client)
        val sender = AtomicReference<Thread>()
        val sending = synchronized(writeLock) {
            h.async { sender.set(Thread.currentThread()); h.client.sendAudio(ByteArray(8192)) }.also {
                waitUntil { sender.get()?.state == Thread.State.BLOCKED }
                h.server(AtvWire.nested(32, AtvWire.int(1, 26)))
                waitUntil { !h.client.isVoiceActive }
            }
        }
        sending.get(2, TimeUnit.SECONDS)
        assertNull(h.client.failure)
        assertFalse(h.channel.closed.get())
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
        h.server(AtvWire.nested(8, AtvWire.int(1, 338)))
        assertEquals(338, h.message().message(9)!!.int(1))
    }

    @Test
    fun aVoiceFeatureAndAKeyFeatureAreBothRequiredBeforeAnySearchIsSent() {
        listOf(1 or 2 or 32, 1 or 8 or 32).forEach { features -> harness { h ->
            val connection = h.async { h.client.connect() }
            h.server(AtvWire.nested(1, AtvWire.int(1, features)))
            assertTrue(failed(connection).message.orEmpty().contains("音声入力に対応していません"))
            // The reader publishes CLOSED before closing I/O outside the state lock. Failure
            // delivery must be immediate; verify physical cleanup independently and boundedly.
            waitUntil { h.channel.closed.get() }
            assertFalse(h.client.isVoiceActive)
            assertNotNull(h.client.failure)
            assertNull(h.output.poll(50, TimeUnit.MILLISECONDS))
        } }
    }

    @Test
    fun closeDuringPendingBeginNeverEchoesALateBeginOrSendsAudio() = harness { h ->
        h.connectReady()
        val beginning = h.async { h.client.beginVoice() }
        h.assertSearch()
        h.client.close()
        failed(beginning)
        h.server(AtvWire.nested(30, AtvWire.int(1, 88)))
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
        assertFalse(h.client.isVoiceActive)
        assertNull(h.client.failure) // Deliberate cancellation is not a failed TV session.
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(8192)) }
    }

    @Test
    fun closingAnOpeningChannelPreventsConnectFromPublishingALateConnection() {
        val channel = FakeChannel()
        val opened = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val client = AtvRemoteVoiceClient({ opening ->
            opening(channel)
            opened.countDown()
            check(release.await(2, TimeUnit.SECONDS))
            channel
        }, 500, 500)
        try {
            val connecting = executor.submit(Callable { client.connect() })
            assertTrue(opened.await(1, TimeUnit.SECONDS))
            client.close()
            assertTrue(channel.closed.get())
            release.countDown()
            failed(connecting)
            assertNull(channel.messages.poll(80, TimeUnit.MILLISECONDS))
        } finally {
            release.countDown(); client.close(); executor.shutdownNow()
        }
    }

    @Test
    fun eofDuringAnActiveSessionClearsVoiceAndSurfacesFailure() = harness { h ->
        h.connectReady(); h.beginReady(19)
        h.channel.incoming.close()
        waitUntil { !h.client.isVoiceActive }
        assertNotNull(h.client.failure)
        waitUntil { h.channel.closed.get() }
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(8192)) }
    }

    @Test
    fun beginTimeoutClosesWithoutRetryAndLateDataCannotStartAnotherSession() = harness(voiceTimeout = 80) { h ->
        h.connectReady()
        val beginning = h.async { h.client.beginVoice() }
        h.assertSearch()
        assertTrue(failed(beginning).message.orEmpty().contains("開始応答がありませんでした"))
        assertTrue(h.channel.closed.get())
        h.server(AtvWire.nested(30, AtvWire.int(1, 22)))
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
        assertFalse(h.client.isVoiceActive)
        assertNotNull(h.client.failure)
    }

    @Test
    fun readinessRequiresConfigureActiveAndStartAndTimesOutBoundedly() = harness(readyTimeout = 120) { h ->
        val connection = h.async { h.client.connect() }
        h.server(AtvWire.nested(1, AtvWire.int(1, 1023)))
        h.message()
        h.server(AtvWire.nested(2, AtvWire.int(1, 1023)))
        h.message()
        assertTrue(failed(connection).message.orEmpty().contains("タイムアウト"))
        assertTrue(h.channel.closed.get())
        assertFalse(h.client.isVoiceActive)
    }

    @Test
    fun malformedSessionOrMultipleControlMessagesFailClosed() {
        listOf(
            AtvWire.encode(AtvWire.nested(30, AtvWire.long(1, Int.MAX_VALUE.toLong() + 1))),
            AtvWire.encode(AtvWire.nested(30, AtvWire.int(1, 1), AtvWire.int(1, 2))),
            AtvWire.encode(AtvWire.nested(30, AtvWire.int(1, 1)), AtvWire.nested(40, AtvWire.int(1, 1))),
        ).forEach { malformed -> harness { h ->
            h.connectReady()
            val beginning = h.async { h.client.beginVoice() }
            h.assertSearch()
            h.channel.incoming.offer(encodeFrame(malformed))
            failed(beginning)
            assertFalse(h.client.isVoiceActive)
            assertNotNull(h.client.failure)
            assertNull(h.output.poll(50, TimeUnit.MILLISECONDS))
        } }
    }

    @Test
    fun invalidPcmDoesNotReachTheWriterAndNeverExpandsIntoAnotherUtterance() = harness { h ->
        h.connectReady(); h.beginReady(12)
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(3)) }
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(65538)) }
        h.client.sendAudio(byteArrayOf())
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
        assertTrue(h.client.isVoiceActive)
        h.client.sendAudio(byteArrayOf(1, 2))
        val audio = h.message().message(31)!!
        assertEquals(12, audio.int(1)); assertEquals(20480, audio.bytes(2)!!.size)
    }

    @Test
    fun aDelayedVoiceBeginBeyondTwoSecondsStillUsesOnlyOneSearchRequest() = harness(voiceTimeout = 8_000) { h ->
        h.connectReady()
        val beginning = h.async { h.client.beginVoice() }
        h.assertSearch()
        Thread.sleep(2_100)
        assertFalse(beginning.isDone)
        assertNull(h.output.poll())
        h.server(AtvWire.nested(8, AtvWire.int(1, 340)))
        assertEquals(340, h.message().message(9)!!.int(1))
        h.server(AtvWire.nested(30, AtvWire.int(1, 44)))
        assertEquals(44, h.message().message(30)!!.int(1))
        beginning.get(2, TimeUnit.SECONDS)
        assertTrue(h.client.isVoiceActive)
        assertNull(h.output.poll())
    }

    @Test
    fun aMatchingEosDuringCaptureIsRetainedAndFinishKeepsPingAliveDuringGrace() = harness(finishGrace = 120) { h ->
        h.connectReady(); h.beginReady(45)
        h.server(AtvWire.nested(31, AtvWire.int(1, 45)))
        h.server(AtvWire.nested(8, AtvWire.int(1, 341)))
        assertEquals(341, h.message().message(9)!!.int(1))
        val finishing = h.async { h.client.finishVoice() }
        assertNull(h.output.poll(35, TimeUnit.MILLISECONDS)) // No silence or premature end.
        h.server(AtvWire.nested(8, AtvWire.int(1, 342)))
        assertEquals(342, h.message().message(9)!!.int(1))
        finishing.get(2, TimeUnit.SECONDS)
        assertEquals(45, h.message().message(32)!!.int(1))
        h.client.finishVoice()
        assertNull(h.output.poll(50, TimeUnit.MILLISECONDS))
        assertFalse(h.client.isVoiceActive)
        assertNull(h.client.failure)
    }

    @Test
    fun finishingStreamsExactTwentyKiBSilenceAndOnlyMatchingEmptyPayloadIsAnEos() = harness(
        finishTimeout = 1_000, finishGrace = 40, silenceInterval = 500,
    ) { h ->
        h.connectReady(); h.beginReady(46)
        val finishing = h.async { h.client.finishVoice() }
        val silence = h.message().message(31)!!
        assertEquals(46, silence.int(1))
        assertEquals(20 * 1024, silence.bytes(2)!!.size)
        assertTrue(silence.bytes(2)!!.all { it == 0.toByte() })
        h.server(AtvWire.nested(31, AtvWire.int(1, 999)))
        h.server(AtvWire.nested(31, AtvWire.int(1, 46), AtvWire.bytes(2, byteArrayOf(1, 2))))
        h.server(AtvWire.nested(8, AtvWire.int(1, 343)))
        assertEquals(343, h.message().message(9)!!.int(1))
        assertNull(h.output.poll(75, TimeUnit.MILLISECONDS))
        assertFalse(finishing.isDone)
        h.server(AtvWire.nested(31, AtvWire.int(1, 46), AtvWire.bytes(2, byteArrayOf())))
        finishing.get(2, TimeUnit.SECONDS)
        assertEquals(46, h.message().message(32)!!.int(1))
        assertNull(h.output.poll(50, TimeUnit.MILLISECONDS))
        assertNull(h.client.failure)
    }

    @Test
    fun missingEosEndsBoundedlyWithoutGraceReconnectOrAnotherSearch() = harness(
        finishTimeout = 100, finishGrace = 1_500, silenceInterval = 30,
    ) { h ->
        h.connectReady(); h.beginReady(47)
        val finishing = h.async { h.client.finishVoice() }
        finishing.get(1, TimeUnit.SECONDS) // Missing EOS must not also consume the grace period.
        val sent = buildList { while (true) add(AtvWire.parse(h.output.poll() ?: break)) }
        assertTrue(sent.dropLast(1).isNotEmpty())
        assertTrue(sent.dropLast(1).all {
            it.message(31)?.let { payload -> payload.int(1) == 47 && payload.bytes(2)?.size == 20480 } == true
        })
        assertEquals(47, sent.last().message(32)!!.int(1))
        assertFalse(h.client.isVoiceActive)
        assertNull(h.client.failure)
        assertFalse(h.channel.closed.get())
        assertNull(h.output.poll(50, TimeUnit.MILLISECONDS))
    }

    @Test
    fun closeUnblocksBothEosWaitAndRecognitionGraceWithoutSendingAnEndOrRetry() {
        for (duringGrace in listOf(false, true)) harness(finishTimeout = 1_500, finishGrace = 1_500) { h ->
            h.connectReady(); h.beginReady(48)
            if (duringGrace) {
                h.server(AtvWire.nested(31, AtvWire.int(1, 48)))
                h.server(AtvWire.nested(8, AtvWire.int(1, 344)))
                assertEquals(344, h.message().message(9)!!.int(1))
            }
            val worker = AtomicReference<Thread>()
            val finishing = h.async { worker.set(Thread.currentThread()); h.client.finishVoice() }
            if (!duringGrace) assertEquals(48, h.message().message(31)!!.int(1))
            waitUntil { worker.get()?.state == Thread.State.TIMED_WAITING }
            h.client.close()
            finishing.get(1, TimeUnit.SECONDS)
            assertFalse(h.client.isVoiceActive)
            assertTrue(h.channel.closed.get())
            assertNull(h.client.failure)
            assertNull(h.output.poll(50, TimeUnit.MILLISECONDS))
        }
    }

    @Test
    fun normalRemoteEndDuringFinishStopsImmediatelyAndOldEosCannotFinishTheNextRequest() = harness(
        finishTimeout = 1_000, finishGrace = 60, silenceInterval = 500,
    ) { h ->
        h.connectReady(); h.beginReady(49)
        val finishing = h.async { h.client.finishVoice() }
        assertEquals(49, h.message().message(31)!!.int(1))
        h.server(AtvWire.nested(32, AtvWire.int(1, 49)))
        finishing.get(1, TimeUnit.SECONDS)
        assertNull(h.output.poll(40, TimeUnit.MILLISECONDS))
        assertNull(h.client.failure)

        h.beginReady(50)
        h.server(AtvWire.nested(31, AtvWire.int(1, 49)))
        h.server(AtvWire.nested(8, AtvWire.int(1, 345)))
        assertEquals(345, h.message().message(9)!!.int(1))
        val next = h.async { h.client.finishVoice() }
        assertEquals(50, h.message().message(31)!!.int(1)) // The old hint did not skip EOS wait.
        h.server(AtvWire.nested(31, AtvWire.int(1, 50)))
        next.get(1, TimeUnit.SECONDS)
        assertEquals(50, h.message().message(32)!!.int(1))
        assertNull(h.client.failure)
    }

    @Test
    fun malformedEosSessionAndSamplesFailClosedInsteadOfCompletingRecognition() {
        listOf(
            AtvWire.nested(31, AtvWire.long(1, Int.MAX_VALUE.toLong() + 1)),
            AtvWire.nested(31, AtvWire.int(1, 51), AtvWire.int(1, 51)),
            AtvWire.nested(31, AtvWire.int(1, 51), AtvWire.int(2, 1)),
        ).forEach { malformed -> harness { h ->
            h.connectReady(); h.beginReady(51)
            h.server(malformed)
            waitUntil { h.client.failure != null }
            waitUntil { h.channel.closed.get() }
            assertFalse(h.client.isVoiceActive)
            assertNull(h.output.poll(40, TimeUnit.MILLISECONDS))
        } }
    }

    @Test
    fun aRemoteStartBeforeConfigurationIsRejectedWithoutHandshakeReplay() = harness { h ->
        val connection = h.async { h.client.connect() }
        h.server(AtvWire.nested(40, AtvWire.int(1, 1)))
        failed(connection)
        assertNotNull(h.client.failure)
        waitUntil { h.channel.closed.get() }
        assertNull(h.output.poll(50, TimeUnit.MILLISECONDS))
    }

    @Test
    fun optionalProtocolObserverReportsSafeStagesAndTagsWithoutDecodingPrivateNotifications() {
        val events = CopyOnWriteArrayList<String>()
        harness(onProtocolEvent = { events.add(it) }) { h ->
            h.connectReady(); h.beginReady(76)
            val privateText = "sensitive-app-text-PIN-ABCDEF"
            h.server(AtvWire.nested(20, AtvWire.text(1, privateText)),
                AtvWire.nested(21, AtvWire.text(2, privateText)))
            h.server(AtvWire.bytes(22, byteArrayOf(0xff.toByte(), 0xfe.toByte())))
            h.server(AtvWire.nested(50, AtvWire.text(3, privateText)))
            h.server(AtvWire.text(127, privateText))
            h.server(AtvWire.nested(8, AtvWire.int(1, 351)))
            assertEquals(351, h.message().message(9)!!.int(1))
            waitUntil { events.contains("tx field=9") }
            h.client.sendAudio(privateText.toByteArray().let { if (it.size % 2 == 0) it else it + 0.toByte() })
            assertEquals(76, h.message().message(31)!!.int(1))
            h.client.endVoice()
            assertEquals(76, h.message().message(32)!!.int(1))
            h.client.close()

            val expected = setOf("connect_start", "tls_connected", "ready", "voice_started", "closed",
                "rx fields=1", "rx_configure features=1023", "tx field=1 features=623",
                "rx fields=2", "rx_active features=1023", "tx field=2 features=623",
                "rx fields=40", "rx_start powered=1", "tx field=10 keycode=84 direction=3",
                "rx fields=30", "rx_begin session=76", "tx field=30 session=76",
                "rx fields=20,21", "rx fields=22", "rx fields=50", "rx fields=127",
                "rx fields=8", "tx field=9", "tx field=31 session=76", "tx field=32 session=76")
            assertEquals(expected, events.toSet())
            assertFalse(events.joinToString().contains(privateText))
            assertFalse(events.joinToString().contains("io.github.ninbyo02.lami"))
            assertNull(h.client.failure)
        }
    }

    @Test
    fun aThrowingProtocolObserverCannotFailHandshakeVoiceOrCleanup() = harness(
        onProtocolEvent = { throw IllegalStateException("observer failure must remain private") },
    ) { h ->
        h.connectReady(); h.beginReady(77)
        h.client.sendAudio(ByteArray(20 * 1024))
        assertEquals(77, h.message().message(31)!!.int(1))
        h.client.endVoice()
        assertEquals(77, h.message().message(32)!!.int(1))
        h.client.close()
        assertTrue(h.channel.closed.get())
        assertNull(h.client.failure)
    }

    @Test
    fun optionalVersionAndImeDiagnosticsExposeOnlyNumericVersionAndAllowlistedAppPredicate() {
        for (version in listOf("7.0.525948881", "private-text-ABCDEF", "1".repeat(65))) {
            val events = CopyOnWriteArrayList<String>()
            harness(onProtocolEvent = { events.add(it) }) { h ->
                h.connectReady(serviceVersion = version)
                val privateText = "private-app-field-text"
                h.server(AtvWire.nested(20,
                    AtvWire.nested(1, AtvWire.text(12, "com.google.android.katniss")),
                    AtvWire.nested(2, AtvWire.text(2, privateText))))
                h.server(AtvWire.nested(20, AtvWire.nested(1, AtvWire.text(12, privateText))))
                // This unsupported notification was ignored before diagnostics; its optional
                // nested parse must still not turn malformed data into a transport failure.
                h.server(AtvWire.bytes(20, byteArrayOf(0xff.toByte())))
                h.server(AtvWire.nested(8, AtvWire.int(1, 352)))
                assertEquals(352, h.message().message(9)!!.int(1))
                waitUntil { events.contains("tx field=9") }
                assertTrue(events.contains("rx_ime foreground_google_katniss=1"))
                assertTrue(events.contains("rx_ime foreground_google_katniss=0"))
                assertEquals(version == "7.0.525948881",
                    events.contains("rx_service_version version=$version"))
                assertFalse(events.joinToString().contains(privateText))
                assertFalse(events.joinToString().contains("com.google.android.katniss"))
                if (version != "7.0.525948881") assertFalse(events.joinToString().contains(version))
                assertNull(h.client.failure)
            }
        }
    }

    @Test
    fun imeIsRequestedOnlyWhenOfferedByTheTvAndVoiceStillWorksWithoutIt() = harness { h ->
        h.connectReady(supportedFeatures = 619)
        h.beginReady(805)
        assertTrue(h.client.isVoiceActive)
        assertNull(h.client.failure)
    }

    @Test
    fun inputSettlingDefersSearchAndIgnoresAnUnrequestedVoiceWhilePingRemainsResponsive() = harness(
        inputSettleMillis = 800,
    ) { h ->
        h.connectReady()
        val readyObserved = System.nanoTime()
        val beginning = h.async { h.client.beginVoice() }
        assertNull("SEARCH was sent before the TV input could settle.", h.output.poll(35, TimeUnit.MILLISECONDS))
        h.server(AtvWire.nested(30, AtvWire.int(1, 801)))
        h.server(AtvWire.nested(8, AtvWire.int(1, 801)))
        assertEquals(801, h.message().message(9)!!.int(1))
        assertFalse("An unsolicited voice begin during settling activated audio.", h.client.isVoiceActive)
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(20480)) }
        assertNull(h.output.poll(35, TimeUnit.MILLISECONDS))
        h.assertSearch()
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - readyObserved) >= 500)
        h.server(AtvWire.nested(30, AtvWire.int(1, 802)))
        assertEquals(802, h.message().message(30)!!.int(1))
        beginning.get(2, TimeUnit.SECONDS)
        assertTrue(h.client.isVoiceActive)
        assertNull(h.output.poll(40, TimeUnit.MILLISECONDS))
    }

    @Test
    fun closeDuringInputSettlingUnblocksBeginWithoutADelayedSearchOrAudio() = harness(
        inputSettleMillis = 1_200,
    ) { h ->
        h.connectReady()
        val worker = AtomicReference<Thread>()
        val beginning = h.async { worker.set(Thread.currentThread()); h.client.beginVoice() }
        waitUntil { worker.get()?.state == Thread.State.TIMED_WAITING }
        assertNull(h.output.poll(35, TimeUnit.MILLISECONDS))
        h.client.close()
        failed(beginning)
        assertTrue(h.channel.closed.get())
        assertFalse(h.client.isVoiceActive)
        assertNull(h.client.failure)
        assertNull(h.output.poll(80, TimeUnit.MILLISECONDS))
        assertThrows(IOException::class.java) { h.client.sendAudio(ByteArray(20480)) }
    }

    @Test
    fun laterPowerNotificationsDoNotRestartTheInitialInputSettleDeadline() = harness(
        inputSettleMillis = 500,
    ) { h ->
        h.connectReady()
        Thread.sleep(350)
        h.server(AtvWire.nested(40, AtvWire.int(1, 1)))
        h.server(AtvWire.nested(8, AtvWire.int(1, 803)))
        assertEquals(803, h.message().message(9)!!.int(1))
        val beginning = h.async { h.client.beginVoice() }
        val sent = assertNotNullMessage(h.output.poll(300, TimeUnit.MILLISECONDS))
        val key = AtvWire.parse(sent).message(10)!!
        assertEquals(84, key.int(1)); assertEquals(3, key.int(2))
        h.server(AtvWire.nested(30, AtvWire.int(1, 803)))
        assertEquals(803, h.message().message(30)!!.int(1))
        beginning.get(2, TimeUnit.SECONDS)
        assertTrue(h.client.isVoiceActive)
    }

    @Test
    fun anAlreadySettledConnectionDoesNotAddAnotherDelayAtEveryVoiceRequest() = harness(
        inputSettleMillis = 300,
    ) { h ->
        h.connectReady()
        Thread.sleep(350)
        val beginning = h.async { h.client.beginVoice() }
        val key = AtvWire.parse(assertNotNullMessage(h.output.poll(150, TimeUnit.MILLISECONDS))).message(10)!!
        assertEquals(84, key.int(1)); assertEquals(3, key.int(2))
        h.server(AtvWire.nested(30, AtvWire.int(1, 804)))
        assertEquals(804, h.message().message(30)!!.int(1))
        beginning.get(2, TimeUnit.SECONDS)
        assertTrue(h.client.isVoiceActive)
    }

    private class Harness(readyTimeout: Long, voiceTimeout: Long, finishTimeout: Long, finishGrace: Long,
        silenceInterval: Long, onProtocolEvent: (String) -> Unit, inputSettleMillis: Long) : AutoCloseable {
        val channel = FakeChannel()
        val output get() = channel.messages
        val client = AtvRemoteVoiceClient({ opening -> opening(channel); channel }, readyTimeout, voiceTimeout,
            finishTimeoutMillis = finishTimeout, finishGraceMillis = finishGrace, silenceIntervalMillis = silenceInterval,
            onProtocolEvent = onProtocolEvent, inputSettleMillis = inputSettleMillis)
        private val executor = Executors.newSingleThreadExecutor()
        fun async(work: () -> Unit): Future<Unit> = executor.submit(Callable { work() })
        fun server(vararg fields: AtvWire.Field) = channel.incoming.offer(encodeFrame(AtvWire.encode(*fields)))
        fun message(): AtvWireMessage = AtvWire.parse(requireNotNull(output.poll(2, TimeUnit.SECONDS)) {
            "Expected a framed client message"
        })
        fun connectReady(serviceVersion: String? = null, supportedFeatures: Int = 1023) {
            val connection = async { client.connect() }
            if (serviceVersion == null) server(AtvWire.nested(1, AtvWire.int(1, supportedFeatures)))
            else server(AtvWire.nested(1, AtvWire.int(1, supportedFeatures),
                AtvWire.nested(2, AtvWire.text(6, serviceVersion))))
            val configure = message().message(1)!!
            assertEquals(supportedFeatures and 623, configure.int(1))
            assertEquals("io.github.ninbyo02.lami", configure.message(2)!!.text(5))
            server(AtvWire.nested(2, AtvWire.int(1, supportedFeatures)))
            assertEquals(supportedFeatures and 623, message().message(2)!!.int(1))
            server(AtvWire.nested(40, AtvWire.int(1, 1)))
            connection.get(2, TimeUnit.SECONDS)
        }
        fun assertSearch() {
            val key = message().message(10)!!
            assertEquals(84, key.int(1)); assertEquals(3, key.int(2))
        }
        fun beginReady(id: Int) {
            val beginning = async { client.beginVoice() }
            assertSearch(); server(AtvWire.nested(30, AtvWire.int(1, id)))
            assertEquals(id, message().message(30)!!.int(1))
            beginning.get(2, TimeUnit.SECONDS)
        }
        override fun close() { client.close(); executor.shutdownNow() }
    }

    private class FakeChannel : AtvVoiceChannel {
        val incoming = QueuedInput()
        val messages = LinkedBlockingQueue<ByteArray>()
        val closed = AtomicBoolean(false)
        override val input: InputStream = incoming
        override val output: OutputStream = object : OutputStream() {
            private val bytes = ByteArrayOutputStream()
            override fun write(value: Int) { if (closed.get()) throw IOException("Closed"); bytes.write(value) }
            override fun write(buffer: ByteArray, offset: Int, size: Int) {
                if (closed.get()) throw IOException("Closed"); bytes.write(buffer, offset, size)
            }
            override fun flush() {
                if (closed.get()) throw IOException("Closed")
                val framed = ByteArrayInputStream(bytes.toByteArray())
                val payload = AtvFrames.read(framed) ?: error("Empty frame")
                check(framed.available() == 0)
                messages.add(payload); bytes.reset()
            }
        }
        override fun close() { closed.set(true); incoming.close() }
    }

    private class QueuedInput : InputStream() {
        private val bytes = LinkedBlockingQueue<Int>()
        @Volatile private var closed = false
        fun offer(input: ByteArray) { if (!closed) input.forEach { bytes.offer(it.toInt() and 255) } }
        override fun read(): Int {
            if (closed) return -1
            return bytes.poll(100, TimeUnit.MILLISECONDS) ?: throw SocketTimeoutException("Test read poll")
        }
        override fun close() { closed = true; bytes.clear(); bytes.offer(-1) }
    }

    private companion object {
        fun assertNotNullMessage(value: ByteArray?): ByteArray = requireNotNull(value) { "Expected SEARCH within the existing input-settle deadline" }
        fun encodeFrame(payload: ByteArray): ByteArray = ByteArrayOutputStream().also { AtvFrames.write(it, payload) }.toByteArray()
        fun failed(future: Future<*>): IOException {
            val failure = assertThrows(ExecutionException::class.java) { future.get(2, TimeUnit.SECONDS) }
            assertTrue(failure.cause is IOException)
            return failure.cause as IOException
        }
        fun waitUntil(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!predicate()) {
                if (System.nanoTime() >= deadline) fail("Timed out waiting for voice state")
                Thread.sleep(2)
            }
        }
        fun harness(readyTimeout: Long = 1000, voiceTimeout: Long = 1000,
            finishTimeout: Long = 500, finishGrace: Long = 30, silenceInterval: Long = 100,
            onProtocolEvent: (String) -> Unit = {}, inputSettleMillis: Long = 0,
            test: (Harness) -> Unit) {
            Harness(readyTimeout, voiceTimeout, finishTimeout, finishGrace, silenceInterval, onProtocolEvent, inputSettleMillis).use(test)
        }
    }
}
