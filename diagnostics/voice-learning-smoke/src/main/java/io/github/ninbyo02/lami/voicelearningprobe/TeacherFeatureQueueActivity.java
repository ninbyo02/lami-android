package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Activity;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Bundle;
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

/** Schedule a finite teacher-extraction queue which does not depend on an Activity staying alive. */
public final class TeacherFeatureQueueActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);String session=getIntent().getStringExtra("session"),action=getIntent().getStringExtra("action");
        if (session==null || !session.matches("[a-zA-Z0-9_-]{1,30}")) {finish();return;}
        new Thread(()->{
            JSONObject result=new JSONObject();
            try {
                WorkManager manager=WorkManager.getInstance(getApplicationContext());String name="teacher-features-"+session;
                if ("enqueue".equals(action)) {
                    File root=getFilesDir(),source=new File(root,"teacher-feature-requests.json");JSONObject request=TeacherFeatureWorker.read(source);
                    JSONArray cases=request.getJSONArray("cases");if (cases.length()<1 || cases.length()>29) throw new IllegalArgumentException("teacher count");
                    String requestHash=TeacherFeatureWorker.hash(source),modelHash=TeacherFeatureWorker.hash(new File(root,"teacher-features.pte"));
                    boolean charging=getIntent().getBooleanExtra("require_charging",true);
                    Constraints constraints=new Constraints.Builder().setRequiresCharging(charging).setRequiresBatteryNotLow(true).setRequiresStorageNotLow(true).build();
                    WorkContinuation chain=null;
                    for (int i=0;i<cases.length();i++) {
                        OneTimeWorkRequest work=new OneTimeWorkRequest.Builder(TeacherFeatureWorker.class).setConstraints(constraints)
                            .setInputData(new Data.Builder().putInt("index",i).putString("request_sha256",requestHash)
                                .putString("model_sha256",modelHash).putBoolean("require_charging",charging).build())
                            .setBackoffCriteria(BackoffPolicy.LINEAR,10,TimeUnit.SECONDS).build();
                        chain=chain==null?manager.beginUniqueWork(name,ExistingWorkPolicy.KEEP,work):chain.then(work);
                    }
                    chain.enqueue().getResult().get(30,TimeUnit.SECONDS);
                } else if ("cancel".equals(action)) manager.cancelUniqueWork(name).getResult().get(30,TimeUnit.SECONDS);
                else if (!"status".equals(action)) throw new IllegalArgumentException("teacher queue action");
                List<WorkInfo> work=manager.getWorkInfosForUniqueWork(name).get(30,TimeUnit.SECONDS);JSONArray rows=new JSONArray();
                for (WorkInfo item:work) rows.put(new JSONObject().put("id",item.getId().toString()).put("state",item.getState().name())
                    .put("attempt",item.getRunAttemptCount()).put("output",new JSONObject(item.getOutputData().getKeyValueMap())));
                Intent battery=registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                result.put("status","ok").put("work",rows).put("session",session)
                    .put("battery_manager_is_charging",((BatteryManager)getSystemService(BATTERY_SERVICE)).isCharging())
                    .put("battery_status",battery==null?-1:battery.getIntExtra(BatteryManager.EXTRA_STATUS,-1))
                    .put("battery_plugged",battery==null?-1:battery.getIntExtra(BatteryManager.EXTRA_PLUGGED,-1))
                    .put("effective_charging",ChargingState.isCharging(this));
            } catch (Throwable error) {try {result.put("status","failed").put("error",error.toString());} catch (Exception ignored) {}}
            try {TrainingState.atomicWrite(new File(getFilesDir(),"teacher-work-status-"+session+".json"),result.toString(2).getBytes("UTF-8"));} catch (Exception ignored) {}
            runOnUiThread(this::finish);
        },"teacher-feature-queue").start();
    }
}
