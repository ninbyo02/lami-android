package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import org.json.JSONArray;
import org.json.JSONObject;
import org.pytorch.executorch.EValue;
import org.pytorch.executorch.Module;
import org.pytorch.executorch.Tensor;

/** Recompute corrected quality targets while verifying prior Android speaker caches. */
public final class TeacherQualityActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        new Thread(()->{
            File root=getFilesDir();JSONObject report=new JSONObject();
            try {
                JSONObject request=read(new File(root,"anchor-feature-requests.json"));
                if (!request.getString("quality_revision").equals("anchor_ac_v1")) throw new IllegalArgumentException("quality revision");
                File cacheFile=new File(root,"teacher-speaker-cache.json");
                String cacheHash=TrainingState.hex(TrainingState.fileDigest(cacheFile));
                if (!cacheHash.equals(request.getString("speaker_cache_sha256"))) throw new IllegalArgumentException("speaker cache digest");
                JSONObject cache=read(cacheFile);
                String speakerHash=TrainingState.hex(TrainingState.fileDigest(new File(root,"teacher-features.pte")));
                if (!cache.getString("status").equals("teacher_features_saved") || !cache.getString("model_sha256").equals(speakerHash)
                    || !cache.getString("train_manifest_sha256").equals(request.getString("train_manifest_sha256")))
                    throw new IllegalArgumentException("speaker cache identity");
                HashMap<String,JSONObject> byId=new HashMap<>();JSONArray oldRows=cache.getJSONArray("rows");
                for (int i=0;i<oldRows.length();i++) {
                    JSONObject row=oldRows.getJSONObject(i);if (byId.put(row.getString("id"),row)!=null) throw new IllegalArgumentException("duplicate cached id");
                }
                File qualityFile=new File(root,"teacher-quality.pte");String qualityHash=TrainingState.hex(TrainingState.fileDigest(qualityFile));
                if (!qualityHash.equals(request.getString("quality_model_sha256"))) throw new IllegalArgumentException("quality model digest");
                JSONArray rows=new JSONArray(),probes=new JSONArray(),cases=request.getJSONArray("cases");HashSet<String> seen=new HashSet<>();
                if (cases.length()!=29 || byId.size()!=29) throw new IllegalArgumentException("train29 required");
                try (Module quality=Module.load(qualityFile.getAbsolutePath())) {
                    for (int i=0;i<cases.length();i++) {
                        JSONObject item=cases.getJSONObject(i);String id=item.getString("id");
                        if (!id.matches("[a-zA-Z0-9_-]{1,60}") || !seen.add(id) || !byId.containsKey(id)) throw new IllegalArgumentException("sample id");
                        JSONObject previous=byId.get(id);float[] audio=TrainingState.readFloats(new File(root,"teacher-input-"+id+".f32"));
                        long valid=item.getLong("valid_samples");if (valid<6000 || valid>audio.length || valid!=previous.getLong("valid_samples"))
                            throw new IllegalArgumentException("sample length");
                        byte[] pcm=TrainingState.floats(audio);
                        if (!TrainingState.hex(TrainingState.digest(pcm)).equals(previous.getString("padded_pcm_sha256"))
                            || !TrainingState.hex(TrainingState.digest(Arrays.copyOf(pcm,(int)valid*4))).equals(previous.getString("source_pcm_sha256")))
                            throw new IllegalArgumentException("cached PCM changed");
                        JSONArray features=new JSONArray();
                        for (int k=0;k<2;k++) {
                            JSONObject spec=previous.getJSONArray("features").getJSONObject(k);File vector=new File(root,spec.getString("file"));
                            if (vector.length()!=4096 || !TrainingState.hex(TrainingState.fileDigest(vector)).equals(spec.getString("sha256")))
                                throw new IllegalArgumentException("speaker vector digest");
                            for (float v:TrainingState.readFloats(vector)) if (!Float.isFinite(v) || (k==1 && v<0)) throw new IllegalArgumentException("speaker vector value");
                            features.put(spec);
                        }
                        long start=SystemClock.elapsedRealtime();EValue[] out=run(quality,audio,valid);
                        float[] values=out[0].toTensor().getDataAsFloatArray(),count=out[1].toTensor().getDataAsFloatArray();
                        float[] voiced=out[2].toTensor().getDataAsFloatArray(),usable=out[3].toTensor().getDataAsFloatArray();
                        if (values.length!=13 || count.length!=1 || count[0]<3) throw new IllegalArgumentException("fewer than three corrected voiced frames");
                        for (float value:values) if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite corrected quality");
                        verifyMasks(voiced,usable,count[0]);
                        if ((id.equals("bright-c-greeting") || id.equals("usual-battery")) && voiced[11]!=0)
                            throw new IllegalStateException("constant comparison anchor was voiced");
                        String file="teacher-"+id+"-quality.f32";byte[] data=TrainingState.floats(values);
                        TrainingState.atomicWrite(new File(root,file),data);
                        features.put(new JSONObject().put("file",file).put("sha256",TrainingState.hex(TrainingState.digest(data))).put("shape",new JSONArray(new int[]{1,13})));
                        rows.put(new JSONObject().put("id",id).put("valid_samples",valid).put("padded_pcm_sha256",previous.getString("padded_pcm_sha256"))
                            .put("source_pcm_sha256",previous.getString("source_pcm_sha256")).put("features",features).put("quality_voiced_count",count[0])
                            .put("quality_voiced_mask",new JSONArray(voiced)).put("anchor_usable_mask",new JSONArray(usable))
                            .put("speaker_cache_reused",true).put("elapsed_ms",SystemClock.elapsedRealtime()-start));
                    }
                    JSONArray invalid=request.getJSONArray("invalid_cases");
                    for (int i=0;i<invalid.length();i++) {
                        JSONObject test=invalid.getJSONObject(i);String file=test.getString("file");
                        if (!file.matches("[a-zA-Z0-9_-]{1,100}\\.f32")) throw new IllegalArgumentException("probe path");
                        float[] audio=TrainingState.readFloats(new File(root,file));EValue[] out=run(quality,audio,audio.length);
                        float count=out[1].toTensor().getDataAsFloatArray()[0],frame11=out[2].toTensor().getDataAsFloatArray()[11];
                        if (!Float.isFinite(count) || count>=3 || frame11!=0) throw new IllegalStateException("constant input passed quality guard");
                        probes.put(new JSONObject().put("id",test.getString("id")).put("voiced_count",count).put("frame_11_voiced",false).put("refused",true));
                    }
                }
                report.put("status","teacher_features_saved").put("rows",rows).put("invalid_input_checks",probes)
                    .put("model_sha256",speakerHash).put("quality_model_sha256",qualityHash).put("quality_revision","anchor_ac_v1")
                    .put("speaker_features_reused_from_sha256",cacheHash).put("train_manifest_sha256",request.getString("train_manifest_sha256"));
            } catch (Throwable error) {try {report.put("status","failed").put("error",error.toString());} catch (Exception ignored) { }}
            try {TrainingState.atomicWrite(new File(root,"teacher-feature-result.json"),report.toString(2).getBytes("UTF-8"));} catch (Exception ignored) { }
            runOnUiThread(this::finish);
        },"anchor-quality-features").start();
    }
    private static JSONObject read(File file) throws Exception {return new JSONObject(new String(Files.readAllBytes(file.toPath()),"UTF-8"));}
    private static EValue[] run(Module model,float[] audio,long valid) {
        for (float value:audio) if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite PCM");
        EValue[] out=model.forward(EValue.from(Tensor.fromBlob(audio,new long[]{1,audio.length})),EValue.from(Tensor.fromBlob(new long[]{valid},new long[]{1})));
        if (out.length!=4) throw new IllegalStateException("corrected teacher output contract");return out;
    }
    private static void verifyMasks(float[] voiced,float[] usable,float count) {
        if (voiced.length!=usable.length || !Float.isFinite(count)) throw new IllegalArgumentException("quality mask shape");
        float sum=0;
        for (int i=0;i<voiced.length;i++) {
            if ((voiced[i]!=0 && voiced[i]!=1) || (usable[i]!=0 && usable[i]!=1) || voiced[i]>usable[i]) throw new IllegalArgumentException("quality mask value");
            sum+=voiced[i];
        }
        if (sum!=count) throw new IllegalArgumentException("quality mask count");
    }
}
