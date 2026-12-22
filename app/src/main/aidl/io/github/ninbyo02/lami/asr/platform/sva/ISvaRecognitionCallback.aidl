package io.github.ninbyo02.lami.asr.platform.sva;

import android.os.ParcelFileDescriptor;

/** Delivers only the bounded PCM capture associated with the client's loaded sound model. */
oneway interface ISvaRecognitionCallback {
    void onCapture(in ParcelFileDescriptor pcm, long triggerElapsedMillis, int captureDelayMillis, int capturePreambleMillis, int keywordEndSamples, int confidence);
    void onFailure(int reason);
}
