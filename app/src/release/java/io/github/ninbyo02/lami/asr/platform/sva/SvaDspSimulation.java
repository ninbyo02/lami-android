package io.github.ninbyo02.lami.asr.platform.sva;

/** The simulation implementation is available only in debug builds. */
public final class SvaDspSimulation {
    private SvaDspSimulation() { }

    public static boolean enabled() { return false; }

    static SvaRecognitionSession create(SvaSoundTrigger.Listener listener) {
        throw new UnsupportedOperationException("DSP simulation is unavailable");
    }
}
