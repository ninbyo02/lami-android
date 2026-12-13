package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Activity;
import android.os.Bundle;
import android.os.Build;
import android.os.Debug;
import android.os.SystemClock;
import android.util.Log;
import android.widget.TextView;
import org.json.JSONObject;
import org.pytorch.executorch.EValue;
import org.pytorch.executorch.Tensor;
import org.pytorch.executorch.training.TrainingModule;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;

/** Isolated offline diagnostic. No microphone, network, playback, or LAMI writes. */
public final class ProbeActivity extends Activity {
    private static final int COUNT = 12800;
    private static final String TAG = "VoiceLearningProbe";

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        TextView status = new TextView(this);
        status.setText("Running isolated voice training diagnostic");
        setContentView(status);
        new Thread(() -> {
            JSONObject report = new JSONObject();
            try {
                report = runProbe();
            } catch (Throwable error) {
                try {
                    report.put("status", "failed");
                    report.put("error", error.toString());
                    StringWriter trace = new StringWriter();
                    error.printStackTrace(new PrintWriter(trace));
                    report.put("traceback", trace.toString());
                } catch (Exception ignored) { }
                Log.e(TAG, "Training diagnostic failed", error);
            }
            try { atomicWrite(new File(getFilesDir(), "result.json"), report.toString(2).getBytes("UTF-8")); }
            catch (Exception error) { Log.e(TAG, "Cannot save report", error); }
            Log.i(TAG, report.toString());
            runOnUiThread(this::finish);
        }, "voice-learning-probe").start();
    }

    private JSONObject runProbe() throws Exception {
        File root = getFilesDir();
        File model = new File(root, "speaker-update.pte");
        float[] teacher = readFloats(new File(root, "teacher.f32"));
        float[] reference = readFloats(new File(root, "reference-gradient.f32"));
        float learningRate=getIntent().getFloatExtra("learning_rate",5e-5f);
        if (!Float.isFinite(learningRate) || learningRate<=0 || learningRate>1e-3f)
            throw new IllegalArgumentException("learning rate");
        if (reference.length != COUNT || teacher.length == 0) throw new IllegalArgumentException("fixture sizes");
        Tensor input = Tensor.fromBlob(teacher, new long[] {1, teacher.length});
        long started = SystemClock.elapsedRealtimeNanos();
        JSONObject report = new JSONObject();
        try (TrainingModule training = TrainingModule.load(model.getAbsolutePath())) {
            EValue[] outputs = training.executeForwardBackward("forward", EValue.from(input));
            long backwardEnd = SystemClock.elapsedRealtimeNanos();
            if (getIntent().getBooleanExtra("dump_trace",false)) {
                for (int i=2;i<outputs.length;i++)
                    writeFloats(new File(root,"trace-"+i+".f32"),outputs[i].toTensor().getDataAsFloatArray());
                report.put("trace_outputs",outputs.length-2);
            }
            Map<String, Tensor> params = training.namedParameters("forward");
            Map<String, Tensor> grads = training.namedGradients("forward");
            if (params.size() != 1 || grads.size() != 1 || !params.containsKey("ttl") || !grads.containsKey("ttl"))
                throw new IllegalStateException("Only TTL may be mutable");
            Tensor parameter = params.get("ttl");
            float[] gradient = grads.get("ttl").getDataAsFloatArray();
            float[] initial = parameter.getDataAsFloatArray();
            if (gradient.length != COUNT || initial.length != COUNT) throw new IllegalArgumentException("TTL shape");
            writeFloats(new File(root, "android-gradient.f32"), gradient);
            double delta = 0, norm = 0, dot = 0, actualNorm = 0, gradNorm = 0;
            for (int i=0; i<COUNT; i++) {
                if (!Float.isFinite(gradient[i])) throw new ArithmeticException("nonfinite gradient");
                delta += Math.pow((double)gradient[i]-reference[i],2);
                norm += (double)reference[i]*reference[i];
                actualNorm += (double)gradient[i]*gradient[i];
                dot += (double)gradient[i]*reference[i];
                gradNorm += (double)gradient[i]*gradient[i];
            }
            report.put("gradient_relative_l2", Math.sqrt(delta/Math.max(norm,Double.MIN_NORMAL)));
            report.put("gradient_cosine",dot/Math.sqrt(norm*actualNorm));
            report.put("strict_original_eager_gradient_parity_passed",
                Math.sqrt(delta/Math.max(norm,Double.MIN_NORMAL))<=1e-4 && dot/Math.sqrt(norm*actualNorm)>=.999999);
            report.put("loss_before",outputs[0].toTensor().getDataAsFloatArray()[0]);
            FloatBuffer live = (FloatBuffer)parameter.getRawDataBuffer();
            if (!live.isDirect() || live.isReadOnly()) throw new IllegalStateException("writable native weights required");
            float[] first = new float[COUNT], second = new float[COUNT], updated = new float[COUNT];
            float clip = (float)Math.min(1.0,5.0/(Math.sqrt(gradNorm)+1e-6));
            for (int i=0; i<COUNT; i++) {
                float g = gradient[i]*clip;
                first[i] = 0.1f*g;
                second[i] = 0.001f*g*g;
                double m = first[i]/(1.0-0.9), v = second[i]/(1.0-0.999);
                updated[i] = initial[i]-(float)(learningRate*m/(Math.sqrt(v)+1e-8));
            }
            for (int row=0; row<50; row++) {
                double sum=0;
                for (int j=0; j<256; j++) sum+=(double)updated[row*256+j]*updated[row*256+j];
                float length=(float)Math.sqrt(sum);
                for (int j=0; j<256; j++) updated[row*256+j]/=Math.max(length,1e-8f);
            }
            for (int i=0; i<COUNT; i++) live.put(i,updated[i]);
            if (Arrays.equals(initial,parameter.getDataAsFloatArray())) throw new IllegalStateException("update did not mutate native TTL");
            if (!Arrays.equals(updated,parameter.getDataAsFloatArray())) throw new IllegalStateException("native TTL readback mismatch");
            writeFloats(new File(root,"updated-ttl.f32"),updated);
            byte[] checkpoint=checkpoint(updated,first,second,1);
            atomicWrite(new File(root,"checkpoint.bin"),checkpoint);
            float[] restored=readCheckpoint(new File(root,"checkpoint.bin"));
            if (!Arrays.equals(updated,restored)) throw new IllegalStateException("checkpoint roundtrip mismatch");
            report.put("checkpoint_step",1);
            report.put("learning_rate",learningRate);
            report.put("checkpoint_roundtrip_byte_exact",true);
            report.put("native_parameter_write_verified",true);
            report.put("forward_backward_ms",(backwardEnd-started)/1e6);
            report.put("total_ms",(SystemClock.elapsedRealtimeNanos()-started)/1e6);
            report.put("native_heap_bytes",Debug.getNativeHeapAllocatedSize());
            Debug.MemoryInfo memory=new Debug.MemoryInfo();Debug.getMemoryInfo(memory);
            report.put("total_pss_kib",memory.getTotalPss());
            String processStatus=new String(Files.readAllBytes(new File("/proc/self/status").toPath()),"UTF-8");
            for (String line:processStatus.split("\n")) {
                if (line.startsWith("VmHWM:") || line.startsWith("VmRSS:")) {
                    String[] fields=line.trim().split("\\s+");report.put(fields[0].replace(":",""),Long.parseLong(fields[1])*1024);
                }
            }
            report.put("android_api",Build.VERSION.SDK_INT);
            report.put("abi",Build.SUPPORTED_ABIS[0]);
            MessageDigest modelDigest=MessageDigest.getInstance("SHA-256");
            try (FileInputStream stream=new FileInputStream(model)) {
                byte[] block=new byte[1024*1024];int length;
                while ((length=stream.read(block))!=-1) modelDigest.update(block,0,length);
            }
            report.put("model_sha256",hex(modelDigest.digest()));
            report.put("status","one_audio_one_update_saved");
            report.put("scope","speaker-loss diagnostic only; not the full quality objective");
        }
        return report;
    }

    private static float[] readFloats(File path) throws Exception {
        byte[] raw=Files.readAllBytes(path.toPath());
        if (raw.length%4!=0) throw new IllegalArgumentException("float file size");
        FloatBuffer buffer=ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        float[] result=new float[buffer.remaining()];buffer.get(result);return result;
    }

    private static void writeFloats(File path,float[] values) throws Exception {
        ByteBuffer buffer=ByteBuffer.allocate(values.length*4).order(ByteOrder.LITTLE_ENDIAN);
        buffer.asFloatBuffer().put(values);atomicWrite(path,buffer.array());
    }

    private static byte[] checkpoint(float[] ttl,float[] m,float[] v,long step) throws Exception {
        ByteBuffer data=ByteBuffer.allocate(16+COUNT*12).order(ByteOrder.LITTLE_ENDIAN);
        data.putInt(0x31544d4c);data.putInt(COUNT);data.putLong(step);
        for (float[] array:new float[][]{ttl,m,v}) for (float value:array) data.putFloat(value);
        byte[] hash=MessageDigest.getInstance("SHA-256").digest(data.array());
        ByteBuffer result=ByteBuffer.allocate(data.capacity()+hash.length);result.put(data.array());result.put(hash);return result.array();
    }

    private static float[] readCheckpoint(File path) throws Exception {
        byte[] all=Files.readAllBytes(path.toPath());
        if (all.length!=16+COUNT*12+32) throw new IllegalArgumentException("checkpoint size");
        byte[] body=Arrays.copyOf(all,all.length-32);
        if (!Arrays.equals(MessageDigest.getInstance("SHA-256").digest(body),Arrays.copyOfRange(all,body.length,all.length)))
            throw new IllegalArgumentException("checkpoint hash");
        ByteBuffer data=ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
        if (data.getInt()!=0x31544d4c || data.getInt()!=COUNT || data.getLong()!=1) throw new IllegalArgumentException("checkpoint header");
        float[] ttl=new float[COUNT];for (int i=0;i<COUNT;i++) ttl[i]=data.getFloat();return ttl;
    }

    private static void atomicWrite(File target,byte[] data) throws Exception {
        File temporary=new File(target.getParentFile(),target.getName()+".tmp");
        try (FileOutputStream out=new FileOutputStream(temporary)) {out.write(data);out.getFD().sync();}
        Files.move(temporary.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
    }

    private static String hex(byte[] bytes) {
        StringBuilder result=new StringBuilder();for (byte value:bytes) result.append(String.format("%02x",value&255));return result.toString();
    }
}
