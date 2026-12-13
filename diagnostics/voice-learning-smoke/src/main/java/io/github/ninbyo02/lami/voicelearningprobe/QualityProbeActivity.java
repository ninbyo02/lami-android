package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.File;
import org.json.JSONArray;
import org.json.JSONObject;
import org.pytorch.executorch.EValue;
import org.pytorch.executorch.Tensor;
import org.pytorch.executorch.training.TrainingModule;

/** Isolated audio-gradient test: no TTL update and no voice installation. */
public final class QualityProbeActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        new Thread(()->{
            JSONObject report=new JSONObject();File root=getFilesDir();long start=SystemClock.elapsedRealtime();
            try (TrainingModule model=TrainingModule.load(new File(root,"quality-wave-backward.pte").getAbsolutePath())) {
                float[] target=TrainingState.readFloats(new File(root,"quality-target.f32"));
                if (target.length!=13) throw new IllegalArgumentException("quality target shape");
                EValue[] outputs=model.executeForwardBackward("forward",EValue.from(Tensor.fromBlob(target,new long[]{1,13})));
                if (outputs.length!=2) throw new IllegalStateException("quality backward output contract");
                float loss=outputs[0].toTensor().getDataAsFloatArray()[0];
                float[] metrics=outputs[1].toTensor().getDataAsFloatArray();
                if (metrics.length!=4 || metrics[2]<3 || !Float.isFinite(loss)) throw new IllegalArgumentException("invalid voiced quality output");
                for (float value:metrics) if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite quality metric");
                if (model.namedGradients("forward").size()!=1 || !model.namedGradients("forward").containsKey("waveform"))
                    throw new IllegalStateException("waveform gradient contract");
                float[] gradient=model.namedGradients("forward").get("waveform").getDataAsFloatArray();
                for (float value:gradient) if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite quality gradient");
                byte[] data=TrainingState.floats(gradient);TrainingState.atomicWrite(new File(root,"quality-gradient.f32"),data);
                report.put("status","quality_gradient_saved").put("loss",loss).put("metrics",new JSONArray(metrics))
                    .put("gradient_values",gradient.length).put("gradient_sha256",TrainingState.hex(TrainingState.digest(data)))
                    .put("elapsed_ms",SystemClock.elapsedRealtime()-start);
            } catch (Throwable error) {try {report.put("status","failed").put("error",error.toString());} catch (Exception ignored) { }}
            try {TrainingState.atomicWrite(new File(root,"quality-probe.json"),report.toString(2).getBytes("UTF-8"));} catch (Exception ignored) { }
            runOnUiThread(this::finish);
        },"quality-gradient-probe").start();
    }
}
