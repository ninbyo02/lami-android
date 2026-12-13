package io.github.ninbyo02.lami.voicelearningprobe;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import androidx.annotation.NonNull;
import androidx.work.Data;
import androidx.work.Worker;
import androidx.work.WorkerParameters;
import java.io.File;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** One saved update per ordinary WorkManager request; compute is in a bound child process. */
public final class ChargingTrainingWorker extends Worker {
    private final CountDownLatch finished=new CountDownLatch(1);
    private final AtomicBoolean bound=new AtomicBoolean();
    private volatile Messenger remote;
    private volatile JSONObject report;
    private ServiceConnection connection;
    public ChargingTrainingWorker(@NonNull Context context,@NonNull WorkerParameters parameters) {super(context,parameters);}

    @NonNull @Override public Result doWork() {
        String id=getInputData().getString("request_id");
        if (id==null || !id.matches("[a-zA-Z0-9_-]{1,60}")) return Result.failure();
        String token=getId().toString()+"_"+getRunAttemptCount();HandlerThread messages=new HandlerThread("training-replies");messages.start();
        Messenger reply=new Messenger(new Handler(messages.getLooper(),message -> {
            if (message.what==TrainingProcessService.READY) {
                setProgressAsync(new Data.Builder().putString("request_id",id).putInt("worker_pid",Process.myPid())
                    .putInt("service_pid",message.getData().getInt("service_pid")).build());
            }
            if (message.what==TrainingProcessService.COMPLETE) {
                try {report=new JSONObject(message.getData().getString("report","{}"));} catch (Exception ignored) { }
                finished.countDown();
            }
            return true;
        }));
        connection=new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name,IBinder binder) {
                remote=new Messenger(binder);Message begin=Message.obtain(null,TrainingProcessService.BEGIN);begin.replyTo=reply;
                Bundle data=new Bundle();data.putString("request_id",id);data.putString("attempt_token",token);begin.setData(data);
                try {remote.send(begin);} catch (Exception error) {finished.countDown();}
            }
            @Override public void onServiceDisconnected(ComponentName name) {finished.countDown();}
            @Override public void onBindingDied(ComponentName name) {finished.countDown();}
            @Override public void onNullBinding(ComponentName name) {finished.countDown();}
        };
        try {
            JSONObject started=new JSONObject().put("worker_pid",Process.myPid()).put("request_id",id).put("attempt_token",token);
            TrainingState.atomicWrite(new File(getApplicationContext().getFilesDir(),"worker-"+id+"-"+token+".json"),started.toString().getBytes("UTF-8"));
            boolean accepted=getApplicationContext().bindService(new Intent(getApplicationContext(),TrainingProcessService.class),connection,Context.BIND_AUTO_CREATE);
            bound.set(accepted);if (!accepted) return Result.retry();
            if (!finished.await(8,TimeUnit.MINUTES)) return Result.retry();
            if (isStopped()) return Result.retry();
            if (report==null) return getRunAttemptCount()<3?Result.retry():Result.failure();
            String status=report.optString("status");
            if (status.equals("updates_saved")) return Result.success(new Data.Builder().putLong("end_step",report.optLong("end_step"))
                .putBoolean("already_committed",report.optBoolean("already_committed")).build());
            if (status.equals("waiting_for_charging") || status.equals("cancelled") || status.equals("busy")) return Result.retry();
            return Result.failure(new Data.Builder().putString("error",report.optString("error","training failed")).build());
        } catch (InterruptedException error) {Thread.currentThread().interrupt();return Result.retry();}
        catch (Exception error) {return Result.failure(new Data.Builder().putString("error",error.toString()).build());}
        finally {unbind();messages.quitSafely();}
    }
    @Override public void onStopped() {
        Messenger target=remote;
        if (target!=null) try {target.send(Message.obtain(null,TrainingProcessService.ABORT));} catch (Exception ignored) { }
        unbind();finished.countDown();
    }
    private void unbind() {
        if (bound.getAndSet(false) && connection!=null) try {getApplicationContext().unbindService(connection);} catch (Exception ignored) { }
    }
}
