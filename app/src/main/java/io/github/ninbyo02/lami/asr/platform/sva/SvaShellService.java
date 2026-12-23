package io.github.ninbyo02.lami.asr.platform.sva;

import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SharedMemory;
import android.system.OsConstants;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs in the authorized ADB shell process with LAMI's application context. */
public final class SvaShellService extends ISvaShellService.Stub {
    private static final int SHELL_UID = 2000;
    private static final String VENDOR_PACKAGE = "com.quicinc.voice.activation";
    private static final int MAGIC = 0x4c535641;
    private static final int MAX_LANGUAGE_BYTES = 16 * 1024 * 1024;
    private static final byte[] LANGUAGE_MAGIC = "LMFORUDK".getBytes(StandardCharsets.US_ASCII);
    private static final String QUALCOMM_LANGUAGE_SHA256 = "6444e99f5442ce5ee0dcf0dde96850255130180aeb00b4dc3b77bfa601b01ccd";
    static final String LAMI_LANGUAGE_ASSET = "sva/lami-udk-ja.lm";
    private static final String LAMI_LANGUAGE_HASH_ASSET = "sva/lami-udk-ja.sha256";

    private final Context appContext;
    private final Context shellContext;
    private final int appUid;
    private final Object lock = new Object();
    private final AtomicBoolean disconnected = new AtomicBoolean(false);
    private final IBinder.DeathRecipient ownerDeath = this::ownerDied;
    private IBinder owner;
    private SvaRecognitionSession recognition;
    private volatile java.lang.Process trainingProcess;

    public SvaShellService(Context context) {
        appContext = context;
        appUid = context.getApplicationInfo().uid;
        if (Process.myUid() != SHELL_UID) throw new SecurityException("SVA requires an authorized ADB shell service");
        // Attribute the capture to the process that really owns it. The context supplied
        // carries the application's package, whose UID is different.
        shellContext = new ContextWrapper(context) {
            @Override public AttributionSource getAttributionSource() {
                return new AttributionSource.Builder(Process.myUid()).setPackageName("com.android.shell").build();
            }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public String getPackageName() { return "com.android.shell"; }
        };
    }

    @Override
    public void connect(IBinder token) {
        enforceApp();
        synchronized (lock) {
            if (owner != null || token == null) throw new IllegalStateException("SVA service already has a client");
            try { token.linkToDeath(ownerDeath, 0); }
            catch (Exception failure) { throw new IllegalStateException("SVA client disappeared"); }
            owner = token;
            disconnected.set(false);
        }
    }

    @Override
    public boolean isSupported() {
        enforceApp();
        if (SvaDspSimulation.enabled()) return true;
        long identity = Binder.clearCallingIdentity();
        try {
            return vendorApk().isFile() && new File("/system_ext/lib64/liblistenjni.qti.so").canRead()
                    && SvaSoundTrigger.isSupported();
        } catch (Exception | LinkageError failure) {
            return false;
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override
    public ParcelFileDescriptor train(ParcelFileDescriptor languageModel, byte[] recordings, int[] sampleCounts) {
        enforceApp();
        long identity = Binder.clearCallingIdentity();
        byte[] language = null;
        byte[] model = null;
        try {
            synchronized (lock) {
                requireOwner();
                if (recognition != null || trainingProcess != null) throw new IllegalStateException("SVA service is busy");
                validateRecordings(recordings, sampleCounts);
                try (InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(languageModel)) {
                    language = input.readNBytes(MAX_LANGUAGE_BYTES + 1);
                }
                if (!validLanguage(appContext, language)) throw new IllegalArgumentException("Unsupported UDK language model");
                TrainingResult result = runTrainer(language, recordings, sampleCounts);
                model = result.model;
                requireOwner();
                // Enrollment is only complete if the device's real HAL accepts the
                // converted model. Loading alone does not begin microphone capture.
                try (SvaSoundTrigger validation = new SvaSoundTrigger(shellContext, new SvaSoundTrigger.Listener() {
                    @Override public void onCapture(ParcelFileDescriptor pcm, long elapsed, int delay, int preamble,
                            int keywordEndSamples, int confidence) { }
                    @Override public void onFailure(int reason) { }
                })) {
                    validation.loadModel(model);
                }
                try (SharedMemory memory = SharedMemory.create("LAMI trained SVA model", 8 + model.length)) {
                    ByteBuffer data = memory.mapReadWrite();
                    try { data.putInt(result.score).putInt(model.length).put(model); }
                    finally { SharedMemory.unmap(data); }
                    memory.setProtect(OsConstants.PROT_READ);
                    return SvaSoundTrigger.duplicate(memory);
                }
            }
        } catch (Exception failure) {
            throw new IllegalStateException("SVA enrollment failed: " + failure.getMessage());
        } finally {
            if (language != null) Arrays.fill(language, (byte) 0);
            if (recordings != null) Arrays.fill(recordings, (byte) 0);
            if (model != null) Arrays.fill(model, (byte) 0);
            try { if (languageModel != null) languageModel.close(); } catch (Exception ignored) { }
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public void startRecognition(byte[] model, int threshold, ISvaRecognitionCallback callback) {
        enforceApp();
        long identity = Binder.clearCallingIdentity();
        try {
            synchronized (lock) {
                requireOwner();
                if (recognition != null) throw new IllegalStateException("SVA recognition already started");
                if (callback == null || model == null || trainingProcess != null) throw new IllegalStateException("SVA service is busy");
                SvaSoundTrigger.Listener listener = new SvaSoundTrigger.Listener() {
                    @Override public void onCapture(ParcelFileDescriptor pcm, long elapsed, int delay, int preamble,
                            int keywordEndSamples, int confidence) throws Exception {
                        callback.onCapture(pcm, elapsed, delay, preamble, keywordEndSamples, confidence);
                    }
                    @Override public void onFailure(int reason) {
                        try { callback.onFailure(reason); } catch (Exception ignored) { }
                    }
                };
                SvaRecognitionSession candidate = SvaDspSimulation.enabled()
                        ? SvaDspSimulation.create(listener) : new SvaSoundTrigger(shellContext, listener);
                try {
                    candidate.start(model, threshold);
                    recognition = candidate;
                } catch (Exception failure) {
                    try { candidate.close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
                    throw new IllegalStateException("SVA hardware recognition could not start", failure);
                }
            }
        } finally {
            if (model != null) Arrays.fill(model, (byte) 0);
            Binder.restoreCallingIdentity(identity);
        }
    }

    @Override
    public void stopRecognition() {
        enforceApp();
        long identity = Binder.clearCallingIdentity();
        try { synchronized (lock) { stopLocked(); } }
        finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override
    public boolean rearmRecognition() {
        enforceApp();
        long identity = Binder.clearCallingIdentity();
        try {
            synchronized (lock) {
                requireOwner();
                if (recognition == null || trainingProcess != null) throw new IllegalStateException("No SVA recognition to rearm");
                try {
                    if (recognition.rearm()) return true;
                } catch (Exception failure) {
                    android.util.Log.w("LamiSva", "rearm_failed type=" + failure.getClass().getSimpleName());
                }
                // An incompatible HAL can still use the original load/start path.
                // Do not report a reusable session when cleanup failed.
                stopLocked();
                return false;
            }
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    @Override
    public void disconnect() {
        enforceApp();
        releaseClient();
    }

    @Override
    public void destroy() {
        int caller = Binder.getCallingUid();
        if (caller != appUid && caller != SHELL_UID) throw new SecurityException("Unauthorized SVA destruction");
        try { releaseClient(); } finally { Process.killProcess(Process.myPid()); }
    }

    private void ownerDied() {
        try { releaseClient(); }
        finally {
            // Explicitly reap the service even if Shizuku cannot deliver destroy.
            Process.killProcess(Process.myPid());
        }
    }

    private void releaseClient() {
        disconnected.set(true);
        java.lang.Process child = trainingProcess;
        if (child != null) child.destroyForcibly();
        long identity = Binder.clearCallingIdentity();
        try {
            synchronized (lock) {
                try { stopLocked(); }
                finally {
                    if (owner != null) try { owner.unlinkToDeath(ownerDeath, 0); } catch (RuntimeException ignored) { }
                    owner = null;
                }
            }
        } finally { Binder.restoreCallingIdentity(identity); }
    }

    private void stopLocked() {
        SvaRecognitionSession active = recognition;
        recognition = null;
        if (active != null) active.close();
    }

    private File vendorApk() throws Exception {
        ApplicationInfo info = appContext.getPackageManager().getApplicationInfo(VENDOR_PACKAGE, 0);
        if ((info.flags & ApplicationInfo.FLAG_SYSTEM) == 0) throw new SecurityException("Qualcomm runtime must be preinstalled");
        return new File(info.sourceDir);
    }

    private TrainingResult runTrainer(byte[] language, byte[] pcm, int[] counts) throws Exception {
        Path directory = Files.createTempDirectory(new File("/data/local/tmp").toPath(), "lami-sva-trainer-");
        Path jar = directory.resolve("trainer.jar");
        ScheduledExecutorService timeout = Executors.newSingleThreadScheduledExecutor();
        java.lang.Process child = null;
        try {
            try (InputStream input = appContext.getAssets().open("sva/trainer.jar")) { Files.copy(input, jar); }
            if (!jar.toFile().setReadOnly()) throw new IllegalStateException("Cannot protect trainer jar");
            String vendor = vendorApk().getAbsolutePath();
            ProcessBuilder builder = new ProcessBuilder("/system/bin/app_process", "/system/bin",
                    "io.github.ninbyo02.lami.asr.platform.sva.SvaTrainerMain", vendor);
            String boot = builder.environment().get("BOOTCLASSPATH");
            if (boot == null || boot.isEmpty()) throw new IllegalStateException("Android boot classpath unavailable");
            builder.environment().put("BOOTCLASSPATH", boot + ":" + jar);
            builder.environment().put("CLASSPATH", vendor + ":" + jar);
            builder.redirectError(new File("/dev/null"));
            child = builder.start();
            trainingProcess = child;
            if (disconnected.get()) throw new IllegalStateException("SVA enrollment cancelled");
            java.lang.Process running = child;
            timeout.schedule(running::destroyForcibly, 90, TimeUnit.SECONDS);
            try (DataOutputStream output = new DataOutputStream(child.getOutputStream())) {
                output.writeInt(MAGIC);
                output.writeInt(language.length);
                output.write(language);
                output.writeInt(counts.length);
                int offset = 0;
                for (int count : counts) {
                    output.writeInt(count);
                    output.write(pcm, offset, count * 2);
                    offset += count * 2;
                }
            }
            try (DataInputStream result = new DataInputStream(child.getInputStream())) {
                if (result.readInt() != MAGIC) throw new IllegalStateException("Invalid vendor trainer response");
                int status = result.readInt();
                if (status != 0) throw new IllegalStateException("Qualcomm UDK status " + status);
                int score = result.readInt();
                int length = result.readInt();
                if (score < 0 || score > 100 || length <= 0 || length > SvaSoundTrigger.MAX_MODEL_BYTES) {
                    throw new IllegalStateException("Invalid vendor trainer result");
                }
                byte[] model = new byte[length];
                result.readFully(model);
                if (!child.waitFor(5, TimeUnit.SECONDS) || child.exitValue() != 0) {
                    Arrays.fill(model, (byte) 0);
                    throw new IllegalStateException("Vendor trainer did not finish");
                }
                return new TrainingResult(score, model);
            }
        } finally {
            if (child != null && child.isAlive()) child.destroyForcibly();
            trainingProcess = null;
            timeout.shutdownNow();
            Files.deleteIfExists(jar);
            Files.deleteIfExists(directory);
        }
    }

    private static final class TrainingResult {
        final int score;
        final byte[] model;
        TrainingResult(int score, byte[] model) { this.score = score; this.model = model; }
    }

    private static void validateRecordings(byte[] pcm, int[] counts) {
        if (pcm == null || counts == null || counts.length != 5) throw new IllegalArgumentException("Five recordings required");
        int bytes = 0;
        for (int count : counts) {
            if (count < 3200 || count > 64_000) throw new IllegalArgumentException("Invalid recording length");
            bytes += count * 2;
        }
        if (bytes != pcm.length) throw new IllegalArgumentException("Invalid recording stream");
    }

    private static String languageDigest(byte[] language) throws Exception {
        if (language.length < LANGUAGE_MAGIC.length || language.length > MAX_LANGUAGE_BYTES) return null;
        for (int i = 0; i < LANGUAGE_MAGIC.length; i++) if (language[i] != LANGUAGE_MAGIC[i]) return null;
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(language);
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
        return hex.toString();
    }

    private static String bundledLanguageDigest(Context context) {
        // This manifest is shipped in the signed LAMI APK with the independently trained model.
        try (InputStream input = context.getAssets().open(LAMI_LANGUAGE_HASH_ASSET)) {
            String digest = new String(input.readNBytes(129), StandardCharsets.US_ASCII).trim();
            return digest.matches("[0-9a-f]{64}") ? digest : null;
        } catch (Exception ignored) { return null; }
    }

    static boolean validQualcommLanguage(byte[] language) throws Exception {
        return QUALCOMM_LANGUAGE_SHA256.equals(languageDigest(language));
    }

    static boolean validLamiLanguage(Context context, byte[] language) throws Exception {
        String digest = languageDigest(language);
        return digest != null && digest.equals(bundledLanguageDigest(context));
    }

    static boolean validLanguage(Context context, byte[] language) throws Exception {
        String digest = languageDigest(language);
        return digest != null && (digest.equals(QUALCOMM_LANGUAGE_SHA256) ||
                digest.equals(bundledLanguageDigest(context)));
    }

    private void enforceApp() {
        if (Binder.getCallingUid() != appUid) throw new SecurityException("Unauthorized SVA client");
    }

    private void requireOwner() {
        if (disconnected.get() || owner == null || !owner.isBinderAlive()) throw new IllegalStateException("SVA client is unavailable");
    }
}
