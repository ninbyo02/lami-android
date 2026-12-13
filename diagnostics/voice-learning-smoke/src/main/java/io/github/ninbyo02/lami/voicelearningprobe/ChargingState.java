package io.github.ninbyo02.lami.voicelearningprobe;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;

/** Use the current battery broadcast consistently with WorkManager's charging tracker. */
final class ChargingState {
    static boolean fromBatteryStatus(int status,int plugged) {
        return plugged>0 && (status==BatteryManager.BATTERY_STATUS_CHARGING || status==BatteryManager.BATTERY_STATUS_FULL);
    }
    static boolean isCharging(Context context) {
        Intent battery=context.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        return battery!=null && fromBatteryStatus(battery.getIntExtra(BatteryManager.EXTRA_STATUS,-1),
            battery.getIntExtra(BatteryManager.EXTRA_PLUGGED,-1));
    }
}
