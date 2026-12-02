package com.acm.remote;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

public class RelayUpdateReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent != null ? intent.getAction() : "";
        Log.i("RelayUpdateReceiver", "onReceive: " + action);
        try {
            Intent si = new Intent(context, RelayBridgeService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(si);
            } else {
                context.startService(si);
            }
        } catch (Exception e) {
            Log.e("RelayUpdateReceiver", "Start eroare: " + e.getMessage());
        }
    }
}
