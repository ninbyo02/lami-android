package io.github.ninbyo02.lami.tts

import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRouting
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.AudioDeviceInfoBuilder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
@LooperMode(LooperMode.Mode.PAUSED)
class MediaPlayerSpeechRouteTest {
    private val app = RuntimeEnvironment.getApplication()
    private val main = shadowOf(Looper.getMainLooper())
    private val selected = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_WIRED_HEADSET).build()
    private val speaker = AudioDeviceInfoBuilder.newBuilder().setType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()
    private val player = TestPlayer()
    private val failures = mutableListOf<String>()
    private var outputSelected = true
    private var speechStarts = 0
    private val route = MediaPlayerSpeechRoute(app, player, selected, Handler(Looper.getMainLooper()),
        ensureAllowed = { if (!outputSelected) throw MediaPlayerSpeechRoute.Blocked("Selection changed") },
        onSpeechStarted = { speechStarts++ }, onBlocked = failures::add)

    @After fun release() {
        route.close()
        player.release()
    }

    @Test fun `playback stays muted until the verified route has rewound`() {
        route.start()
        assertEquals(listOf("volume:0.0", "start"), player.operations)

        player.reportRoute(selected)
        assertEquals("rewind", player.operations.last())
        assertFalse(route.speechStarted)

        player.rewound()
        assertTrue(route.speechStarted)
        assertEquals("volume:1.0", player.operations.last())
        assertEquals(1, speechStarts)
        assertFalse(player.isLooping)
    }

    @Test fun `unexpected output during startup never becomes audible`() {
        route.start()
        player.reportRoute(speaker)

        assertEquals(listOf("Speech output route changed"), failures)
        assertEquals(listOf("volume:0.0", "start", "volume:0.0"), player.operations)
        assertEquals(0, speechStarts)
    }

    @Test fun `route is checked again after rewinding`() {
        route.start()
        player.reportRoute(selected)
        player.actual = speaker
        player.rewound()

        assertEquals(listOf("Speech output route changed"), failures)
        assertEquals("volume:0.0", player.operations.last())
        assertEquals(0, speechStarts)
    }

    @Test fun `unavailable route times out without releasing the mute`() {
        route.start()
        main.idleFor(Duration.ofMillis(1_001))

        assertEquals(listOf("Speech output route verification timed out"), failures)
        assertFalse(player.operations.contains("volume:1.0"))
    }

    @Test fun `routing change during speech mutes immediately and removes the listener`() {
        route.start()
        player.reportRoute(selected)
        player.rewound()

        player.reportRoute(null)
        player.reportRoute(speaker)

        assertEquals(listOf("Speech output route changed"), failures)
        assertEquals(listOf("volume:1.0", "volume:0.0"), player.operations.takeLast(2))
        assertEquals(1, speechStarts)
    }

    @Test fun `changed selection stops speech even if the old route is still active`() {
        route.start()
        player.reportRoute(selected)
        player.rewound()

        outputSelected = false
        main.idleFor(Duration.ofMillis(50))

        assertEquals(listOf("Selection changed"), failures)
        assertEquals("volume:0.0", player.operations.last())
    }

    @Test fun `disconnect warning mutes speech before the reported route changes`() {
        route.start()
        player.reportRoute(selected)
        player.rewound()
        assertTrue(route.speechStarted)

        app.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        main.idle()

        assertEquals(listOf("Speech output became noisy"), failures)
        assertEquals("volume:0.0", player.operations.last())
        assertFalse(route.speechStarted)
    }

    @Test fun `normal completion may clear the route without an output failure`() {
        route.start()
        player.reportRoute(selected)
        player.rewound()

        player.playing = false
        player.reportRoute(null)

        assertTrue(failures.isEmpty())
        assertTrue(route.speechStarted)
    }

    private class TestPlayer : MediaPlayer() {
        var actual: AudioDeviceInfo? = null
        var playing = false
        private var looping = false
        private var seekListener: OnSeekCompleteListener? = null
        private var routingListener: AudioRouting.OnRoutingChangedListener? = null
        val operations = mutableListOf<String>()

        override fun setVolume(leftVolume: Float, rightVolume: Float) { operations += "volume:$leftVolume" }
        override fun start() {
            playing = true
            operations += "start"
        }
        override fun isPlaying() = playing
        override fun setLooping(enabled: Boolean) { looping = enabled }
        override fun isLooping() = looping
        override fun getRoutedDevice() = actual
        override fun seekTo(msec: Long, mode: Int) {
            assertEquals(0L, msec)
            operations += "rewind"
        }
        override fun setOnSeekCompleteListener(listener: OnSeekCompleteListener?) { seekListener = listener }
        override fun addOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener, handler: Handler?) {
            routingListener = listener
        }
        override fun removeOnRoutingChangedListener(listener: AudioRouting.OnRoutingChangedListener) {
            if (routingListener === listener) routingListener = null
        }

        fun reportRoute(device: AudioDeviceInfo?) {
            actual = device
            routingListener?.onRoutingChanged(this)
        }

        fun rewound() = seekListener?.onSeekComplete(this)
    }
}
