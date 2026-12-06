package io.github.ninbyo02.lami.tts;

import com.google.ai.edge.litert.Accelerator;
import com.google.ai.edge.litert.CompiledModel;
import com.google.ai.edge.litert.LiteRtException;
import com.google.ai.edge.litert.TensorBuffer;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.pytorch.executorch.EValue;
import org.pytorch.executorch.Module;
import org.pytorch.executorch.Tensor;

/** Standalone Android app_process test of the same resident Qwen codec stage. */
public final class QwenLiteRtAndroidProbe {
    private static final int GROUPS = 16;
    static final int WINDOW = 64;
    private static final int SAMPLES_PER_FRAME = 1920;

    private QwenLiteRtAndroidProbe() {}

    public static void main(String[] args) {
        try {
            run(args);
        } catch (Exception | LinkageError error) {
            error.printStackTrace(System.err);
            System.exit(1);
        }
        // ExecuTorch's Android bindings leave a native worker alive after close.
        System.exit(0);
    }

    private static void run(String[] args) throws Exception {
        if (args.length < 6) {
            throw new IllegalArgumentException("PTE TFLITE THREADS REPEATS cpu|gpu|npu CODES_I64LE...");
        }
        int threads = Integer.parseInt(args[2]);
        int repeats = Integer.parseInt(args[3]);
        if (threads < 1 || repeats < 2 || !List.of("cpu", "gpu", "npu").contains(args[4])) {
            throw new IllegalArgumentException("Invalid threads, repeats or accelerator");
        }
        long started = System.nanoTime();
        try (Module baseline = Module.load(args[0], Module.LOAD_MODE_MMAP, threads)) {
            baseline.loadMethod("forward");
            double baselineLoadMs = elapsedMs(started);
            started = System.nanoTime();
            boolean javaCpu = args[4].equals("cpu") && !Boolean.getBoolean("lami.qwen.nativeCpu");
            try (CodecDecoder candidate = javaCpu
                    ? new JavaCpuDecoder(args[1], threads)
                    : new LamiQwenLiteRtDecoder(args[1], args[4], threads)) {
                double candidateLoadMs = elapsedMs(started);
                System.out.printf(
                    "configuration executorch_threads=%d litert_cpu_threads=%s repeats=%d accelerator=%s "
                        + "executorch_load_ms=%.3f litert_load_ms=%.3f%n",
                    threads, args[4].equals("cpu") ? Integer.toString(threads) : "n/a",
                    repeats, args[4], baselineLoadMs, candidateLoadMs
                );
                System.out.println("placement=" + candidate.hardwareEvidence());
                boolean passed = true;
                for (int i = 5; i < args.length; i++) {
                    passed &= runCase(args[i], repeats, baseline, candidate);
                }
                if (!passed) {
                    throw new IllegalStateException("PCM waveform parity thresholds were exceeded");
                }
            }
        }
    }

    private static boolean runCase(
        String file, int repeats, Module baseline, CodecDecoder candidate
    ) throws Exception {
        ByteBuffer raw = ByteBuffer.wrap(Files.readAllBytes(new File(file).toPath())).order(ByteOrder.LITTLE_ENDIAN);
        if (raw.remaining() % (GROUPS * Long.BYTES) != 0) {
            throw new IllegalArgumentException("Invalid code buffer size: " + file);
        }
        int frames = raw.remaining() / (GROUPS * Long.BYTES);
        if (frames < 2 || frames > 256) {
            throw new IllegalArgumentException("Expected 2–256 code frames: " + file);
        }
        long[] codes = new long[frames * GROUPS];
        raw.asLongBuffer().get(codes);
        for (long code : codes) {
            if (code < 0 || code >= 2048) {
                throw new IllegalArgumentException("Invalid codec index: " + file);
            }
        }
        EValue dynamicInput = EValue.from(Tensor.fromBlob(codes, new long[] {1, GROUPS, frames}));
        List<long[]> codecInputs = new ArrayList<>();
        List<int[]> crop = new ArrayList<>();
        for (int start = 0; start < frames;) {
            int context = Math.min(25, start);
            int end = Math.min(start + WINDOW - context, frames);
            long[] padded = new long[GROUPS * WINDOW];
            for (int group = 0; group < GROUPS; group++) {
                for (int position = start - context; position < end; position++) {
                    padded[group * WINDOW + position - (start - context)] =
                        codes[group * frames + position];
                }
            }
            codecInputs.add(padded);
            crop.add(new int[] {context * SAMPLES_PER_FRAME, (end - start) * SAMPLES_PER_FRAME});
            start = end;
        }
        float[] reference = baseline.forward(dynamicInput)[0].toTensor().getDataAsFloatArray();
        float[] waveform = liteRtDecode(candidate, codecInputs, crop, frames);
        if (reference.length != waveform.length) {
            throw new IllegalStateException("Decoder returned wrong waveform length");
        }
        double maxAbs = 0;
        double sumSquares = 0;
        double peak = 0;
        for (int i = 0; i < reference.length; i++) {
            if (!Float.isFinite(waveform[i]) || Math.abs(waveform[i]) > 1f
                || !Float.isFinite(reference[i]) || Math.abs(reference[i]) > 1f) {
                throw new IllegalStateException("Decoder returned invalid waveform data");
            }
            peak = Math.max(peak, Math.abs(waveform[i]));
            double delta = (double) waveform[i] - reference[i];
            maxAbs = Math.max(maxAbs, Math.abs(delta));
            sumSquares += delta * delta;
        }
        if (peak <= 1e-5) {
            throw new IllegalStateException("LiteRT waveform is silent");
        }
        double rms = Math.sqrt(sumSquares / reference.length);
        double[] baselineMs = new double[repeats];
        double[] candidateMs = new double[repeats];
        for (int i = 0; i < repeats; i++) {
            if (i % 2 == 0) {
                baselineMs[i] = timedBaseline(baseline, dynamicInput);
                candidateMs[i] = timedCandidate(candidate, codecInputs, crop, frames);
            } else {
                candidateMs[i] = timedCandidate(candidate, codecInputs, crop, frames);
                baselineMs[i] = timedBaseline(baseline, dynamicInput);
            }
        }
        System.out.printf(
            "case=%s frames=%d executorch_median_ms=%.3f litert_median_ms=%.3f "
                + "max_abs=%.9g rms=%.9g executorch_trials=%s litert_trials=%s%n",
            new File(file).getName(), frames, median(baselineMs), median(candidateMs), maxAbs, rms,
            Arrays.toString(baselineMs), Arrays.toString(candidateMs)
        );
        return maxAbs <= 1e-4 && rms <= 1e-5;
    }

    private static float[] liteRtDecode(
        CodecDecoder model, List<long[]> codecInputs, List<int[]> crop, int frames
    ) throws Exception {
        float[] pcm = new float[frames * SAMPLES_PER_FRAME];
        int offset = 0;
        for (int i = 0; i < codecInputs.size(); i++) {
            float[] block = model.decode(codecInputs.get(i));
            if (block.length != WINDOW * SAMPLES_PER_FRAME) {
                throw new IllegalStateException("LiteRT returned wrong waveform window length");
            }
            int[] slice = crop.get(i);
            System.arraycopy(block, slice[0], pcm, offset, slice[1]);
            offset += slice[1];
        }
        return pcm;
    }

    private static double timedBaseline(Module baseline, EValue codes) {
        long started = System.nanoTime();
        baseline.forward(codes)[0].toTensor().getDataAsFloatArray();
        return elapsedMs(started);
    }

    private static double timedCandidate(
        CodecDecoder model, List<long[]> codecInputs, List<int[]> crop, int frames
    ) throws Exception {
        long started = System.nanoTime();
        liteRtDecode(model, codecInputs, crop, frames);
        return elapsedMs(started);
    }

    private static double elapsedMs(long started) {
        return (System.nanoTime() - started) / 1e6;
    }

    private static double median(double[] trials) {
        double[] sorted = trials.clone();
        Arrays.sort(sorted);
        int middle = sorted.length / 2;
        return sorted.length % 2 == 0 ? (sorted[middle - 1] + sorted[middle]) / 2 : sorted[middle];
    }
}

interface CodecDecoder extends AutoCloseable {
    float[] decode(long[] codes) throws LiteRtException;
    String hardwareEvidence();
    void close();
}

final class JavaCpuDecoder implements CodecDecoder {
    private final CompiledModel model;
    private final List<TensorBuffer> inputs;
    private final List<TensorBuffer> outputs;

    JavaCpuDecoder(String path, int threads) throws LiteRtException {
        CompiledModel.Options options = new CompiledModel.Options(Accelerator.CPU);
        options.setCpuOptions(new CompiledModel.CpuOptions(threads, null, null));
        model = CompiledModel.create(path, options, null);
        List<TensorBuffer> createdInputs = List.of();
        List<TensorBuffer> createdOutputs = List.of();
        try {
            createdInputs = model.createInputBuffers();
            createdOutputs = model.createOutputBuffers();
            if (createdInputs.size() != 1 || createdOutputs.size() != 1) {
                throw new IllegalStateException("Expected a single input and output");
            }
        } catch (LiteRtException | RuntimeException | Error error) {
            createdInputs.forEach(TensorBuffer::close);
            createdOutputs.forEach(TensorBuffer::close);
            model.close();
            throw error;
        }
        inputs = createdInputs;
        outputs = createdOutputs;
    }

    public float[] decode(long[] codes) throws LiteRtException {
        int[] narrowed = new int[codes.length];
        for (int i = 0; i < codes.length; i++) narrowed[i] = (int) codes[i];
        inputs.get(0).writeInt(narrowed);
        model.run(inputs, outputs);
        return outputs.get(0).readFloat();
    }

    public String hardwareEvidence() { return "LiteRT CPU via CompiledModel Java API"; }

    public void close() {
        inputs.forEach(TensorBuffer::close);
        outputs.forEach(TensorBuffer::close);
        model.close();
    }
}

// The standalone dex shares the application's JNI entry points.
final class LamiQwenLiteRtDecoder implements CodecDecoder {
    static { System.loadLibrary("lami_qwen_litert_decoder"); }

    private final long handle;

    LamiQwenLiteRtDecoder(String path, String accelerator, int threads) {
        int hardware = switch (accelerator) {
            case "cpu" -> 1;
            case "gpu" -> 2;
            case "npu" -> 4;
            default -> throw new IllegalArgumentException("Invalid accelerator");
        };
        String runtime = System.getProperty("java.library.path");
        handle = openNative(new File(path).getAbsolutePath().getBytes(StandardCharsets.UTF_8),
            runtime.getBytes(StandardCharsets.UTF_8), hardware, QwenLiteRtAndroidProbe.WINDOW, threads,
            Boolean.getBoolean("lami.qwen.htpHighPerformance"));
    }

    public float[] decode(long[] codes) { return runNative(handle, codes); }
    public String hardwareEvidence() { return hardwareEvidenceNative(handle); }
    public void close() { closeNative(handle); }

    private native long openNative(byte[] model, byte[] runtime, int hardware, int frames, int threads,
        boolean highPerformance);
    private native String hardwareEvidenceNative(long handle);
    private native float[] runNative(long handle, long[] codes);
    private native void closeNative(long handle);
}
