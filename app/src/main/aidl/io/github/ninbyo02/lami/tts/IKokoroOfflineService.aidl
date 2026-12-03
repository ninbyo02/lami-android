package io.github.ninbyo02.lami.tts;

import android.os.ParcelFileDescriptor;

interface IKokoroOfflineService {
    ParcelFileDescriptor synthesize(IBinder session, String text);
    oneway void release(IBinder session);
}
