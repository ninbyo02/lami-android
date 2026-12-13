package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Activity;
import android.os.Bundle;
import android.os.Debug;
import android.os.SystemClock;
import android.widget.TextView;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;
import org.pytorch.executorch.EValue;
import org.pytorch.executorch.Module;
import org.pytorch.executorch.Tensor;

/** Frozen feature extraction for variable valid recording lengths in one padded graph. */
public final class TeacherFeaturesActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);TextView view=new TextView(this);view.setText("Extracting teacher voice features");setContentView(view);
        new Thread(()->{
            JSONObject report=new JSONObject();
            try {
                File root=getFilesDir();JSONObject request=new JSONObject(new String(Files.readAllBytes(new File(root,"teacher-feature-requests.json").toPath()),"UTF-8"));
                File path=new File(root,"teacher-features.pte");JSONArray rows=new JSONArray();
                boolean full=request.optBoolean("quality",false);File qualityPath=new File(root,"teacher-quality.pte");
                try (Module model=Module.load(path.getAbsolutePath());
                     Module quality=full?Module.load(qualityPath.getAbsolutePath()):null) {
                    JSONArray cases=request.getJSONArray("cases");
                    for (int i=0;i<cases.length();i++) {
                        JSONObject item=cases.getJSONObject(i);String id=item.getString("id");
                        if (!id.matches("[a-zA-Z0-9_-]{1,60}")) throw new IllegalArgumentException("sample id");
                        float[] audio=TrainingState.readFloats(new File(root,"teacher-input-"+id+".f32"));
                        for (float value:audio) if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite audio");
                        long valid=item.getLong("valid_samples");
                        if (valid<6000 || valid>audio.length) throw new IllegalArgumentException("recording length");
                        long started=SystemClock.elapsedRealtimeNanos();
                        EValue[] output=model.forward(EValue.from(Tensor.fromBlob(audio,new long[]{1,audio.length})),
                            EValue.from(Tensor.fromBlob(new long[]{valid},new long[]{1})));
                        if (output.length!=2) throw new IllegalStateException("teacher feature outputs");
                        String[] names={"mean","std"};JSONArray features=new JSONArray();
                        for (int j=0;j<2;j++) {
                            float[] values=output[j].toTensor().getDataAsFloatArray();
                            if (values.length!=1024) throw new IllegalStateException("teacher feature shape");
                            for (float value:values) if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite teacher feature");
                            String name="teacher-"+id+"-"+names[j]+".f32";byte[] bytes=TrainingState.floats(values);
                            TrainingState.atomicWrite(new File(root,name),bytes);
                            features.put(new JSONObject().put("file",name).put("sha256",TrainingState.hex(TrainingState.digest(bytes)))
                                .put("shape",new JSONArray(new int[]{1,1024})));
                        }
                        float voicedCount=-1;
                        if (quality!=null) {
                            EValue[] q=quality.forward(EValue.from(Tensor.fromBlob(audio,new long[]{1,audio.length})),
                                EValue.from(Tensor.fromBlob(new long[]{valid},new long[]{1})));
                            if (q.length!=2) throw new IllegalStateException("quality output contract");
                            float[] values=q[0].toTensor().getDataAsFloatArray();
                            float[] counts=q[1].toTensor().getDataAsFloatArray();
                            if (values.length!=13 || counts.length!=1 || !Float.isFinite(counts[0]) || counts[0]<3)
                                throw new IllegalArgumentException("fewer than three voiced quality frames");
                            voicedCount=counts[0];
                            for (float value:values) if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite quality feature");
                            String name="teacher-"+id+"-quality.f32";byte[] data=TrainingState.floats(values);
                            TrainingState.atomicWrite(new File(root,name),data);
                            features.put(new JSONObject().put("file",name).put("sha256",TrainingState.hex(TrainingState.digest(data)))
                                .put("shape",new JSONArray(new int[]{1,13})));
                        }
                        byte[] bytes=TrainingState.floats(audio);
                        rows.put(new JSONObject().put("id",id).put("valid_samples",valid)
                            .put("padded_pcm_sha256",TrainingState.hex(TrainingState.digest(bytes)))
                            .put("source_pcm_sha256",TrainingState.hex(TrainingState.digest(Arrays.copyOf(bytes,(int)valid*4))))
                            .put("features",features).put("quality_voiced_count",voicedCount)
                            .put("elapsed_ms",(SystemClock.elapsedRealtimeNanos()-started)/1e6));
                    }
                }
                report.put("status","teacher_features_saved").put("rows",rows).put("native_heap_bytes",Debug.getNativeHeapAllocatedSize())
                    .put("model_sha256",TrainingState.hex(TrainingState.fileDigest(path)));
                if (full) report.put("quality_model_sha256",TrainingState.hex(TrainingState.fileDigest(qualityPath)));
                if (request.has("train_manifest_sha256"))
                    report.put("train_manifest_sha256",request.getString("train_manifest_sha256"));
            } catch (Throwable error) {try {report.put("status","failed").put("error",error.toString());} catch (Exception ignored) { }}
            try {TrainingState.atomicWrite(new File(getFilesDir(),"teacher-feature-result.json"),report.toString(2).getBytes("UTF-8"));} catch (Exception ignored) { }
            runOnUiThread(this::finish);
        },"teacher-feature-probe").start();
    }
}
