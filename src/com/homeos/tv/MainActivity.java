package com.homeos.tv;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.StatFs;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

public class MainActivity extends Activity implements HomeOSDaemonService.UiListener {
    private WebView webView;
    private AppManagerBridge localAppManager;
    private HomeStore localStore;
    private NetworkScanner localScanner;
    private TelemetryBridge localTelemetry;

    private boolean okLongPressHandled = false;
    private boolean appsDirtyOnResume = false;
    private long lastLongPressAtMs = 0;
    private final android.os.Handler keyHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable okLongPressTask = () -> {
        okLongPressHandled = true;
        lastLongPressAtMs = android.os.SystemClock.uptimeMillis();
        if (webView != null) {
            webView.evaluateJavascript("if(window.openAppMenu) window.openAppMenu();", null);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        );

        // Start 24/7 Foreground Daemon Service (:3850 Phone Remote + :3851 Alexa Bridge)
        Intent svc = new Intent(this, HomeOSDaemonService.class);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
            else startService(svc);
        } catch (Exception ignored) {}

        localAppManager = new AppManagerBridge(this);
        localStore = new HomeStore(this);
        localScanner = new NetworkScanner(this, localStore);
        localTelemetry = new TelemetryBridge(this);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#111317"));
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setOffscreenPreRaster(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new HomeOSBridge(), "HomeOSBridge");

        setContentView(webView);
        webView.loadUrl("file:///android_asset/home.html");
        webView.requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        HomeOSDaemonService.setUiListener(this);
        if (webView != null) {
            webView.requestFocus();
            if (appsDirtyOnResume) {
                appsDirtyOnResume = false;
                webView.evaluateJavascript("if(window.refreshHome) window.refreshHome(); if(window.refreshNowPlaying) window.refreshNowPlaying();", null);
            } else {
                webView.evaluateJavascript("if(window.onHomeResume) window.onHomeResume(); if(window.refreshNowPlaying) window.refreshNowPlaying();", null);
            }
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) {
            webView.evaluateJavascript("if(window.onHomePause) window.onHomePause();", null);
        }
        HomeOSDaemonService.setUiListener(null);
        super.onPause();
    }

    private AppManagerBridge appMgr() {
        HomeOSDaemonService d = HomeOSDaemonService.getInstance();
        return d != null ? d.getAppManager() : localAppManager;
    }

    private HomeStore store() {
        HomeOSDaemonService d = HomeOSDaemonService.getInstance();
        return d != null ? d.getStore() : localStore;
    }

    private NetworkScanner scanner() {
        HomeOSDaemonService d = HomeOSDaemonService.getInstance();
        return d != null ? d.getNetScanner() : localScanner;
    }

    private TelemetryBridge telemetry() {
        HomeOSDaemonService d = HomeOSDaemonService.getInstance();
        return d != null ? d.getTelemetry() : localTelemetry;
    }

    // --- UI LISTENER CALLBACKS FROM 24/7 DAEMON ---

    @Override
    public void onBoardChanged() {
        if (webView != null) webView.evaluateJavascript("if(window.refreshBoard) window.refreshBoard();", null);
    }

    @Override
    public void onAlert(String message, String from) {
        if (webView != null) {
            webView.evaluateJavascript("if(window.showFamilyAlert) window.showFamilyAlert("
                + JSONObject.quote(message) + "," + JSONObject.quote(from) + ");", null);
        }
    }

    @Override
    public void onLanScanResult(String json) {
        if (webView != null) webView.evaluateJavascript("if(window.onLanScanResult) window.onLanScanResult(" + json + ");", null);
    }

    @Override
    public void onOpenAmbient() {
        if (webView != null) webView.evaluateJavascript("if(window.openAmbientWall) window.openAmbientWall();", null);
    }

    @Override
    public void onSleepMode(boolean active) {
        if (webView != null) webView.evaluateJavascript("if(window.setBlackoutSleep) window.setBlackoutSleep(" + active + ");", null);
    }

    @Override
    public void onSleepTimerChanged(int remainingMin) {
        if (webView != null) webView.evaluateJavascript("if(window.onSleepTimerUpdate) window.onSleepTimerUpdate(" + remainingMin + ");", null);
    }

    @Override
    public void onMediaChanged(String json) {
        if (webView != null) webView.evaluateJavascript("if(window.onNowPlayingUpdate) window.onNowPlayingUpdate(" + json + ");", null);
    }

    @Override
    public void onTimersChanged(String json) {
        if (webView != null) webView.evaluateJavascript("if(window.onTimersUpdate) window.onTimersUpdate(" + json + ");", null);
    }

    @Override
    public void onTimerAlarm(String label) {
        if (webView != null) webView.evaluateJavascript("if(window.showTimerAlarmCard) window.showTimerAlarmCard(" + JSONObject.quote(label) + ");", null);
    }

    @Override
    public void onMorningBriefing() {
        if (webView != null) webView.evaluateJavascript("if(window.openMorningBriefing) window.openMorningBriefing();", null);
    }

    @Override
    public void onRemoteNavKey(String key) {
        if (webView == null) return;
        if ("Escape".equals(key)) {
            webView.evaluateJavascript("if(window.handleBack) window.handleBack();", null);
        } else {
            webView.evaluateJavascript("document.dispatchEvent(new KeyboardEvent('keydown',{key:" + JSONObject.quote(key) + ",bubbles:true,cancelable:true}));", null);
        }
    }

    @Override
    public void onOpenKaraokeStudio() {
        if (webView != null) webView.evaluateJavascript("if(window.openKaraokeStudioFromNative) window.openKaraokeStudioFromNative();", null);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        int action = event.getAction();

        if (action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_BACK) {
            webView.evaluateJavascript("if(window.handleBack) window.handleBack();", val -> {
                if ("\"exit\"".equals(val) && !appMgr().isDefaultHomeLauncher()) {
                    finish();
                }
            });
            return true;
        }

        if (action == KeyEvent.ACTION_DOWN && (code == KeyEvent.KEYCODE_INFO || code == KeyEvent.KEYCODE_BOOKMARK || code == KeyEvent.KEYCODE_MENU)) {
            webView.evaluateJavascript("if(window.openAppMenu) window.openAppMenu();", null);
            return true;
        }

        // Physical TV Remote: Source / Input button -> HomeOS Branded HDMI Source Switcher
        if (code == KeyEvent.KEYCODE_TV_INPUT) {
            if (action == KeyEvent.ACTION_DOWN) {
                webView.evaluateJavascript("if(window.toggleSourceOverlay) window.toggleSourceOverlay();", null);
            }
            return true;
        }

        // Physical TV Remote: Settings gear button -> HomeOS Control Center
        if (code == KeyEvent.KEYCODE_SETTINGS) {
            if (action == KeyEvent.ACTION_DOWN) {
                webView.evaluateJavascript("if(window.toggleControlCenterFromRemote) window.toggleControlCenterFromRemote();", null);
            }
            return true;
        }

        // Physical TV Remote: Volume Up / Down / Mute -> Native Audio + HomeOS Branded Volume HUD
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
            if (action == KeyEvent.ACTION_DOWN) {
                String volAct = code == KeyEvent.KEYCODE_VOLUME_UP ? "up"
                    : (code == KeyEvent.KEYCODE_VOLUME_DOWN ? "down" : "mute");
                String volJson = adjustVolumeQuiet(volAct);
                webView.evaluateJavascript("if(window.showVolumeHud) window.showVolumeHud(" + volJson + ");", null);
            }
            return true;
        }

        // Physical TV Remote: Live TV / Guide button -> TCL Live TV
        if (code == KeyEvent.KEYCODE_TV || code == KeyEvent.KEYCODE_GUIDE) {
            if (action == KeyEvent.ACTION_DOWN) {
                appMgr().switchTvInput("", false);
            }
            return true;
        }

        // Physical TV Remote: Media playback keys
        if (code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_NEXT || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS) {
            if (action == KeyEvent.ACTION_DOWN) {
                String mk = code == KeyEvent.KEYCODE_MEDIA_NEXT ? "next"
                    : (code == KeyEvent.KEYCODE_MEDIA_PREVIOUS ? "prev" : "playpause");
                HomeOSDaemonService d = HomeOSDaemonService.getInstance();
                if (d != null) d.dispatchMediaKey(mk);
                else HomeMediaListenerService.controlActiveMedia(MainActivity.this, mk);
                webView.postDelayed(() -> webView.evaluateJavascript("if(window.refreshNowPlaying) window.refreshNowPlaying();", null), 250);
            }
            return true;
        }

        // Physical TV Remote: Dedicated App Shortcut Buttons (YouTube, Prime Video, Netflix, WeTV, TCL Channel, iQIYI)
        if (handlePhysicalRemoteAppKey(event)) {
            return true;
        }

        // Physical TV Remote: Color shortcut buttons (Red=Ambient, Green=Sources, Yellow=Control)
        if (action == KeyEvent.ACTION_DOWN) {
            if (code == KeyEvent.KEYCODE_PROG_RED) {
                webView.evaluateJavascript("if(window.openAmbient) window.openAmbient();", null);
                return true;
            } else if (code == KeyEvent.KEYCODE_PROG_GREEN) {
                webView.evaluateJavascript("if(window.toggleSourceOverlay) window.toggleSourceOverlay();", null);
                return true;
            } else if (code == KeyEvent.KEYCODE_PROG_YELLOW) {
                webView.evaluateJavascript("if(window.toggleControlCenterFromRemote) window.toggleControlCenterFromRemote();", null);
                return true;
            }
        }

        // Proper Short-Press vs Long-Press OK (never launches app on hold or release bounce!)
        if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
            long nowMs = android.os.SystemClock.uptimeMillis();
            if (nowMs - lastLongPressAtMs < 380) {
                return true; // Absorb release/bounce right after long-press opened the options sheet
            }
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    okLongPressHandled = false;
                    keyHandler.removeCallbacks(okLongPressTask);
                    keyHandler.postDelayed(okLongPressTask, 450);
                }
                return true;
            } else if (action == KeyEvent.ACTION_UP) {
                keyHandler.removeCallbacks(okLongPressTask);
                if (!okLongPressHandled && webView != null) {
                    webView.evaluateJavascript("if(window.handleShortOk) window.handleShortOk();", null);
                }
                okLongPressHandled = false;
                return true;
            }
            return true;
        }

        return super.dispatchKeyEvent(event);
    }

    /**
     * Handles physical TCL remote dedicated app buttons (YouTube, Prime Video, Netflix,
     * WeTV, TCL Channel, iQIYI) using both TCL's vendor keycode names and exact Linux
     * hardware scan codes from /system/usr/keylayout/{IR_rca,mtkinp,Generic}.kl.
     */
    private boolean handlePhysicalRemoteAppKey(KeyEvent event) {
        int code = event.getKeyCode();
        int scan = event.getScanCode();
        int action = event.getAction();
        String keyName = KeyEvent.keyCodeToString(code);
        if (keyName == null) keyName = "";
        String upper = keyName.toUpperCase(java.util.Locale.US);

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
        } else if (upper.contains("TCL_SET") || upper.contains("TCL_QUICK_MENU") || upper.contains("TCL_DASHBOARD")
                || scan == 561 || scan == 233 || scan == 456 || scan == 227 || scan == 204) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && webView != null) {
                webView.evaluateJavascript("if(window.toggleControlCenterFromRemote) window.toggleControlCenterFromRemote();", null);
            }
            return true;
        }

        if (targetPkg != null) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                android.util.Log.i("HomeOSKey", "Launching " + appLabel + " (code=" + code + " " + keyName + " scan=" + scan + ")");
                boolean ok = appMgr().launchApp(targetPkg);
                if (!ok && fallbackPkg != null) ok = appMgr().launchApp(fallbackPkg);
                if (webView != null) {
                    String msg = ok ? ("Opening " + appLabel) : (appLabel + " not installed");
                    webView.evaluateJavascript("if(window.showToast) window.showToast('" + msg + "');", null);
                }
            }
            return true;
        }

        // Log any unknown/vendor remote key on ACTION_DOWN so we can map rare remote variants instantly
        if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && code > 250) {
            android.util.Log.d("HomeOSKey", "Unhandled vendor key: code=" + code + " name=" + keyName + " scan=" + scan);
        }
        return false;
    }

    /** Adjusts real TV volume without showing stock Android's grey bar so HomeOS's branded HUD shines */
    private String adjustVolumeQuiet(String action) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                if ("up".equals(action)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0);
                } else if ("down".equals(action)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0);
                } else if ("mute".equals(action)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0);
                }
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                int pct = Math.round((cur * 100f) / max);
                boolean muted = am.isStreamMute(AudioManager.STREAM_MUSIC) || cur == 0;
                return "{\"percent\":" + pct + ",\"muted\":" + muted + "}";
            }
        } catch (Exception ignored) {}
        return "{\"percent\":0,\"muted\":false}";
    }

    private String getQuickStatsJson() {
        long freeRam = 0, totalRam = 2048;
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            if (am != null) {
                am.getMemoryInfo(mi);
                freeRam = mi.availMem / (1024L * 1024L);
                totalRam = mi.totalMem / (1024L * 1024L);
            }
        } catch (Exception ignored) {}

        double freeGb = 0.0;
        try {
            StatFs sf = new StatFs(Environment.getDataDirectory().getPath());
            freeGb = (sf.getAvailableBlocksLong() * sf.getBlockSizeLong()) / (1024.0 * 1024.0 * 1024.0);
        } catch (Exception ignored) {}

        HomeOSDaemonService d = HomeOSDaemonService.getInstance();
        String ip = HomeServer.getLocalIpAddress();
        String wifiJson = scanner().getWifiStatusObject().toString();
        String dns = telemetry().getPrivateDnsStatus();
        boolean srv = d == null || d.isServerRunning();
        boolean alexa = d != null && d.isAlexaRunning();
        int alexaCount = d != null ? d.getAlexaDeviceCount() : 8;
        String alexaLabel = d != null ? d.getAlexaGlanceLabel() : "Standby";
        int sleepMin = d != null ? d.getSleepTimerRemainingMin() : 0;

        return "{\"freeRamMb\":" + freeRam + ",\"totalRamMb\":" + totalRam
            + ",\"freeStorageGb\":" + String.format(java.util.Locale.US, "%.1f", freeGb)
            + ",\"tvIp\":\"" + ip + "\",\"port\":" + HomeServer.PORT
            + ",\"serverRunning\":" + srv
            + ",\"alexaRunning\":" + alexa + ",\"alexaCount\":" + alexaCount
            + ",\"alexaLabel\":\"" + alexaLabel.replace("\"", "") + "\""
            + ",\"sleepTimerMin\":" + sleepMin
            + ",\"accent\":\"" + store().getAccent() + "\""
            + ",\"privateDns\":\"" + dns + "\""
            + ",\"wifi\":" + wifiJson + "}";
    }

    public class HomeOSBridge {
        @JavascriptInterface public String getAppsJson() { return appMgr().getInstalledAppsJson(); }
        @JavascriptInterface public void launchApp(String pkg) {
            runOnUiThread(() -> {
                if (!appMgr().launchApp(pkg)) Toast.makeText(MainActivity.this, "Unable to open app", Toast.LENGTH_SHORT).show();
            });
        }
        @JavascriptInterface public boolean toggleFavorite(String pkg) { return appMgr().toggleFavorite(pkg); }
        @JavascriptInterface public boolean toggleHidden(String pkg) { return appMgr().toggleHidden(pkg); }
        @JavascriptInterface public int unhideAllApps() { return appMgr().unhideAllApps(); }
        @JavascriptInterface public void openAppInfo(String pkg) { runOnUiThread(() -> appMgr().openAppDetails(pkg)); }
        @JavascriptInterface public void uninstallApp(String pkg) {
            appsDirtyOnResume = true;
            runOnUiThread(() -> appMgr().uninstallApp(pkg));
        }
        @JavascriptInterface public void openSettings() { runOnUiThread(() -> appMgr().openSystemSettings()); }
        @JavascriptInterface public String getQuickStats() { return getQuickStatsJson(); }
        @JavascriptInterface public String getBoardJson() { return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT); }
        @JavascriptInterface public String toggleGrocery(String id) {
            store().toggleGrocery(id);
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String clearDoneGroceries() {
            store().clearDoneGroceries();
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String deleteGrocery(String id) {
            store().deleteGrocery(id);
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String deleteNote(String id) {
            store().deleteNote(id);
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String deleteCountdown(String id) {
            store().deleteCountdown(id);
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String toggleBillPaid(String id) {
            store().toggleBillPaid(id);
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String deleteBill(String id) {
            store().deleteBill(id);
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String deleteWatchlistItem(String id) {
            store().deleteWatchlistItem(id);
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String gameAction(String json) {
            try {
                store().handleGameAction(new org.json.JSONObject(json));
            } catch (Exception ignored) {}
            return store().getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
        }
        @JavascriptInterface public String setAccent(String accent) { return store().setAccent(accent); }
        @JavascriptInterface public String getTelemetrySample() { return telemetry().getTelemetrySampleJson(); }
        @JavascriptInterface public String getDroppedFilesJson() { return telemetry().listDroppedFilesJson(); }
        @JavascriptInterface public String getNowPlayingJson() {
            HomeOSDaemonService d = HomeOSDaemonService.getInstance();
            return d != null ? d.getUnifiedNowPlayingJson() : HomeMediaListenerService.getNowPlayingJson(MainActivity.this);
        }
        @JavascriptInterface public void mediaControl(String action) {
            HomeOSDaemonService d = HomeOSDaemonService.getInstance();
            if (d != null) d.dispatchMediaKey(action);
            else HomeMediaListenerService.controlActiveMedia(MainActivity.this, action);
            runOnUiThread(() -> {
                if (webView != null) webView.postDelayed(() -> webView.evaluateJavascript("if(window.refreshNowPlaying) window.refreshNowPlaying();", null), 250);
            });
        }
        @JavascriptInterface public void openNowPlayingApp() {
            String pkg = HomeMediaListenerService.getActiveMediaPackage(MainActivity.this);
            if (pkg != null && !pkg.isEmpty()) {
                runOnUiThread(() -> appMgr().launchApp(pkg));
            }
        }

        @JavascriptInterface public void runRoutine(String name) {
            HomeOSDaemonService d = HomeOSDaemonService.getInstance();
            if (d != null) d.runRoutine(name);
        }
        @JavascriptInterface public String controlVolume(String action) {
            return adjustVolumeQuiet(action);
        }
        @JavascriptInterface public String getTvInputsJson() { return appMgr().getTvInputsJson(); }
        @JavascriptInterface public void switchTvInput(String inputId, boolean isPassthrough) {
            runOnUiThread(() -> appMgr().switchTvInput(inputId, isPassthrough));
        }
        @JavascriptInterface public String setSleepTimer(int minutes) {
            HomeOSDaemonService d = HomeOSDaemonService.getInstance();
            return d != null ? d.setSleepTimer(minutes) : "{\"minutes\":0}";
        }
        @JavascriptInterface public String getTimersJson() {
            HomeOSDaemonService d = HomeOSDaemonService.getInstance();
            return d != null ? d.getNamedTimersJson() : "[]";
        }
        @JavascriptInterface public String cancelTimer(String id) {
            HomeOSDaemonService d = HomeOSDaemonService.getInstance();
            return d != null ? d.cancelNamedTimer(id) : "[]";
        }
        @JavascriptInterface public void openUrlOnTv(String url) {
            runOnUiThread(() -> appMgr().openUrlOnTv(url));
        }
        @JavascriptInterface public void openTrailer(String title) {
            runOnUiThread(() -> appMgr().openTrailerInNativeApp(title));
        }

        @JavascriptInterface public void boostMemory() {
            new Thread(() -> {
                HomeOSDaemonService d = HomeOSDaemonService.getInstance();
                String res = d != null ? d.boostMemorySync() : "{\"freedMb\":0,\"freeRamMb\":0,\"totalRamMb\":2048}";
                runOnUiThread(() -> {
                    if (webView != null) webView.evaluateJavascript("if(window.onBoostResult) window.onBoostResult(" + res + ");", null);
                });
            }, "HomeOS-Boost").start();
        }

        @JavascriptInterface public void runSpeedTest() {
            telemetry().runDownloadSpeedTestAsync(json -> runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript("if(window.onSpeedTestResult) window.onSpeedTestResult(" + json + ");", null);
            }));
        }

        @JavascriptInterface public void runPingTest() {
            scanner().runPingTestAsync(json -> runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript("if(window.onPingResult) window.onPingResult(" + json + ");", null);
            }));
        }

        @JavascriptInterface public void scanLanDevices() {
            scanner().scanLanAsync(json -> runOnUiThread(() -> {
                if (webView != null) webView.evaluateJavascript("if(window.onLanScanResult) window.onLanScanResult(" + json + ");", null);
            }));
        }

        @JavascriptInterface public void runFullSpeedTest() {
            new Thread(() -> {
                HomeOSDaemonService d = HomeOSDaemonService.getInstance();
                String res = d != null ? d.runWifiSpeedTestSync() : "{\"ok\":false}";
                runOnUiThread(() -> {
                    if (webView != null) webView.evaluateJavascript("if(window.onFullSpeedTestResult) window.onFullSpeedTestResult(" + res + ");", null);
                });
            }, "HomeOS-SpeedTest").start();
        }

        @JavascriptInterface public String karaokeAction(String json) {
            try {
                HomeOSDaemonService d = HomeOSDaemonService.getInstance();
                if (d != null) return d.handleKaraokeAction(new JSONObject(json));
            } catch (Exception ignored) {}
            return "{\"ok\":false}";
        }

        @JavascriptInterface public String setAmbientWidget(String mode) {
            String m = store().setAmbientWidgetMode(mode);
            HomeOSDaemonService d = HomeOSDaemonService.getInstance();
            if (d != null) d.notifyBoardChanged();
            return m;
        }

        @JavascriptInterface public String getScreenTimeJson() {
            return RemoteKeyAccessibilityService.getScreenTimeSnapshot().toString();
        }

        @JavascriptInterface public void exitApp() {
            runOnUiThread(() -> {
                if (appMgr().isDefaultHomeLauncher()) appMgr().openStockGoogleTv();
                else finish();
            });
        }
    }
}
