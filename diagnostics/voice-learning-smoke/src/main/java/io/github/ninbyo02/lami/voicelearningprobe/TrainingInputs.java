package io.github.ninbyo02.lami.voicelearningprobe;

import java.io.File;
import java.nio.file.Files;
import java.util.HashSet;
import org.json.JSONArray;
import org.json.JSONObject;
import org.pytorch.executorch.EValue;
import org.pytorch.executorch.Tensor;

/** Immutable input contract; checkpoint step determines the next round-robin sample. */
final class TrainingInputs {
    final byte[] digest;
    final String kind;
    private final String[] ids;
    private final float[][][] values;

    private TrainingInputs(byte[] digest,String kind,String[] ids,float[][][] values) {
        this.digest=digest;this.kind=kind;this.ids=ids;this.values=values;
    }
    int size() {return ids.length;}
    int index(long step) {return (int)(step%ids.length);}
    String id(long step) {return ids[index(step)];}
    EValue[] at(long step) {
        float[][] row=values[index(step)];EValue[] inputs=new EValue[row.length];
        for (int i=0;i<row.length;i++) inputs[i]=EValue.from(Tensor.fromBlob(row[i],new long[]{1,row[i].length}));
        return inputs;
    }
    static boolean validDatasetName(String name) {return name.matches("[a-zA-Z0-9_-]{1,60}\\.json");}
    static TrainingInputs load(File root,JSONObject request,byte[] modelHash) throws Exception {
        String name=request.optString("dataset","");
        if (name.isEmpty()) {
            File file=new File(root,"teacher.f32");float[] raw=TrainingState.readFloats(file);
            return new TrainingInputs(TrainingState.fileDigest(file),"raw_teacher",new String[]{"raw_teacher"},new float[][][]{{raw}});
        }
        if (!validDatasetName(name)) throw new IllegalArgumentException("dataset name");
        File file=new File(root,name);if (file.length()>1_000_000) throw new IllegalArgumentException("dataset size");
        byte[] bytes=Files.readAllBytes(file.toPath());JSONObject manifest=new JSONObject(new String(bytes,"UTF-8"));
        String kind=manifest.getString("kind");boolean full=kind.equals("cached_full_quality_v1");
        if (manifest.getInt("schema")!=1 || !(kind.equals("cached_wavlm_mean_std") || full)
            || !manifest.getString("order").equals("step_mod_sample_count")) throw new IllegalArgumentException("dataset protocol");
        if (!manifest.getString("training_model_sha256").equals(TrainingState.hex(modelHash)))
            throw new IllegalArgumentException("dataset training model mismatch");
        JSONArray samples=manifest.getJSONArray("samples");int count=samples.length();
        if (count<1 || count>64) throw new IllegalArgumentException("dataset sample count");
        int inputCount=full?5:2;
        String[] ids=new String[count];float[][][] data=new float[count][inputCount][];HashSet<String> unique=new HashSet<>();
        for (int s=0;s<count;s++) {
            JSONObject sample=samples.getJSONObject(s);ids[s]=sample.getString("id");
            if (!ids[s].matches("[a-zA-Z0-9_-]{1,60}") || !unique.add(ids[s])) throw new IllegalArgumentException("dataset sample id");
            JSONArray inputs=sample.getJSONArray("inputs");if (inputs.length()!=inputCount) throw new IllegalArgumentException("dataset input count");
            for (int i=0;i<inputCount;i++) {
                int width=full && i==2?13:1024;
                JSONObject input=inputs.getJSONObject(i);String leaf=input.getString("file");JSONArray shape=input.getJSONArray("shape");
                if (!leaf.matches("[a-zA-Z0-9_-]{1,100}\\.f32") || shape.length()!=2 || shape.getInt(0)!=1 || shape.getInt(1)!=width)
                    throw new IllegalArgumentException("dataset input shape/path");
                File vector=new File(root,leaf);
                if (vector.length()!=width*4 || !TrainingState.hex(TrainingState.fileDigest(vector)).equals(input.getString("sha256")))
                    throw new IllegalArgumentException("dataset feature hash mismatch");
                data[s][i]=TrainingState.readFloats(vector);
                for (float value:data[s][i]) if (!Float.isFinite(value) || ((i==1 || (full && i==4)) && value<0))
                    throw new IllegalArgumentException("dataset feature value");
                if (full && i==2) {
                    float[] q=data[s][i];
                    if (q[1]<0 || q[2]<0 || q[2]>1 || q[3]<0 || q[3]>1) throw new IllegalArgumentException("quality target range");
                    for (int band=8;band<12;band++) if (q[band]<0) throw new IllegalArgumentException("quality spread range");
                }
            }
        }
        return new TrainingInputs(TrainingState.digest(bytes),kind,ids,data);
    }
}
