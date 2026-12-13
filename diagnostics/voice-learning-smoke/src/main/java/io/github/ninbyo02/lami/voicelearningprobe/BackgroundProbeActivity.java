package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkContinuation;
import androidx.work.WorkInfo;
import androidx.work.WorkManager;
import java.io.File;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Debug-only enqueue/status surface; it performs no training on the Activity thread. */
public final class BackgroundProbeActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);TextView text=new TextView(this);text.setText("Checking queued voice learning");setContentView(text);
        String session=getIntent().getStringExtra("session");String action=getIntent().getStringExtra("action");
        if (session==null || !session.matches("[a-zA-Z0-9_-]{1,30}")) {finish();return;}
        new Thread(()->{
            JSONObject result=new JSONObject();
            try {
                WorkManager manager=WorkManager.getInstance(getApplicationContext());String unique="voice-learning-"+session;
                if ("enqueue".equals(action)) {
                    int count=getIntent().getIntExtra("updates",1);if (count<1 || count>6) throw new IllegalArgumentException("updates");
                    String dataset=getIntent().getStringExtra("dataset");
                    if (dataset!=null && !TrainingInputs.validDatasetName(dataset)) throw new IllegalArgumentException("dataset name");
                    Constraints constraints=new Constraints.Builder().setRequiresCharging(true).setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).build();
                    WorkContinuation chain=null;
                    for (int target=1;target<=count;target++) {
                        String id=session+"_step"+target;
                        JSONObject request=new JSONObject().put("mode","resume").put("checkpoint",session).put("steps",1)
                            .put("target_step",target).put("learning_rate",5e-6).put("require_charging",true).put("initialize_missing",target==1)
                            .put("fault_after_commit_once",target==1 && getIntent().getBooleanExtra("fault_after_commit_once",false));
                        if (dataset!=null) request.put("dataset",dataset);
                        File file=new File(getFilesDir(),"request-"+id+".json");
                        // Existing requests are immutable; KEEP must not change a running job's contract.
                        if (!file.exists()) TrainingState.atomicWrite(file,request.toString().getBytes("UTF-8"));
                        OneTimeWorkRequest work=new OneTimeWorkRequest.Builder(ChargingTrainingWorker.class).setConstraints(constraints)
                            .addTag(id)
                            .setInputData(new Data.Builder().putString("request_id",id).build()).setBackoffCriteria(BackoffPolicy.LINEAR,10,TimeUnit.SECONDS).build();
                        chain=chain==null?manager.beginUniqueWork(unique,ExistingWorkPolicy.KEEP,work):chain.then(work);
                    }
                    chain.enqueue().getResult().get(30,TimeUnit.SECONDS);
                } else if ("cancel".equals(action)) manager.cancelUniqueWork(unique).getResult().get(30,TimeUnit.SECONDS);
                else if (!"status".equals(action)) throw new IllegalArgumentException("action");
                List<WorkInfo> info=manager.getWorkInfosForUniqueWork(unique).get(30,TimeUnit.SECONDS);JSONArray rows=new JSONArray();
                for (WorkInfo work:info) rows.put(new JSONObject().put("id",work.getId().toString()).put("state",work.getState().name())
                    .put("tags",new JSONArray(work.getTags()))
                    .put("attempt",work.getRunAttemptCount()).put("progress",new JSONObject(work.getProgress().getKeyValueMap()))
                    .put("output",new JSONObject(work.getOutputData().getKeyValueMap())));
                result.put("status","ok").put("work",rows);
            } catch (Throwable error) {try {result.put("status","failed").put("error",error.toString());} catch (Exception ignored) { }}
            try {TrainingState.atomicWrite(new File(getFilesDir(),"work-status-"+session+".json"),result.toString(2).getBytes("UTF-8"));} catch (Exception ignored) { }
            runOnUiThread(this::finish);
        },"training-scheduler-probe").start();
    }
}
