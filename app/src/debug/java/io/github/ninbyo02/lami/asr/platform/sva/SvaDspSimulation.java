package io.github.ninbyo02.lami.asr.platform.sva;

import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;
import android.os.SystemClock;
import android.system.OsConstants;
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
    private boolean closed;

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

    private synchronized void capture() {
        if (closed || !armed || remainingCaptures == 0) return;
        armed = false;
        remainingCaptures--;
        // Anonymous memory contains one second of silent PCM16. Deliver the
        // descriptor through the same Binder callback as a real DSP candidate.
        try (SharedMemory memory = SharedMemory.create("LAMI simulated DSP PCM", PCM_BYTES)) {
            memory.setProtect(OsConstants.PROT_READ);
            try (ParcelFileDescriptor pcm = SvaSoundTrigger.duplicate(memory)) {
                listener.onCapture(pcm, SystemClock.elapsedRealtime(), 0, 0, 0, 50);
            }
        } catch (Exception failure) {
            Log.w("LamiSva", "simulated_capture_failed", failure);
            listener.onFailure(1);
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        armed = false;
        worker.shutdownNow();
    }
}
