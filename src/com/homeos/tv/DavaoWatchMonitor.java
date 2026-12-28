package com.homeos.tv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 24/7 Davao Smart Watch Monitor (Earthquakes M5.0+ & Incoming Heavy Rain).
 * Polls USGS & Open-Meteo every 15 minutes with strict deduplication/cooldowns
 * and routes verified alerts to BOTH the TV Overlay and Amazon Echo Dot.
 */
public class DavaoWatchMonitor {
    public interface AlertCallback {
        void onWatchAlert(String message, String source);
    }

    private static final String PREFS = "homeos_watch_prefs";
    private static final String KEY_QUAKE_ON = "quake_watch_on";
    private static final String KEY_RAIN_ON = "rain_watch_on";
    private static final long RAIN_COOLDOWN_MS = 3L * 60L * 60L * 1000L; // 3 hours

    private final SharedPreferences prefs;
    private final AlertCallback callback;
    private ScheduledExecutorService scheduler;

    private final Set<String> seenQuakeIds = new HashSet<>();
    private boolean firstQuakePoll = true;
    private long lastRainAlertMs = 0;
    private volatile String lastChecked = "Starting...";
    private volatile String lastSummary = "All clear in Davao";

    public DavaoWatchMonitor(Context ctx, AlertCallback cb) {
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.callback = cb;
    }

    public boolean isQuakeWatchOn() { return prefs.getBoolean(KEY_QUAKE_ON, true); }
    public boolean isRainWatchOn() { return prefs.getBoolean(KEY_RAIN_ON, true); }

    public void setConfig(boolean quakeOn, boolean rainOn) {
        prefs.edit().putBoolean(KEY_QUAKE_ON, quakeOn).putBoolean(KEY_RAIN_ON, rainOn).apply();
    }

    public JSONObject getStatusJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("quakeOn", isQuakeWatchOn());
            obj.put("rainOn", isRainWatchOn());
            obj.put("lastChecked", lastChecked);
            obj.put("summary", lastSummary);
        } catch (Exception ignored) {}
        return obj;
    }

    public void start() {
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HomeOS-DavaoWatch");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::pollAll, 30, 15 * 60, TimeUnit.SECONDS);
    }

    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    public void pollNowAsync() {
        if (scheduler != null) scheduler.execute(this::pollAll);
    }

    private void pollAll() {
        try {
            String summary = "All clear in Davao";
            if (isQuakeWatchOn()) {
                String q = checkMindanaoQuakes();
                if (q != null) summary = q;
            }
            if (isRainWatchOn()) {
                String r = checkDavaoRain();
                if (r != null) summary = r;
            }
            lastSummary = summary;
            lastChecked = new SimpleDateFormat("h:mm a", Locale.US).format(new Date());
        } catch (Exception ignored) {}
    }

    private String checkMindanaoQuakes() {
        try {
            String url = "https://earthquake.usgs.gov/fdsnws/event/1/query?format=geojson"
                + "&minlatitude=4.5&maxlatitude=10.5&minlongitude=121.5&maxlongitude=128.0"
                + "&minmagnitude=5.0&limit=5&orderby=time";
            String body = httpGet(url);
            if (body == null) return null;
            JSONObject root = new JSONObject(body);
            JSONArray feats = root.optJSONArray("features");
            if (feats == null) return null;

            long cutoffMs = System.currentTimeMillis() - (60L * 60L * 1000L);
            String latestAlert = null;
            for (int i = 0; i < feats.length(); i++) {
                JSONObject f = feats.getJSONObject(i);
                String id = f.optString("id", "");
                JSONObject p = f.optJSONObject("properties");
                if (id.isEmpty() || p == null) continue;
                long t = p.optLong("time", 0);
                double mag = p.optDouble("mag", 0);
                String place = p.optString("place", "Mindanao");

                if (firstQuakePoll) {
                    seenQuakeIds.add(id);
                    continue;
                }
                if (!seenQuakeIds.contains(id) && t >= cutoffMs && mag >= 5.0) {
                    seenQuakeIds.add(id);
                    String msg = String.format(Locale.US, "M%.1f Earthquake near %s", mag, place);
                    latestAlert = msg;
                    if (callback != null) callback.onWatchAlert(msg, "Davao Watch · Quake");
                }
            }
            firstQuakePoll = false;
            return latestAlert;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String checkDavaoRain() {
        try {
            String url = "https://api.open-meteo.com/v1/forecast?latitude=7.1907&longitude=125.4553"
                + "&hourly=precipitation_probability,precipitation&forecast_hours=2&timezone=Asia%2FManila";
            String body = httpGet(url);
            if (body == null) return null;
            JSONObject root = new JSONObject(body);
            JSONObject hourly = root.optJSONObject("hourly");
            if (hourly == null) return null;
            JSONArray probs = hourly.optJSONArray("precipitation_probability");
            JSONArray mmArr = hourly.optJSONArray("precipitation");
            int maxProb = 0;
            double maxMm = 0;
            if (probs != null) {
                for (int i = 0; i < probs.length(); i++) maxProb = Math.max(maxProb, probs.optInt(i, 0));
            }
            if (mmArr != null) {
                for (int i = 0; i < mmArr.length(); i++) maxMm = Math.max(maxMm, mmArr.optDouble(i, 0));
            }
            if (maxProb >= 75 || maxMm >= 5.0) {
                String msg = String.format(Locale.US, "Heavy rain incoming in Davao (%d%% · %.1f mm/h)", maxProb, maxMm);
                long now = System.currentTimeMillis();
                if (now - lastRainAlertMs >= RAIN_COOLDOWN_MS) {
                    lastRainAlertMs = now;
                    if (callback != null) callback.onWatchAlert(msg, "Davao Watch · Weather");
                }
                return msg;
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private String httpGet(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("User-Agent", "HomeOS-TV/6.0");
            if (conn.getResponseCode() != 200) return null;
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return sb.toString();
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
