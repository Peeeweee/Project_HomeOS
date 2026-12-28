package com.homeos.tv;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Automatically starts the 24/7 HomeOSDaemonService (:3850 Phone Remote + :3851 Alexa Bridge)
 * whenever the TCL TV boots or wakes from Quick Start.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String act = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(act) || "android.intent.action.QUICKBOOT_POWERON".equals(act)) {
            Intent svc = new Intent(context, HomeOSDaemonService.class);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svc);
                } else {
                    context.startService(svc);
                }
            } catch (Exception ignored) {}
        }
    }
}
