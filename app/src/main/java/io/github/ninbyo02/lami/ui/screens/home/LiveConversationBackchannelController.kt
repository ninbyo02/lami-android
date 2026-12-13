package io.github.ninbyo02.lami.ui.screens.home

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Main-thread confined. Prepared cues are separate from answer playback and never enter chat history. */
internal class LiveConversationBackchannelController(
    private val scope: CoroutineScope,
    private val clock: () -> Long,
    private val prepare: suspend (String) -> FloatArray?,
    private val play: suspend (FloatArray) -> Unit,
    private val onReaction: (LiveConversationBackchannelPolicy.Reaction) -> Unit,
) : AutoCloseable {
    private val policy = LiveConversationBackchannelPolicy()
    private val clips = mutableMapOf<String, FloatArray>()
    private var preparation: Job? = null
    private var boundary: Job? = null
    private var playback: Job? = null
    private var playbackPhrase: String? = null
    private var playbackSerial = 0L
    private val attempted = mutableSetOf<String>()
    private var listening = false
    private var closed = false
    var speechAllowed = false
        set(value) {
            val becameAllowed = value && !field
            field = value
            if (!value) {
                stopPlayback()
                preparation?.cancel()
            } else if (becameAllowed) prepareRelevantPhrases()
        }

    fun beginUtterance() {
        if (closed) return
        listening = true
        policy.beginUtterance()
        attempted.clear()
        prepareRelevantPhrases()
    }

    private fun prepareRelevantPhrases() {
        if (!listening || closed || !speechAllowed) return
        if (policy.preparationPhrases().none { it !in clips && it !in attempted }) return
        if (preparation?.isCompleted != false) {
            preparation = scope.launch {
                while (listening && !closed && speechAllowed) {
                    val phrase = policy.preparationPhrases().firstOrNull { it !in clips && it !in attempted } ?: break
                    attempted += phrase
                    try {
                        val clip = prepare(phrase)
                        currentCoroutineContext().ensureActive()
                        if (clip != null && !closed) clips[phrase] = clip
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Nodding remains available when the selected offline voice cannot prepare a cue.
                    } catch (_: LinkageError) {
                        break
                    }
                }
            }
        }
    }

    fun onTranscript(text: String) {
        if (!listening || closed) return
        policy.onTranscript(text)
        if (playbackPhrase?.let { !policy.permitsPhrase(it) } == true) stopPlayback()
        prepareRelevantPhrases()
        scheduleBoundary()
    }

    fun onSpeechActivity(active: Boolean, heldVowel: Boolean = false) {
        if (!listening || closed) return
        policy.onSpeechActivity(active, clock(), heldVowel)
        if (active) {
            boundary?.cancel()
            stopPlayback()
        } else scheduleBoundary()
    }

    private fun scheduleBoundary() {
        val wait = policy.boundaryDelayMs(clock()) ?: return
        boundary?.cancel()
        boundary = scope.launch {
            delay(wait)
            if (!listening || closed) return@launch
            val available = if (speechAllowed && playback?.isActive != true) clips.keys else emptySet()
            val reaction = policy.takeReaction(clock(), available) ?: return@launch
            onReaction(reaction)
            val pcm = reaction.phrase?.let(clips::get) ?: return@launch
            val serial = ++playbackSerial
            playbackPhrase = reaction.phrase
            playback = scope.launch {
                try {
                    // A route or AudioTrack failure must never hold up the user's next turn.
                    withTimeoutOrNull(1_800) { play(pcm) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // The visual reaction has already been delivered.
                } finally {
                    if (serial == playbackSerial) playbackPhrase = null
                }
            }
        }
    }

    private fun stopPlayback() {
        playbackSerial++
        playback?.cancel()
        playbackPhrase = null
    }

    fun finishUtterance() {
        listening = false
        policy.finishUtterance()
        boundary?.cancel()
        stopPlayback()
        preparation?.cancel()
    }

    suspend fun finishAndJoin() {
        finishUtterance()
        preparation?.cancelAndJoin()
        playback?.cancelAndJoin()
    }

    override fun close() {
        closed = true
        finishUtterance()
        clips.clear()
    }
}
