package io.github.ninbyo02.lami.asr.platform.sva

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import io.github.ninbyo02.lami.asr.foundation.audio.FiniteAudioCaptureInput
import java.util.concurrent.atomic.AtomicBoolean

/** The DSP capture is a finite, memory-only little-endian PCM16 stream at 16 kHz. */
internal class SvaPcmInput(private val descriptor: ParcelFileDescriptor) : FiniteAudioCaptureInput {
    private val stopped = AtomicBoolean(false)
    // AudioRecordFrameSource owns a single reader for this finite stream.
    private var bytes = ByteArray(0)
    private val poll = arrayOf(StructPollfd().apply {
        fd = descriptor.fileDescriptor
        events = OsConstants.POLLIN.toShort()
    })
    @Volatile private var exhausted = false
    override val endOfInput: Boolean get() = exhausted
    override val isInitialized: Boolean get() = !stopped.get()

    override fun routedDeviceId(): Int? = null

    override fun start() {
        Os.fcntlInt(descriptor.fileDescriptor, OsConstants.F_SETFL, OsConstants.O_NONBLOCK)
    }

    override fun read(target: ShortArray, offset: Int, length: Int): Int {
        if (exhausted || stopped.get()) return -1
        val requestedBytes = length * 2
        if (bytes.size < requestedBytes) bytes = ByteArray(requestedBytes)
        var received = 0
        val deadline = SystemClock.elapsedRealtime() + 2_000L
        try {
            while (received < requestedBytes && !stopped.get()) {
                try {
                    val count = Os.read(descriptor.fileDescriptor, bytes, received, requestedBytes - received)
                    if (count == 0) {
                        exhausted = true
                        break
                    }
                    received += count
                } catch (failure: ErrnoException) {
                    if (stopped.get()) return -1
                    if (failure.errno != OsConstants.EAGAIN) throw failure
                    check(SystemClock.elapsedRealtime() < deadline) { "SVA capture stalled" }
                    Os.poll(poll, 100)
                }
            }
            if (stopped.get()) return -1
            check(received % 2 == 0) { "Truncated SVA PCM16 stream" }
            for (i in 0 until received / 2) {
                target[offset + i] = ((bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)).toShort()
            }
            return if (received == 0) -1 else received / 2
        } finally { bytes.fill(0, toIndex = requestedBytes) }
    }

    override fun stop() {
        if (stopped.compareAndSet(false, true)) runCatching { descriptor.close() }
    }

    override fun release() = stop()
}
