package io.github.ninbyo02.lami.tts

import android.graphics.Bitmap
import android.graphics.Rect
import android.media.AudioDeviceInfo
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.test.platform.app.InstrumentationRegistry
import io.github.ninbyo02.lami.data.JapaneseVowel
import io.github.ninbyo02.lami.data.SpriteSheetConfig
import io.github.ninbyo02.lami.data.SpriteVowelFrames
import io.github.ninbyo02.lami.data.boxesWithInternalIndex
import io.github.ninbyo02.lami.sprite.LamiSpriteSheetRepository
import io.github.ninbyo02.lami.sprite.SpriteSheetLoadResult
import io.github.ninbyo02.lami.ui.components.LamiSpriteStatus
import io.github.ninbyo02.lami.ui.components.LamiStatusSprite
import io.github.ninbyo02.lami.ui.components.LamiStatusSpriteFrameOverrides
import io.github.ninbyo02.lami.ui.components.LamiStatusSpriteOptions
import io.github.ninbyo02.lami.ui.components.frameForPlayback
import io.github.ninbyo02.lami.ui.components.headerAvatarLayout
import io.github.ninbyo02.lami.ui.screens.settings.SettingsPreferences
import io.github.ninbyo02.lami.ui.screens.settings.resolvedSettingsDataStoreNameForTesting
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Opt-in audible test of the real chat voice, AudioTrack and sprite renderer on a phone. */
class SpriteAudibleVowelInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private data class SpriteProbe(val name: String, val status: LamiSpriteStatus, val base: Int, val enabled: Boolean)
    private val probes = listOf(
        SpriteProbe("Speaking", LamiSpriteStatus.Speaking, 6, true),
        SpriteProbe("TalkShort", LamiSpriteStatus.TalkShort, 6, true),
        SpriteProbe("TalkLong", LamiSpriteStatus.TalkLong, 6, true),
        SpriteProbe("TalkCalm", LamiSpriteStatus.TalkCalm, 6, true),
        SpriteProbe("Closed", LamiSpriteStatus.Speaking, 0, false),
        SpriteProbe("Listening", LamiSpriteStatus.Listening, 6, false),
    )
    // Five distinguishable patches from the bundled PNG. Frame 7 is the unchanged open base.
    private val vowels = SpriteVowelFrames(2, 4, 1, 3, 5)
    private val bounds = ConcurrentHashMap<String, Rect>()
    private val mainHandler = Handler(Looper.getMainLooper())

    private data class Clip(val id: String, val text: String, val vowel: JapaneseVowel?,
        val done: CompletableDeferred<Boolean> = CompletableDeferred())

    private data class Observation(
        val head: Long, val timestamp: Long, val estimatedFrame: Long, val elapsedMs: Long,
        val before: LiveVoicePlaybackState, val after: LiveVoicePlaybackState, val poses: List<Int>,
    )

    @Test fun selectedVoiceDrivesActualMouthsDuringAudiblePlayback() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Pass -e audibleSpriteVowels true to play audible speech", args.getString("audibleSpriteVowels") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(resolvedSettingsDataStoreNameForTesting().startsWith("ollama_settings_android_test_run_"))
        val modelId = args.getString("spriteVoiceModel") ?: LamiSupertonicGpuBundle.MODEL_ID
        val output = context.cacheDir.resolve("sprite-audible-vowels").apply { mkdirs() }
        val settings = SettingsPreferences(context)
        val bundled = SpriteSheetConfig.default3x3().withBundledMouthDefaults()
        val config = bundled.copy(mouthFrames = requireNotNull(bundled.mouthFrames).copy(
            vowelFrames = vowels, vowelSyncEnabled = true, permittedFrames = listOf(1, 2, 3, 6),
        ))
        settings.saveSpriteSheetConfig(config)
        val sheet = (LamiSpriteSheetRepository.reload(context) as SpriteSheetLoadResult.Success).data
        check(sheet.config.mouthFrames?.activeVowels == vowels)
        val crop = requireNotNull(config.mouthCrop)
        val patches = crop.regions(config.boxesWithInternalIndex()).associate { box ->
            box.frameIndex to BooleanArray(box.width * box.height) { index ->
                darkPixel(sheet.bitmap.getPixel(box.x + index % box.width, box.y + index / box.width))
            }
        }.filterKeys { it in setOf(0, 1, 2, 3, 4, 5, 6) }
        val active = AtomicReference<Clip>()
        val text = mutableStateOf("準備中")
        lateinit var engine: LamiSelectedVoiceEngine
        engine = LamiVoiceEngineFactory.createForChat(context, flowOf(modelId), playPcm = { chunks, started ->
            val clip = checkNotNull(active.get())
            try {
                clip.done.complete(observePlayback(clip, chunks, started, engine.playbackState, output, config, patches))
            } catch (error: Throwable) {
                clip.done.completeExceptionally(error)
                throw error
            }
        })
        try {
            compose.setContent {
                MaterialTheme(colorScheme = lightColorScheme()) {
                    val playback = engine.playbackState.collectAsState()
                    Column(Modifier.fillMaxSize().background(Color.White).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("母音連動 実機テスト", style = MaterialTheme.typography.titleLarge)
                        Text("発話 ${text.value}")
                        Text("判定 ${playback.value.vowel?.label ?: "—"}")
                        probes.chunked(3).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { probe ->
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(probe.name, fontSize = 12.sp)
                                        LamiStatusSprite(
                                            status = probe.status, layout = headerAvatarLayout(88.dp),
                                            options = LamiStatusSpriteOptions(debugOverlayEnabled = false),
                                            frameOverrides = LamiStatusSpriteFrameOverrides(
                                                frameIndexProvider = { probe.base },
                                                mouthFrameIndexProvider = { it.frameForPlayback(playback.value, true) },
                                            ),
                                            modifier = Modifier.onGloballyPositioned { coordinates ->
                                                val rect = coordinates.boundsInWindow()
                                                bounds[probe.name] = Rect(rect.left.roundToInt(), rect.top.roundToInt(),
                                                    rect.right.roundToInt(), rect.bottom.roundToInt())
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(timeoutMillis = 15_000) { bounds.size == probes.size && bounds.values.all { it.width() > 0 } }
            compose.waitForIdle()
            val region = Rect().apply { bounds.values.forEach { union(it) } }
            val baseline = Bitmap.createBitmap(region.width(), region.height(), Bitmap.Config.ARGB_8888)
            try {
                assertTrue(copyWindow(compose.activity.window, region, baseline))
                assertEquals(probes.map { it.base }, readPoses(baseline, region, config, patches))
            } finally { baseline.recycle() }
            val clips = JapaneseVowel.entries.map { vowel -> Clip(vowel.name, "${vowel.label}ー、${vowel.label}ー。", vowel) } +
                Clip("sequence", "あー、いー、うー、えー、おー。", null) +
                Clip("speech", "あいうえお。かきくけこ。さしすせそ。", null)
            val missing = mutableListOf<String>()
            for (clip in clips) {
                active.set(clip)
                compose.runOnIdle { text.value = clip.text }
                println("Audible sprite test model=$modelId clip=${clip.id} text=${clip.text}")
                engine.speak(clip.text)
                val matched = withTimeout(120_000) {
                    val result = clip.done.await()
                    engine.isSpeaking.first { !it }
                    engine.playbackState.first { it.output == null }
                    result
                }
                if (!matched) missing += clip.id
                assertEquals(LiveVoicePlaybackState(), engine.playbackState.value)
            }
            assertTrue("No correct mouth appeared for: $missing", missing.isEmpty())
        } finally {
            withTimeout(30_000) { engine.shutdownAndAwait() }
        }
    }

    private suspend fun observePlayback(
        clip: Clip, chunks: ReceiveChannel<FloatArray>, started: CompletableDeferred<Long>,
        playback: StateFlow<LiveVoicePlaybackState>, output: File, config: SpriteSheetConfig,
        patches: Map<Int, BooleanArray>,
    ) = coroutineScope {
        val captured = mutableListOf<FloatArray>()
        val observations = mutableListOf<Observation>()
        val track = AtomicReference<AudioTrack>()
        var drainedFrames = 0L
        var route = 0
        var underruns = 0
        val region = Rect().apply { bounds.values.forEach { union(it) } }
        val bitmap = Bitmap.createBitmap(region.width(), region.height(), Bitmap.Config.ARGB_8888)
        val forwarded = Channel<FloatArray>(Channel.RENDEZVOUS)
        val tee = launch {
            try {
                for (samples in chunks) {
                    captured.add(samples.copyOf())
                    forwarded.send(samples)
                }
            } finally { forwarded.close() }
        }
        val sampler = launch(Dispatchers.Default) {
            var saved = false
            while (isActive) {
                val audio = track.get()
                val head = audio?.playbackHeadPosition?.toUInt()?.toLong() ?: 0L
                if (audio == null || head == 0L) {
                    delay(8)
                    continue
                }
                val timestamp = AudioTimestamp()
                val hasTimestamp = audio.getTimestamp(timestamp)
                val estimated = if (hasTimestamp) (timestamp.framePosition +
                    (System.nanoTime() - timestamp.nanoTime).coerceAtLeast(0) * LamiPcmContract.SAMPLE_RATE / 1_000_000_000L)
                    .coerceAtMost(head) else head
                val before = playback.value
                val elapsed = SystemClock.elapsedRealtime()
                if (!copyWindow(compose.activity.window, region, bitmap)) continue
                val after = playback.value
                val poses = readPoses(bitmap, region, config, patches)
                observations += Observation(head, if (hasTimestamp) timestamp.framePosition else -1, estimated,
                    elapsed, before, after, poses)
                if (!saved && clip.vowel != null && before.vowel == clip.vowel && before == after &&
                    poses == probes.map { if (it.enabled) vowels.frame(clip.vowel) else it.base }) {
                    output.resolve("${clip.id}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    saved = true
                }
                delay(8)
            }
        }
        try {
            playVoicePcm(forwarded, started, output = null, prepareTrackBeforePcm = true,
                onTrackReady = { audio ->
                    // Audible without changing the phone's media volume.
                    check(audio.setVolume(0.35f) == AudioTrack.SUCCESS)
                    track.set(audio)
                }, onTrackDrained = { audio ->
                    drainedFrames = audio.playbackHeadPosition.toUInt().toLong()
                    route = audio.routedDevice?.type ?: 0
                    underruns = audio.underrunCount
                    track.set(null)
                })
        } finally {
            track.set(null)
            sampler.cancelAndJoin()
            tee.cancelAndJoin()
            forwarded.cancel()
            bitmap.recycle()
        }
        val pcm = FloatArray(captured.sumOf { it.size })
        var cursor = 0
        for (part in captured) { part.copyInto(pcm, cursor); cursor += part.size }
        writeTtsSweepWav(output.resolve("${clip.id}.wav"), pcm)
        output.resolve("${clip.id}.tsv").printWriter().use { writer ->
            writer.println("head\ttimestamp\testimatedFrame\telapsedMs\tvowelBefore\tvowelAfter\tmouthBefore\tmouthAfter\tpause\t" + probes.joinToString("\t") { it.name })
            for (row in observations) writer.println(listOf(
                row.head, row.timestamp, row.estimatedFrame, row.elapsedMs, row.before.vowel ?: "-", row.after.vowel ?: "-",
                row.before.mouth, row.after.mouth, row.before.isSentencePause,
            ).plus(row.poses).joinToString("\t"))
        }
        val detected = observations.groupingBy { it.before.vowel?.name ?: "unknown" }.eachCount()
        println("Audible sprite result clip=${clip.id} frames=${pcm.size} drained=$drainedFrames route=$route underruns=$underruns observations=${observations.size} detected=$detected")
        assertTrue("AudioTrack did not reach the end of the speech", drainedFrames >= pcm.size)
        assertEquals("Expected the device speaker", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, route)
        assertTrue("No rendered frames captured", observations.isNotEmpty())
        assertTrue("A closed or disabled frame was replaced", observations.all { row ->
            probes.indices.filter { !probes[it].enabled }.all { row.poses[it] == probes[it].base }
        })
        val correctlyRendered = observations.mapNotNull { row ->
            val vowel = row.before.vowel ?: return@mapNotNull null
            vowel.takeIf { row.before == row.after && probes.indices.filter { probes[it].enabled }.all { index ->
                row.poses[index] == vowels.frame(vowel)
            } }
        }.toSet()
        println("Audible sprite matched clip=${clip.id} vowels=$correctlyRendered")
        when {
            clip.vowel != null -> clip.vowel in correctlyRendered
            clip.id == "sequence" -> correctlyRendered.containsAll(JapaneseVowel.entries)
            else -> correctlyRendered.isNotEmpty()
        }
    }

    private suspend fun copyWindow(window: Window, region: Rect, bitmap: Bitmap): Boolean =
        suspendCoroutine { continuation ->
            PixelCopy.request(window, region, bitmap, { result ->
                continuation.resume(result == PixelCopy.SUCCESS)
            }, mainHandler)
        }

    private fun readPoses(bitmap: Bitmap, region: Rect, config: SpriteSheetConfig,
        patches: Map<Int, BooleanArray>): List<Int> {
        val crop = requireNotNull(config.mouthCrop)
        val offset = requireNotNull(crop.commonOffset)
        return probes.map { probe ->
            val rect = requireNotNull(bounds[probe.name])
            val pixels = BooleanArray(crop.widthPx * crop.heightPx) { index ->
                val x = rect.left - region.left + ((offset.x + index % crop.widthPx + 0.5) * rect.width() / config.frameWidth).toInt()
                val y = rect.top - region.top + ((offset.y + index / crop.widthPx + 0.5) * rect.height() / config.frameHeight).toInt()
                darkPixel(bitmap.getPixel(x, y))
            }
            val closest = patches.mapValues { (_, patch) -> patch.indices.count { patch[it] != pixels[it] } }
                .entries.minBy { it.value }
            closest.key.takeIf { closest.value <= 10 } ?: -1
        }
    }

    private fun darkPixel(pixel: Int): Boolean = android.graphics.Color.red(pixel) < 128
}
