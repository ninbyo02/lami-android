package io.github.ninbyo02.lami.tts

import io.github.ninbyo02.lami.data.JapaneseVowel

internal data class AndroidTtsMouthPose(val mouth: LiveVoiceMouth, val vowel: JapaneseVowel? = null)

/**
 * Android supplies synthesis bytes ahead of playback. Keep only timestamped mouth poses so
 * MediaPlayer positions or onRangeStart frame anchors can choose them at presentation time.
 */
internal class AndroidTtsMouthAnalysis(private val model: JapaneseVowelModel) {
    private var converter: AndroidTtsPcmConverter? = null
    private var analyzer: PcmMouthAnalyzer? = null
    private var block = FloatArray(0)
    private var pendingFrames = 0
    private val segments = mutableListOf<PcmMouthSegment>()
    private var disabled = false
    private var anchorFrame = 0L
    private var anchorTime: Long? = null
    private var lastFrame = -1L
    private var advancedAt = 0L

    @Synchronized fun begin(rate: Int, encoding: Int, channels: Int) {
        if (disabled || converter != null) return
        runCatching {
            val format = AndroidTtsPcmFormat(rate, encoding, channels)
            converter = AndroidTtsPcmConverter(format, usbStereo48k = false)
            analyzer = PcmMouthAnalyzer(rate, model.estimator(rate))
            block = FloatArray(rate / 50)
        }.onFailure { disable() }
    }

    @Synchronized fun audioAvailable(bytes: ByteArray) {
        val decoder = converter ?: return
        val active = analyzer ?: return
        runCatching {
            val format = decoder.outputFormat
            val decoded = decoder.convert(bytes)
            val frameCount = decoded.size / format.channels
            check(active.submittedFrames + pendingFrames + frameCount <= format.rate * 180L)
            for (frame in 0 until frameCount) {
                val index = frame * format.channels
                val sum = if (format.channels == 1) decoded[index].toInt()
                    else decoded[index].toInt() + decoded[index + 1].toInt()
                block[pendingFrames++] = sum / (format.channels * 32768f)
                if (pendingFrames == block.size) flushBlock(active)
            }
        }.onFailure { disable() }
    }

    @Synchronized fun end() {
        val active = analyzer ?: return
        flushBlock(active)
    }

    private fun flushBlock(active: PcmMouthAnalyzer) {
        if (pendingFrames > 0) active.queue(block, 0, pendingFrames) { segments.add(it) }
        pendingFrames = 0
    }

    @Synchronized fun start(now: Long) {
        if (anchorTime == null) anchorTime = now
    }

    @Synchronized fun anchor(frame: Int, now: Long) {
        if (frame < 0) return
        anchorFrame = frame.toLong()
        anchorTime = now
    }

    @Synchronized fun atPlaybackTime(now: Long): AndroidTtsMouthPose? {
        val started = anchorTime ?: return null
        val rate = converter?.outputFormat?.rate ?: return null
        val frame = anchorFrame + (now - started).coerceAtLeast(0L) * rate / 1_000
        return atFrame(frame, now)
    }

    @Synchronized fun atPositionMs(position: Long, now: Long): AndroidTtsMouthPose? {
        val rate = converter?.outputFormat?.rate ?: return null
        return atFrame(position.coerceAtLeast(0L) * rate / 1_000, now)
    }

    private fun atFrame(requestedFrame: Long, now: Long): AndroidTtsMouthPose? {
        val active = analyzer ?: return null
        if (active.submittedFrames == 0L) return null
        val rate = converter?.outputFormat?.rate ?: return null
        val frame = requestedFrame.coerceIn(0L, active.submittedFrames)
        if (frame != lastFrame) {
            lastFrame = frame
            advancedAt = now
        }
        val found = segments.binarySearch { it.first.compareTo(frame) }
        val segment = segments.getOrNull(if (found >= 0) found else -found - 2)
        if (segment == null || frame - segment.last > rate * PCM_MOUTH_SILENCE_HOLD_MS / 1_000 ||
            now - advancedAt >= PCM_MOUTH_STALL_MS
        ) return AndroidTtsMouthPose(LiveVoiceMouth.CLOSED)
        return AndroidTtsMouthPose(segment.mouth, segment.vowel)
    }

    private fun disable() {
        disabled = true
        analyzer = null
        converter = null
        pendingFrames = 0
        segments.clear()
    }
}
