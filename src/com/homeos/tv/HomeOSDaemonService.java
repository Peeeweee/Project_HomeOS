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
        void onMorningBriefing();
        void onRemoteNavKey(String key);
        void onOpenKaraokeStudio();
    }

    private static volatile HomeOSDaemonService instance;
    private static volatile UiListener uiListener;

    public static HomeOSDaemonService getInstance() { return instance; }
    public static void setUiListener(UiListener l) {
        uiListener = l;
        HomeOSDaemonService svc = instance;
        if (svc != null && svc.mainHandler != null) {
            svc.mainHandler.post(svc::syncFloatingTimerOverlay);
        }
    }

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
    private volatile boolean isBlackoutSleeping = false;

    // System-wide Floating OLED Timer Pill (visible over YouTube / Crunchyroll / Netflix / ANY app!)
    private View timerOverlayView;
    private TextView timerOverlayText;
    private Runnable timerOverlayTicker;
    private volatile String cachedDavaoWx = "Davao";

    // Karaoke Auto-Return to Karaoke Studio when YouTube TV song finishes!
    private volatile boolean karaokeSessionActive = false;
    private volatile boolean karaokeSeenPlaying = false;
    private volatile long karaokeStartedAtMs = 0L;
    private Runnable karaokeReturnTask;

    // System-wide Ambient Photo Overlay over Crunchyroll / YouTube / Spotify / Netflix
    private View ambientPhotoOverlayView;
    private android.widget.ImageView ambientPhotoImgView;
    private TextView ambientPhotoLabelView;
    private LinearLayout ambientNpCardView;
    private TextView ambientNpSourceView;
    private TextView ambientNpTitleView;
    private TextView ambientNpSubView;
    private android.graphics.Bitmap ambientPhotoBitmap;
    private Runnable ambientPhotoCycleTask;
    private volatile String ambientOverlayMode = "off";      // "off" | "corner" | "fullscreen"
    private volatile String preferredOverlayMode = "corner"; // used when autoOnMedia triggers
    private volatile boolean ambientAutoOnMedia = false;
    private volatile boolean ambientManualActive = false;
    private int ambientPhotoIdx = 0;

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
            @Override public String getAmbientOverlayStatusJson() {
                return buildAmbientOverlayStatusJson();
            }
            @Override public String onSetAmbientOverlay(JSONObject data) {
                return setAmbientOverlayConfig(data);
            }
            @Override public String onKaraokeAction(JSONObject data) {
                return handleKaraokeAction(data);
            }
            @Override public String onSaveAutomations(JSONObject data) {
                JSONObject saved = store.saveAutomations(data);
                notifyBoardChanged();
                return saved.toString();
            }
            @Override public void onPreviewMorningBriefing() {
                triggerMorningBriefing();
            }
            @Override public String onSetAmbientWidget(String mode) {
                String m = store.setAmbientWidgetMode(mode);
                notifyBoardChanged();
                UiListener l = uiListener;
                if (l != null) mainHandler.post(l::onOpenAmbient);
                return "{\"mode\":\"" + m + "\"}";
            }
            @Override public String onRemoteKey(JSONObject data) {
                return handlePhoneRemoteKey(data);
            }
            @Override public String runSpeedTestSync() {
                return runWifiSpeedTestSync();
            }
            @Override public String getScreenTimeJson() {
                return RemoteKeyAccessibilityService.getScreenTimeSnapshot().toString();
            }
            @Override public String onParentalAction(JSONObject data) {
                return handleParentalAction(data);
            }
            @Override public String onCheckOta() {
                return checkOtaReleaseSync();
            }
            @Override public String onInstallOta(JSONObject data) {
                return installOtaApkSync(data);
            }
            @Override public String onSmartCommand(String text) {
                return handleSmartCommand(text);
            }
        });
        homeServer.start();
        startAutomationAndNetMonitor();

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
            String unified = mergeNowPlaying(json);
            if (l != null) {
                mainHandler.post(() -> l.onMediaChanged(unified));
            }
            handleAmbientAutoMediaState(unified);
            checkKaraokeSongFinished(unified);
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
        removeFloatingTimerOverlay();
        removeAmbientPhotoOverlay();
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

    public void notifyBoardChanged() {
        UiListener l = uiListener;
        if (l != null) mainHandler.post(l::onBoardChanged);
        if (homeServer != null && store != null) {
            new Thread(() -> {
                try {
                    String json = store.getBoardJson(HomeServer.getLocalIpAddress(), HomeServer.PORT);
                    homeServer.broadcastSse("board", json);
                } catch (Exception ignored) {}
            }, "HomeOS-SsePush").start();
        }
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
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                boolean alreadyAwake = pm != null && pm.isInteractive();
                // CRITICAL GUARD: If TV screen is ALREADY on and NOT in blackout sleep,
                // never hijack the foreground app (YouTube/Netflix/Crunchyroll) on a redundant
                // Alexa/SinricPro "On" sync!
                if (alreadyAwake && !isBlackoutSleeping) {
                    android.util.Log.i("HomeOSDaemon", "Ignored redundant wake — TV is already awake");
                    return;
                }
                isBlackoutSleeping = false;
                try {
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
                isBlackoutSleeping = true;
                bringHomeOSToFront();
                mainHandler.postDelayed(() -> {
                    UiListener l = uiListener;
                    if (l != null) l.onSleepMode(true);
                }, 250);
            } else if ("home".equals(action)) {
                isBlackoutSleeping = false;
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
        } else {
            mainHandler.post(() -> showSystemOverlayBanner("Timer Started: " + finalLabel + " (" + durTxt + ")", "HOMEOS TIMER"));
        }
        mainHandler.post(this::syncFloatingTimerOverlay);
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
        mainHandler.post(this::syncFloatingTimerOverlay);
        return getNamedTimersJson();
    }

    private void notifyTimersChanged() {
        String json = getNamedTimersJson();
        UiListener l = uiListener;
        if (l != null) mainHandler.post(() -> l.onTimersChanged(json));
        if (mainHandler != null) mainHandler.post(this::syncFloatingTimerOverlay);
    }

    /**
     * System-wide click-through OLED Floating Timer Pill that stays visible
     * over YouTube, Crunchyroll, Netflix, Spotify, or ANY foreground app!
     */
    private void syncFloatingTimerOverlay() {
        // Hide system overlay when no timers are active OR when HomeOS itself is in front
        if (namedTimers.isEmpty() || uiListener != null) {
            removeFloatingTimerOverlay();
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !android.provider.Settings.canDrawOverlays(this)) {
            return;
        }
        if (timerOverlayView == null) {
            try {
                WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
                if (wm == null) return;
                float dens = getResources().getDisplayMetrics().density;
                LinearLayout pill = new LinearLayout(this);
                pill.setOrientation(LinearLayout.HORIZONTAL);
                pill.setGravity(Gravity.CENTER_VERTICAL);
                int padH = Math.round(16 * dens);
                int padV = Math.round(9 * dens);
                pill.setPadding(padH, padV, padH, padV);

                GradientDrawable bg = new GradientDrawable();
                bg.setColor(0xEB080B11);
                bg.setCornerRadius(999 * dens);
                bg.setStroke(Math.max(1, Math.round(1.2f * dens)), 0x9910B981);
                pill.setBackground(bg);

                TextView tv = new TextView(this);
                tv.setTextColor(0xFFF8FAFC);
                tv.setTextSize(14);
                tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                pill.addView(tv);

                int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                );
                lp.gravity = Gravity.TOP | Gravity.END;
                lp.x = Math.round(36 * dens);
                lp.y = Math.round(26 * dens);

                wm.addView(pill, lp);
                timerOverlayView = pill;
                timerOverlayText = tv;
            } catch (Exception ignored) {
                return;
            }
        }
        if (timerOverlayTicker == null) {
            timerOverlayTicker = new Runnable() {
                @Override public void run() {
                    if (namedTimers.isEmpty() || uiListener != null || timerOverlayText == null) {
                        removeFloatingTimerOverlay();
                        return;
                    }
                    NamedTimer soonest = null;
                    for (NamedTimer nt : namedTimers.values()) {
                        if (soonest == null || nt.endMs < soonest.endMs) soonest = nt;
                    }
                    if (soonest == null) {
                        removeFloatingTimerOverlay();
                        return;
                    }
                    long remSec = Math.max(0, (soonest.endMs - System.currentTimeMillis() + 999L) / 1000L);
                    long mm = remSec / 60;
                    long ss = remSec % 60;
                    String clock = String.format(java.util.Locale.US, "%02d:%02d", mm, ss);
                    String extra = namedTimers.size() > 1 ? (" +" + (namedTimers.size() - 1)) : "";
                    timerOverlayText.setText("● " + soonest.label + " · " + clock + extra);
                    timerOverlayText.setTextColor(remSec <= 10 ? 0xFFFCD34D : 0xFFF8FAFC);
                    mainHandler.postDelayed(this, 1000L);
                }
            };
            mainHandler.post(timerOverlayTicker);
        }
    }

    private void removeFloatingTimerOverlay() {
        if (timerOverlayTicker != null) {
            mainHandler.removeCallbacks(timerOverlayTicker);
            timerOverlayTicker = null;
        }
        if (timerOverlayView != null) {
            try {
                WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) wm.removeView(timerOverlayView);
            } catch (Exception ignored) {}
            timerOverlayView = null;
            timerOverlayText = null;
        }
    }

    private String buildLiveAmbientHudLine() {
        String clk = new java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(new java.util.Date());
        String wx = (cachedDavaoWx != null && !cachedDavaoWx.isEmpty()) ? cachedDavaoWx : "Davao";
        return clk + "\n" + wx;
    }

    private void refreshDavaoWeatherAsync() {
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                    "https://api.open-meteo.com/v1/forecast?latitude=7.0731&longitude=125.6128&current=temperature_2m,weather_code&timezone=Asia%2FManila"
                ).openConnection();
                c.setConnectTimeout(4500);
                c.setReadTimeout(4500);
                try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream()))) {
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    JSONObject cur = new JSONObject(sb.toString()).optJSONObject("current");
                    if (cur != null) {
                        int temp = (int) Math.round(cur.optDouble("temperature_2m", 28));
                        cachedDavaoWx = "Davao · " + temp + "°C";
                    }
                } finally {
                    c.disconnect();
                }
            } catch (Exception ignored) {}
        }, "HomeOS-Wx").start();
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

    // --- SYSTEM-WIDE AMBIENT PHOTO OVERLAY (OVER NETFLIX / YOUTUBE / CRUNCHYROLL / SPOTIFY) ---

    public String buildAmbientOverlayStatusJson() {
        JSONObject o = new JSONObject();
        try {
            int count = store != null ? store.listPhotosArray().length() : 0;
            o.put("mode", ambientOverlayMode);
            o.put("preferredMode", preferredOverlayMode);
            o.put("autoOnMedia", ambientAutoOnMedia);
            o.put("photoCount", count);
            o.put("activePhotoId", store != null ? store.getActivePhotoId() : "");
            o.put("autoCycle", store == null || store.isPhotoAutoCycle());
        } catch (Exception ignored) {}
        return o.toString();
    }

    public String setAmbientOverlayConfig(JSONObject data) {
        if (data != null) {
            boolean boardMutated = false;
            if (data.has("autoOnMedia")) {
                ambientAutoOnMedia = data.optBoolean("autoOnMedia", false);
            }
            if (data.has("autoCycle") && store != null) {
                store.setPhotoAutoCycle(data.optBoolean("autoCycle", true));
                boardMutated = true;
            }
            if (data.has("photoId") && store != null) {
                String pid = data.optString("photoId", "");
                store.setActivePhotoId(pid);
                store.setPhotoAutoCycle(false); // Pin chosen photo until user re-enables Auto Cycle
                boardMutated = true;
            }
            if (data.has("step") && store != null) {
                String dir = data.optString("step", "next");
                JSONArray photos = store.listPhotosArray();
                if (photos.length() > 0) {
                    String curId = store.getActivePhotoId();
                    int curIdx = 0;
                    for (int i = 0; i < photos.length(); i++) {
                        if (curId.equals(photos.optJSONObject(i).optString("id", ""))) { curIdx = i; break; }
                    }
                    int nextIdx = "prev".equals(dir)
                        ? (curIdx - 1 + photos.length()) % photos.length()
                        : (curIdx + 1) % photos.length();
                    store.setActivePhotoId(photos.optJSONObject(nextIdx).optString("id", ""));
                    store.setPhotoAutoCycle(false);
                    boardMutated = true;
                }
            }
            if (data.has("mode")) {
                String m = data.optString("mode", "off").trim().toLowerCase();
                if (!"corner".equals(m) && !"fullscreen".equals(m)) m = "off";
                ambientOverlayMode = m;
                if (!"off".equals(m)) {
                    preferredOverlayMode = m;
                    ambientManualActive = true;
                } else {
                    ambientManualActive = false;
                }
                final String finalMode = m;
                mainHandler.post(() -> {
                    if ("off".equals(finalMode)) removeAmbientPhotoOverlay();
                    else showAmbientPhotoOverlay(finalMode);
                });
            } else if (boardMutated && !"off".equals(ambientOverlayMode)) {
                final boolean isFull = "fullscreen".equals(ambientOverlayMode);
                mainHandler.post(() -> renderNextAmbientOverlayPhoto(isFull));
            }
            if (boardMutated) notifyBoardChanged();
        }
        return buildAmbientOverlayStatusJson();
    }

    private void handleAmbientAutoMediaState(String unifiedJson) {
        // Always refresh the Now Playing card on top of the Full-Screen photo overlay if active!
        if ("fullscreen".equals(ambientOverlayMode) && ambientPhotoOverlayView != null) {
            mainHandler.post(() -> updateAmbientOverlayNowPlayingCard(unifiedJson));
        }
        if (!ambientAutoOnMedia || ambientManualActive) return;
        try {
            JSONObject o = new JSONObject(unifiedJson);
            boolean playing = o.optBoolean("playing", false);
            String pkg = o.optString("packageName", "").toLowerCase();
            boolean supportedApp = pkg.contains("netflix") || pkg.contains("youtube")
                || pkg.contains("crunchyroll") || pkg.contains("spotify")
                || o.optString("source", "").toLowerCase().contains("spotify");
            boolean inExternalApp = (uiListener == null);
            if (playing && supportedApp && inExternalApp) {
                if ("off".equals(ambientOverlayMode)) {
                    ambientOverlayMode = preferredOverlayMode;
                    mainHandler.post(() -> showAmbientPhotoOverlay(preferredOverlayMode));
                }
            } else if (!playing && !"off".equals(ambientOverlayMode) && !ambientManualActive) {
                ambientOverlayMode = "off";
                mainHandler.post(this::removeAmbientPhotoOverlay);
            }
        } catch (Exception ignored) {}
    }

    private void updateAmbientOverlayNowPlayingCard(String unifiedJson) {
        if (ambientNpCardView == null || ambientNpTitleView == null) return;
        try {
            JSONObject j = new JSONObject(unifiedJson != null ? unifiedJson : getUnifiedNowPlayingJson());
            String title = j.optString("title", "").trim();
            boolean active = j.optBoolean("active", false) || j.optBoolean("playing", false);
            if (active && !title.isEmpty()) {
                String app = j.optString("appName", j.optString("source", "Media")).trim();
                String artist = j.optString("artist", "").trim();
                boolean playing = j.optBoolean("playing", true);
                ambientNpSourceView.setText((playing ? "● NOW PLAYING · " : "❚❚ PAUSED · ") + app.toUpperCase());
                ambientNpTitleView.setText(title);
                ambientNpSubView.setText(!artist.isEmpty() ? artist : app);
                ambientNpCardView.setVisibility(View.VISIBLE);
            } else {
                ambientNpCardView.setVisibility(View.GONE);
            }
        } catch (Exception ignored) {}
    }

    private void showAmbientPhotoOverlay(final String mode) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) return;
        if (store == null || store.listPhotosArray().length() == 0) {
            ambientOverlayMode = "off";
            removeAmbientPhotoOverlay();
            return;
        }
        removeAmbientPhotoOverlay();
        try {
            WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;
            final boolean isFull = "fullscreen".equals(mode);
            final float dens = getResources().getDisplayMetrics().density;

            android.widget.FrameLayout frame = new android.widget.FrameLayout(this);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Color.parseColor("#F2070A10"));
            if (!isFull) {
                bg.setCornerRadius(14f * dens);
                bg.setStroke(Math.max(1, Math.round(1.5f * dens)), Color.parseColor("#33FFFFFF"));
            }
            frame.setBackground(bg);
            if (!isFull) frame.setClipToOutline(true);

            android.widget.ImageView iv = new android.widget.ImageView(this);
            iv.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
            frame.addView(iv, new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.MATCH_PARENT));

            TextView pill = new TextView(this);
            pill.setTextColor(Color.parseColor("#F8FAFC"));
            pill.setTextSize(isFull ? 13f : 10f);
            pill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            pill.setPadding(Math.round((isFull ? 14 : 9) * dens), Math.round((isFull ? 7 : 4) * dens),
                Math.round((isFull ? 14 : 9) * dens), Math.round((isFull ? 7 : 4) * dens));
            GradientDrawable pBg = new GradientDrawable();
            pBg.setColor(Color.parseColor("#CC090C12"));
            pBg.setCornerRadius(99f * dens);
            pBg.setStroke(1, Color.parseColor("#2AFFFFFF"));
            pill.setBackground(pBg);
            android.widget.FrameLayout.LayoutParams plp = new android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                isFull ? (Gravity.TOP | Gravity.END) : (Gravity.BOTTOM | Gravity.END));
            int pm = Math.round((isFull ? 32 : 8) * dens);
            plp.rightMargin = pm;
            if (isFull) plp.topMargin = Math.round(24 * dens);
            else plp.bottomMargin = pm;
            frame.addView(pill, plp);

            // In Full-Screen mode, add a sleek HomeOS Now Playing Card on top (bottom-left safe area)
            ambientNpCardView = null;
            ambientNpSourceView = null;
            ambientNpTitleView = null;
            ambientNpSubView = null;
            if (isFull) {
                int accent = getActiveAccentColor();
                LinearLayout npCard = new LinearLayout(this);
                npCard.setOrientation(LinearLayout.HORIZONTAL);
                npCard.setGravity(Gravity.CENTER_VERTICAL);
                npCard.setPadding(Math.round(16 * dens), Math.round(13 * dens), Math.round(22 * dens), Math.round(13 * dens));
                GradientDrawable cBg = new GradientDrawable();
                cBg.setColor(Color.parseColor("#E60A0D14"));
                cBg.setCornerRadius(16f * dens);
                cBg.setStroke(Math.max(1, Math.round(1 * dens)), Color.parseColor("#2BFFFFFF"));
                npCard.setBackground(cBg);

                View bar = new View(this);
                GradientDrawable bBg = new GradientDrawable();
                bBg.setColor(accent);
                bBg.setCornerRadius(4f * dens);
                bar.setBackground(bBg);
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(Math.round(4.5f * dens), Math.round(48 * dens));
                bLp.rightMargin = Math.round(14 * dens);
                npCard.addView(bar, bLp);

                LinearLayout col = new LinearLayout(this);
                col.setOrientation(LinearLayout.VERTICAL);

                TextView tvSrc = new TextView(this);
                tvSrc.setTextColor(accent);
                tvSrc.setTextSize(10.5f);
                tvSrc.setTypeface(Typeface.DEFAULT_BOLD);
                tvSrc.setLetterSpacing(0.11f);

                TextView tvTitle = new TextView(this);
                tvTitle.setTextColor(Color.parseColor("#FFFFFF"));
                tvTitle.setTextSize(19f);
                tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                tvTitle.setMaxWidth(Math.round(520 * dens));
                tvTitle.setMaxLines(2);

                TextView tvSub = new TextView(this);
                tvSub.setTextColor(Color.parseColor("#CBD5E1"));
                tvSub.setTextSize(13f);
                tvSub.setPadding(0, Math.round(2 * dens), 0, 0);

                col.addView(tvSrc);
                col.addView(tvTitle);
                col.addView(tvSub);
                npCard.addView(col);

                android.widget.FrameLayout.LayoutParams clp = new android.widget.FrameLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM | Gravity.START);
                clp.leftMargin = Math.round(38 * dens);
                clp.bottomMargin = Math.round(28 * dens);
                npCard.setVisibility(View.GONE);
                frame.addView(npCard, clp);

                ambientNpCardView = npCard;
                ambientNpSourceView = tvSrc;
                ambientNpTitleView = tvTitle;
                ambientNpSubView = tvSub;
            }

            int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                isFull ? WindowManager.LayoutParams.MATCH_PARENT : Math.round(248 * dens),
                isFull ? WindowManager.LayoutParams.MATCH_PARENT : Math.round(146 * dens),
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            );
            if (!isFull) {
                lp.gravity = Gravity.TOP | Gravity.END;
                lp.x = Math.round(36 * dens);
                lp.y = Math.round(26 * dens);
            }

            wm.addView(frame, lp);
            ambientPhotoOverlayView = frame;
            ambientPhotoImgView = iv;
            ambientPhotoLabelView = pill;

            ambientPhotoCycleTask = new Runnable() {
                @Override
                public void run() {
                    if (ambientPhotoOverlayView == null || ambientPhotoImgView == null) return;
                    renderNextAmbientOverlayPhoto(isFull);
                    mainHandler.postDelayed(this, 12000L);
                }
            };
            mainHandler.post(ambientPhotoCycleTask);
        } catch (Exception ignored) {}
    }

    private void renderNextAmbientOverlayPhoto(boolean isFull) {
        try {
            JSONArray photos = store.listPhotosArray();
            if (photos.length() == 0) { removeAmbientPhotoOverlay(); return; }
            int idx = ambientPhotoIdx % photos.length();
            String activeId = store.getActivePhotoId();
            if (!store.isPhotoAutoCycle() && activeId != null && !activeId.isEmpty()) {
                for (int i = 0; i < photos.length(); i++) {
                    if (activeId.equals(photos.optJSONObject(i).optString("id", ""))) { idx = i; break; }
                }
            } else {
                ambientPhotoIdx = (idx + 1) % photos.length();
            }
            String id = photos.getJSONObject(idx).optString("id", "");
            byte[] bytes = store.getPhotoBytes(id);
            if (bytes == null || bytes.length == 0) return;

            android.graphics.BitmapFactory.Options opts = new android.graphics.BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            int maxDim = isFull ? 1920 : 540;
            int sample = 1;
            while (opts.outWidth / sample > maxDim || opts.outHeight / sample > maxDim) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
            if (bmp != null && ambientPhotoImgView != null) {
                ambientPhotoImgView.setAlpha(0f);
                ambientPhotoImgView.setImageBitmap(bmp);
                ambientPhotoImgView.animate().alpha(1f).setDuration(320).start();
                if (ambientPhotoBitmap != null && !ambientPhotoBitmap.isRecycled()) {
                    ambientPhotoBitmap.recycle();
                }
                ambientPhotoBitmap = bmp;
            }
            if (ambientPhotoLabelView != null) {
                if (isFull) {
                    ambientPhotoLabelView.setGravity(Gravity.END);
                    ambientPhotoLabelView.setText(buildLiveAmbientHudLine());
                    updateAmbientOverlayNowPlayingCard(null);
                } else {
                    String clk = new java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(new java.util.Date());
                    ambientPhotoLabelView.setText(clk);
                }
            }
        } catch (Exception ignored) {}
    }

    private void removeAmbientPhotoOverlay() {
        if (ambientPhotoCycleTask != null) {
            mainHandler.removeCallbacks(ambientPhotoCycleTask);
            ambientPhotoCycleTask = null;
        }
        if (ambientPhotoOverlayView != null) {
            try {
                WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
                if (wm != null) wm.removeView(ambientPhotoOverlayView);
            } catch (Exception ignored) {}
            ambientPhotoOverlayView = null;
            ambientPhotoImgView = null;
            ambientPhotoLabelView = null;
            ambientNpCardView = null;
            ambientNpSourceView = null;
            ambientNpTitleView = null;
            ambientNpSubView = null;
        }
        if (ambientPhotoBitmap != null && !ambientPhotoBitmap.isRecycled()) {
            ambientPhotoBitmap.recycle();
            ambientPhotoBitmap = null;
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

    // --- V7.0: FAMILY KARAOKE QUEUE ---

    public String handleKaraokeAction(JSONObject req) {
        if (req == null) return "{\"ok\":false}";
        String act = req.optString("action", "");
        try {
            if ("add".equals(act)) {
                String title = req.optString("title", "").trim();
                String singer = req.optString("singer", "Family").trim();
                if (title.isEmpty()) return "{\"ok\":false,\"error\":\"empty_title\"}";
                JSONArray q = store.addKaraokeSong(title, singer);
                notifyBoardChanged();
                triggerAlert("Karaoke Added: " + title + " (" + singer + ")", "Karaoke");
                return new JSONObject().put("ok", true).put("queue", q).toString();
            } else if ("play_next".equals(act)) {
                JSONObject song = store.popKaraokeSong();
                notifyBoardChanged();
                if (song == null) return "{\"ok\":false,\"error\":\"queue_empty\"}";
                String title = song.optString("title", "");
                String singer = song.optString("singer", "Family");
                triggerAlert("Now Singing: " + title + " — " + singer, "Karaoke");
                armKaraokeAutoReturn();
                mainHandler.post(() -> appManager.searchYouTubeTv(title + " karaoke"));
                return new JSONObject().put("ok", true).put("playing", song).toString();
            } else if ("play_one".equals(act)) {
                String title = req.optString("title", "").trim();
                String singer = req.optString("singer", "Family").trim();
                String id = req.optString("id", "");
                if (!id.isEmpty()) store.deleteKaraokeSong(id);
                notifyBoardChanged();
                if (title.isEmpty()) return "{\"ok\":false}";
                triggerAlert("Now Singing: " + title + " — " + singer, "Karaoke");
                armKaraokeAutoReturn();
                mainHandler.post(() -> appManager.searchYouTubeTv(title + " karaoke"));
                return "{\"ok\":true}";
            } else if ("delete".equals(act)) {
                boolean ok = store.deleteKaraokeSong(req.optString("id", ""));
                notifyBoardChanged();
                return "{\"ok\":" + ok + "}";
            } else if ("clear".equals(act)) {
                store.clearKaraokeQueue();
                notifyBoardChanged();
                return "{\"ok\":true}";
            }
        } catch (Exception ignored) {}
        return "{\"ok\":false}";
    }

    // --- V7.0: PHONE-TO-TV REMOTE D-PAD & KEYBOARD SEARCH ---

    public String handlePhoneRemoteKey(JSONObject req) {
        if (req == null) return "{\"ok\":false}";
        String key = req.optString("key", "").toLowerCase(java.util.Locale.US);
        String text = req.optString("text", "").trim();
        try {
            if ("home".equals(key)) {
                handlePower("home");
                return "{\"ok\":true}";
            } else if ("back".equals(key)) {
                UiListener l = uiListener;
                if (l != null) mainHandler.post(() -> l.onRemoteNavKey("Escape"));
                else RemoteKeyAccessibilityService.triggerGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK);
                return "{\"ok\":true}";
            } else if ("up".equals(key) || "down".equals(key) || "left".equals(key) || "right".equals(key) || "ok".equals(key)) {
                String jsKey = "up".equals(key) ? "ArrowUp"
                    : "down".equals(key) ? "ArrowDown"
                    : "left".equals(key) ? "ArrowLeft"
                    : "right".equals(key) ? "ArrowRight" : "Enter";
                UiListener l = uiListener;
                if (l != null) mainHandler.post(() -> l.onRemoteNavKey(jsKey));
                return "{\"ok\":true}";
            } else if ("volup".equals(key)) {
                return handleVolume("up");
            } else if ("voldown".equals(key)) {
                return handleVolume("down");
            } else if ("mute".equals(key)) {
                return handleVolume("mute");
            } else if ("search_yt".equals(key) && !text.isEmpty()) {
                triggerAlert("Searching YouTube: " + text, "Phone Keyboard");
                mainHandler.post(() -> appManager.searchYouTubeTv(text));
                return "{\"ok\":true}";
            } else if ("search_karaoke".equals(key) && !text.isEmpty()) {
                triggerAlert("Karaoke: " + text, "Phone Keyboard");
                mainHandler.post(() -> appManager.searchYouTubeTv(text + " karaoke"));
                return "{\"ok\":true}";
            }
        } catch (Exception ignored) {}
        return "{\"ok\":false}";
    }

    // --- V7.0: BUILT-IN WI-FI SPEED TEST & PING MONITOR ---

    public String runWifiSpeedTestSync() {
        JSONObject res = new JSONObject();
        try {
            long[] pings = new long[3];
            int okPings = 0;
            for (int i = 0; i < 3; i++) {
                long t0 = android.os.SystemClock.elapsedRealtime();
                java.net.HttpURLConnection pc = (java.net.HttpURLConnection) new java.net.URL("https://www.gstatic.com/generate_204").openConnection();
                pc.setConnectTimeout(3500);
                pc.setReadTimeout(3500);
                pc.setRequestMethod("HEAD");
                int code = pc.getResponseCode();
                pc.disconnect();
                if (code >= 200 && code < 400) {
                    pings[okPings++] = Math.max(1, android.os.SystemClock.elapsedRealtime() - t0);
                }
            }
            long avgPing = 0, jitter = 0;
            if (okPings > 0) {
                long sum = 0, minP = pings[0], maxP = pings[0];
                for (int i = 0; i < okPings; i++) {
                    sum += pings[i];
                    if (pings[i] < minP) minP = pings[i];
                    if (pings[i] > maxP) maxP = pings[i];
                }
                avgPing = sum / okPings;
                jitter = maxP - minP;
            }

            // 4 MB Cloudflare speed test stream (fast 1-3s measurement, low RAM)
            long dlStart = android.os.SystemClock.elapsedRealtime();
            long totalBytes = 0;
            java.net.HttpURLConnection dc = (java.net.HttpURLConnection) new java.net.URL("https://speed.cloudflare.com/__down?bytes=4000000").openConnection();
            dc.setConnectTimeout(5000);
            dc.setReadTimeout(9000);
            try (InputStream is = dc.getInputStream()) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = is.read(buf)) > 0) {
                    totalBytes += n;
                    if (android.os.SystemClock.elapsedRealtime() - dlStart > 7500) break;
                }
            } finally {
                dc.disconnect();
            }
            long elapsedMs = Math.max(50, android.os.SystemClock.elapsedRealtime() - dlStart);
            double mbps = Math.round(((totalBytes * 8.0) / (elapsedMs / 1000.0) / 1_000_000.0) * 10.0) / 10.0;
            String quality = mbps >= 50 ? "4K Ultra Ready" : (mbps >= 15 ? "HD Ready" : (mbps >= 5 ? "Fair" : "Slow"));

            res.put("ok", true);
            res.put("pingMs", avgPing);
            res.put("jitterMs", jitter);
            res.put("downMbps", mbps);
            res.put("quality", quality);
            res.put("ts", System.currentTimeMillis());
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", e.getMessage() != null ? e.getMessage() : "network_error");
            } catch (Exception ignored) {}
        }
        return res.toString();
    }

    // --- V7.0: PARENTAL PAUSE, 5-MIN WARNING & PIN ---

    public String handleParentalAction(JSONObject req) {
        if (req == null) return "{\"ok\":false}";
        String act = req.optString("action", "");
        String pin = req.optString("pin", "");
        String savedPin = store.getParentPin();
        try {
            if ("set_pin".equals(act)) {
                String oldPin = req.optString("oldPin", "");
                if (!savedPin.isEmpty() && !savedPin.equals(oldPin)) {
                    return "{\"ok\":false,\"error\":\"wrong_pin\"}";
                }
                boolean ok = store.setParentPin(pin);
                notifyBoardChanged();
                return "{\"ok\":" + ok + ",\"hasPin\":" + (!store.getParentPin().isEmpty()) + "}";
            }
            if (!savedPin.isEmpty() && !savedPin.equals(pin)) {
                return "{\"ok\":false,\"error\":\"wrong_pin\"}";
            }
            if ("warn5".equals(act)) {
                String msg = req.optString("message", "5-Minute Screen-Time Warning — wrap up soon!");
                triggerAlert(msg, "Family Control");
                return "{\"ok\":true}";
            } else if ("home".equals(act)) {
                triggerAlert("Returning to HomeOS...", "Family Control");
                handlePower("home");
                return "{\"ok\":true}";
            } else if ("sleep".equals(act)) {
                handlePower("sleep");
                return "{\"ok\":true}";
            }
        } catch (Exception ignored) {}
        return "{\"ok\":false}";
    }

    // --- V7.0: DAILY AUTOMATIONS SCHEDULER + WI-FI RECOVERY MONITOR ---

    private String lastMorningFiredDay = "";
    private String lastNightFiredDay = "";
    private boolean lastWifiOnline = true;

    public void triggerMorningBriefing() {
        UiListener l = uiListener;
        if (l != null) {
            mainHandler.post(l::onMorningBriefing);
        } else {
            triggerAlert("Good Morning Davao! Open HomeOS for today's weather & bills.", "Morning Briefing");
        }
    }

    private void startAutomationAndNetMonitor() {
        refreshDavaoWeatherAsync();
        Runnable tick = new Runnable() {
            int wxTick = 0;
            @Override public void run() {
                try {
                    if (++wxTick >= 15) { wxTick = 0; refreshDavaoWeatherAsync(); }
                    // 1. Check scheduled Morning Briefing & Night Cinema Auto-Dim
                    JSONObject au = store.getAutomationsObject();
                    java.util.Calendar cal = java.util.Calendar.getInstance();
                    String dayKey = cal.get(java.util.Calendar.YEAR) + "-" + cal.get(java.util.Calendar.DAY_OF_YEAR);
                    String hhmm = String.format(java.util.Locale.US, "%02d:%02d",
                        cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE));

                    if (au.optBoolean("morningEnabled", true) && hhmm.equals(au.optString("morningTime", "07:00")) && !dayKey.equals(lastMorningFiredDay)) {
                        lastMorningFiredDay = dayKey;
                        triggerMorningBriefing();
                    }
                    if (au.optBoolean("nightEnabled", false) && hhmm.equals(au.optString("nightTime", "23:30")) && !dayKey.equals(lastNightFiredDay)) {
                        lastNightFiredDay = dayKey;
                        handlePower("sleep");
                    }

                    // 2. Wi-Fi drop & recovery monitor
                    android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                    boolean online = false;
                    if (cm != null) {
                        android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
                        online = ni != null && ni.isConnected();
                    }
                    if (!lastWifiOnline && online) {
                        triggerAlert("Wi-Fi Back Online · HomeOS Reconnected", "Network");
                    }
                    lastWifiOnline = online;
                } catch (Exception ignored) {}
                mainHandler.postDelayed(this, 60000);
            }
        };
        mainHandler.postDelayed(tick, 15000);
    }

    // --- A3: ONE-TAP OTA SELF-UPDATER (GITHUB RELEASES + DROPPED APK INSTALLER) ---

    public String checkOtaReleaseSync() {
        JSONObject out = new JSONObject();
        try {
            String curVer = "7.0.0";
            try {
                curVer = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            } catch (Exception ignored) {}
            out.put("ok", true);
            out.put("currentVersion", curVer);

            // List any .apk files already uploaded to Dropzone
            JSONArray apks = new JSONArray();
            java.io.File dir = ApkContentProvider.getDropzoneDir(this);
            java.io.File[] files = dir.listFiles();
            if (files != null) {
                for (java.io.File f : files) {
                    if (f.isFile() && f.getName().toLowerCase(java.util.Locale.US).endsWith(".apk")) {
                        apks.put(new JSONObject().put("name", f.getName()).put("sizeKb", Math.max(1, f.length() / 1024L)));
                    }
                }
            }
            out.put("droppedApks", apks);

            // Check GitHub Releases API (zero API key!)
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(
                    "https://api.github.com/repos/Peeeweee/Project_HomeOS/releases/latest"
                ).openConnection();
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setRequestProperty("User-Agent", "HomeOS-TV/" + curVer);
                if (c.getResponseCode() == 200) {
                    try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream()))) {
                        StringBuilder sb = new StringBuilder();
                        String line;
                        while ((line = br.readLine()) != null) sb.append(line);
                        JSONObject rel = new JSONObject(sb.toString());
                        String tag = rel.optString("tag_name", "").replaceFirst("^[vV]", "");
                        String apkUrl = "";
                        JSONArray assets = rel.optJSONArray("assets");
                        if (assets != null) {
                            for (int i = 0; i < assets.length(); i++) {
                                JSONObject a = assets.optJSONObject(i);
                                if (a != null && a.optString("name", "").toLowerCase(java.util.Locale.US).endsWith(".apk")) {
                                    apkUrl = a.optString("browser_download_url", "");
                                    break;
                                }
                            }
                        }
                        out.put("latestVersion", tag);
                        out.put("downloadUrl", apkUrl);
                        out.put("hasUpdate", !tag.isEmpty() && !tag.equals(curVer) && !apkUrl.isEmpty());
                        out.put("notes", rel.optString("name", ""));
                    }
                } else {
                    out.put("latestVersion", curVer);
                    out.put("hasUpdate", false);
                }
                c.disconnect();
            } catch (Exception e) {
                out.put("latestVersion", curVer);
                out.put("hasUpdate", false);
            }
        } catch (Exception ignored) {}
        return out.toString();
    }

    public String installOtaApkSync(JSONObject req) {
        if (req == null) return "{\"ok\":false,\"error\":\"empty\"}";
        try {
            String fileName = req.optString("fileName", "").trim();
            String url = req.optString("url", "").trim();
            java.io.File dir = ApkContentProvider.getDropzoneDir(this);

            if (fileName.isEmpty() && !url.isEmpty() && url.startsWith("https://")) {
                fileName = "HomeOS-OTA-Update.apk";
                java.io.File dest = new java.io.File(dir, fileName);
                java.net.HttpURLConnection c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(25000);
                c.setInstanceFollowRedirects(true);
                try (InputStream is = c.getInputStream(); java.io.FileOutputStream fos = new java.io.FileOutputStream(dest)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = is.read(buf)) > 0) fos.write(buf, 0, n);
                } finally {
                    c.disconnect();
                }
            }

            if (fileName.isEmpty() || !fileName.toLowerCase(java.util.Locale.US).endsWith(".apk")) {
                return "{\"ok\":false,\"error\":\"invalid_apk\"}";
            }
            java.io.File target = new java.io.File(dir, fileName);
            if (!target.exists()) return "{\"ok\":false,\"error\":\"not_found\"}";

            final android.net.Uri apkUri = ApkContentProvider.uriForFileName(fileName);
            final String fLabel = fileName;
            mainHandler.post(() -> {
                try {
                    Intent install = new Intent(Intent.ACTION_VIEW);
                    install.setDataAndType(apkUri, "application/vnd.android.package-archive");
                    install.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(install);
                    triggerAlert("Installing " + fLabel + " — press OK on TV", "OTA Updater");
                } catch (Exception e) {
                    triggerAlert("Install prompt failed: " + e.getMessage(), "OTA Updater");
                }
            });
            return "{\"ok\":true,\"fileName\":\"" + fileName + "\"}";
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"" + (e.getMessage() != null ? e.getMessage().replace("\"", "'") : "failed") + "\"}";
        }
    }

    // --- B5: SMART VOICE & NATURAL-LANGUAGE COMMAND BAR ---

    public String handleSmartCommand(String rawText) {
        if (rawText == null || rawText.trim().isEmpty()) {
            return "{\"ok\":false,\"reply\":\"Type or say a command\"}";
        }
        String text = rawText.trim();
        String lower = text.toLowerCase(java.util.Locale.US);
        try {
            // 1. Living-Room Timers ("timer 15m rice", "set timer 30 seconds", "timer 5 min")
            if (lower.contains("timer")) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*(s|sec|secs|second|seconds|m|min|mins|minute|minutes|h|hr|hour|hours)?").matcher(lower);
                if (m.find()) {
                    int n = Integer.parseInt(m.group(1));
                    String unit = m.group(2) != null ? m.group(2) : "m";
                    int secs = unit.startsWith("s") ? n : (unit.startsWith("h") ? n * 3600 : n * 60);
                    String lbl = text.replaceAll("(?i)\\b(set|start|a|for|timer|min|mins|minute|minutes|sec|secs|second|seconds|hr|hour|hours|m|s|h)\\b", "")
                        .replaceAll("\\b\\d+\\b", "").trim();
                    if (lbl.isEmpty()) lbl = "Voice Timer";
                    addNamedTimerSeconds(lbl, secs);
                    return new JSONObject().put("ok", true).put("reply", "Timer started: " + lbl).toString();
                }
            }

            // 2. Karaoke ("sing multo", "karaoke ere")
            if (lower.startsWith("sing ") || lower.startsWith("karaoke ")) {
                String song = text.replaceFirst("(?i)^(sing|karaoke)\\s+", "").trim();
                if (!song.isEmpty()) {
                    store.addKaraokeSong(song, "Voice");
                    notifyBoardChanged();
                    triggerAlert("Karaoke: " + song, "Voice");
                    armKaraokeAutoReturn();
                    mainHandler.post(() -> appManager.searchYouTubeTv(song + " karaoke"));
                    return new JSONObject().put("ok", true).put("reply", "Opening karaoke: " + song).toString();
                }
            }

            // 3. Volume ("volume 40", "volume up", "volume down", "mute", "unmute")
            if (lower.contains("mute") || lower.contains("volume")) {
                if (lower.contains("unmute")) {
                    handleVolume("mute:false");
                    return "{\"ok\":true,\"reply\":\"TV Unmuted\"}";
                } else if (lower.contains("mute")) {
                    handleVolume("mute");
                    return "{\"ok\":true,\"reply\":\"TV Muted\"}";
                } else if (lower.contains("up") || lower.contains("louder")) {
                    handleVolume("up");
                    return "{\"ok\":true,\"reply\":\"Volume Up\"}";
                } else if (lower.contains("down") || lower.contains("quieter")) {
                    handleVolume("down");
                    return "{\"ok\":true,\"reply\":\"Volume Down\"}";
                } else {
                    java.util.regex.Matcher vm = java.util.regex.Pattern.compile("(\\d{1,3})").matcher(lower);
                    if (vm.find()) {
                        int v = Math.max(0, Math.min(100, Integer.parseInt(vm.group(1))));
                        handleVolume("set:" + v);
                        return "{\"ok\":true,\"reply\":\"Volume set to " + v + "%\"}";
                    }
                }
            }

            // 4. Announcements ("announce dinner is ready", "say ...")
            if (lower.startsWith("announce ") || lower.startsWith("say ") || lower.startsWith("alert ")) {
                String msg = text.replaceFirst("(?i)^(announce|say|alert)\\s+", "").trim();
                if (!msg.isEmpty()) {
                    triggerAlert(msg, "Voice");
                    return new JSONObject().put("ok", true).put("reply", "Sent alert: " + msg).toString();
                }
            }

            // 5. System & Ambient shortcuts
            if (lower.equals("ambient") || lower.contains("ambient wall")) {
                bringHomeOSToFront();
                mainHandler.postDelayed(() -> { UiListener l = uiListener; if (l != null) l.onOpenAmbient(); }, 250);
                return "{\"ok\":true,\"reply\":\"Opening Ambient Wall\"}";
            }
            if (lower.equals("home") || lower.contains("go home")) {
                handlePower("home");
                return "{\"ok\":true,\"reply\":\"Returned to HomeOS\"}";
            }
            if (lower.equals("sleep") || lower.contains("blackout") || lower.contains("turn off screen")) {
                handlePower("sleep");
                return "{\"ok\":true,\"reply\":\"TV Blackout Sleep active\"}";
            }
            if (lower.contains("boost") || lower.contains("clean ram")) {
                new Thread(() -> {
                    String r = boostMemorySync();
                    try {
                        JSONObject o = new JSONObject(r);
                        triggerAlert("TV Boosted · " + o.optInt("freeRamMb", 0) + " MB free", "Voice");
                    } catch (Exception ignored) {}
                }).start();
                return "{\"ok\":true,\"reply\":\"Boosting TV RAM...\"}";
            }
            if (lower.contains("morning briefing") || lower.equals("briefing")) {
                triggerMorningBriefing();
                return "{\"ok\":true,\"reply\":\"Showing Morning Briefing\"}";
            }

            // 6. Native TV Apps ("open netflix", "open crunchyroll", etc.)
            String[][] apps = new String[][]{
                {"netflix", "com.netflix.ninja", "Netflix"},
                {"youtube music", "com.google.android.youtube.tvmusic", "YouTube Music"},
                {"youtube kids", "com.google.android.youtube.tvkids", "YouTube Kids"},
                {"youtube", "com.google.android.youtube.tv", "YouTube"},
                {"crunchyroll", "com.crunchyroll.crunchyroid", "Crunchyroll"},
                {"spotify", "com.spotify.tv.android", "Spotify"},
                {"disney", "com.disneyplus.ph", "Disney+"},
                {"prime", "com.amazon.amazonvideo.livingroom", "Prime Video"},
                {"wetv", "com.tencent.qqlivei18n", "WeTV"},
                {"iqiyi", "com.iqiyi.i18n.tv", "iQIYI"},
                {"apple tv", "com.apple.atve.androidtv.appletv", "Apple TV"},
                {"hbo", "com.wbd.stream", "Max"},
                {"max", "com.wbd.stream", "Max"},
                {"brave", "com.bravetv.apple", "Brave TV"}
            };
            if (lower.startsWith("open ") || lower.startsWith("launch ") || lower.startsWith("play ")) {
                for (String[] a : apps) {
                    if (lower.contains(a[0])) {
                        final String pkg = a[1];
                        mainHandler.post(() -> appManager.launchApp(pkg));
                        return "{\"ok\":true,\"reply\":\"Opening " + a[2] + "\"}";
                    }
                }
            }

            // 7. Search YouTube ("search ...", "watch ...", "trailer ...")
            if (lower.startsWith("search ") || lower.startsWith("watch ") || lower.contains("trailer")) {
                String q = text.replaceFirst("(?i)^(search|watch)\\s+", "").trim();
                if (!q.isEmpty()) {
                    mainHandler.post(() -> appManager.searchYouTubeTv(q));
                    return new JSONObject().put("ok", true).put("reply", "Searching YouTube TV: " + q).toString();
                }
            }

            // 8. Smart URL or Brave Search fallback
            mainHandler.post(() -> appManager.openUrlOnTv(text));
            return new JSONObject().put("ok", true).put("reply", "Opened on TV: " + text).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"reply\":\"Could not run command\"}";
        }
    }

    private void armKaraokeAutoReturn() {
        karaokeSessionActive = true;
        karaokeSeenPlaying = false;
        karaokeStartedAtMs = System.currentTimeMillis();
        if (karaokeReturnTask != null) {
            mainHandler.removeCallbacks(karaokeReturnTask);
            karaokeReturnTask = null;
        }
    }

    private void checkKaraokeSongFinished(String unifiedJson) {
        if (!karaokeSessionActive) return;
        // Auto-expire guard after 12 minutes so normal TV watching later isn't affected
        if (System.currentTimeMillis() - karaokeStartedAtMs > 12 * 60 * 1000L) {
            karaokeSessionActive = false;
            return;
        }
        try {
            JSONObject np = new JSONObject(unifiedJson);
            String pkg = np.optString("package", "").toLowerCase(java.util.Locale.US);
            boolean isYt = pkg.contains("youtube") || np.optString("appName", "").toLowerCase(java.util.Locale.US).contains("youtube");
            boolean playing = np.optBoolean("playing", false);
            long pos = np.optLong("positionMs", 0L);
            long dur = np.optLong("durationMs", 0L);

            if (isYt && playing) {
                karaokeSeenPlaying = true;
                if (karaokeReturnTask != null) {
                    mainHandler.removeCallbacks(karaokeReturnTask);
                    karaokeReturnTask = null;
                }
                // Near the very end of the karaoke video (last 3 seconds of a >=25s track)
                if (dur >= 25000L && pos >= dur - 3500L) {
                    scheduleReturnToKaraokeMenu(3200L);
                }
            } else if (karaokeSeenPlaying && (!playing || !np.optBoolean("active", false))) {
                // Song stopped or ended after playing — wait 5s then return smoothly to Karaoke Studio!
                if (System.currentTimeMillis() - karaokeStartedAtMs >= 15000L && karaokeReturnTask == null) {
                    scheduleReturnToKaraokeMenu(5000L);
                }
            }
        } catch (Exception ignored) {}
    }

    private void scheduleReturnToKaraokeMenu(long delayMs) {
        if (karaokeReturnTask != null) mainHandler.removeCallbacks(karaokeReturnTask);
        karaokeReturnTask = () -> {
            if (!karaokeSessionActive) return;
            karaokeSessionActive = false;
            karaokeSeenPlaying = false;
            karaokeReturnTask = null;
            bringHomeOSToFront();
            mainHandler.postDelayed(() -> {
                UiListener l = uiListener;
                if (l != null) l.onOpenKaraokeStudio();
                triggerAlert("Song finished! Pick or sing the next track", "Karaoke");
            }, 450);
        };
        mainHandler.postDelayed(karaokeReturnTask, delayMs);
    }
}
