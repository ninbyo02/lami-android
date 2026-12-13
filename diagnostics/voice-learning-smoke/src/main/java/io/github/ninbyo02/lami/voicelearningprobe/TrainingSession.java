package io.github.ninbyo02.lami.voicelearningprobe;

import android.os.Process;
import android.os.SystemClock;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.pytorch.executorch.EValue;
import org.pytorch.executorch.Tensor;
import org.pytorch.executorch.training.TrainingModule;

/** Shared fixed-fixture update engine for foreground and background diagnostics. */
final class TrainingSession {
    static JSONObject run(android.content.Context context,String id,java.util.function.BooleanSupplier stopped) throws Exception {
        File root=context.getFilesDir();
        JSONObject request=new JSONObject(new String(Files.readAllBytes(new File(root,"request-"+id+".json").toPath()),"UTF-8"));
        String name=request.getString("checkpoint");
        if (!name.matches("[a-zA-Z0-9_-]{1,60}")) throw new IllegalArgumentException("checkpoint name");
        String mode=request.getString("mode");
        if (!Arrays.asList("reset","resume","verify").contains(mode)) throw new IllegalArgumentException("mode");
        int count=request.optInt("steps",1);if (count<0 || count>6) throw new IllegalArgumentException("steps");
        long target=request.optLong("target_step",-1);if (target < -1 || target>1_000_000_000L) throw new IllegalArgumentException("target step");
        boolean requireCharging=request.optBoolean("require_charging",false);
        double lr=request.getDouble("learning_rate");if (!Double.isFinite(lr) || lr<=0 || lr>1e-3) throw new IllegalArgumentException("learning rate");
        long delay=request.optLong("pause_before_commit_ms",0);if (delay<0 || delay>300_000) throw new IllegalArgumentException("delay");
        File checkpoint=new File(root,"state-"+name+".bin");long started=SystemClock.elapsedRealtime();
        try (RandomAccessFile lockFile=new RandomAccessFile(new File(root,"training.lock"),"rw");
             FileLock lock=lockFile.getChannel().tryLock()) {
            if (lock==null) throw new IllegalStateException("training already running");
            byte[] modelHash=TrainingState.fileDigest(new File(root,"speaker-update.pte"));
            TrainingInputs inputs=TrainingInputs.load(root,request,modelHash);byte[] teacherHash=inputs.digest;
            try (TrainingModule training=TrainingModule.load(new File(root,"speaker-update.pte").getAbsolutePath())) {
                // Native TrainingModule loads parameter tensors without executing a gradient pass.
                Map<String,Tensor> params=training.namedParameters("forward");
                if (params.size()!=1 || !params.containsKey("ttl")) throw new IllegalStateException("TTL parameter contract");
                Tensor parameter=params.get("ttl");float[] initial=parameter.getDataAsFloatArray();
                ByteBuffer identity=ByteBuffer.allocate(96+48).order(ByteOrder.LITTLE_ENDIAN);
                identity.put(modelHash).put(teacherHash).put(TrainingState.digest(TrainingState.floats(initial)));
                identity.putDouble(lr).putDouble(.9).putDouble(.999).putDouble(1e-8).putDouble(5).putLong(42);
                byte[] fingerprint=TrainingState.digest(identity.array());
                TrainingState state;
                boolean initialized=mode.equals("reset") || (!checkpoint.exists() && mode.equals("resume")
                    && target==1 && request.optBoolean("initialize_missing",false));
                if (initialized) {
                    state=new TrainingState(0,fingerprint,initial,new float[TrainingState.COUNT],new float[TrainingState.COUNT]);
                    TrainingState.atomicWrite(checkpoint,state.encode());
                } else state=TrainingState.read(checkpoint,fingerprint);
                long firstStep=state.step;FloatBuffer live=(FloatBuffer)parameter.getRawDataBuffer();
                if (!live.isDirect() || live.isReadOnly()) throw new IllegalStateException("native TTL must be writable");
                for (int i=0;i<TrainingState.COUNT;i++) live.put(i,state.ttl[i]);
                if (!Arrays.equals(state.ttl,parameter.getDataAsFloatArray())) throw new IllegalStateException("restore readback");
                JSONObject result=new JSONObject().put("start_step",firstStep).put("pid",Process.myPid())
                    .put("restored_before_forward",!initialized).put("fingerprint",TrainingState.hex(fingerprint))
                    .put("input_kind",inputs.kind).put("dataset_size",inputs.size()).put("input_contract_sha256",TrainingState.hex(teacherHash))
                    .put("start_sample_index",inputs.index(firstStep))
                    .put("model_sha256",TrainingState.hex(modelHash)).put("teacher_sha256",TrainingState.hex(teacherHash));
                JSONArray updates=new JSONArray();boolean waitingForCharging=false,cancelled=false;
                if (!mode.equals("verify")) {
                    for (int step=0;step<count;step++) {
                        if (target>=0 && state.step>=target) break;
                        if (stopped.getAsBoolean()) {cancelled=true;break;}
                        if (requireCharging && !charging(context)) {waitingForCharging=true;progress(root,id,"waiting_for_charging",state.step,inputs);break;}
                        int sampleIndex=inputs.index(state.step);String sampleId=inputs.id(state.step);
                        progress(root,id,"forward_backward",state.step,inputs);
                        EValue[] outputs=training.executeForwardBackward("forward",inputs.at(state.step));
                        if (stopped.getAsBoolean()) {cancelled=true;break;}
                        JSONObject qualityMetrics=null;
                        if (inputs.kind.equals("cached_full_quality_v1")) {
                            if (outputs.length!=2 || !Float.isFinite(outputs[0].toTensor().getDataAsFloatArray()[0]))
                                throw new IllegalArgumentException("invalid full quality loss");
                            float[] values=outputs[1].toTensor().getDataAsFloatArray();
                            if (values.length!=9) throw new IllegalArgumentException("full quality output contract");
                            for (float value:values) if (!Float.isFinite(value)) throw new IllegalArgumentException("nonfinite quality metric");
                            if (values[6]<3 || values[7]<.75f) throw new IllegalArgumentException("lost voiced quality coverage");
                            String[] fields={"speaker","pitch","spectral","te_retention","anchor","voiced_fraction","voiced_count","voiced_retention","waveform_peak"};
                            qualityMetrics=new JSONObject();for (int i=0;i<fields.length;i++) qualityMetrics.put(fields[i],values[i]);
                        }
                        Map<String,Tensor> grads=training.namedGradients("forward");
                        if (grads.size()!=1 || !grads.containsKey("ttl")) throw new IllegalStateException("TTL gradient contract");
                        float[] gradient=grads.get("ttl").getDataAsFloatArray();
                        TrainingState next=state.update(gradient,lr);
                        TrainingState.atomicWrite(new File(root,id+"-gradient-"+next.step+".f32"),TrainingState.floats(gradient));
                        progress(root,id,"ready_to_commit",state.step,inputs);
                        long pauseUntil=SystemClock.elapsedRealtime()+delay;
                        while (SystemClock.elapsedRealtime()<pauseUntil && (!requireCharging || charging(context))) Thread.sleep(200);
                        if (stopped.getAsBoolean()) {cancelled=true;break;}
                        if (requireCharging && !charging(context)) {waitingForCharging=true;progress(root,id,"waiting_for_charging",state.step,inputs);break;}
                        for (int i=0;i<TrainingState.COUNT;i++) live.put(i,next.ttl[i]);
                        if (!Arrays.equals(next.ttl,parameter.getDataAsFloatArray())) throw new IllegalStateException("update readback");
                        TrainingState.atomicWrite(checkpoint,next.encode());state=next;
                        JSONObject update=new JSONObject().put("step",state.step).put("sample_id",sampleId).put("sample_index",sampleIndex)
                            .put("loss_before",outputs[0].toTensor().getDataAsFloatArray()[0]);
                        if (qualityMetrics!=null) update.put("quality_metrics",qualityMetrics);
                        updates.put(update);
                        progress(root,id,"committed",state.step,inputs);
                    }
                }
                TrainingState restored=TrainingState.read(checkpoint,fingerprint);
                if (!Arrays.equals(restored.encode(),state.encode())) throw new IllegalStateException("checkpoint roundtrip");
                return result.put("status",mode.equals("verify")?"checkpoint_verified":cancelled?"cancelled":waitingForCharging?"waiting_for_charging":"updates_saved")
                    .put("target_step",target).put("already_committed",target>=0 && firstStep>=target)
                    .put("requires_charging",requireCharging)
                    .put("next_sample_index",inputs.index(state.step)).put("next_sample_id",inputs.id(state.step))
                    .put("end_step",state.step).put("updates",updates).put("learning_rate",lr)
                    .put("checkpoint_sha256",TrainingState.hex(TrainingState.fileDigest(checkpoint)))
                    .put("elapsed_ms",SystemClock.elapsedRealtime()-started)
                    .put("scope",inputs.kind.equals("cached_full_quality_v1")?"fixed matched text; speaker/centroid, float64 pitch/spectral, TE retention and anchor; quality acceptance is separate":
                        "fixed generated text and supplied teacher inputs; speaker loss plus anchor; accuracy and full voice quality are separate");
            }
        }
    }

    private static void progress(File root,String id,String phase,long committed,TrainingInputs inputs) throws Exception {
        JSONObject value=new JSONObject().put("phase",phase).put("committed_step",committed).put("pid",Process.myPid())
            .put("next_sample_index",inputs.index(committed)).put("next_sample_id",inputs.id(committed));
        byte[] bytes=value.toString().getBytes("UTF-8");
        TrainingState.atomicWrite(new File(root,"progress-"+id+".json"),bytes);
        TrainingState.atomicWrite(new File(root,"history-"+id+"-"+Process.myPid()+"-"+committed+"-"+phase+".json"),bytes);
    }
    private static boolean charging(android.content.Context context) {
        return ChargingState.isCharging(context);
    }
}
