package io.github.ninbyo02.lami.asr.platform.sva;

import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import io.github.ninbyo02.lami.asr.platform.sva.ISvaRecognitionCallback;

/** A narrow Shizuku user service; it has no general shell-command interface. */
interface ISvaShellService {
    void connect(IBinder owner) = 1;
    boolean isSupported() = 2;
    ParcelFileDescriptor train(in ParcelFileDescriptor languageModel, in byte[] recordings, in int[] sampleCounts) = 3;
    void startRecognition(in byte[] model, int threshold, ISvaRecognitionCallback callback) = 4;
    void stopRecognition() = 5;
    void disconnect() = 6;
    // Rearm the same loaded model after consuming a capture. False means a full reload is needed.
    boolean rearmRecognition() = 7;
    // Shizuku's documented user-service destruction transaction.
    void destroy() = 16777114;
}
