package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.SystemClock;
import java.io.File;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** Killable compute process. Only the isolated training process terminates on cancellation. */
public final class TrainingProcessService extends Service {
    static final int BEGIN=1,COMPLETE=2,READY=3,ABORT=4;
    private final AtomicBoolean active=new AtomicBoolean(),cancelled=new AtomicBoolean();
    private String id="none",token="none";
    private final BroadcastReceiver battery=new BroadcastReceiver() {
        @Override public void onReceive(Context context,Intent intent) {
            if (active.get() && (Intent.ACTION_POWER_DISCONNECTED.equals(intent.getAction()) || !charging())) abort("unplugged");
        }
    };
    private final Messenger inbox=new Messenger(new Handler(Looper.getMainLooper(),message -> {
        if (message.what==ABORT) {if (active.get()) abort("worker_stopped");return true;}
        if (message.what!=BEGIN) return false;
        if (active.get()) {send(message.replyTo,COMPLETE,"{\"status\":\"busy\"}");return true;}
        id=message.getData().getString("request_id","");token=message.getData().getString("attempt_token","");
        if (!id.matches("[a-zA-Z0-9_-]{1,60}") || !token.matches("[a-zA-Z0-9_-]{1,60}")) return true;
        Messenger reply=message.replyTo;active.set(true);cancelled.set(false);event("started");
        send(reply,READY,"{}");
        if (!charging()) {abort("unplugged");return true;}
        new Thread(()->execute(reply),"voice-training-process").start();return true;
    }));

    @Override public void onCreate() {
        super.onCreate();IntentFilter filter=new IntentFilter(Intent.ACTION_BATTERY_CHANGED);filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
        if (Build.VERSION.SDK_INT>=33) registerReceiver(battery,filter,Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(battery,filter);
    }
    @Override public IBinder onBind(Intent intent) {return inbox.getBinder();}
    @Override public boolean onUnbind(Intent intent) {if (active.get()) abort("client_unbound");return false;}
    @Override public void onDestroy() {unregisterReceiver(battery);super.onDestroy();}

    private void execute(Messenger reply) {
        JSONObject report;
        try {
            report=TrainingSession.run(getApplicationContext(),id,cancelled::get);
            TrainingState.atomicWrite(new File(getFilesDir(),"report-"+id+"-"+token+".json"),report.toString(2).getBytes("UTF-8"));
            JSONObject request=new JSONObject(new String(Files.readAllBytes(new File(getFilesDir(),"request-"+id+".json").toPath()),"UTF-8"));
            File marker=new File(getFilesDir(),"fault-once-"+id+".done");
            if (request.optBoolean("fault_after_commit_once",false) && !marker.exists()
                && report.optString("status").equals("updates_saved") && report.optJSONArray("updates").length()>0) {
                TrainingState.atomicWrite(marker,new byte[]{1});abort("injected_after_commit");return;
            }
        } catch (Throwable error) {
            report=new JSONObject();try {report.put("status","failed").put("error",error.toString());} catch (Exception ignored) { }
        }
        active.set(false);event("completed");send(reply,COMPLETE,report.toString());
    }
    private void send(Messenger reply,int what,String json) {
        if (reply==null) return;
        Message message=Message.obtain(null,what);Bundle data=new Bundle();data.putInt("service_pid",Process.myPid());data.putString("report",json);message.setData(data);
        try {reply.send(message);} catch (Exception error) {if (active.get()) abort("client_unreachable");}
    }
    private boolean charging() {return ChargingState.isCharging(this);}
    private void event(String phase) {
        try {
            JSONObject report=new JSONObject().put("phase",phase).put("request_id",id).put("attempt_token",token)
                .put("pid",Process.myPid()).put("elapsed_realtime_ms",SystemClock.elapsedRealtime());
            TrainingState.atomicWrite(new File(getFilesDir(),"service-"+id+"-"+token+"-"+phase+".json"),report.toString().getBytes("UTF-8"));
        } catch (Exception ignored) { }
    }
    private void abort(String reason) {
        cancelled.set(true);event(reason);Process.killProcess(Process.myPid());
    }
}
