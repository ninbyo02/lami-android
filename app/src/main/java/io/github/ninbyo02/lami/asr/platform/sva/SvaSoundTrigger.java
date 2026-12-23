package io.github.ninbyo02.lami.asr.platform.sva;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.Parcelable;
import android.os.Process;
import android.os.SharedMemory;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Owns one Qualcomm Sound Trigger session, running in the authorized ADB shell process.
 * The AOSP middleware references are resolved there because they are not public Android SDK APIs.
 */
final class SvaSoundTrigger implements SvaRecognitionSession {
    private static final String ST = "android.media.soundtrigger.";
    private static final String MW = "android.media.soundtrigger_middleware.";
    private static final String CALLBACK = MW + "ISoundTriggerCallback";
    private static final String QUALCOMM_UUID = "68ab2d40-e860-11e3-95ef-0002a5d5c51b";
    static final int SAMPLE_RATE = 16_000;
    static final int MAX_MODEL_BYTES = 512 * 1024;
    // Complete lookback, keyword decoder context and the existing four-second command tail.
    private static final int MAX_CAPTURE_SAMPLES = SAMPLE_RATE * 10;
    private static final int AUDIO_SOURCE_HOTWORD = 1999;
    private static final int CAPTURE_UNAVAILABLE = 1;
    private static final int RECOGNITION_LOST = 2;

    interface Listener {
        void onCapture(ParcelFileDescriptor pcm, long elapsedMillis, int delayMillis, int preambleMillis,
                int keywordEndSamples, int confidence)
                throws Exception;
        void onFailure(int reason);
    }

    private final Context shellContext;
    private final Listener listener;
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final Object captureLock = new Object();
    private Object session;
    private Object recognitionConfig;
    private int handle = -1;
    private boolean started;
    // A callback can arrive as startRecognition returns. Under captureLock it
    // observes the token for that arm, never the preceding capture's token.
    private final RecognitionCycle cycle = new RecognitionCycle();
    private volatile boolean captureOpen;
    private volatile Thread captureWorker;
    private volatile AudioRecord recorder;

    SvaSoundTrigger(Context context, Listener listener) {
        shellContext = context;
        this.listener = listener;
    }

    static boolean isSupported() throws Exception {
        Object identity = identity();
        return qualcommModule(middleware(), identity) >= 0;
    }

    void loadModel(byte[] model) throws Exception {
        if (model.length == 0 || model.length > MAX_MODEL_BYTES) {
            throw new IllegalArgumentException("Invalid SVA model");
        }
        if (session != null || closed.get()) throw new IllegalStateException("SVA session already used");
        Object identity = identity();
        Object service = middleware();
        int module = qualcommModule(service, identity);
        if (module < 0) throw new IllegalStateException("Qualcomm Sound Trigger is unavailable");
        Class<?> callbackType = Class.forName(CALLBACK);
        Binder binder = new RecognitionCallback();
        Object callback = Proxy.newProxyInstance(callbackType.getClassLoader(), new Class<?>[]{callbackType},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("asBinder")) return binder;
                    if (method.getName().equals("toString")) return "LamiSvaRecognitionCallback";
                    throw new UnsupportedOperationException(method.getName());
                });
        session = invoke(service, MW + "ISoundTriggerMiddlewareService", "attachAsOriginator",
                new Class<?>[]{int.class, identity.getClass(), callbackType}, module, identity, callback);
        try {
            Object common = create(ST + "SoundModel");
            set(common, "type", 0); // KEYPHRASE
            set(common, "uuid", UUID.randomUUID().toString());
            set(common, "vendorUuid", QUALCOMM_UUID);
            set(common, "dataSize", model.length);
            Object phrase = create(ST + "Phrase");
            set(phrase, "id", 0);
            set(phrase, "recognitionModes", 1); // VOICE_TRIGGER
            set(phrase, "users", new int[]{0});
            set(phrase, "locale", "ja-JP");
            set(phrase, "text", "lami wake");
            Object phraseModel = create(ST + "PhraseSoundModel");
            set(phraseModel, "common", common);
            set(phraseModel, "phrases", singletonArray(phrase));

            // Use anonymous shared memory, just as AOSP's SoundTriggerModule does. A file
            // descriptor backed by the shell's private files is rejected by the vendor HAL.
            try (SharedMemory memory = SharedMemory.create("LAMI SVA model", model.length)) {
                ByteBuffer mapped = memory.mapReadWrite();
                try { mapped.put(model); } finally { SharedMemory.unmap(mapped); }
                memory.setProtect(OsConstants.PROT_READ);
                try (ParcelFileDescriptor fd = duplicate(memory)) {
                    set(common, "data", fd);
                    handle = (int) moduleCall("loadPhraseModel", new Class<?>[]{phraseModel.getClass()}, phraseModel);
                }
            }
        } catch (Exception failure) {
            try { close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    @Override
    public void start(byte[] model, int threshold) throws Exception {
        if (threshold < 1 || threshold > 100) throw new IllegalArgumentException("Invalid SVA threshold");
        loadModel(model);
        try {
            Object extra = create(ST + "PhraseRecognitionExtra");
            set(extra, "id", 0);
            set(extra, "recognitionModes", 1);
            set(extra, "confidenceLevel", threshold);
            set(extra, "levels", Array.newInstance(Class.forName(ST + "ConfidenceLevel"), 0));
            recognitionConfig = create(ST + "RecognitionConfig");
            set(recognitionConfig, "captureRequested", true);
            set(recognitionConfig, "phraseRecognitionExtras", singletonArray(extra));
            set(recognitionConfig, "audioCapabilities", 0);
            set(recognitionConfig, "data", recognitionData(threshold));
            armLoadedModel(false);
        } catch (Exception failure) {
            try { close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    /** Keep the HAL model and audio session loaded; the previous LAB capture must be fully released. */
    @Override
    public boolean rearm() throws Exception {
        synchronized (captureLock) {
            // Old middleware may not expose recognition tokens. Keep the usual
            // one-shot model lifecycle on those devices to avoid stale callbacks.
            if (closed.get() || !cycle.canRearm()) return false;
        }
        if (!stopCycle()) throw new IllegalStateException("Previous SVA capture did not release cleanly");
        armLoadedModel(true);
        return true;
    }

    private void armLoadedModel(boolean reuse) throws Exception {
        synchronized (captureLock) {
            if (closed.get() || session == null || handle < 0 || started) {
                throw new IllegalStateException("SVA model cannot be armed");
            }
            started = true;
            Object token = moduleCall("startRecognition",
                    new Class<?>[]{int.class, recognitionConfig.getClass()}, handle, recognitionConfig);
            cycle.arm(token instanceof IBinder ? token : null, reuse);
            captureOpen = true;
        }
    }

    /** Token matching is protected by captureLock, including callback delivery during rearm. */
    static final class RecognitionCycle {
        enum Event { ACCEPT, IGNORE, LOST }

        private Object token;
        private boolean accepting;
        private boolean reused;
        private boolean tokenValidated;

        void arm(Object token, boolean reused) {
            this.token = token;
            this.reused = reused;
            tokenValidated = false;
            accepting = true;
        }

        Event onEvent(Object eventToken) {
            if (!accepting) return Event.IGNORE;
            if (token != null && eventToken != null) {
                if (!token.equals(eventToken)) return Event.IGNORE;
                tokenValidated = true;
            } else if (reused) {
                accepting = false;
                return Event.LOST;
            }
            accepting = false;
            return Event.ACCEPT;
        }

        boolean canRearm() { return !accepting && tokenValidated && token != null; }

        void stop() {
            accepting = false;
            token = null;
            tokenValidated = false;
        }
    }

    /** Qualcomm recognition-config TLVs: one first-stage keyword and its lookback buffer. */
    static byte[] recognitionData(int threshold) {
        // Layout documented by the open-source android-dsp-wakeword project (MIT).
        // The confidence structures are packed: 10 user levels per keyword,
        // 10 keywords per sound model, and 10 sound models per confidence item.
        int keywordBytes = 1 + 4 + 10 * (4 + 1);
        int soundModelBytes = 8 + 10 * keywordBytes;
        int confidenceBytes = 8 + 10 * soundModelBytes;
        ByteBuffer data = ByteBuffer.allocate(8 + confidenceBytes + 8 + 12).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0).putInt(confidenceBytes);
        data.putInt(1).putInt(1); // confidence version, model count
        data.putInt(1).putInt(1); // first-stage model ID, keyword count
        data.put((byte) threshold).putInt(0); // keyword confidence, no speaker-verification levels
        data.position(8 + confidenceBytes);
        data.putInt(1).putInt(12); // history buffer TLV
        data.putInt(2).putInt(2000).putInt(1000); // version, history ms, preroll ms
        return data.array();
    }

    static final class CandidateMetadata {
        final int keywordEndSamples;
        final int confidence;
        CandidateMetadata(int keywordEndSamples, int confidence) {
            this.keywordEndSamples = keywordEndSamples;
            this.confidence = confidence;
        }
    }

    /** Qualcomm's packed keyword indices refer to bytes from the start of the LAB PCM stream. */
    static CandidateMetadata candidateMetadata(byte[] opaqueData) {
        int keywordEndSamples = 0;
        int confidence = -1;
        ByteBuffer data = ByteBuffer.wrap(opaqueData == null ? new byte[0] : opaqueData).order(ByteOrder.LITTLE_ENDIAN);
        while (data.remaining() >= 8) {
            int type = data.getInt();
            int size = data.getInt();
            if (size < 0 || size > data.remaining()) break;
            int payload = data.position();
            if (type == 2 && size >= 12 && data.getInt(payload) == 1) {
                int start = data.getInt(payload + 4);
                int end = data.getInt(payload + 8);
                if (start >= 0 && end > start && end % 2 == 0 && end <= SAMPLE_RATE * 2 * 4) {
                    keywordEndSamples = end / 2;
                }
            } else if (type == 0 && size == 5588 && (data.getInt(payload) == 0 || data.getInt(payload) == 1)
                    && data.getInt(payload + 4) > 0 && data.getInt(payload + 8) == 1 && data.getInt(payload + 12) > 0) {
                int level = data.get(payload + 16) & 0xff;
                if (level <= 100) confidence = level;
            }
            data.position(payload + size);
        }
        return new CandidateMetadata(keywordEndSamples, confidence);
    }

    private final class RecognitionCallback extends Binder {
        RecognitionCallback() { attachInterface(null, CALLBACK); }

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            if (code == INTERFACE_TRANSACTION) {
                if (reply != null) reply.writeString(CALLBACK);
                return true;
            }
            if (Binder.getCallingUid() != Process.SYSTEM_UID) return false;
            try {
                data.enforceInterface(CALLBACK);
                if (closed.get()) return true;
                switch (code) {
                    case FIRST_CALL_TRANSACTION: // generic recognition: not our phrase model
                        listener.onFailure(RECOGNITION_LOST);
                        return true;
                    case FIRST_CALL_TRANSACTION + 1:
                        int modelHandle = data.readInt();
                        Parcelable.Creator<?> creator = (Parcelable.Creator<?>) Class.forName(
                                MW + "PhraseRecognitionEventSys").getField("CREATOR").get(null);
                        Object event = data.readTypedObject(creator);
                        int captureSession = data.readInt();
                        synchronized (captureLock) {
                            if (modelHandle != handle || closed.get()) return true;
                            IBinder eventToken = null;
                            try { eventToken = (IBinder) get(event, "token"); }
                            catch (NoSuchFieldException ignored) { }
                            RecognitionCycle.Event decision = cycle.onEvent(eventToken);
                            if (decision == RecognitionCycle.Event.IGNORE) return true;
                            if (decision == RecognitionCycle.Event.LOST) {
                                listener.onFailure(RECOGNITION_LOST);
                                return true;
                            }
                            dispatchCapture(event, captureSession);
                        }
                        return true;
                    case FIRST_CALL_TRANSACTION + 2: // resources available
                        return true;
                    case FIRST_CALL_TRANSACTION + 3: // model unloaded
                    case FIRST_CALL_TRANSACTION + 4: // module died
                        listener.onFailure(RECOGNITION_LOST);
                        return true;
                    default:
                        return false;
                }
            } catch (Exception failure) {
                if (!closed.get()) listener.onFailure(CAPTURE_UNAVAILABLE);
                return true;
            }
        }
    }

    private void dispatchCapture(Object event, int captureSession) throws Exception {
        Object common = get(get(event, "phraseRecognitionEvent"), "common");
        if ((int) get(common, "status") != 0 || !(boolean) get(common, "captureAvailable") || captureSession <= 0) {
            listener.onFailure(CAPTURE_UNAVAILABLE);
            return;
        }
        Object config = get(common, "audioConfig");
        if (config == null) {
            listener.onFailure(CAPTURE_UNAVAILABLE);
            return;
        }
        AudioFormat format = (AudioFormat) Class.forName("android.hardware.soundtrigger.ConversionUtil")
                .getMethod("aidl2apiAudioFormatWithDefault", config.getClass(), boolean.class)
                .invoke(null, config, true);
        // This path must preserve the existing recognizers' PCM contract. A different
        // format cannot silently be interpreted as 16 kHz mono data.
        if (format.getSampleRate() != SAMPLE_RATE || format.getChannelCount() != 1 ||
                format.getEncoding() != AudioFormat.ENCODING_PCM_16BIT) {
            listener.onFailure(CAPTURE_UNAVAILABLE);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        long elapsed = (long) get(event, "halEventReceivedMillis");
        // Android's HAL 3 compatibility adapter reports elapsedRealtimeNanos in
        // this historically named field, while HAL 2 reports milliseconds.
        if (elapsed > now) elapsed /= 1_000_000L;
        if (elapsed <= 0 || elapsed > now || now - elapsed > 10_000L) elapsed = now;
        int delay = (int) get(common, "captureDelayMs");
        int preamble = (int) get(common, "capturePreambleMs");
        CandidateMetadata metadata = candidateMetadata((byte[]) get(common, "data"));
        long triggerTime = elapsed;
        Thread worker = new Thread(() -> capture(captureSession, format, triggerTime, delay, preamble, metadata), "lami-sva-capture");
        captureWorker = worker;
        worker.start();
    }

    @SuppressLint("MissingPermission") // Shell permission is checked by AudioService.
    private void capture(int captureSession, AudioFormat format, long elapsed, int delay, int preamble, CandidateMetadata metadata) {
        short[] samples = new short[320];
        byte[] pcm = new byte[samples.length * 2];
        ShortBuffer encoded = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
        AudioRecord record = null;
        try {
            if (!captureOpen || closed.get()) return;
            int minimum = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IllegalStateException("Invalid hotword buffer size");
            AudioAttributes.Builder attributes = new AudioAttributes.Builder();
            AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", int.class)
                    .invoke(attributes, AUDIO_SOURCE_HOTWORD);
            AudioRecord.Builder builder = new AudioRecord.Builder().setContext(shellContext)
                    .setAudioFormat(format)
                    // Retain the full requested history if the HAL delivers several
                    // seconds of buffered audio immediately when the capture opens.
                    .setBufferSizeInBytes(Math.max(minimum, SAMPLE_RATE * 2 * 4));
            AudioRecord.Builder.class.getMethod("setAudioAttributes", AudioAttributes.class)
                    .invoke(builder, attributes.build());
            AudioRecord.Builder.class.getMethod("setSessionId", int.class).invoke(builder, captureSession);
            record = builder.build();
            recorder = record;
            if (!captureOpen || closed.get()) return;
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING ||
                    record.getAudioSessionId() != captureSession) throw new IllegalStateException("Hotword capture did not start");
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            try (ParcelFileDescriptor read = pipe[0]; ParcelFileDescriptor write = pipe[1]) {
                Os.fcntlInt(write.getFileDescriptor(), OsConstants.F_SETFL, OsConstants.O_NONBLOCK);
                StructPollfd writable = new StructPollfd();
                writable.fd = write.getFileDescriptor();
                writable.events = (short) OsConstants.POLLOUT;
                StructPollfd[] poll = { writable };
                listener.onCapture(read, elapsed, delay, preamble, metadata.keywordEndSamples, metadata.confidence);
                // The remote callback has received its own fd. Close the local read
                // end now so a cancelled recognizer promptly produces EPIPE.
                read.close();
                long deadline = SystemClock.elapsedRealtime() + 12_000L;
                int total = 0;
                while (captureOpen && !closed.get() && total < MAX_CAPTURE_SAMPLES && SystemClock.elapsedRealtime() < deadline) {
                    // Wait for the same 20 ms PCM frames consumed by the OSS detector.
                    // Closing the capture stops AudioRecord and unblocks the read.
                    int count = record.read(samples, 0, Math.min(samples.length, MAX_CAPTURE_SAMPLES - total), AudioRecord.READ_BLOCKING);
                    if (count < 0) throw new IllegalStateException("Hotword capture read failed");
                    if (count == 0) {
                        Thread.sleep(20L);
                        continue;
                    }
                    encoded.clear();
                    encoded.put(samples, 0, count);
                    int offset = 0;
                    while (captureOpen && !closed.get() && offset < count * 2 && SystemClock.elapsedRealtime() < deadline) {
                        try {
                            offset += Os.write(write.getFileDescriptor(), pcm, offset, count * 2 - offset);
                        } catch (ErrnoException failure) {
                            if (failure.errno == OsConstants.EPIPE) return;
                            if (failure.errno != OsConstants.EAGAIN) throw failure;
                            Os.poll(poll, 100);
                        }
                    }
                    total += count;
                }
            }
        } catch (Exception failure) {
            if (captureOpen && !closed.get()) listener.onFailure(CAPTURE_UNAVAILABLE);
        } finally {
            if (record != null) {
                try { record.stop(); } catch (RuntimeException ignored) { }
                record.release();
            }
            recorder = null;
            Arrays.fill(samples, (short) 0);
            Arrays.fill(pcm, (byte) 0);
        }
    }

    private boolean stopCycle() {
        synchronized (captureLock) {
            captureOpen = false;
            cycle.stop();
        }
        boolean clean = true;
        AudioRecord active = recorder;
        if (active != null) try { active.stop(); } catch (RuntimeException ignored) { }
        Thread worker = captureWorker;
        if (worker != null && worker != Thread.currentThread()) {
            try { worker.join(1500L); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            clean = !worker.isAlive();
            if (clean) captureWorker = null;
        }
        if (session != null && started) {
            try {
                moduleCall("stopRecognition", new Class<?>[]{int.class}, handle);
                started = false;
            } catch (Exception failure) { clean = false; }
        }
        return clean;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        boolean clean = stopCycle();
        if (session != null) {
            if (handle >= 0) try { moduleCall("unloadModel", new Class<?>[]{int.class}, handle); } catch (Exception failure) { clean = false; }
            try { moduleCall("detach", new Class<?>[0]); } catch (Exception failure) { clean = false; }
        }
        session = null;
        recognitionConfig = null;
        handle = -1;
        if (!clean) throw new IllegalStateException("SVA session did not release cleanly");
    }

    private Object moduleCall(String name, Class<?>[] signature, Object... arguments) throws Exception {
        return invoke(session, MW + "ISoundTriggerModule", name, signature, arguments);
    }

    private static Object identity() throws Exception {
        Object id = create("android.media.permission.Identity");
        set(id, "uid", Process.myUid());
        set(id, "pid", Process.myPid());
        set(id, "packageName", "com.android.shell");
        return id;
    }

    private static Object middleware() throws Exception {
        IBinder binder = (IBinder) Class.forName("android.os.ServiceManager").getMethod("getService", String.class)
                .invoke(null, "soundtrigger_middleware");
        if (binder == null) throw new IllegalStateException("Sound Trigger middleware is unavailable");
        return Class.forName(MW + "ISoundTriggerMiddlewareService$Stub").getMethod("asInterface", IBinder.class)
                .invoke(null, binder);
    }

    private static int qualcommModule(Object service, Object identity) throws Exception {
        Object modules = invoke(service, MW + "ISoundTriggerMiddlewareService", "listModulesAsOriginator",
                new Class<?>[]{identity.getClass()}, identity);
        for (int i = 0; i < Array.getLength(modules); i++) {
            Object module = Array.get(modules, i);
            Object properties = get(module, "properties");
            if (QUALCOMM_UUID.equals(get(properties, "uuid")) && (boolean) get(properties, "captureTransition")) {
                return (int) get(module, "handle");
            }
        }
        return -1;
    }

    static ParcelFileDescriptor duplicate(SharedMemory memory) throws Exception {
        return (ParcelFileDescriptor) SharedMemory.class.getMethod("getFdDup").invoke(memory);
    }

    private static Object create(String name) throws Exception { return Class.forName(name).getConstructor().newInstance(); }
    private static Object get(Object object, String field) throws Exception { return object.getClass().getField(field).get(object); }
    private static void set(Object object, String field, Object value) throws Exception { object.getClass().getField(field).set(object, value); }

    private static Object singletonArray(Object value) {
        Object array = Array.newInstance(value.getClass(), 1);
        Array.set(array, 0, value);
        return array;
    }

    private static Object invoke(Object object, String api, String name, Class<?>[] signature, Object... args) throws Exception {
        try {
            return Class.forName(api).getMethod(name, signature).invoke(object, args);
        } catch (InvocationTargetException failure) {
            throw new IllegalStateException("Sound Trigger " + name + " failed", failure.getCause());
        }
    }
}
