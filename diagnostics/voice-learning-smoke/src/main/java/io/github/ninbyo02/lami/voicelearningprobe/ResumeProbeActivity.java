package io.github.ninbyo02.lami.voicelearningprobe;

import android.app.Activity;
import android.os.Bundle;
import android.os.BatteryManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.widget.TextView;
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

/** Separate restart/transaction diagnostic; all updates stay in this package. */
public final class ResumeProbeActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);TextView view=new TextView(this);view.setText("Checking saved voice training state");setContentView(view);
        String id=getIntent().getStringExtra("run_id");
        if (id==null || !id.matches("[a-zA-Z0-9_-]{1,60}")) {finish();return;}
        new Thread(() -> {
            JSONObject report=new JSONObject();
            try {report=run(id);} catch (Throwable error) {
                try {report.put("status","failed").put("error",error.toString()).put("pid",Process.myPid());}
                catch (Exception ignored) { }
                Log.e("VoiceLearningResume","Probe failed",error);
            }
            try {TrainingState.atomicWrite(new File(getFilesDir(),"report-"+id+".json"),report.toString(2).getBytes("UTF-8"));}
            catch (Exception error) {Log.e("VoiceLearningResume","Cannot save report",error);}
            runOnUiThread(this::finish);
        },"voice-learning-resume").start();
    }

    private JSONObject run(String id) throws Exception {
        return TrainingSession.run(getApplicationContext(),id,()->false);
    }
}
