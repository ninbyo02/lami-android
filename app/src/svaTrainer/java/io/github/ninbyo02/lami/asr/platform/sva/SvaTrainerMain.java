package io.github.ninbyo02.lami.asr.platform.sva;

import com.qualcomm.listen.ListenSoundModel;
import com.qualcomm.listen.ListenTypes;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.zip.ZipFile;

/**
 * Short-lived shell process for the device's existing vendor training runtime. Enrollment PCM
 * and the language model arrive over a pipe. Only the converted first-stage model leaves it.
 */
public final class SvaTrainerMain {
    private static final int MAGIC = 0x4c535641;
    private static final int MAX_LANGUAGE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_SOUND_MODEL_BYTES = 16 * 1024 * 1024;
    private static final int MAX_FIRST_STAGE_BYTES = 512 * 1024;
    private static final String KEYWORD = "lami wake";
    private static final String[] CODEC_LIBRARIES = {
            "libtensorflowlite_c.so", "libVoiceSdk.so", "libeai_floating.so", "libqvasml.so",
            "libqvapdk.so", "libqvapdkxs.so", "libqvauv.so", "libqvajni.so"
    };

    public static void main(String[] args) {
        byte[] language = null;
        short[][] recordings = null;
        byte[] model = null;
        byte[] firstStage = null;
        try {
            if (args.length != 1) throw new IllegalArgumentException("Expected the installed Qualcomm APK path");
            DataInputStream input = new DataInputStream(System.in);
            if (input.readInt() != MAGIC) throw new IllegalArgumentException("Invalid enrollment stream");
            int languageSize = input.readInt();
            if (languageSize < 8 || languageSize > MAX_LANGUAGE_BYTES) throw new IllegalArgumentException("Invalid language model size");
            language = new byte[languageSize];
            input.readFully(language);
            int count = input.readInt();
            if (count != 5) throw new IllegalArgumentException("Five recordings are required");
            recordings = new short[count][];
            for (int i = 0; i < count; i++) {
                int samples = input.readInt();
                if (samples < 3200 || samples > 64_000) throw new IllegalArgumentException("Invalid recording length");
                byte[] pcm = new byte[samples * 2];
                try {
                    input.readFully(pcm);
                    recordings[i] = new short[samples];
                    ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(recordings[i]);
                } finally {
                    Arrays.fill(pcm, (byte) 0);
                }
            }

            // The small trainer jar is on this process's boot classpath so the system
            // vendor library resolves its own system dependencies in their original
            // namespace. No Android runtime settings or installed packages are changed.
            System.load("/system_ext/lib64/liblistenjni.qti.so");
            ByteBuffer lm = ByteBuffer.wrap(language);
            ShortBuffer[] buffers = new ShortBuffer[count];
            for (int i = 0; i < count; i++) buffers[i] = ShortBuffer.wrap(recordings[i]);
            int size = ListenSoundModel.nativeGetUdkSmSize(KEYWORD, "user", buffers, lm);
            if (size <= 0 || size > MAX_SOUND_MODEL_BYTES) {
                writeFailure(size <= 0 ? size : -100);
                return;
            }
            lm.rewind();
            for (ShortBuffer recording : buffers) recording.rewind();
            ByteBuffer soundModel = ByteBuffer.allocate(size);
            model = soundModel.array();
            ListenTypes.ConfidenceData confidence = new ListenTypes.ConfidenceData();
            int status = ListenSoundModel.nativeCreateUdkSm(KEYWORD, "user", count, buffers, lm, soundModel, confidence);
            if (status != 0) {
                writeFailure(status);
                return;
            }
            int written = soundModel.position() == 0 ? model.length : soundModel.position();
            byte[] raw = written == model.length ? model : Arrays.copyOf(model, written);
            try { firstStage = convert(raw, new File(args[0])); }
            finally { if (raw != model) Arrays.fill(raw, (byte) 0); }

            DataOutputStream output = new DataOutputStream(System.out);
            output.writeInt(MAGIC);
            output.writeInt(0);
            output.writeInt(confidence.userMatch);
            output.writeInt(firstStage.length);
            output.write(firstStage);
            output.flush();
        } catch (Throwable failure) {
            System.err.println("LAMI SVA trainer: " + failure.getClass().getSimpleName());
            // A failed vendor process cannot terminate the assistant or modify its settings.
            try { writeFailure(-101); } catch (Exception ignored) { }
        } finally {
            if (language != null) Arrays.fill(language, (byte) 0);
            if (recordings != null) for (short[] recording : recordings) {
                if (recording != null) Arrays.fill(recording, (short) 0);
            }
            if (model != null) Arrays.fill(model, (byte) 0);
            if (firstStage != null) Arrays.fill(firstStage, (byte) 0);
        }
    }

    private static void writeFailure(int status) throws Exception {
        DataOutputStream output = new DataOutputStream(System.out);
        output.writeInt(MAGIC);
        output.writeInt(status);
        output.flush();
    }

    static byte[] convert(byte[] raw, File vendorApk) throws Exception {
        // These files come exclusively from the device's installed Qualcomm app. The
        // generated LAMI APK does not contain vendor libraries or wake-word models.
        Path directory = Files.createTempDirectory(new File("/data/local/tmp").toPath(), "lami-sva-codec-");
        try (ZipFile apk = new ZipFile(vendorApk)) {
            ClassLoader loader = ClassLoader.getSystemClassLoader();
            Class<?> modelClass = Class.forName("com.quicinc.voice.activation.soundmodel.BigSoundModel", false, loader);
            Class<?> codecClass = Class.forName("com.quicinc.voice.activation.soundmodel.SoundModelCodec", false, loader);
            // Bind the existing vendor JNI libraries to the loader defining their JNI classes.
            Method load = Runtime.class.getDeclaredMethod("load0", Class.class, String.class);
            load.setAccessible(true);
            for (String name : CODEC_LIBRARIES) {
                Path target = directory.resolve(name);
                try (InputStream in = apk.getInputStream(apk.getEntry("lib/arm64-v8a/" + name))) {
                    Files.copy(in, target);
                }
                load.invoke(Runtime.getRuntime(), codecClass, target.toString());
            }
            Object model = modelClass.getConstructor().newInstance();
            ByteBuffer input = ByteBuffer.allocateDirect(raw.length);
            input.put(raw).rewind();
            int queried = (int) codecClass.getMethod("query", ByteBuffer.class, modelClass).invoke(null, input, model);
            if (queried != 0) throw new IllegalStateException("Qualcomm codec rejected sound model");
            int size = (int) codecClass.getMethod("getByteBufferSize", modelClass).invoke(null, model);
            if (size <= 0 || size > MAX_FIRST_STAGE_BYTES) throw new IllegalStateException("Invalid first-stage size");
            ByteBuffer output = ByteBuffer.allocateDirect(size);
            int converted = (int) codecClass.getMethod("createFirstStageSM", modelClass, ByteBuffer.class)
                    .invoke(null, model, output);
            if (converted != 0) throw new IllegalStateException("Qualcomm codec conversion failed");
            byte[] first = new byte[size];
            output.rewind();
            output.get(first);
            return first;
        } finally {
            for (String name : CODEC_LIBRARIES) Files.deleteIfExists(directory.resolve(name));
            Files.deleteIfExists(directory);
        }
    }

    private SvaTrainerMain() {}
}
