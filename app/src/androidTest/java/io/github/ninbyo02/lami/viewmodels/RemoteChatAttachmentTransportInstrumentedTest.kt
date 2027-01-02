package io.github.ninbyo02.lami.viewmodels

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Debug
import android.util.Base64
import android.util.Log
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.R
import io.github.ninbyo02.lami.UiState
import io.github.ninbyo02.lami.api.RetrofitClient
import io.github.ninbyo02.lami.db.AppDatabase
import io.github.ninbyo02.lami.db.ChatDatabase
import io.github.ninbyo02.lami.db.entity.BaseUrl
import io.github.ninbyo02.lami.db.repository.BaseUrlProvider
import io.github.ninbyo02.lami.db.repository.ChatRepository
import io.github.ninbyo02.lami.db.repository.ModelPreferenceRepository
import io.github.ninbyo02.lami.ui.components.InferenceTarget
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.util.ChatAttachmentVideoPreparer
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RemoteChatAttachmentTransportInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun nativeOllamaKeepsTheImageAndPromptOnTheOriginalServerAfterSelectionChanges() = runBlocking {
        LoopbackBackend(null).use { other ->
            captureRequest(
                RemoteProvider.OLLAMA,
                includeAudio = false,
                onPrepared = { RetrofitClient.refreshBaseUrl(testBaseUrl(other.origin)) },
            ) { request ->
                assertEquals("/api/chat", request.path)
                assertTrue(request.body.getBoolean("stream"))
                val user = request.body.getJSONArray("messages").getJSONObject(0)
                assertEquals(PROMPT, user.getString("content"))
                val media = user.getJSONArray("images")
                assertEquals(1, media.length())
                assertJpeg(media.getString(0))
            }
            assertTrue(other.chatRequests.isEmpty())
        }
    }

    @Test
    fun compatibleAndLemonadeSendJpegAndNormalizedWav() = runBlocking {
        for (provider in listOf(RemoteProvider.OPENAI_COMPATIBLE, RemoteProvider.LEMONADE)) {
            captureRequest(provider, includeAudio = true) { request ->
                assertEquals(
                    if (provider == RemoteProvider.LEMONADE) "/api/v1/chat/completions" else "/v1/chat/completions",
                    request.path,
                )
                assertFalse(request.headers.containsKey("authorization"))
                val parts = request.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                assertEquals(3, parts.length())
                val image = parts.getJSONObject(0)
                assertEquals("image_url", image.getString("type"))
                val url = image.getJSONObject("image_url").getString("url")
                assertTrue(url.startsWith(JPEG_DATA_URL))
                assertJpeg(url.removePrefix(JPEG_DATA_URL))
                val audio = parts.getJSONObject(1)
                assertEquals("input_audio", audio.getString("type"))
                assertEquals("wav", audio.getJSONObject("input_audio").getString("format"))
                assertWav(audio.getJSONObject("input_audio").getString("data"))
                assertEquals(PROMPT, parts.getJSONObject(2).getString("text"))
            }
        }
    }

    @Test
    fun lmStudioSendsImageAndTextThroughCompatibleChat() = runBlocking {
        captureRequest(RemoteProvider.LM_STUDIO, includeAudio = false) { request ->
            assertEquals("/v1/chat/completions", request.path)
            val parts = request.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            assertEquals(2, parts.length())
            val url = parts.getJSONObject(0).getJSONObject("image_url").getString("url")
            assertTrue(url.startsWith(JPEG_DATA_URL))
            assertJpeg(url.removePrefix(JPEG_DATA_URL))
            assertEquals(PROMPT, parts.getJSONObject(1).getString("text"))
        }
    }

    @Test
    fun lemonadeSendsOriginalMp4WithAnAttachmentOnlyPrompt() = runBlocking {
        captureRequest(
            RemoteProvider.LEMONADE, includeAudio = false, includeVideo = true, includeVideoAudio = true,
            transcribesVideoAudioSeparately = true,
        ) { request ->
            assertEquals("/api/v1/chat/completions", request.path)
            assertFalse(request.headers.containsKey("authorization"))
            assertTrue(request.body.getBoolean("stream"))
            val parts = request.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            assertEquals(2, parts.length())
            assertEquals("input_video", parts.getJSONObject(0).getString("type"))
            val video = parts.getJSONObject(0).getJSONObject("input_video")
            assertEquals("mp4", video.getString("format"))
            val original = context.resources.openRawResource(R.raw.lemonade_video_probe).use { it.readBytes() }
            assertTrue(original.contentEquals(Base64.decode(video.getString("data"), Base64.DEFAULT)))
            assertEquals(effectiveRemoteVideoPrompt(""), parts.getJSONObject(1).getString("text"))
        }
    }

    @Test
    fun lemonadeTranscribesTheVideoSoundtrackBeforeStreamingTheVideoAnswer() = runBlocking {
        captureRequest(
            RemoteProvider.LEMONADE, includeAudio = false, includeVideo = true,
            includeVideoAudio = true, videoAsset = VIDEO_WITH_AUDIO,
            transcribesVideoAudioSeparately = true, soundtrackTranscript = TRANSCRIPT,
        ) { request ->
            assertEquals("/api/v1/chat/completions", request.path)
            assertFalse(request.headers.containsKey("authorization"))
            assertTrue(request.body.getBoolean("stream"))
            val parts = request.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            assertEquals(2, parts.length())
            val videoPart = parts.getJSONObject(0)
            assertEquals("input_video", videoPart.getString("type"))
            val video = videoPart.getJSONObject("input_video")
            assertEquals("mp4", video.getString("format"))
            val original = InstrumentationRegistry.getInstrumentation().context.assets.open(VIDEO_WITH_AUDIO)
                .use { it.readBytes() }
            assertTrue(original.contentEquals(Base64.decode(video.getString("data"), Base64.DEFAULT)))
            val textPart = parts.getJSONObject(1)
            assertEquals("text", textPart.getString("type"))
            val prompt = textPart.getString("text")
            assertTrue(prompt.contains(effectiveRemoteVideoPrompt("")))
            assertTrue(prompt.contains("動画の音声の文字起こし"))
            assertTrue(prompt.contains(TRANSCRIPT))
        }
    }

    @Test
    fun lemonadeContinuesWithVideoWhenTheTranscriptionFindsNoSpeech() = runBlocking {
        captureRequest(
            RemoteProvider.LEMONADE, includeAudio = false, includeVideo = true,
            includeVideoAudio = true, videoAsset = VIDEO_WITH_AUDIO,
            transcribesVideoAudioSeparately = true, soundtrackTranscript = "[NO_SPEECH]",
        ) { request ->
            assertTrue(request.body.getBoolean("stream"))
            val parts = request.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            assertEquals(2, parts.length())
            assertEquals("input_video", parts.getJSONObject(0).getString("type"))
            val prompt = parts.getJSONObject(1).getString("text")
            assertTrue(prompt.contains("動画の音声から発話を聞き取れませんでした。"))
            assertFalse(prompt.contains("[NO_SPEECH]"))
        }
    }

    @Test
    fun lemonadeKeepsCombinedVideoAndAudioForOtherModels() = runBlocking {
        captureRequest(
            RemoteProvider.LEMONADE, includeAudio = false, includeVideo = true,
            includeVideoAudio = true, videoAsset = VIDEO_WITH_AUDIO,
        ) { request ->
            assertTrue(request.body.getBoolean("stream"))
            val parts = request.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            assertEquals(3, parts.length())
            assertEquals("input_video", parts.getJSONObject(0).getString("type"))
            assertTrue(parts.getJSONObject(1).getString("text").contains("この動画から抽出した音声"))
            val audioPart = parts.getJSONObject(2)
            assertEquals("input_audio", audioPart.getString("type"))
            assertWav(audioPart.getJSONObject("input_audio").getString("data"))
        }
    }

    @Test
    fun lemonadeUsesExplicitAudioInsteadOfExtractingFromTheVideo() = runBlocking {
        captureRequest(
            RemoteProvider.LEMONADE, includeAudio = true, includeVideo = true,
            includeVideoAudio = true, videoAsset = VIDEO_WITH_AUDIO, transcribesVideoAudioSeparately = true,
        ) { request ->
            val parts = request.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
            assertEquals(3, parts.length())
            val wav = parts.getJSONObject(0).getJSONObject("input_audio").getString("data")
            assertWav(wav)
            assertEquals(3_244, Base64.decode(wav, Base64.DEFAULT).size)
            assertEquals("input_video", parts.getJSONObject(1).getString("type"))
            assertEquals(effectiveRemoteVideoPrompt(""), parts.getJSONObject(2).getString("text"))
        }
    }

    @Test
    fun remoteVideoAudioCheckSendsTheBundledSoundtrackAndDoesNotRetainProbeFiles() = runBlocking {
        val attachments = context.filesDir.resolve("chat_attachments")
        val savedBefore = attachments.listFiles().orEmpty().toSet()
        val cacheBefore = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("video-audio-check-") }.toSet()
        for (separate in listOf(false, true)) {
            LoopbackBackend("Copper lantern.").use { server ->
                val outcome = withTimeout(15_000) {
                    probeRemoteVideoAudioSupport(context, RemoteProvider.LEMONADE, server.origin, MODEL, separate)
                }
                assertEquals(RemoteVideoSupport.SUPPORTED, outcome.support)
                val probe = checkNotNull(server.chatRequests.poll(2, TimeUnit.SECONDS))
                assertEquals("/api/v1/chat/completions", probe.path)
                assertFalse(probe.headers.containsKey("authorization"))
                assertFalse(probe.body.getBoolean("stream"))
                val parts = probe.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                val byType = List(parts.length(), parts::getJSONObject).associateBy { it.getString("type") }
                assertEquals(if (separate) setOf("input_audio", "text") else setOf("input_audio", "input_video", "text"), byType.keys)
                val wav = byType.getValue("input_audio").getJSONObject("input_audio")
                assertWav(wav.getString("data"))
                assertFalse(byType.getValue("text").getString("text").contains("copper lantern", ignoreCase = true))
                if (!separate) {
                    val original = context.resources.openRawResource(VideoAudioProbeSample.resourceId).use { it.readBytes() }
                    val video = byType.getValue("input_video").getJSONObject("input_video").getString("data")
                    assertTrue(original.contentEquals(Base64.decode(video, Base64.DEFAULT)))
                }
                assertTrue(server.chatRequests.isEmpty())
            }
            assertEquals(savedBefore, attachments.listFiles().orEmpty().toSet())
            assertEquals(cacheBefore, context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("video-audio-check-") }.toSet())
        }
    }

    @Test
    fun videoAtSizeLimitReachesLemonadeWithBoundedHeapAllocation() = runBlocking {
        withVideoAtSizeLimit { video ->
            val digest = MessageDigest.getInstance("SHA-256")
            java.util.Base64.getEncoder().wrap(DigestOutputStream(OutputStream.nullOutputStream(), digest)).use { output ->
                video.inputStream().use { it.copyTo(output) }
            }
            val expectedDigest = Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
            LoopbackBackend(readChatBody = ::readLargeVideoRequest).use { server ->
                withAttachmentViewModel(server, RemoteProvider.LEMONADE) { viewModel ->
                    val baseline = usedHeap()
                    val peak = AtomicLong(baseline)
                    val sampler = thread(name = "video-upload-heap") {
                        while (!Thread.currentThread().isInterrupted) {
                            peak.accumulateAndGet(usedHeap(), ::maxOf)
                            LockSupport.parkNanos(2_000_000)
                        }
                    }
                    val before = artAllocatedBytes()
                    try {
                        withTimeout(30_000) {
                            withContext(Dispatchers.Main) {
                                viewModel.sendPrompt(PROMPT, MODEL, context = context, videoAttachmentUri = Uri.fromFile(video))
                            }
                        }
                    } finally {
                        sampler.interrupt()
                        sampler.join()
                    }
                    val allocated = artAllocatedBytes() - before
                    Log.i("LamiVideoUpload", "videoBytes=${video.length()} heapLimit=${Runtime.getRuntime().maxMemory()} " +
                        "baselineHeap=$baseline peakHeap=${peak.get()} allocatedBytes=$allocated")
                    assertEquals(UiState.Success(REPLY), viewModel.uiState.value)
                    assertTrue("Allocated $allocated bytes for the upload", allocated in 1L until video.length())
                    val upload = checkNotNull(server.chatRequests.poll(2, TimeUnit.SECONDS))
                    assertEquals("/api/v1/chat/completions", upload.path)
                    assertFalse(upload.headers.containsKey("transfer-encoding"))
                    val parts = upload.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
                    val sentVideo = parts.getJSONObject(0).getJSONObject("input_video")
                    assertEquals("mp4", sentVideo.getString("format"))
                    assertEquals(expectedDigest, sentVideo.getString("data"))
                    assertEquals(PROMPT, parts.getJSONObject(1).getString("text"))
                }
            }
        }
    }

    @Test
    fun cancellingAnUploadStopsTheSocketAndDeletesTheUnretainedVideo() = runBlocking {
        val bodyStarted = CompletableDeferred<Int>()
        val bodyReceived = CompletableDeferred<Int>()
        val allowRead = CountDownLatch(1)
        LoopbackBackend(readChatBody = { input, length ->
            val buffer = ByteArray(64 * 1024)
            input.readFully(buffer)
            bodyStarted.complete(length)
            check(allowRead.await(15, TimeUnit.SECONDS))
            var received = buffer.size
            try {
                while (received < length) {
                    val read = input.read(buffer, 0, minOf(buffer.size, length - received))
                    if (read < 0) break
                    received += read
                }
            } catch (_: SocketException) {
                // A cancelled upload can reset the socket instead of ending the stream cleanly.
            }
            bodyReceived.complete(received)
            throw EOFException("Stopped test upload")
        }).use { server ->
            withVideoAtSizeLimit { video ->
                withAttachmentViewModel(server, RemoteProvider.LEMONADE) { viewModel ->
                    val attachments = context.filesDir.resolve("chat_attachments")
                    val before = attachments.listFiles().orEmpty().toSet()
                    val upload = launch(Dispatchers.Main) {
                        viewModel.sendPrompt(PROMPT, MODEL, context = context, videoAttachmentUri = Uri.fromFile(video))
                    }
                    try {
                        val length = withTimeout(15_000) { bodyStarted.await() }
                        assertTrue(length > video.length())
                        // Cancel the sending coroutine while the server has stopped reading.
                        upload.cancel()
                        withTimeout(5_000) { upload.join() }
                        assertFalse(viewModel.hasActiveRemoteRequest())
                        assertEquals(before, attachments.listFiles().orEmpty().toSet())
                        allowRead.countDown()
                        assertTrue(withTimeout(5_000) { bodyReceived.await() } < length)
                    } finally {
                        allowRead.countDown()
                        upload.cancel()
                    }
                }
            }
        }
    }

    private suspend fun withVideoAtSizeLimit(test: suspend (File) -> Unit) {
        val video = File.createTempFile("remote-video-limit-", ".mp4", context.cacheDir)
        try {
            context.resources.openRawResource(R.raw.lemonade_video_probe).use { input ->
                video.outputStream().use { input.copyTo(it) }
            }
            val size = ChatAttachmentVideoPreparer.MAX_BYTES
            // A valid MP4 free-space box pads the bundled video to the exact size limit.
            RandomAccessFile(video, "rw").use {
                it.seek(it.length())
                it.writeInt(size - it.length().toInt())
                it.writeBytes("free")
                it.setLength(size.toLong())
            }
            test(video)
        } finally {
            video.delete()
        }
    }

    private fun readLargeVideoRequest(input: DataInputStream, length: Int): JSONObject {
        val field = "\"input_video\":{\"data\":\""
        val prefix = ByteArrayOutputStream()
        var matched = 0
        while (matched < field.length) {
            check(prefix.size() < 32 * 1024)
            val next = input.readUnsignedByte()
            prefix.write(next)
            matched = when (next) {
                field[matched].code -> matched + 1
                field.first().code -> 1
                else -> 0
            }
        }
        val encodedSize = (ChatAttachmentVideoPreparer.MAX_BYTES + 2) / 3 * 4
        val suffixSize = length - prefix.size() - encodedSize
        check(suffixSize in 1..32 * 1024)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(16 * 1024)
        var remaining = encodedSize
        while (remaining > 0) {
            val count = minOf(remaining, buffer.size)
            input.readFully(buffer, 0, count)
            digest.update(buffer, 0, count)
            remaining -= count
        }
        val suffix = ByteArray(suffixSize).also(input::readFully)
        // Keep only the digest in the test server's JSON to avoid measuring its copy of the video.
        val data = Base64.encodeToString(digest.digest(), Base64.NO_WRAP)
        return JSONObject(prefix.toString(Charsets.UTF_8.name()) + data + suffix.toString(Charsets.UTF_8))
    }

    private fun usedHeap(): Long = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }

    private fun artAllocatedBytes(): Long = checkNotNull(Debug.getRuntimeStat("art.gc.bytes-allocated")).toLong()

    private suspend fun captureRequest(
        provider: RemoteProvider,
        includeAudio: Boolean,
        includeVideo: Boolean = false,
        includeVideoAudio: Boolean = false,
        videoAsset: String? = null,
        transcribesVideoAudioSeparately: Boolean = false,
        soundtrackTranscript: String? = null,
        onPrepared: suspend () -> Unit = {},
        assertRequest: (ChatRequest) -> Unit,
    ) = LoopbackBackend(
        soundtrackTranscript,
        advertiseModel = provider == RemoteProvider.OPENAI_COMPATIBLE && includeAudio,
    ).use { server ->
        val image = File.createTempFile("remote-attachment-", ".png", context.cacheDir)
        val audio = File.createTempFile("remote-attachment-", ".wav", context.cacheDir)
        val video = if (includeVideo) File.createTempFile("remote-attachment-", ".mp4", context.cacheDir) else null
        val savedAttachments = mutableListOf<File>()
        val preparedAudioDirectory = context.filesDir.resolve("chat_attachments")
        val previouslyExtractedAudio = preparedAudioDirectory.listFiles().orEmpty().filter { it.name.endsWith("_動画音声.wav") }
        try {
            if (video != null) {
                val input = videoAsset?.let { InstrumentationRegistry.getInstrumentation().context.assets.open(it) }
                    ?: context.resources.openRawResource(R.raw.lemonade_video_probe)
                input.use { source -> video.outputStream().use { source.copyTo(it) } }
            } else {
                writePng(image)
            }
            if (includeAudio) writeStereoWav(audio)
            withAttachmentViewModel(server, provider, transcribesVideoAudioSeparately) { viewModel ->
                val callbacks = mutableListOf<String>()
                withTimeout(15_000) {
                    withContext(Dispatchers.Main) {
                        viewModel.sendPrompt(
                            prompt = if (includeVideo) "" else PROMPT,
                            model = MODEL,
                            attachmentUris = if (includeVideo) emptyList() else listOf(Uri.fromFile(image)),
                            context = context,
                            audioUri = if (includeAudio) Uri.fromFile(audio) else null,
                            videoAttachmentUri = video?.let(Uri::fromFile),
                            includeVideoAudio = includeVideoAudio,
                            onRequestPrepared = { uriStrings ->
                                savedAttachments += requireNotNull(uriStrings).map { File(URI(it)) }
                                callbacks += "attachments saved"
                                onPrepared()
                            },
                            onInferenceStarting = { callbacks += "inference started" },
                        )
                    }
                }
                assertEquals(listOf("attachments saved", "inference started"), callbacks)
                assertEquals(if (includeAudio) 2 else 1, savedAttachments.size)
                assertTrue(savedAttachments.all(File::isFile))
                assertEquals(
                    previouslyExtractedAudio.toSet(),
                    preparedAudioDirectory.listFiles().orEmpty().filter { it.name.endsWith("_動画音声.wav") }.toSet(),
                )
                assertEquals(UiState.Success(REPLY, preserveMarkdown = provider == RemoteProvider.OLLAMA), viewModel.uiState.value)
                if (soundtrackTranscript != null) {
                    val transcription = checkNotNull(server.chatRequests.poll(2, TimeUnit.SECONDS)) {
                        "No soundtrack transcription request for $provider"
                    }
                    assertSoundtrackTranscriptionRequest(transcription)
                }
                val request = checkNotNull(server.chatRequests.poll(2, TimeUnit.SECONDS)) { "No chat request for $provider" }
                assertEquals(MODEL, request.body.getString("model"))
                assertRequest(request)
                assertTrue("Unexpected extra chat requests", server.chatRequests.isEmpty())
            }
        } finally {
            savedAttachments.forEach(File::delete)
            image.delete()
            audio.delete()
            video?.delete()
        }
    }

    private suspend fun withAttachmentViewModel(
        server: LoopbackBackend,
        provider: RemoteProvider,
        transcribesVideoAudioSeparately: Boolean = false,
        test: suspend (OllamaViewModel) -> Unit,
    ) {
        val settings = SettingsPreferences(context)
        val previousProvider = settings.remoteProviderFlow.first()
        val previousInferenceTarget = settings.inferenceTargetFlow.first()
        val previousBaseUrl = RetrofitClient.currentBaseUrl()
        val chatDatabase = Room.inMemoryDatabaseBuilder(context, ChatDatabase::class.java).build()
        val appDatabase = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val viewModels = ViewModelStore()
        try {
            settings.saveRemoteProvider(provider)
            settings.saveInferenceTarget(InferenceTarget.SERVER)
            RetrofitClient.initialize(testBaseUrl(server.origin))
            val viewModel = withContext(Dispatchers.Main) {
                OllamaViewModel(
                    chatRepository = ChatRepository(chatDatabase.messageDao(), chatDatabase.chatDao()),
                    modelPreferenceRepository = ModelPreferenceRepository(appDatabase.modelPreferenceDao()),
                    settingsPreferences = settings,
                    initialSelectedModel = null,
                    baseUrlFlow = MutableStateFlow(server.origin),
                    availableModelsFetcher = { _, activeProvider ->
                        if (activeProvider == provider) {
                            listOf(ModelInfo(MODEL, transcribesVideoAudioSeparately = transcribesVideoAudioSeparately))
                        } else {
                            emptyList()
                        }
                    },
                ).also { viewModels.put("remote-attachments", it) }
            }
            withTimeout(10_000) {
                viewModel.selectedModel.first { it == MODEL }
                viewModel.isLoadingModels.first { !it }
            }
            test(viewModel)
        } finally {
            withContext(Dispatchers.Main) { viewModels.clear() }
            chatDatabase.close()
            appDatabase.close()
            settings.saveRemoteProvider(previousProvider)
            settings.saveInferenceTarget(previousInferenceTarget)
            RetrofitClient.initialize(testBaseUrl(previousBaseUrl))
        }
    }

    private fun assertSoundtrackTranscriptionRequest(request: ChatRequest) {
        assertEquals("/api/v1/chat/completions", request.path)
        assertFalse(request.headers.containsKey("authorization"))
        assertEquals(MODEL, request.body.getString("model"))
        assertFalse(request.body.getBoolean("stream"))
        assertFalse(request.body.getBoolean("cache_prompt"))
        val parts = request.body.getJSONArray("messages").getJSONObject(0).getJSONArray("content")
        assertEquals(2, parts.length())
        val byType = List(parts.length(), parts::getJSONObject).associateBy { it.getString("type") }
        val wav = byType.getValue("input_audio").getJSONObject("input_audio")
        assertEquals("wav", wav.getString("format"))
        assertWav(wav.getString("data"))
        val instructions = byType.getValue("text").getString("text")
        assertTrue(instructions.contains("Return the transcript only."))
        assertTrue(instructions.contains("[NO_SPEECH]"))
    }

    private fun writePng(destination: File) {
        val bitmap = Bitmap.createBitmap(24, 16, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.RED)
            destination.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun writeStereoWav(destination: File) {
        val sampleRate = 44_100
        val frames = sampleRate / 10
        val size = frames * 4
        val wav = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size)
            .put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(2).putInt(sampleRate).putInt(sampleRate * 4)
            .putShort(4).putShort(16).put("data".toByteArray()).putInt(size)
        repeat(frames) { wav.putShort(12_000).putShort(4_000) }
        destination.writeBytes(wav.array())
    }

    private fun assertJpeg(encoded: String) {
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        assertTrue(bytes.size > 3)
        assertEquals(listOf(255, 216, 255), bytes.take(3).map { it.toInt() and 255 })
    }

    private fun assertWav(encoded: String) {
        val bytes = Base64.decode(encoded, Base64.DEFAULT)
        assertTrue(bytes.size > 44)
        assertEquals("RIFF", bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII))
        assertEquals("WAVE", bytes.copyOfRange(8, 12).toString(Charsets.US_ASCII))
        val wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, wav.getShort(20).toInt())
        assertEquals(1, wav.getShort(22).toInt())
        assertEquals(16_000, wav.getInt(24))
        assertEquals(16, wav.getShort(34).toInt())
    }

    internal data class ChatRequest(val path: String, val headers: Map<String, String>, val body: JSONObject)

    internal class LoopbackBackend(
        private val soundtrackTranscript: String? = null,
        private val advertiseModel: Boolean = false,
        private val beforeStreamEnd: (() -> Unit)? = null,
        private val readChatBody: ((DataInputStream, Int) -> JSONObject)? = null,
        private val streamingReply: (JSONObject) -> String = { REPLY },
    ) : Closeable {
        private val socket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private val executor = Executors.newSingleThreadExecutor()
        val origin = "http://127.0.0.1:${socket.localPort}"
        val chatRequests = LinkedBlockingQueue<ChatRequest>()

        init {
            executor.submit {
                while (!socket.isClosed) {
                    try {
                        socket.accept().use(::respond)
                    } catch (_: IOException) {
                        if (socket.isClosed) break
                    }
                }
            }
        }

        private fun respond(client: Socket) {
            client.soTimeout = 5_000
            val input = DataInputStream(client.getInputStream().buffered())
            val requestLine = readLine(input).split(' ')
            require(requestLine.size == 3)
            val path = requestLine[1]
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
            }
            val length = headers["content-length"]?.toInt() ?: 0
            val isOllama = path == "/api/chat"
            val isChat = isOllama || path.endsWith("/chat/completions")
            val chatBody = if (isChat && readChatBody != null) {
                readChatBody.invoke(input, length)
            } else {
                require(length in 0..524_288)
                val requestBody = ByteArray(length).also(input::readFully)
                if (isChat) JSONObject(requestBody.toString(Charsets.UTF_8)) else null
            }
            if (chatBody != null) chatRequests.add(ChatRequest(path, headers, chatBody))
            val isCompatibleStream = !isOllama && chatBody?.optBoolean("stream") == true
            val streamText = chatBody?.takeIf { isOllama || isCompatibleStream }?.let { JSONObject.quote(streamingReply(it)) }
            val body = when {
                isOllama -> """{"model":"$MODEL","message":{"role":"assistant","content":$streamText},"done":false}""" +
                    "\n" + """{"model":"$MODEL","done":true}""" + "\n"
                isCompatibleStream -> """data: {"model":"$MODEL","choices":[{"delta":{"content":$streamText},"finish_reason":null}]}""" +
                    "\n\n"
                isChat -> {
                    val content = JSONObject.quote(soundtrackTranscript.orEmpty())
                    """{"model":"$MODEL","choices":[{"message":{"role":"assistant","content":$content},"finish_reason":"stop"}]}"""
                }
                advertiseModel && path == "/v1/models" -> """{"data":[{"id":"$MODEL","context_length":32768,"object":"model","owned_by":"llamacpp","meta":{}}]}"""
                else -> """{"parameters":"num_ctx 4096","data":[],"models":[]}"""
            }.toByteArray(Charsets.UTF_8)
            val type = when {
                isOllama -> "application/x-ndjson"
                isCompatibleStream -> "text/event-stream"
                else -> "application/json"
            }
            val streamEnd = if (isCompatibleStream) "data: [DONE]\n\n".toByteArray(Charsets.US_ASCII) else byteArrayOf()
            val contentLength = body.size + streamEnd.size
            val responseHeaders = "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: $contentLength\r\nConnection: close\r\n\r\n"
            client.getOutputStream().apply {
                write(responseHeaders.toByteArray(Charsets.US_ASCII))
                write(body)
                if (isCompatibleStream && beforeStreamEnd != null) {
                    flush()
                    beforeStreamEnd.invoke()
                }
                write(streamEnd)
                flush()
            }
        }

        private fun readLine(input: DataInputStream): String {
            val line = StringBuilder()
            while (true) {
                val byte = input.readUnsignedByte()
                if (byte == 10) return line.toString().removeSuffix("\r")
                require(line.length < 4_096)
                line.append(byte.toChar())
            }
        }

        override fun close() {
            socket.close()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    companion object {
        internal fun testBaseUrl(url: String): BaseUrlProvider = BaseUrlProvider {
            val entry = url.takeIf(String::isNotBlank)?.let { BaseUrl(url = it, isActive = true) }
            listOfNotNull(entry)
        }

        private const val MODEL = "remote-attachment-model"
        private const val PROMPT = "添付ファイルを確認してください。"
        private const val REPLY = "添付を受信しました。"
        private const val TRANSCRIPT = "明日は午後2時に集合です。"
        private const val JPEG_DATA_URL = "data:image/jpeg;base64,"
        private const val VIDEO_WITH_AUDIO = "chat-video-audio-test.mp4"
    }
}
