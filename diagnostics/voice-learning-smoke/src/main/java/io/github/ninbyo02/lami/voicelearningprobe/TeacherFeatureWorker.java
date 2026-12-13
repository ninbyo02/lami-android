package io.github.ninbyo02.lami.voicelearningprobe;

import android.content.Context;
import android.os.Process;
import android.os.SystemClock;
import androidx.annotation.NonNull;
import androidx.work.Data;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;
import org.pytorch.executorch.EValue;
import org.pytorch.executorch.Module;
import org.pytorch.executorch.Tensor;

/** One frozen recording per scheduled job, with independently verified resumable shards. */
public final class TeacherFeatureWorker extends Worker {
    public TeacherFeatureWorker(@NonNull Context context,@NonNull WorkerParameters params) {super(context,params);}
    static String hash(File file) throws Exception {return TrainingState.hex(TrainingState.fileDigest(file));}
    static JSONObject read(File file) throws Exception {return new JSONObject(new String(Files.readAllBytes(file.toPath()),"UTF-8"));}
    static String shard(String requestHash,String id) {return "teacher-row-"+requestHash.substring(0,16)+"-"+id+".json";}
    private boolean permitted() {
        return !isStopped() && (!getInputData().getBoolean("require_charging",true)
            || ChargingState.isCharging(getApplicationContext()));
    }
    private JSONObject cached(File root,JSONObject item,String requestHash,String modelHash,byte[] pcm) throws Exception {
        JSONObject row=read(new File(root,shard(requestHash,item.getString("id"))));
        if (!row.getString("request_sha256").equals(requestHash) || !row.getString("model_sha256").equals(modelHash)
            || !row.getString("id").equals(item.getString("id")) || row.getLong("valid_samples")!=item.getLong("valid_samples")
            || !row.getString("padded_pcm_sha256").equals(TrainingState.hex(TrainingState.digest(pcm)))
            || !row.getString("source_pcm_sha256").equals(TrainingState.hex(TrainingState.digest(Arrays.copyOf(pcm,(int)item.getLong("valid_samples")*4)))))
            throw new IllegalArgumentException("cached speaker identity");
        JSONArray features=row.getJSONArray("features");
        if (features.length()!=2) throw new IllegalArgumentException("cached speaker feature count");
        for (int i=0;i<2;i++) {
            JSONObject spec=features.getJSONObject(i);String name=spec.getString("file");
            String expected="teacher-"+item.getString("id")+(i==0?"-mean.f32":"-std.f32");
            if (!name.equals(expected)) throw new IllegalArgumentException("cached speaker path");
            File vector=new File(root,name);
            if (vector.length()!=4096 || !hash(vector).equals(spec.getString("sha256"))) throw new IllegalArgumentException("cached speaker digest");
            for (float value:TrainingState.readFloats(vector))
                if (!Float.isFinite(value) || (i==1 && value<0)) throw new IllegalArgumentException("cached speaker value");
        }
        return row;
    }
    @NonNull @Override public Result doWork() {
        try {
            File root=getApplicationContext().getFilesDir(),requestFile=new File(root,"teacher-feature-requests.json");
            String requestHash=getInputData().getString("request_sha256"),modelHash=getInputData().getString("model_sha256");
            if (!hash(requestFile).equals(requestHash)) throw new IllegalArgumentException("teacher request changed");
            JSONObject request=read(requestFile);JSONArray cases=request.getJSONArray("cases");int index=getInputData().getInt("index",-1);
            if (index<0 || index>=cases.length() || request.optBoolean("quality",false)) throw new IllegalArgumentException("speaker job contract");
            JSONObject item=cases.getJSONObject(index);String id=item.getString("id");
            if (!id.matches("[a-zA-Z0-9_-]{1,60}")) throw new IllegalArgumentException("speaker id");
            File modelFile=new File(root,"teacher-features.pte");
            if (!hash(modelFile).equals(modelHash)) throw new IllegalArgumentException("speaker model changed");
            float[] audio=TrainingState.readFloats(new File(root,"teacher-input-"+id+".f32"));
            long valid=item.getLong("valid_samples");if (valid<6000 || valid>audio.length) throw new IllegalArgumentException("teacher length");
            for (float v:audio) if (!Float.isFinite(v)) throw new IllegalArgumentException("nonfinite teacher PCM");
            byte[] pcm=TrainingState.floats(audio);JSONObject row=null;
            try {row=cached(root,item,requestHash,modelHash,pcm);} catch (Exception invalidCache) { /* Recompute incomplete or changed shards. */ }
            if (!permitted()) return Result.retry();
            if (row==null) {
                long start=SystemClock.elapsedRealtime();float[][] vectors=new float[2][];
                try (Module model=Module.load(modelFile.getAbsolutePath())) {
                    EValue[] out=model.forward(EValue.from(Tensor.fromBlob(audio,new long[]{1,audio.length})),
                        EValue.from(Tensor.fromBlob(new long[]{valid},new long[]{1})));
                    if (out.length!=2) throw new IllegalArgumentException("speaker output count");
                    for (int i=0;i<2;i++) {
                        vectors[i]=out[i].toTensor().getDataAsFloatArray();
                        if (vectors[i].length!=1024) throw new IllegalArgumentException("speaker shape");
                        for (float v:vectors[i]) if (!Float.isFinite(v) || (i==1 && v<0)) throw new IllegalArgumentException("speaker value");
                    }
                }
                if (!permitted()) return Result.retry();
                JSONArray features=new JSONArray();
                for (int i=0;i<2;i++) {
                    String name="teacher-"+id+(i==0?"-mean.f32":"-std.f32");byte[] data=TrainingState.floats(vectors[i]);
                    TrainingState.atomicWrite(new File(root,name),data);
                    features.put(new JSONObject().put("file",name).put("sha256",TrainingState.hex(TrainingState.digest(data)))
                        .put("shape",new JSONArray(new int[]{1,1024})));
                }
                row=new JSONObject().put("id",id).put("valid_samples",valid).put("features",features)
                    .put("padded_pcm_sha256",TrainingState.hex(TrainingState.digest(pcm)))
                    .put("source_pcm_sha256",TrainingState.hex(TrainingState.digest(Arrays.copyOf(pcm,(int)valid*4))))
                    .put("model_sha256",modelHash).put("request_sha256",requestHash).put("pid",Process.myPid())
                    .put("elapsed_ms",SystemClock.elapsedRealtime()-start).put("quality_voiced_count",-1);
                if (!permitted()) return Result.retry();
                TrainingState.atomicWrite(new File(root,shard(requestHash,id)),row.toString(2).getBytes("UTF-8"));
            }
            if (index==cases.length()-1) {
                JSONArray rows=new JSONArray();
                for (int i=0;i<cases.length();i++) {
                    JSONObject test=cases.getJSONObject(i);byte[] source=Files.readAllBytes(new File(root,"teacher-input-"+test.getString("id")+".f32").toPath());
                    rows.put(cached(root,test,requestHash,modelHash,source));
                }
                JSONObject report=new JSONObject().put("status","teacher_features_saved").put("rows",rows)
                    .put("model_sha256",modelHash).put("train_manifest_sha256",request.getString("train_manifest_sha256"))
                    .put("execution","one_recording_per_WorkManager_job").put("request_sha256",requestHash);
                if (!permitted()) return Result.retry();
                TrainingState.atomicWrite(new File(root,"teacher-feature-result.json"),report.toString(2).getBytes("UTF-8"));
            }
            // Parent output is merged into the next job's input by WorkManager.
            // Never reuse "index", which selects the next recording.
            return Result.success(new Data.Builder().putInt("completed_index",index).putString("sample_id",id).build());
        } catch (Exception error) {
            return Result.failure(new Data.Builder().putString("error",error.toString()).build());
        }
    }
}
