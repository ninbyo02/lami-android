package io.github.ninbyo02.lami.ui.screens.home

import android.content.Context
import io.github.ninbyo02.lami.viewmodels.RemoteProvider
import io.github.ninbyo02.lami.viewmodels.RemoteVideoProbeFailure
import io.github.ninbyo02.lami.viewmodels.RemoteVideoProbeResult
import io.github.ninbyo02.lami.viewmodels.RemoteVideoSupport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [34])
class RemoteVideoSelectionTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val model = RemoteVideoSelection(RemoteProvider.LEMONADE, "http://lemonade:13305", "vision", "original")
    private val now = 1_800_000_000_000L

    @Test
    fun `verification belongs to the server model and projector configuration`() {
        model.saveVerification(context, RemoteVideoSupport.SUPPORTED, now)

        assertEquals(RemoteVideoSupport.SUPPORTED, model.loadVerification(context, now))
        assertNull(model.copy(configuration = "new projector").loadVerification(context, now))
        assertNull(model.copy(modelName = "other").loadVerification(context, now))
        assertNull(model.copy(baseUrl = "http://another:13305").loadVerification(context, now))
        assertNull(model.copy(provider = RemoteProvider.OPENAI_COMPATIBLE).loadVerification(context, now))
        assertEquals(RemoteVideoSupport.SUPPORTED, model.loadVerification(context, now + 30 * DAY_MS))
    }

    @Test
    fun `reads old supported entries without rewriting their timestamp`() {
        val preferences = context.getSharedPreferences("remote_video_configuration_verification", Context.MODE_PRIVATE)
        val key = "lemonade\nhttp://lemonade:13305\nvision\noriginal"
        val stored = "${now - 30 * DAY_MS}\nsupported"
        preferences.edit().putString(key, stored).apply()

        assertEquals(RemoteVideoSupport.SUPPORTED, model.loadVerification(context, now))
        assertEquals(stored, preferences.getString(key, null))
    }

    @Test
    fun `only definitive evidence is saved against a known configuration`() {
        model.saveVerification(context, RemoteVideoSupport.UNSUPPORTED, now)
        model.saveVerification(context, RemoteVideoSupport.UNAVAILABLE, now + 1)
        assertEquals(RemoteVideoSupport.UNSUPPORTED, model.loadVerification(context, now + 1))
        assertEquals(RemoteVideoSupport.UNSUPPORTED, model.loadVerification(context, now + DAY_MS - 1))
        assertNull(model.loadVerification(context, now + DAY_MS))

        val unknown = model.copy(configuration = null)
        unknown.saveVerification(context, RemoteVideoSupport.SUPPORTED, now)
        assertNull(unknown.loadVerification(context, now))
        assertEquals(RemoteVideoSupport.UNSUPPORTED, model.loadVerification(context, now))
    }

    @Test
    fun `an inconclusive check survives reopening without making video unavailable`() {
        val failure = RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE, RemoteVideoProbeFailure.SERVER_ERROR, 503)
        model.saveFailure(context, failure, now)

        assertEquals(failure, model.loadFailure(context, now))
        assertNull(model.loadVerification(context, now))
        assertNull(model.copy(configuration = "new projector").loadFailure(context, now))
        assertEquals(failure, model.loadFailure(context, now + DAY_MS - 1))
        assertNull(model.loadFailure(context, now + DAY_MS))

        model.saveVerification(context, RemoteVideoSupport.SUPPORTED, now + 1)
        assertNull(model.loadFailure(context, now + 1))
        assertEquals(RemoteVideoSupport.SUPPORTED, model.loadVerification(context, now + 1))
    }

    @Test
    fun `soundtrack and picture store independent evidence`() {
        val audio = model.forAudioTrack(transcribesSeparately = true)
        val failure = RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE, RemoteVideoProbeFailure.ANSWER_MISMATCH)
        model.saveVerification(context, RemoteVideoSupport.SUPPORTED, now)
        audio.saveFailure(context, failure, now)

        assertNull(audio.loadVerification(context, now))
        assertNull(model.loadFailure(context, now))
        assertEquals(failure, audio.loadFailure(context, now))

        audio.saveVerification(context, RemoteVideoSupport.SUPPORTED, now + 1)
        assertEquals(RemoteVideoSupport.SUPPORTED, audio.loadVerification(context, now + 30 * DAY_MS))
        assertNull(model.forAudioTrack(transcribesSeparately = false).loadVerification(context, now + 1))
        assertNull(audio.loadFailure(context, now + 1))
    }

    @Test
    fun `unknown configuration retains dated history without claiming reusable verification`() {
        val unknown = model.copy(configuration = null)
        val audio = unknown.forAudioTrack(transcribesSeparately = true)
        unknown.saveVerification(context, RemoteVideoSupport.SUPPORTED, now)
        audio.saveFailure(context, RemoteVideoProbeResult(RemoteVideoSupport.UNAVAILABLE, RemoteVideoProbeFailure.NETWORK), now + 1)

        assertNull(unknown.loadVerification(context, now))
        assertNull(audio.loadFailure(context, now + 1))
        val entries = ModelCheckHistoryStore(context).read(requireNotNull(unknown.historySubject()))
        assertEquals(listOf(ModelCheckFeature.VIDEO, ModelCheckFeature.VIDEO_AUDIO), entries.map { it.feature })
        assertEquals(listOf(ModelCheckOutcome.PASSED, ModelCheckOutcome.FAILED), entries.map { it.outcome })
        assertEquals(listOf(now, now + 1), entries.map { it.checkedAtMs })
    }

    private companion object {
        const val DAY_MS = 24 * 60 * 60 * 1000L
    }
}
