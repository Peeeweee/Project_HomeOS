package com.homeos.tv;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lightweight global hardware-key interceptor so physical TCL remote app buttons
 * (YouTube, Prime Video, Netflix, WeTV, TCL Channel, iQIYI) work from ANY app
 * (even while inside Netflix, YouTube, Brave, or stacked apps).
 *
 * Inspects zero screen content (canRetrieveWindowContent="false") and uses ~0% CPU.
 */
public class RemoteKeyAccessibilityService extends AccessibilityService {
    private static final String TAG = "HomeOSGlobalKey";
    private static volatile RemoteKeyAccessibilityService instance;
    private static volatile String activePkg = "com.homeos.tv";
    private static volatile String activeLabel = "HomeOS";
    private static volatile long activeSinceMs = System.currentTimeMillis();
    private static volatile String trackedDay = "";
    private static final ConcurrentHashMap<String, Long> dailySec = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, String> labelCache = new ConcurrentHashMap<>();

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) return;
        String pkg = pkgCs.toString();
        if (pkg.isEmpty() || "android".equals(pkg) || "com.android.systemui".equals(pkg)) return;

        long now = System.currentTimeMillis();
        String today = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date(now));
        if (!today.equals(trackedDay)) {
            dailySec.clear();
            trackedDay = today;
        }
        if (!pkg.equals(activePkg)) {
            long elapsedSec = Math.max(0, Math.min(7200, (now - activeSinceMs) / 1000L));
            if (elapsedSec > 0 && activePkg != null && !activePkg.isEmpty()) {
                Long prev = dailySec.get(activePkg);
                dailySec.put(activePkg, (prev != null ? prev : 0L) + elapsedSec);
            }
            activePkg = pkg;
            activeLabel = resolveAppLabel(pkg);
            activeSinceMs = now;
        }
    }

    private String resolveAppLabel(String pkg) {
        if ("com.homeos.tv".equals(pkg)) return "HomeOS";
        String cached = labelCache.get(pkg);
        if (cached != null) return cached;
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence l = pm.getApplicationLabel(ai);
            String name = l != null ? l.toString() : pkg;
            labelCache.put(pkg, name);
            return name;
        } catch (Exception e) {
            return pkg;
        }
    }

    public static boolean triggerGlobalAction(int action) {
        RemoteKeyAccessibilityService svc = instance;
        if (svc == null) return false;
        try { return svc.performGlobalAction(action); } catch (Exception e) { return false; }
    }

    public static JSONObject getScreenTimeSnapshot() {
        JSONObject out = new JSONObject();
        try {
            long now = System.currentTimeMillis();
            long curSec = Math.max(0, (now - activeSinceMs) / 1000L);
            out.put("activePkg", activePkg);
            out.put("activeLabel", activeLabel);
            out.put("activeMinutes", curSec / 60L);

            List<JSONObject> rows = new ArrayList<>();
            long totalSec = 0;
            for (Map.Entry<String, Long> e : dailySec.entrySet()) {
                String p = e.getKey();
                long sec = e.getValue() + (p.equals(activePkg) ? curSec : 0L);
                if (sec < 30 || "com.homeos.tv".equals(p)) continue;
                totalSec += sec;
                JSONObject r = new JSONObject();
                r.put("pkg", p);
                r.put("name", labelCache.getOrDefault(p, p));
                r.put("minutes", Math.max(1, Math.round(sec / 60.0)));
                rows.add(r);
            }
            if (!dailySec.containsKey(activePkg) && !"com.homeos.tv".equals(activePkg) && curSec >= 10) {
                totalSec += curSec;
                JSONObject r = new JSONObject();
                r.put("pkg", activePkg);
                r.put("name", activeLabel);
                r.put("minutes", Math.max(1, Math.round(curSec / 60.0)));
                rows.add(r);
            }
            rows.sort((a, b) -> Integer.compare(b.optInt("minutes", 0), a.optInt("minutes", 0)));
            JSONArray arr = new JSONArray();
            for (int i = 0; i < rows.size() && i < 8; i++) arr.put(rows.get(i));
            out.put("totalMinutesToday", Math.round(totalSec / 60.0));
            out.put("apps", arr);
        } catch (Exception ignored) {}
        return out;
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
