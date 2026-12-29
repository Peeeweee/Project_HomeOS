package com.homeos.tv;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import java.util.Locale;

/**
 * Lightweight global hardware-key interceptor so physical TCL remote app buttons
 * (YouTube, Prime Video, Netflix, WeTV, TCL Channel, iQIYI) work from ANY app
 * (even while inside Netflix, YouTube, Brave, or stacked apps).
 *
 * Inspects zero screen content (canRetrieveWindowContent="false") and uses ~0% CPU.
 */
public class RemoteKeyAccessibilityService extends AccessibilityService {
    private static final String TAG = "HomeOSGlobalKey";

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Intentionally unused — only hardware key events are handled.
    }

    @Override
    public void onInterrupt() {
        // Nothing to clean up.
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (event == null) return false;
        int code = event.getKeyCode();
        int scan = event.getScanCode();
        int action = event.getAction();
        String keyName = KeyEvent.keyCodeToString(code);
        if (keyName == null) keyName = "";
        String upper = keyName.toUpperCase(Locale.US);

        String targetPkg = null;
        String fallbackPkg = null;
        String appLabel = null;

        if (upper.contains("YOUTUBE") || scan == 569 || scan == 245) {
            targetPkg = "com.google.android.youtube.tv";
            appLabel = "YouTube";
        } else if (upper.contains("PRIME") || upper.contains("AMAZON") || scan == 752) {
            targetPkg = "com.amazon.amazonvideo.livingroom";
            appLabel = "Prime Video";
        } else if (upper.contains("NETFLIX") || scan == 758 || scan == 242 || scan == 761) {
            targetPkg = "com.netflix.ninja";
            appLabel = "Netflix";
        } else if (upper.contains("WETV") || scan == 747) {
            targetPkg = "com.tencent.qqlivei18n";
            appLabel = "WeTV";
        } else if (upper.contains("TVPLUS") || upper.contains("GALAVIEW") || upper.contains("TCL_CHANNEL")
                || scan == 650 || scan == 655) {
            targetPkg = "com.tcl.waterfall.overseas";
            fallbackPkg = "com.tcl.channelplus";
            appLabel = "TCL Channel";
        } else if (upper.contains("IQIYI") || scan == 759) {
            targetPkg = "com.iqiyi.i18n.tv";
            appLabel = "iQIYI";
        } else if (upper.contains("DISNEY") || scan == 762) {
            targetPkg = "com.disneyplus.ph";
            appLabel = "Disney+";
        } else if (upper.contains("APPLETV") || scan == 652) {
            targetPkg = "com.apple.atve.androidtv.appletv";
            appLabel = "Apple TV";
        }

        if (targetPkg != null) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                Log.i(TAG, "Global remote button -> " + appLabel + " (code=" + code + " " + keyName + " scan=" + scan + ")");
                if (!launchGlobal(targetPkg) && fallbackPkg != null) {
                    launchGlobal(fallbackPkg);
                }
            }
            return true; // Consume key so foreground app (Netflix/etc.) doesn't swallow or react weirdly
        }

        return false;
    }

    private boolean launchGlobal(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (i == null) i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startActivity(i);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "Failed to launch " + pkg + ": " + e.getMessage());
            return false;
        }
    }
}
