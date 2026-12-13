package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.HashSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** Builds the immutable input manifest from features computed in this Android package. */
public final class PrepareDatasetActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);TextView view=new TextView(this);view.setText("Preparing cached teacher inputs");setContentView(view);
        String name=getIntent().getStringExtra("dataset");
        boolean full=getIntent().getBooleanExtra("full_quality",false);
        if (name==null || !TrainingInputs.validDatasetName(name)) {finish();return;}
        new Thread(()->{
            JSONObject report=new JSONObject();File root=getFilesDir();
            try (RandomAccessFile lockFile=new RandomAccessFile(new File(root,"training.lock"),"rw");FileLock lock=lockFile.getChannel().tryLock()) {
                if (lock==null) throw new IllegalStateException("training already running");
                JSONObject source=new JSONObject(new String(Files.readAllBytes(new File(root,"teacher-feature-result.json").toPath()),"UTF-8"));
                if (!source.getString("status").equals("teacher_features_saved")) throw new IllegalArgumentException("teacher extraction not complete");
                String encoderHash=TrainingState.hex(TrainingState.fileDigest(new File(root,"teacher-features.pte")));
                if (!encoderHash.equals(source.getString("model_sha256"))) throw new IllegalArgumentException("teacher encoder mismatch");
                String qualityHash="";
                if (full) {
                    qualityHash=TrainingState.hex(TrainingState.fileDigest(new File(root,"teacher-quality.pte")));
                    if (!qualityHash.equals(source.getString("quality_model_sha256"))) throw new IllegalArgumentException("quality encoder mismatch");
                }
                JSONArray rows=source.getJSONArray("rows"),samples=new JSONArray();
                float[][] centroid=new float[2][1024];JSONArray centroidIds=new JSONArray();HashSet<String> seen=new HashSet<>();
                if (full && rows.length()!=29) throw new IllegalArgumentException("full train29 centroid required");
                for (int i=0;i<rows.length();i++) {
                    JSONObject row=rows.getJSONObject(i);String id=row.getString("id");
                    if (!id.matches("[a-zA-Z0-9_-]{1,60}") || !seen.add(id)) throw new IllegalArgumentException("sample id");
                    File audio=new File(root,"teacher-input-"+id+".f32");
                    if (!TrainingState.hex(TrainingState.fileDigest(audio)).equals(row.getString("padded_pcm_sha256")))
                        throw new IllegalArgumentException("source audio changed after feature extraction");
                    if (full) {
                        centroidIds.put(id);
                        for (int kind=0;kind<2;kind++) {
                            JSONObject spec=row.getJSONArray("features").getJSONObject(kind);File vector=new File(root,spec.getString("file"));
                            if (!TrainingState.hex(TrainingState.fileDigest(vector)).equals(spec.getString("sha256")))
                                throw new IllegalArgumentException("centroid source hash mismatch");
                            float[] value=TrainingState.readFloats(vector);
                            if (value.length!=1024) throw new IllegalArgumentException("centroid source shape");
                            for (int j=0;j<value.length;j++) {
                                if (!Float.isFinite(value[j]) || (kind==1 && value[j]<0)) throw new IllegalArgumentException("centroid source value");
                                centroid[kind][j]+=value[j];
                            }
                        }
                        // This export has one matched generated text. Other 28 rows
                        // contribute to the speaker centroid, never another text's quality target.
                        if (!id.equals("usual-thanks")) continue;
                        if (row.getJSONArray("features").length()!=3 || row.getDouble("quality_voiced_count")<3)
                            throw new IllegalArgumentException("matched quality target unavailable");
                    }
                    samples.put(new JSONObject().put("id",id).put("source_pcm_sha256",row.getString("source_pcm_sha256"))
                        .put("valid_samples",row.getLong("valid_samples")).put("inputs",new JSONArray(row.getJSONArray("features").toString())));
                }
                if (full) {
                    if (samples.length()!=1) throw new IllegalArgumentException("matched train sample missing");
                    String tag=TrainingState.hex(TrainingState.fileDigest(new File(root,"teacher-feature-result.json"))).substring(0,16);
                    for (int kind=0;kind<2;kind++) {
                        for (int j=0;j<1024;j++) centroid[kind][j]/=29f;
                        String file="centroid-"+tag+(kind==0?"-mean.f32":"-std.f32");byte[] data=TrainingState.floats(centroid[kind]);
                        TrainingState.atomicWrite(new File(root,file),data);
                        samples.getJSONObject(0).getJSONArray("inputs").put(new JSONObject().put("file",file)
                            .put("sha256",TrainingState.hex(TrainingState.digest(data))).put("shape",new JSONArray(new int[]{1,1024})));
                    }
                }
                byte[] modelHash=TrainingState.fileDigest(new File(root,"speaker-update.pte"));
                JSONObject manifest=new JSONObject().put("schema",1).put("kind",full?"cached_full_quality_v1":"cached_wavlm_mean_std").put("order","step_mod_sample_count")
                    .put("generated_text","「ありがとう」").put("training_model_sha256",TrainingState.hex(modelHash))
                    .put("teacher_encoder_sha256",encoderHash).put("sample_rate",24000).put("samples",samples);
                if (full) manifest.put("quality_encoder_sha256",qualityHash).put("quality_compute_precision","float64")
                    .put("quality_revision",source.optString("quality_revision","legacy"))
                    .put("train_manifest_sha256",source.getString("train_manifest_sha256"))
                    .put("centroid_source_ids",centroidIds).put("centroid_sample_count",29);
                byte[] bytes=manifest.toString(2).getBytes("UTF-8");File destination=new File(root,name);
                if (destination.exists() && !Arrays.equals(Files.readAllBytes(destination.toPath()),bytes))
                    throw new IllegalArgumentException("dataset is immutable; use a new name");
                if (!destination.exists()) TrainingState.atomicWrite(destination,bytes);
                TrainingInputs inputs=TrainingInputs.load(root,new JSONObject().put("dataset",name),modelHash);
                report.put("status","dataset_prepared_on_android").put("dataset",name).put("samples",inputs.size())
                    .put("dataset_sha256",TrainingState.hex(inputs.digest));
            } catch (Throwable error) {try {report.put("status","failed").put("error",error.toString());} catch (Exception ignored) { }}
            try {TrainingState.atomicWrite(new File(root,"dataset-prepare-result.json"),report.toString(2).getBytes("UTF-8"));} catch (Exception ignored) { }
            runOnUiThread(this::finish);
        },"prepare-teacher-dataset").start();
    }
}
