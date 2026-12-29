package com.homeos.tv;

import android.app.ActivityManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 24/7 Always-On Foreground Service for HomeOS TV v4.0.
 * Keeps :3850 Phone Companion and :3851 Local Alexa Bridge alive even while
 * watching Netflix/YouTube or in TCL Networked Standby, and powers TV-wide
 * Family Alert overlays, Living-Room Routines, Sleep Timer, and Wake/Sleep TV.
 */
public class HomeOSDaemonService extends Service {
    private static final String CHANNEL_ID = "homeos_daemon_v4";
    private static final int NOTIF_ID = 3850;

    public interface UiListener {
        void onBoardChanged();
        void onAlert(String message, String from);
        void onLanScanResult(String json);
        void onOpenAmbient();
        void onSleepMode(boolean active);
        void onSleepTimerChanged(int remainingMin);
        void onMediaChanged(String json);
        void onTimersChanged(String json);
        void onTimerAlarm(String label);
    }

    private static volatile HomeOSDaemonService instance;
    private static volatile UiListener uiListener;

    public static HomeOSDaemonService getInstance() { return instance; }
    public static void setUiListener(UiListener l) { uiListener = l; }

    private Handler mainHandler;
    private HomeStore store;
    private AppManagerBridge appManager;
    private NetworkScanner netScanner;
    private TelemetryBridge telemetry;
    private HomeServer homeServer;
    private AlexaBridgeService alexaBridge;
    private SinricProClient sinricClient;
    private DavaoWatchMonitor watchMonitor;
    private SpotifySyncClient spotifySync;

    private View activeOverlayView;
    private Runnable hideOverlayRunnable;
    private Runnable sleepTimerRunnable;
    private long sleepTimerEndMs = 0;

    private static class NamedTimer {
        final String id;
        final String label;
        final long endMs;
        final int totalSec;
        final Runnable task;
        NamedTimer(String id, String label, long endMs, int totalSec, Runnable task) {
            this.id = id; this.label = label; this.endMs = endMs; this.totalSec = totalSec; this.task = task;
        }
    }
    private final Map<String, NamedTimer> namedTimers = new ConcurrentHashMap<>();

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        mainHandler = new Handler(Looper.getMainLooper());

        startForegroundNotification();

        store = new HomeStore(this);
        appManager = new AppManagerBridge(this);
        netScanner = new NetworkScanner(this, store);
        telemetry = new TelemetryBridge(this);

        homeServer = new HomeServer(this, store, new HomeServer.TvActions() {
            @Override public void onBoardChanged() { notifyBoardChanged(); }
            @Override public void onAlert(String message, String from) { triggerAlert(message, from); }
            @Override public void onLaunchApp(String pkg) { mainHandler.post(() -> appManager.launchApp(pkg)); }
            @Override public void onOpenUrl(String url) {
                store.recordCastHistory(url);
                notifyBoardChanged();
                mainHandler.post(() -> appManager.openUrlOnTv(url));
            }
            @Override public String onVolume(String action) { return handleVolume(action); }
            @Override public String getLightweightAppsJson() { return appManager.getLightweightAppsJson(); }
            @Override public String getLanDevicesJson() { return netScanner.getLastScanJson(); }
            @Override public void triggerLanRescan() { scanLan(); }
            @Override public boolean onSaveDroppedFile(String fileName, InputStream in, long contentLength) {
                boolean ok = telemetry.saveDroppedStream(fileName, in, contentLength);
                if (ok) triggerAlert("File received: " + telemetry.sanitizeFileName(fileName), "Dropzone");
                return ok;
            }
            @Override public String getDroppedFilesJson() { return telemetry.listDroppedFilesJson(); }
            @Override public boolean onDeleteDroppedFile(String fileName) { return telemetry.deleteDroppedFile(fileName); }
            @Override public void onMediaKey(String key) { dispatchMediaKey(key); }
            @Override public void onPower(String action) { handlePower(action); }
            @Override public void onRoutine(String name) { runRoutine(name); }
            @Override public String onSleepTimer(int minutes) { return setSleepTimer(minutes); }
            @Override public String onExportBackup() { return exportFullBackupJson(); }
            @Override public boolean onImportBackup(JSONObject data) { return importFullBackupJson(data); }
            @Override public String getAlexaConfigJson() { return buildAlexaConfigJson(); }
            @Override public String onSaveAlexaConfig(JSONObject data) { return saveAndReconnectSinric(data); }
            @Override public String getNowPlayingJson() { return getUnifiedNowPlayingJson(); }
            @Override public String getSpotifyConfigJson() {
                return spotifySync != null ? spotifySync.getConfigStatusJson().toString() : "{}";
            }
            @Override public String onSpotifyExchange(JSONObject data) {
                if (spotifySync == null || data == null) return "{}";
                return spotifySync.exchangePkceCode(
                    data.optString("clientId", ""),
                    data.optString("code", ""),
                    data.optString("codeVerifier", ""),
                    data.optString("redirectUri", "")
                ).toString();
            }
            @Override public String onSpotifyDisconnect() {
                if (spotifySync != null) spotifySync.disconnect();
                return spotifySync != null ? spotifySync.getConfigStatusJson().toString() : "{}";
            }
            @Override public String getTimersJson() { return getNamedTimersJson(); }
            @Override public String onAddTimer(String label, int seconds) { return addNamedTimerSeconds(label, seconds); }
            @Override public String onDeleteTimer(String id) { return cancelNamedTimer(id); }
            @Override public String getWatchConfigJson() {
                return watchMonitor != null ? watchMonitor.getStatusJson().toString() : "{}";
            }
            @Override public String onSaveWatchConfig(JSONObject data) {
                if (watchMonitor != null && data != null) {
                    watchMonitor.setConfig(
                        data.optBoolean("quakeOn", watchMonitor.isQuakeWatchOn()),
                        data.optBoolean("rainOn", watchMonitor.isRainWatchOn()));
                    watchMonitor.pollNowAsync();
                    return watchMonitor.getStatusJson().toString();
                }
                return "{}";
            }
            @Override public void onTestWatchAlert() {
                triggerAlert("Davao Smart Watch active: Quake M5.0+ & Heavy Rain alerts linked to TV + Echo Dot!", "Davao Watch");
            }
        });
        homeServer.start();

        watchMonitor = new DavaoWatchMonitor(this, (msg, src) -> triggerAlert(msg, src));
        watchMonitor.start();

        alexaBridge = new AlexaBridgeService(this, this::handleAlexaCommand);
        alexaBridge.start();

        sinricClient = new SinricProClient(new SinricProClient.Handler() {
            @Override public void onPower(String deviceId, boolean on) { handleSinricPower(deviceId, on); }
            @Override public void onSetVolume(String deviceId, int volume) { handleVolume("set:" + volume); }
            @Override public void onAdjustVolume(String deviceId, int delta) { handleVolume("adjust:" + delta); }
            @Override public void onSetMute(String deviceId, boolean mute) { handleVolume(mute ? "mute:true" : "mute:false"); }
            @Override public void onMediaControl(String deviceId, String control) { handleSinricMedia(control); }
            @Override public void onSelectInput(String deviceId, String input) { handleSinricInput(input); }
        });
        applySavedSinricConfig();

        spotifySync = new SpotifySyncClient(this, json -> {
            UiListener l = uiListener;
            if (l != null) {
                String unified = getUnifiedNowPlayingJson();
                mainHandler.post(() -> l.onMediaChanged(unified));
            }
        });
        spotifySync.start();

        HomeMediaListenerService.setUpdateListener(json -> {
            UiListener l = uiListener;
            if (l != null) {
                String unified = mergeNowPlaying(json);
                mainHandler.post(() -> l.onMediaChanged(unified));
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        if (homeServer != null) homeServer.stop();
        if (alexaBridge != null) alexaBridge.stop();
        if (sinricClient != null) sinricClient.stop();
        if (watchMonitor != null) watchMonitor.stop();
        if (spotifySync != null) spotifySync.stop();
        removeOverlay();
        instance = null;
        super.onDestroy();
    }

    private void startForegroundNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, "HomeOS TV Remote & Alexa", NotificationManager.IMPORTANCE_MIN);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
            Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("HomeOS TV Active")
                .setContentText("Phone Remote :3850 & Alexa Bridge :3851")
                .setSmallIcon(android.R.drawable.ic_menu_compass)
                .build();
            startForeground(NOTIF_ID, notif);
        }
    }

    // --- ACCESSORS FOR MAINACTIVITY ---

    public HomeStore getStore() { return store; }
    public AppManagerBridge getAppManager() { return appManager; }
    public NetworkScanner getNetScanner() { return netScanner; }
    public TelemetryBridge getTelemetry() { return telemetry; }
    public boolean isServerRunning() { return homeServer != null && homeServer.isRunning(); }
    public boolean isAlexaRunning() {
        return (sinricClient != null && sinricClient.isConnected()) || (alexaBridge != null && alexaBridge.isRunning());
    }
    public int getAlexaDeviceCount() { return alexaBridge != null ? alexaBridge.getDeviceCount() : 0; }
    public String getAlexaGlanceLabel() {
        if (sinricClient != null && sinricClient.isConfigured()) {
            return sinricClient.isConnected() ? "Sinric Live" : "Connecting...";
        }
        return (alexaBridge != null && alexaBridge.isRunning()) ? (alexaBridge.getDeviceCount() + " local") : "Standby";
    }
    public int getSleepTimerRemainingMin() {
        if (sleepTimerEndMs <= System.currentTimeMillis()) return 0;
        return (int) Math.max(1, Math.ceil((sleepTimerEndMs - System.currentTimeMillis()) / 60000.0));
    }

    private void notifyBoardChanged() {
        UiListener l = uiListener;
        if (l != null) mainHandler.post(l::onBoardChanged);
    }

    public void scanLan() {
        netScanner.scanLanAsync(json -> {
            UiListener l = uiListener;
            if (l != null) mainHandler.post(() -> l.onLanScanResult(json));
        });
    }

    // --- TV POWER (WAKE / SLEEP) ---

    @SuppressWarnings("deprecation")
    public void handlePower(String action) {
        mainHandler.post(() -> {
            if ("wake".equals(action)) {
                try {
                    PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                    if (pm != null) {
                        PowerManager.WakeLock wl = pm.newWakeLock(
                            PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE,
                            "HomeOS:WakeTV");
                        wl.acquire(4000);
                    }
                } catch (Exception ignored) {}
                bringHomeOSToFront();
                UiListener l = uiListener;
                if (l != null) l.onSleepMode(false);
                triggerAlert("TV Awakened", "Remote");
            } else if ("sleep".equals(action)) {
                bringHomeOSToFront();
                mainHandler.postDelayed(() -> {
                    UiListener l = uiListener;
                    if (l != null) l.onSleepMode(true);
                }, 250);
            } else if ("home".equals(action)) {
                bringHomeOSToFront();
            }
        });
    }

    private void bringHomeOSToFront() {
        try {
            Intent i = new Intent(this, MainActivity.class);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            startActivity(i);
        } catch (Exception ignored) {}
    }

    // --- GLOBAL VOLUME & MEDIA KEYS ---

    public String handleVolume(String action) {
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                if ("up".equals(action)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI);
                } else if ("down".equals(action)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI);
                } else if ("mute".equals(action)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, AudioManager.FLAG_SHOW_UI);
                } else if ("mute:true".equals(action)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI);
                } else if ("mute:false".equals(action)) {
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI);
                } else if (action != null && action.startsWith("adjust:")) {
                    int delta = Integer.parseInt(action.substring(7));
                    int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    int curPct = Math.round((am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f) / max);
                    int nextPct = Math.min(100, Math.max(0, curPct + delta));
                    int target = Math.round((nextPct / 100f) * max);
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
                } else if (action != null && action.startsWith("set:")) {
                    int pct = Math.min(100, Math.max(0, Integer.parseInt(action.substring(4))));
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int target = Math.round((pct / 100f) * max);
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI);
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

    private String mergeNowPlaying(String localJson) {
        boolean localPlaying = localJson != null && localJson.contains("\"playing\":true");
        if (localPlaying) {
            // Enrich local TV Spotify/music playback with official Spotify Artist Press Photo!
            if (spotifySync != null && !localJson.contains("\"artistArt\"")) {
                try {
                    JSONObject obj = new JSONObject(localJson);
                    String artist = obj.optString("artist", "");
                    String aArt = spotifySync.getArtistPhotoForName(artist);
                    if (aArt != null && !aArt.isEmpty()) {
                        obj.put("artistArt", aArt);
                        return obj.toString();
                    }
                } catch (Exception ignored) {}
            }
            return localJson;
        }
        if (spotifySync != null && spotifySync.isTrackActive()) {
            return spotifySync.getNowPlayingJson();
        }
        return localJson != null ? localJson : "{\"active\":false}";
    }

    public String getUnifiedNowPlayingJson() {
        return mergeNowPlaying(HomeMediaListenerService.getNowPlayingJson(this));
    }

    public void dispatchMediaKey(String key) {
        String localJson = HomeMediaListenerService.getNowPlayingJson(this);
        boolean localPlaying = localJson != null && localJson.contains("\"playing\":true");
        if (!localPlaying && spotifySync != null && spotifySync.isTrackActive()) {
            if (spotifySync.sendMediaControl(key)) return;
        }
        if (HomeMediaListenerService.controlActiveMedia(this, key)) {
            return;
        }
        int code = -1;
        if ("playpause".equals(key)) code = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        else if ("next".equals(key)) code = KeyEvent.KEYCODE_MEDIA_NEXT;
        else if ("prev".equals(key)) code = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
        if (code < 0) return;
        try {
            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
                am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
            }
        } catch (Exception ignored) {}
    }

    // --- ALEXA ECHO DOT VOICE HANDLER ---

    private void handleAlexaCommand(int deviceId, boolean on, int pct) {
        switch (deviceId) {
            case 1: // TV Volume
                if (pct >= 0) handleVolume("set:" + pct);
                else handleVolume(on ? "up" : "mute");
                break;
            case 2: // Netflix
                if (on) mainHandler.post(() -> appManager.launchApp("com.netflix.ninja"));
                break;
            case 3: // YouTube
                if (on) mainHandler.post(() -> appManager.launchApp("com.google.android.youtube.tv"));
                break;
            case 4: // Brave
                if (on) mainHandler.post(() -> appManager.launchApp("com.bravetv.apple"));
                break;
            case 5: // Spotify
                if (on) mainHandler.post(() -> appManager.launchApp("com.spotify.tv.android"));
                break;
            case 6: // Ambient Wall
                if (on) {
                    bringHomeOSToFront();
                    mainHandler.postDelayed(() -> {
                        UiListener l = uiListener;
                        if (l != null) l.onOpenAmbient();
                    }, 300);
                } else {
                    handlePower("sleep");
                }
                break;
            case 7: // Movie Night
                if (on) runRoutine("movie");
                break;
            case 8: // Bedtime
                if (on) runRoutine("bedtime");
                break;
        }
    }

    // --- SINRIC PRO NATIVE ALEXA SMART TV HANDLER ---

    private void applySavedSinricConfig() {
        if (sinricClient == null || store == null) return;
        JSONObject cfg = store.getSinricConfig();
        sinricClient.configureAndRestart(
            cfg.optString("appKey", ""),
            cfg.optString("appSecret", ""),
            cfg.optString("tvDeviceId", ""),
            cfg.optString("movieDeviceId", ""),
            cfg.optString("ambientDeviceId", ""),
            cfg.optString("notifyDeviceId", "")
        );
    }

    private String buildAlexaConfigJson() {
        try {
            JSONObject cfg = store.getSinricConfig();
            JSONObject out = new JSONObject();
            out.put("appKey", cfg.optString("appKey", ""));
            out.put("hasSecret", !cfg.optString("appSecret", "").isEmpty());
            out.put("tvDeviceId", cfg.optString("tvDeviceId", ""));
            out.put("movieDeviceId", cfg.optString("movieDeviceId", ""));
            out.put("ambientDeviceId", cfg.optString("ambientDeviceId", ""));
            out.put("notifyDeviceId", cfg.optString("notifyDeviceId", ""));
            out.put("configured", sinricClient != null && sinricClient.isConfigured());
            out.put("connected", sinricClient != null && sinricClient.isConnected());
            out.put("status", sinricClient != null ? sinricClient.getStatusText() : "Not configured");
            return out.toString();
        } catch (Exception e) {
            return "{}";
        }
    }

    private String saveAndReconnectSinric(JSONObject data) {
        if (data != null && data.optBoolean("clear", false)) {
            store.setSinricConfig("", "", "", "", "", "");
        } else if (data != null) {
            store.setSinricConfig(
                data.optString("appKey", ""),
                data.optString("appSecret", ""),
                data.optString("tvDeviceId", ""),
                data.optString("movieDeviceId", ""),
                data.optString("ambientDeviceId", ""),
                data.optString("notifyDeviceId", "")
            );
        }
        applySavedSinricConfig();
        notifyBoardChanged();
        return buildAlexaConfigJson();
    }

    private void handleSinricPower(String deviceId, boolean on) {
        JSONObject cfg = store.getSinricConfig();
        String movieId = cfg.optString("movieDeviceId", "");
        String ambientId = cfg.optString("ambientDeviceId", "");

        if (!movieId.isEmpty() && movieId.equals(deviceId)) {
            if (on) runRoutine("movie");
            else handlePower("home");
            return;
        }
        if (!ambientId.isEmpty() && ambientId.equals(deviceId)) {
            if (on) {
                bringHomeOSToFront();
                mainHandler.postDelayed(() -> {
                    UiListener l = uiListener;
                    if (l != null) l.onOpenAmbient();
                }, 300);
            } else {
                runRoutine("bedtime");
            }
            return;
        }
        // Main Smart TV device
        handlePower(on ? "wake" : "sleep");
    }

    private void handleSinricMedia(String control) {
        String c = SinricProClient.normalizeInput(control);
        if (c.contains("next") || c.contains("forward")) dispatchMediaKey("next");
        else if (c.contains("prev") || c.contains("rewind")) dispatchMediaKey("prev");
        else dispatchMediaKey("playpause");
    }

    private void handleSinricInput(String input) {
        String s = SinricProClient.normalizeInput(input);
        String chNum = s.startsWith("ch:") ? s.substring(3).trim() : "";

        // --- APPS (HDMI 1-10, AUX 1-2, or Channel 1-12) ---
        if (s.contains("netflix") || s.equals("hdmi 1") || s.equals("hdmi1") || chNum.equals("1")) {
            launchWithToast("com.netflix.ninja", "Opening Netflix");
        } else if (s.contains("youtube kids") || s.equals("aux 1") || s.equals("aux1") || chNum.equals("11")) {
            launchWithToast("com.google.android.youtube.tvkids", "Opening YouTube Kids");
        } else if (s.contains("youtube") || s.equals("hdmi 2") || s.equals("hdmi2") || chNum.equals("2")) {
            launchWithToast("com.google.android.youtube.tv", "Opening YouTube");
        } else if (s.contains("brave") || s.contains("browser") || s.equals("hdmi 3") || s.equals("hdmi3") || chNum.equals("3")) {
            launchWithToast("com.bravetv.apple", "Opening Brave TV");
        } else if (s.contains("spotify") || s.contains("music") || s.equals("hdmi 4") || s.equals("hdmi4") || chNum.equals("4")) {
            launchWithToast("com.spotify.tv.android", "Opening Spotify");
        } else if (s.contains("disney") || s.equals("hdmi 5") || s.equals("hdmi5") || chNum.equals("5")) {
            launchWithToast("com.disneyplus.ph", "Opening Disney+");
        } else if (s.contains("hbo") || s.contains("max") || s.equals("hdmi 6") || s.equals("hdmi6") || chNum.equals("6")) {
            mainHandler.post(() -> {
                if (!appManager.launchApp("com.wbd.stream")) appManager.launchApp("com.hbo.asia.androidtv");
            });
            triggerAlert("Opening Max", "Alexa");
        } else if (s.contains("apple") || s.equals("hdmi 7") || s.equals("hdmi7") || chNum.equals("7")) {
            launchWithToast("com.apple.atve.androidtv.appletv", "Opening Apple TV");
        } else if (s.contains("crunchyroll") || s.contains("anime") || s.equals("hdmi 8") || s.equals("hdmi8") || chNum.equals("8")) {
            launchWithToast("com.crunchyroll.crunchyroid", "Opening Crunchyroll");
        } else if (s.contains("iqiyi") || s.equals("hdmi 9") || s.equals("hdmi9") || chNum.equals("9")) {
            launchWithToast("com.iqiyi.i18n.tv", "Opening iQIYI");
        } else if (s.contains("wetv") || s.contains("tencent") || s.equals("hdmi 10") || s.equals("hdmi10") || chNum.equals("10")) {
            launchWithToast("com.tencent.qqlivei18n", "Opening WeTV");
        } else if (s.contains("vlc") || s.equals("aux 2") || s.equals("aux2") || chNum.equals("12")) {
            launchWithToast("org.videolan.vlc", "Opening VLC");

        // --- SMART ROUTINES & SYSTEM ACTIONS (AUX 3-7 or Channel 14-22) ---
        } else if (s.contains("ambient") || s.contains("photo") || s.equals("aux 3") || s.equals("aux3") || chNum.equals("14")) {
            bringHomeOSToFront();
            mainHandler.postDelayed(() -> {
                UiListener l = uiListener;
                if (l != null) l.onOpenAmbient();
            }, 300);
        } else if (s.contains("movie") || s.equals("aux 4") || s.equals("aux4") || chNum.equals("15")) {
            runRoutine("movie");
        } else if (s.contains("bedtime") || s.contains("goodnight") || s.equals("aux 5") || s.equals("aux5") || chNum.equals("16")) {
            runRoutine("bedtime");
        } else if (s.contains("boost") || s.contains("ram") || s.equals("aux 6") || s.equals("aux6") || chNum.equals("17")) {
            new Thread(() -> {
                String res = boostMemorySync();
                try {
                    JSONObject o = new JSONObject(res);
                    triggerAlert("TV Boosted · " + o.optInt("afterFreeMb", 0) + " MB free", "Alexa");
                } catch (Exception e) {
                    triggerAlert("TV Memory Boosted", "Alexa");
                }
            }).start();
        } else if (s.equals("aux 7") || s.equals("aux7") || chNum.equals("18")) {
            setSleepTimer(30);
        } else if (chNum.equals("19")) {
            setSleepTimer(60);
        } else if (s.contains("dinner") || chNum.equals("20")) {
            triggerAlert("Dinner is ready!", "Alexa");
        } else if (chNum.equals("24")) {
            addNamedTimerSeconds("Alexa 5m Timer", 5 * 60);
        } else if (chNum.equals("25")) {
            addNamedTimerSeconds("Alexa 15m Timer", 15 * 60);
        } else if (chNum.equals("26")) {
            addNamedTimerSeconds("Alexa 30m Timer", 30 * 60);
        } else if (chNum.equals("21")) {
            setSleepTimer(0);
        } else if (s.contains("morning") || chNum.equals("22")) {
            runRoutine("morning");
        } else if (s.contains("live tv") || s.contains("cable") || s.contains("antenna") || s.contains("tuner") || s.equals("tv") || chNum.equals("23")) {
            launchWithToast("com.tcl.tv", "Opening Live TV");
        } else {
            // Home / Channel 0 or 13
            handlePower("home");
        }
    }

    private void launchWithToast(String pkg, String label) {
        mainHandler.post(() -> appManager.launchApp(pkg));
        triggerAlert(label, "Alexa");
    }

    // --- SMART LIVING-ROOM ROUTINES & SLEEP TIMER ---

    public void runRoutine(String name) {
        if ("movie".equals(name)) {
            new Thread(this::boostMemorySync).start();
            handleVolume("set:40");
            triggerAlert("Movie Night active (Volume 40%)", "Routine");
            mainHandler.postDelayed(() -> {
                if (!appManager.launchApp("com.netflix.ninja")) {
                    appManager.launchApp("com.bravetv.apple");
                }
            }, 900);
        } else if ("morning".equals(name)) {
            handlePower("wake");
            handleVolume("set:25");
            triggerAlert("Good morning — Davao forecast & board ready", "Routine");
        } else if ("bedtime".equals(name)) {
            handleVolume("set:15");
            setSleepTimer(30);
            bringHomeOSToFront();
            mainHandler.postDelayed(() -> {
                UiListener l = uiListener;
                if (l != null) l.onOpenAmbient();
            }, 350);
            triggerAlert("Bedtime mode · 30m Sleep Timer started", "Routine");
        }
    }

    public String setSleepTimer(int minutes) {
        if (sleepTimerRunnable != null) {
            mainHandler.removeCallbacks(sleepTimerRunnable);
            sleepTimerRunnable = null;
        }
        if (minutes <= 0) {
            sleepTimerEndMs = 0;
        } else {
            sleepTimerEndMs = System.currentTimeMillis() + (minutes * 60_000L);
            sleepTimerRunnable = () -> {
                sleepTimerEndMs = 0;
                dispatchMediaKey("playpause");
                handlePower("sleep");
                UiListener l = uiListener;
                if (l != null) l.onSleepTimerChanged(0);
            };
            mainHandler.postDelayed(sleepTimerRunnable, minutes * 60_000L);
        }
        int rem = getSleepTimerRemainingMin();
        UiListener l = uiListener;
        if (l != null) mainHandler.post(() -> l.onSleepTimerChanged(rem));
        return "{\"minutes\":" + rem + "}";
    }

    // --- TV-WIDE ALERT OVERLAY (WORKS OVER NETFLIX / YOUTUBE / ANY APP) ---

    public void triggerAlert(String message, String from) {
        if (message == null || message.trim().isEmpty()) return;
        final String msg = message.trim();
        final String sender = (from != null && !from.trim().isEmpty()) ? from.trim() : "Family";

        // Always play native TV chime on STREAM_MUSIC so it is 100% audible on HomeOS AND over Netflix/YouTube!
        playNativeChimeAsync(sender);

        // Sync every Family Note / Grocery / Countdown / Alert to Sinric Pro & Amazon Alexa Echo Dot!
        if (sinricClient != null && !"Alexa".equalsIgnoreCase(sender) && !"Routine".equalsIgnoreCase(sender)) {
            sinricClient.notifyAlexaAsync(sender, msg);
        }

        UiListener l = uiListener;
        if (l != null) {
            // HomeOS is in the foreground: show ONLY the sleek in-app toast (never stack two banners!)
            mainHandler.post(() -> {
                removeOverlay();
                l.onAlert(msg, sender);
            });
            return;
        }

        // User is in Netflix/YouTube/Brave/Live TV: show clean bottom-right native overlay pill
        mainHandler.post(() -> showSystemOverlayBanner(msg, sender));
    }

    private int getActiveAccentColor() {
        String a = store != null ? store.getAccent() : "emerald";
        if ("ocean".equals(a)) return Color.parseColor("#38BDF8");
        if ("amber".equals(a)) return Color.parseColor("#F59E0B");
        if ("mono".equals(a)) return Color.parseColor("#E2E8F0");
        return Color.parseColor("#10B981");
    }

    private void playNativeChimeAsync(final String sender) {
        final String s = sender != null ? sender.toLowerCase() : "";
        if (s.equals("alexa") || s.equals("routine")) return;
        new Thread(() -> {
            try {
                // Distinct soft musical bell chimes over any app (Netflix/YouTube/Live TV)
                double[] freqs;
                int noteMs;
                if (s.startsWith("note")) {
                    freqs = new double[]{ 523.25, 659.25, 783.99 }; // Warm C5-E5-G5 marimba chord for Living Room Notes
                    noteMs = 150;
                } else if (s.startsWith("list") || s.startsWith("board")) {
                    freqs = new double[]{ 698.46, 880.00 }; // Gentle F5-A5 pluck for Grocery / Countdown
                    noteMs = 140;
                } else {
                    freqs = new double[]{ 587.33, 880.00 }; // Crisp D5-A5 living-room doorbell for Family Alerts
                    noteMs = 190;
                }
                int sr = 44100;
                int totalSamples = (int) ((freqs.length * noteMs + 180) * (sr / 1000.0));
                short[] pcm = new short[totalSamples];
                for (int n = 0; n < freqs.length; n++) {
                    int start = (int) (n * noteMs * (sr / 1000.0));
                    int dur = (int) ((noteMs + 140) * (sr / 1000.0));
                    double f = freqs[n];
                    for (int i = 0; i < dur && (start + i) < totalSamples; i++) {
                        double t = i / (double) sr;
                        double env = Math.min(1.0, t / 0.012) * Math.exp(-t * 7.5);
                        double sample = (Math.sin(2 * Math.PI * f * t) * 0.74
                            + Math.sin(2 * Math.PI * (f * 2.0) * t) * 0.18) * env * 0.48;
                        int mixed = pcm[start + i] + (int) (sample * 32767.0);
                        pcm[start + i] = (short) Math.max(-32767, Math.min(32767, mixed));
                    }
                }
                AudioTrack track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build())
                    .setAudioFormat(new AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                    .setBufferSizeInBytes(pcm.length * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
                track.write(pcm, 0, pcm.length);
                track.play();
                Thread.sleep(freqs.length * noteMs + 260L);
                track.stop();
                track.release();
            } catch (Exception ignored) {}
        }, "HomeOS-Chime").start();
    }

    // --- NAMED LIVING-ROOM TIMERS (WITH UNIQUE ALARM MELODY + ECHO DOT SYNC) ---

    public String getNamedTimersJson() {
        JSONArray arr = new JSONArray();
        long now = System.currentTimeMillis();
        List<NamedTimer> list = new ArrayList<>(namedTimers.values());
        list.sort((a, b) -> Long.compare(a.endMs, b.endMs));
        for (NamedTimer nt : list) {
            long remSec = Math.max(0, (nt.endMs - now + 500) / 1000);
            if (remSec <= 0) continue;
            try {
                JSONObject o = new JSONObject();
                o.put("id", nt.id);
                o.put("label", nt.label);
                o.put("endMs", nt.endMs);
                o.put("totalSec", nt.totalSec);
                o.put("remainingSec", remSec);
                arr.put(o);
            } catch (Exception ignored) {}
        }
        return arr.toString();
    }

    public String addNamedTimerSeconds(String rawLabel, int totalSeconds) {
        int secs = Math.max(5, Math.min(360 * 60, totalSeconds));
        String durTxt = secs < 60 ? (secs + "s") : ((secs / 60) + " min");
        String label = (rawLabel == null || rawLabel.trim().isEmpty()) ? (durTxt + " Timer") : rawLabel.trim();
        if (label.length() > 32) label = label.substring(0, 32);
        final String id = UUID.randomUUID().toString().substring(0, 8);
        final String finalLabel = label;
        final long delayMs = secs * 1000L;
        final long endMs = System.currentTimeMillis() + delayMs;

        Runnable fire = () -> {
            namedTimers.remove(id);
            notifyTimersChanged();
            playTimerAlarmAsync();
            UiListener l = uiListener;
            if (l != null) {
                mainHandler.post(() -> l.onTimerAlarm(finalLabel));
            } else {
                mainHandler.post(() -> showSystemOverlayBanner("Timer Finished: " + finalLabel, "ALARM · HOMEOS TIMER"));
            }
            if (sinricClient != null && sinricClient.isConnected()) {
                sinricClient.notifyAlexaAsync("HomeOS Timer", "Timer finished: " + finalLabel);
            }
        };

        namedTimers.put(id, new NamedTimer(id, finalLabel, endMs, secs, fire));
        mainHandler.postDelayed(fire, delayMs);
        notifyTimersChanged();
        // Local-only TV toast on start so we do NOT consume Amazon Alexa's ~60s DoorbellPress cooldown
        // before the timer finishes and needs to chime the Echo Dot.
        UiListener l = uiListener;
        if (l != null) {
            mainHandler.post(() -> l.onAlert("Timer started: " + finalLabel + " (" + durTxt + ")", "Timer"));
        }
        return getNamedTimersJson();
    }

    public String cancelNamedTimer(String id) {
        if (id != null) {
            NamedTimer removed = namedTimers.remove(id);
            if (removed != null && mainHandler != null) {
                mainHandler.removeCallbacks(removed.task);
            }
        }
        notifyTimersChanged();
        return getNamedTimersJson();
    }

    private void notifyTimersChanged() {
        String json = getNamedTimersJson();
        UiListener l = uiListener;
        if (l != null) mainHandler.post(() -> l.onTimersChanged(json));
    }

    /** Distinctive 3-burst ascending bell alarm melody over STREAM_MUSIC so it is audible across the room */
    private void playTimerAlarmAsync() {
        new Thread(() -> {
            try {
                final int sr = 24000;
                final double[] freqs = new double[] { 880.0, 1108.73, 1318.51, 1760.0 }; // A5 - C#6 - E6 - A6
                final int noteMs = 115;
                final int noteSamples = (sr * noteMs) / 1000;
                final int tailSamples = (sr * 320) / 1000;
                final int total = freqs.length * noteSamples + tailSamples;
                short[] pcm = new short[total];
                for (int n = 0; n < freqs.length; n++) {
                    int start = n * noteSamples;
                    int dur = Math.min(total - start, noteSamples + tailSamples);
                    double f = freqs[n];
                    for (int i = 0; i < dur; i++) {
                        double t = i / (double) sr;
                        double env = Math.min(1.0, t / 0.008) * Math.exp(-t * 6.5);
                        double s = (Math.sin(2 * Math.PI * f * t) * 0.72 + Math.sin(2 * Math.PI * f * 2.0 * t) * 0.22) * env * 0.62;
                        int mixed = pcm[start + i] + (int) (s * 32767.0);
                        pcm[start + i] = (short) Math.max(-32767, Math.min(32767, mixed));
                    }
                }
                for (int burst = 0; burst < 3; burst++) {
                    AudioTrack track = new AudioTrack.Builder()
                        .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build())
                        .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                        .setBufferSizeInBytes(pcm.length * 2)
                        .setTransferMode(AudioTrack.MODE_STATIC)
                        .build();
                    track.write(pcm, 0, pcm.length);
                    track.play();
                    Thread.sleep(freqs.length * noteMs + 420L);
                    track.stop();
                    track.release();
                }
            } catch (Exception ignored) {}
        }, "HomeOS-Alarm").start();
    }

    private void showSystemOverlayBanner(String msg, String sender) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            return;
        }
        removeOverlay();
        try {
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;

            int accentColor = getActiveAccentColor();

            LinearLayout root = new LinearLayout(this);
            root.setOrientation(LinearLayout.HORIZONTAL);
            root.setGravity(Gravity.CENTER_VERTICAL);
            root.setPadding(24, 18, 30, 18);
            root.setElevation(26f);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#F511141B"));
            bg.setCornerRadius(20f);
            bg.setStroke(2, Color.parseColor("#2AFFFFFF"));
            root.setBackground(bg);

            // Clean 5px rounded left accent indicator (matches HomeOS obsidian toast)
            View bar = new View(this);
            GradientDrawable barBg = new GradientDrawable();
            barBg.setColor(accentColor);
            barBg.setCornerRadius(6f);
            bar.setBackground(barBg);
            LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(8, 52);
            barLp.setMargins(0, 0, 20, 0);
            root.addView(bar, barLp);

            LinearLayout textCol = new LinearLayout(this);
            textCol.setOrientation(LinearLayout.VERTICAL);

            TextView tvFrom = new TextView(this);
            tvFrom.setText(sender.toUpperCase());
            tvFrom.setTextColor(accentColor);
            tvFrom.setTextSize(10.5f);
            tvFrom.setTypeface(Typeface.DEFAULT_BOLD);
            tvFrom.setLetterSpacing(0.1f);

            TextView tvMsg = new TextView(this);
            tvMsg.setText(msg);
            tvMsg.setTextColor(Color.parseColor("#F8FAFC"));
            tvMsg.setTextSize(16f);
            tvMsg.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            tvMsg.setPadding(0, 3, 0, 0);
            tvMsg.setMaxWidth(680);

            textCol.addView(tvFrom);
            textCol.addView(tvMsg);
            root.addView(textCol);

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            );
            // Bottom-right inside 5% TV overscan safe zone — works over Netflix/YouTube/Live TV
            lp.gravity = Gravity.BOTTOM | Gravity.END;
            lp.x = 58;
            lp.y = 46;

            root.setAlpha(0f);
            root.setTranslationY(24f);
            wm.addView(root, lp);
            root.animate().alpha(1f).translationY(0f).setDuration(240).start();

            activeOverlayView = root;
            hideOverlayRunnable = () -> {
                View v = activeOverlayView;
                if (v != null) {
                    v.animate().alpha(0f).translationY(16f).setDuration(200).withEndAction(this::removeOverlay).start();
                } else {
                    removeOverlay();
                }
            };
            long durationMs = ("Alexa".equalsIgnoreCase(sender) || "Routine".equalsIgnoreCase(sender)) ? 4200 : 7500;
            mainHandler.postDelayed(hideOverlayRunnable, durationMs);
        } catch (Exception ignored) {}
    }

    private void removeOverlay() {
        if (hideOverlayRunnable != null) {
            mainHandler.removeCallbacks(hideOverlayRunnable);
            hideOverlayRunnable = null;
        }
        if (activeOverlayView != null) {
            try {
                WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) wm.removeView(activeOverlayView);
            } catch (Exception ignored) {}
            activeOverlayView = null;
        }
    }

    // --- MEMORY BOOSTER ---

    public String boostMemorySync() {
        long beforeMb = 0, afterMb = 0, totalMb = 2048;
        int killed = 0;
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            PackageManager pm = getPackageManager();
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                beforeMb = mi.availMem / (1024L * 1024L);
                totalMb = mi.totalMem / (1024L * 1024L);

                List<ApplicationInfo> pkgs = pm.getInstalledApplications(0);
                for (ApplicationInfo ai : pkgs) {
                    String pkg = ai.packageName;
                    if (pkg.equals(getPackageName()) || pkg.equals("com.aura.tv")
                        || pkg.startsWith("com.android.systemui") || pkg.equals("android")) {
                        continue;
                    }
                    if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) == 0 || pkg.contains("youtube") || pkg.contains("netflix") || pkg.contains("spotify")) {
                        try {
                            am.killBackgroundProcesses(pkg);
                            killed++;
                        } catch (Exception ignored) {}
                    }
                }
                System.gc();
                try { Thread.sleep(250); } catch (InterruptedException ignored) {}
                am.getMemoryInfo(mi);
                afterMb = mi.availMem / (1024L * 1024L);
            }
        } catch (Exception ignored) {}
        long freed = Math.max(0, afterMb - beforeMb);
        return "{\"freedMb\":" + freed + ",\"freeRamMb\":" + afterMb
            + ",\"totalRamMb\":" + totalMb + ",\"killedCount\":" + killed + "}";
    }

    // --- 1-CLICK CONFIG BACKUP & RESTORE ---

    public String exportFullBackupJson() {
        JSONObject root = store.exportBackupObject();
        try {
            root.put("version", "4.0");
            root.put("exportedAt", System.currentTimeMillis());
            root.put("favorites", new JSONArray(appManager.getFavoritePackages()));
            root.put("hidden", new JSONArray(appManager.getHiddenPackages()));
        } catch (Exception ignored) {}
        return root.toString();
    }

    public boolean importFullBackupJson(JSONObject data) {
        if (data == null) return false;
        boolean ok = store.importBackupObject(data);
        appManager.importLists(data.optJSONArray("favorites"), data.optJSONArray("hidden"));
        notifyBoardChanged();
        return ok;
    }
}
