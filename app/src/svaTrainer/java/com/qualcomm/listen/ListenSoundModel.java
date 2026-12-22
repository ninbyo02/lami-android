package com.qualcomm.listen;

import java.nio.ByteBuffer;
import java.nio.ShortBuffer;

/** JNI entry points exported by the device's existing Qualcomm Listen runtime. */
public final class ListenSoundModel {
    private ListenSoundModel() {}

    public static native int nativeGetUdkSmSize(
            String keyword, String user, ShortBuffer[] recordings, ByteBuffer languageModel);

    public static native int nativeCreateUdkSm(
            String keyword, String user, int recordingCount, ShortBuffer[] recordings,
            ByteBuffer languageModel, ByteBuffer soundModel, ListenTypes.ConfidenceData confidence);
}
