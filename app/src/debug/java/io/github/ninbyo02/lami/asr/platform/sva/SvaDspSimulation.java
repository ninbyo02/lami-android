package io.github.ninbyo02.lami.asr.platform.sva;

import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.util.Log;

import io.github.ninbyo02.lami.BuildConfig;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** Opt-in DSP replacement for the dedicated emulator APK and its instrumentation tests. */
public final class SvaDspSimulation implements SvaRecognitionSession {
    private static final int MAX_CAPTURES = 5;
    private static final int CAPTURE_DELAY_MILLIS = 1500;
    private static final int PCM_BYTES = 16_000 * Short.BYTES;

    private final SvaSoundTrigger.Listener listener;
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
    private int remainingCaptures;
    private boolean loaded;
    private boolean armed;
    private volatile boolean closed;

    private SvaDspSimulation(SvaSoundTrigger.Listener listener) {
        this.listener = listener;
    }

    public static boolean enabled() {
        return BuildConfig.SVA_EMULATOR_TEST && BuildConfig.DEBUG
                && BuildConfig.APPLICATION_ID.endsWith(".dspemu")
                && ("ranchu".equals(Build.HARDWARE) || "goldfish".equals(Build.HARDWARE));
    }

    static SvaRecognitionSession create(SvaSoundTrigger.Listener listener) {
        if (!enabled()) throw new IllegalStateException("DSP simulation is disabled");
        return new SvaDspSimulation(listener);
    }

    /** A synthetic model that emits a bounded number of silent, rejected candidates. */
    static byte[] modelForTest(int captures) {
        if (!enabled() || captures < 0 || captures > MAX_CAPTURES) {
            throw new IllegalArgumentException("Invalid simulated DSP model");
        }
        return new byte[] { 'S', 'V', 'A', 'T', (byte) captures };
    }

    @Override
    public synchronized void start(byte[] model, int threshold) {
        if (closed || loaded || threshold < 1 || threshold > 100) {
            throw new IllegalStateException("Simulated DSP cannot start");
        }
        if (model.length != 5 || model[0] != 'S' || model[1] != 'V'
                || model[2] != 'A' || model[3] != 'T' || model[4] < 0 || model[4] > MAX_CAPTURES) {
            throw new IllegalArgumentException("Expected a simulated DSP model");
        }
        remainingCaptures = model[4];
        loaded = true;
        arm();
    }

    @Override
    public synchronized boolean rearm() {
        if (closed || !loaded || armed) return false;
        arm();
        return true;
    }

    private void arm() {
        armed = true;
        if (remainingCaptures > 0) {
            worker.schedule(this::capture, CAPTURE_DELAY_MILLIS, TimeUnit.MILLISECONDS);
        }
    }

    private void capture() {
        synchronized (this) {
            if (closed || !armed || remainingCaptures == 0) return;
            armed = false;
            remainingCaptures--;
        }
        // Use the same finite PCM pipe as the hardware implementation; ashmem
        // descriptors for model storage do not necessarily support stream reads.
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            try (ParcelFileDescriptor read = pipe[0]; ParcelFileDescriptor write = pipe[1]) {
                synchronized (this) {
                    if (closed) return;
                    listener.onCapture(read, SystemClock.elapsedRealtime(), 0, 0, 0, 50);
                }
                read.close(); // Binder now owns the receiver's read end.
                Os.fcntlInt(write.getFileDescriptor(), OsConstants.F_SETFL, OsConstants.O_NONBLOCK);
                StructPollfd poll = new StructPollfd();
                poll.fd = write.getFileDescriptor();
                poll.events = (short) OsConstants.POLLOUT;
                byte[] pcm = new byte[PCM_BYTES];
                int offset = 0;
                long deadline = SystemClock.elapsedRealtime() + 2000;
                // Do not hold the session lock while writing. Closing standby
                // must also cancel a capture whose reader has stopped.
                while (!closed && offset < pcm.length && SystemClock.elapsedRealtime() < deadline) {
                    try {
                        offset += Os.write(write.getFileDescriptor(), pcm, offset, pcm.length - offset);
                    } catch (ErrnoException failure) {
                        if (failure.errno == OsConstants.EPIPE) return;
                        if (failure.errno != OsConstants.EAGAIN) throw failure;
                        Os.poll(new StructPollfd[] { poll }, 100);
                    }
                }
                if (!closed && offset != pcm.length) throw new IllegalStateException("Simulated DSP capture stalled");
            }
        } catch (Exception failure) {
            if (!closed) {
                Log.w("LamiSva", "simulated_capture_failed", failure);
                listener.onFailure(1);
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        armed = false;
        worker.shutdownNow();
    }
}
