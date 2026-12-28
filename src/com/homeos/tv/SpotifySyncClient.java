package com.homeos.tv;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * 24/7 Spotify Connect Live Sync for HomeOS TV.
 * Polls Spotify Web API (/v1/me/player) using PKCE OAuth with automatic
 * refresh-token renewal so music playing on Amazon Echo Dot, iPhone, or Laptop
 * appears live on the HomeOS TV Play Card, Ambient Wall, and :3850 Companion.
 */
public class SpotifySyncClient {
    public interface UpdateListener {
        void onSpotifyChanged(String nowPlayingJson);
    }

    private static final String PREFS = "homeos_spotify_prefs";
    private static final String KEY_CLIENT_ID = "client_id";
    private static final String KEY_REFRESH_TOKEN = "refresh_token";
    private static final String KEY_ACCESS_TOKEN = "access_token";
    private static final String KEY_EXPIRES_AT = "expires_at";
    private static final String KEY_REDIRECT_URI = "redirect_uri";
    private static final String DEFAULT_REDIRECT = "http://127.0.0.1:8888/callback";

    private final SharedPreferences prefs;
    private final UpdateListener listener;
    private ScheduledExecutorService scheduler;

    private volatile String lastNowPlayingJson = "{\"active\":false}";
    private volatile boolean lastActive = false;
    private volatile String lastDeviceName = "";
    private volatile String lastStatus = "Not connected";
    private volatile boolean lastPlaying = false;

    public SpotifySyncClient(Context ctx, UpdateListener listener) {
        this.prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.listener = listener;
        if (isConnected()) {
            lastStatus = "Connected (Syncing...)";
        }
    }

    public boolean isConnected() {
        return !getClientId().isEmpty() && !getRefreshToken().isEmpty();
    }

    public String getClientId() { return prefs.getString(KEY_CLIENT_ID, ""); }
    public String getRefreshToken() { return prefs.getString(KEY_REFRESH_TOKEN, ""); }
    public String getRedirectUri() { return prefs.getString(KEY_REDIRECT_URI, DEFAULT_REDIRECT); }
    public boolean isTrackActive() { return lastActive; }
    public boolean isTrackPlaying() { return lastActive && lastPlaying; }
    public String getNowPlayingJson() { return lastNowPlayingJson; }

    public JSONObject getConfigStatusJson() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("clientId", getClientId());
            obj.put("redirectUri", getRedirectUri());
            obj.put("connected", isConnected());
            obj.put("active", lastActive);
            obj.put("deviceName", lastDeviceName);
            obj.put("status", lastStatus);
        } catch (Exception ignored) {}
        return obj;
    }

    public void start() {
        if (scheduler != null) return;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HomeOS-Spotify");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleAtFixedRate(this::pollCurrentPlayback, 2, 3, TimeUnit.SECONDS);
    }

    public void stop() {
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
    }

    public void disconnect() {
        prefs.edit()
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_EXPIRES_AT)
            .apply();
        lastActive = false;
        lastPlaying = false;
        lastDeviceName = "";
        lastStatus = "Disconnected";
        lastNowPlayingJson = "{\"active\":false}";
        if (listener != null) listener.onSpotifyChanged(lastNowPlayingJson);
    }

    /** Exchanges PKCE authorization code for Access + Refresh Token and saves permanently */
    public JSONObject exchangePkceCode(String clientId, String codeOrUrl, String codeVerifier, String redirectUri) {
        try {
            String cid = clientId == null ? "" : clientId.trim();
            String redir = (redirectUri == null || redirectUri.trim().isEmpty()) ? DEFAULT_REDIRECT : redirectUri.trim();
            String code = extractCode(codeOrUrl);
            if (cid.isEmpty() || code.isEmpty() || codeVerifier == null || codeVerifier.isEmpty()) {
                lastStatus = "Missing Client ID or authorization code";
                return getConfigStatusJson();
            }

            String form = "client_id=" + enc(cid)
                + "&grant_type=authorization_code"
                + "&code=" + enc(code)
                + "&redirect_uri=" + enc(redir)
                + "&code_verifier=" + enc(codeVerifier.trim());

            String resp = postForm("https://accounts.spotify.com/api/token", form);
            if (resp == null) {
                lastStatus = "Spotify token exchange failed (check Redirect URI)";
                return getConfigStatusJson();
            }
            JSONObject tok = new JSONObject(resp);
            String access = tok.optString("access_token", "");
            String refresh = tok.optString("refresh_token", "");
            long expiresIn = tok.optLong("expires_in", 3600);
            if (access.isEmpty() || refresh.isEmpty()) {
                lastStatus = tok.optString("error_description", "Token exchange rejected");
                return getConfigStatusJson();
            }

            prefs.edit()
                .putString(KEY_CLIENT_ID, cid)
                .putString(KEY_REDIRECT_URI, redir)
                .putString(KEY_ACCESS_TOKEN, access)
                .putString(KEY_REFRESH_TOKEN, refresh)
                .putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + (expiresIn - 120) * 1000L)
                .apply();
            lastStatus = "Connected · Live Sync Active";
            if (scheduler != null) scheduler.execute(this::pollCurrentPlayback);
        } catch (Exception e) {
            lastStatus = "Auth error: " + e.getMessage();
        }
        return getConfigStatusJson();
    }

    public boolean sendMediaControl(String action) {
        if (!isConnected()) return false;
        if (scheduler != null) {
            scheduler.execute(() -> {
                try {
                    String token = ensureValidAccessToken();
                    if (token == null) return;
                    if ("next".equals(action)) {
                        apiRequest("POST", "https://api.spotify.com/v1/me/player/next", token);
                    } else if ("prev".equals(action)) {
                        apiRequest("POST", "https://api.spotify.com/v1/me/player/previous", token);
                    } else if ("playpause".equals(action)) {
                        String ep = lastPlaying
                            ? "https://api.spotify.com/v1/me/player/pause"
                            : "https://api.spotify.com/v1/me/player/play";
                        apiRequest("PUT", ep, token);
                    }
                    Thread.sleep(350);
                    pollCurrentPlayback();
                } catch (Exception ignored) {}
            });
            return true;
        }
        return false;
    }

    private void pollCurrentPlayback() {
        if (!isConnected()) return;
        try {
            String token = ensureValidAccessToken();
            if (token == null) return;

            HttpURLConnection conn = (HttpURLConnection) new URL("https://api.spotify.com/v1/me/player").openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Authorization", "Bearer " + token);

            int code = conn.getResponseCode();
            if (code == 204) {
                // Nothing playing on any Spotify device right now
                boolean wasActive = lastActive;
                lastActive = false;
                lastPlaying = false;
                lastDeviceName = "";
                lastStatus = "Connected · Idle";
                lastNowPlayingJson = "{\"active\":false}";
                if (wasActive && listener != null) listener.onSpotifyChanged(lastNowPlayingJson);
                conn.disconnect();
                return;
            }
            if (code == 401) {
                prefs.edit().putLong(KEY_EXPIRES_AT, 0).apply();
                conn.disconnect();
                return;
            }
            if (code != 200) {
                conn.disconnect();
                return;
            }

            String body = readAll(conn.getInputStream());
            conn.disconnect();
            if (body == null || body.isEmpty()) return;

            JSONObject root = new JSONObject(body);
            JSONObject item = root.optJSONObject("item");
            if (item == null) {
                lastActive = false;
                lastNowPlayingJson = "{\"active\":false}";
                return;
            }

            boolean playing = root.optBoolean("is_playing", false);
            long progressMs = root.optLong("progress_ms", 0);
            long durationMs = item.optLong("duration_ms", 0);
            String title = item.optString("name", "");

            StringBuilder artists = new StringBuilder();
            JSONArray aArr = item.optJSONArray("artists");
            if (aArr != null) {
                for (int i = 0; i < aArr.length(); i++) {
                    JSONObject a = aArr.optJSONObject(i);
                    if (a != null) {
                        if (artists.length() > 0) artists.append(", ");
                        artists.append(a.optString("name", ""));
                    }
                }
            }

            String albumName = "";
            String artUrl = "";
            JSONObject album = item.optJSONObject("album");
            if (album != null) {
                albumName = album.optString("name", "");
                JSONArray imgs = album.optJSONArray("images");
                if (imgs != null && imgs.length() > 0) {
                    artUrl = imgs.optJSONObject(0).optString("url", "");
                }
            }

            String devName = "";
            JSONObject dev = root.optJSONObject("device");
            if (dev != null) devName = dev.optString("name", "");

            JSONObject out = new JSONObject();
            out.put("active", true);
            out.put("playing", playing);
            out.put("title", title);
            out.put("artist", artists.toString());
            out.put("album", albumName);
            out.put("pkg", "com.spotify.tv.android");
            out.put("appName", devName.isEmpty() ? "Spotify" : ("Spotify · " + devName));
            out.put("source", "spotify_connect");
            out.put("deviceName", devName);
            out.put("durationMs", durationMs);
            out.put("positionMs", progressMs);
            out.put("updatedAt", System.currentTimeMillis());
            out.put("art", artUrl);

            String nextJson = out.toString();
            lastActive = true;
            lastPlaying = playing;
            lastDeviceName = devName;
            lastStatus = (playing ? "Playing on " : "Paused on ") + (devName.isEmpty() ? "Spotify" : devName);
            lastNowPlayingJson = nextJson;
            if (listener != null) listener.onSpotifyChanged(nextJson);
        } catch (Exception ignored) {}
    }

    private synchronized String ensureValidAccessToken() {
        String access = prefs.getString(KEY_ACCESS_TOKEN, "");
        long expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0);
        if (!access.isEmpty() && System.currentTimeMillis() < expiresAt) {
            return access;
        }
        String cid = getClientId();
        String refresh = getRefreshToken();
        if (cid.isEmpty() || refresh.isEmpty()) return null;
        try {
            String form = "client_id=" + enc(cid)
                + "&grant_type=refresh_token"
                + "&refresh_token=" + enc(refresh);
            String resp = postForm("https://accounts.spotify.com/api/token", form);
            if (resp == null) return null;
            JSONObject tok = new JSONObject(resp);
            String newAccess = tok.optString("access_token", "");
            String newRefresh = tok.optString("refresh_token", "");
            long expiresIn = tok.optLong("expires_in", 3600);
            if (newAccess.isEmpty()) return null;
            SharedPreferences.Editor ed = prefs.edit()
                .putString(KEY_ACCESS_TOKEN, newAccess)
                .putLong(KEY_EXPIRES_AT, System.currentTimeMillis() + (expiresIn - 120) * 1000L);
            if (!newRefresh.isEmpty()) ed.putString(KEY_REFRESH_TOKEN, newRefresh);
            ed.apply();
            return newAccess;
        } catch (Exception e) {
            return null;
        }
    }

    private String extractCode(String input) {
        if (input == null) return "";
        String s = input.trim();
        int idx = s.indexOf("code=");
        if (idx >= 0) {
            s = s.substring(idx + 5);
            int amp = s.indexOf('&');
            if (amp >= 0) s = s.substring(0, amp);
            int hash = s.indexOf('#');
            if (hash >= 0) s = s.substring(0, hash);
        }
        return s.trim();
    }

    private void apiRequest(String method, String urlStr, String token) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("Authorization", "Bearer " + token);
            conn.setRequestProperty("Content-Length", "0");
            if ("POST".equals(method) || "PUT".equals(method)) {
                conn.setDoOutput(true);
                try (OutputStream os = conn.getOutputStream()) { os.flush(); }
            }
            conn.getResponseCode();
        } catch (Exception ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String postForm(String urlStr, String form) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(7000);
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            byte[] bytes = form.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) { os.write(bytes); }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            return is != null ? readAll(is) : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String readAll(InputStream is) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }

    private String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }
}
