package com.homeos.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.UUID;

/**
 * Thread-safe local persistence for HomeOS TV v2.0:
 * - Shared groceries/errands, sticky notes, countdowns
 * - Custom Wi-Fi device names (IP -> friendly name)
 * - Accent theme preference (emerald / ocean / amber / mono)
 * - Ambient Wall family photos stored on disk in filesDir/photos
 */
public class HomeStore {
    private static final String PREFS = "homeos_board";
    private static final String KEY_GROCERIES = "groceries";
    private static final String KEY_NOTES = "notes";
    private static final String KEY_COUNTDOWNS = "countdowns";
    private static final String KEY_DEVICE_NAMES = "device_names";
    private static final String KEY_ACCENT = "accent_theme";
    private static final String KEY_SINRIC = "sinric_config";
    private static final String KEY_CAST_HISTORY = "cast_history";
    private static final String KEY_PINNED_LINKS = "pinned_links";
    private static final String KEY_WATCHLIST = "watchlist";

    private static final int MAX_GROCERIES = 40;
    private static final int MAX_NOTES = 12;
    private static final int MAX_COUNTDOWNS = 10;
    private static final int MAX_PHOTOS = 8;
    private static final int MAX_CAST_HISTORY = 10;
    private static final int MAX_PINNED_LINKS = 12;
    private static final int MAX_WATCHLIST = 24;

    private final SharedPreferences prefs;
    private final File photosDir;

    public HomeStore(Context context) {
        Context app = context.getApplicationContext();
        this.prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.photosDir = new File(app.getFilesDir(), "photos");
        if (!this.photosDir.exists()) this.photosDir.mkdirs();
    }

    private JSONArray loadArray(String key) {
        String raw = prefs.getString(key, "[]");
        try {
            return new JSONArray(raw);
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private void saveArray(String key, JSONArray arr) {
        prefs.edit().putString(key, arr.toString()).apply();
    }

    private String makeId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private String clean(String s, int maxLen) {
        if (s == null) return "";
        s = s.trim().replaceAll("\\s+", " ");
        return s.length() > maxLen ? s.substring(0, maxLen) : s;
    }

    // --- THEME ACCENT ---

    public synchronized String getAccent() {
        return prefs.getString(KEY_ACCENT, "emerald");
    }

    public synchronized String setAccent(String accent) {
        String a = clean(accent, 16).toLowerCase();
        if (!"emerald".equals(a) && !"ocean".equals(a) && !"amber".equals(a) && !"mono".equals(a)) {
            a = "emerald";
        }
        prefs.edit().putString(KEY_ACCENT, a).apply();
        return a;
    }

    // --- CUSTOM WI-FI DEVICE NAMES ---

    public synchronized JSONObject getDeviceNamesObject() {
        String raw = prefs.getString(KEY_DEVICE_NAMES, "{}");
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public synchronized boolean setDeviceName(String ip, String name) {
        String cleanIp = clean(ip, 32);
        if (cleanIp.isEmpty()) return false;
        String cleanName = clean(name, 36);
        try {
            JSONObject map = getDeviceNamesObject();
            if (cleanName.isEmpty()) {
                map.remove(cleanIp);
            } else {
                map.put(cleanIp, cleanName);
            }
            prefs.edit().putString(KEY_DEVICE_NAMES, map.toString()).apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // --- AMBIENT FAMILY PHOTOS ---

    public synchronized JSONArray listPhotosArray() {
        JSONArray arr = new JSONArray();
        File[] files = photosDir.listFiles((dir, name) -> name.endsWith(".jpg"));
        if (files == null || files.length == 0) return arr;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for (File f : files) {
            try {
                String id = f.getName().replace(".jpg", "");
                JSONObject obj = new JSONObject();
                obj.put("id", id);
                obj.put("url", "/api/photo/" + id);
                obj.put("ts", f.lastModified());
                arr.put(obj);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    public synchronized boolean savePhotoBase64(String dataUrl) {
        if (dataUrl == null || dataUrl.isEmpty()) return false;
        try {
            String b64 = dataUrl;
            int comma = b64.indexOf(',');
            if (comma >= 0) b64 = b64.substring(comma + 1);
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);
            if (bytes == null || bytes.length < 256 || bytes.length > 1_200_000) return false;

            // Enforce MAX_PHOTOS by removing oldest if needed
            File[] existing = photosDir.listFiles((dir, name) -> name.endsWith(".jpg"));
            if (existing != null && existing.length >= MAX_PHOTOS) {
                Arrays.sort(existing, Comparator.comparingLong(File::lastModified));
                for (int i = 0; i <= existing.length - MAX_PHOTOS; i++) {
                    existing[i].delete();
                }
            }

            String id = makeId();
            File out = new File(photosDir, id + ".jpg");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(bytes);
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized byte[] getPhotoBytes(String id) {
        if (id == null || !id.matches("[a-zA-Z0-9_-]{4,24}")) return null;
        File f = new File(photosDir, id + ".jpg");
        if (!f.exists() || !f.isFile()) return null;
        try (FileInputStream fis = new FileInputStream(f);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized boolean deletePhoto(String id) {
        if (id == null || !id.matches("[a-zA-Z0-9_-]{4,24}")) return false;
        File f = new File(photosDir, id + ".jpg");
        return f.exists() && f.delete();
    }

    // --- BACKUP & RESTORE ---

    public synchronized JSONObject exportBackupObject() {
        JSONObject o = new JSONObject();
        try {
            o.put("groceries", loadArray(KEY_GROCERIES));
            o.put("notes", loadArray(KEY_NOTES));
            o.put("countdowns", loadArray(KEY_COUNTDOWNS));
            o.put("deviceNames", getDeviceNamesObject());
            o.put("accent", getAccent());
        } catch (Exception ignored) {}
        return o;
    }

    public synchronized boolean importBackupObject(JSONObject o) {
        if (o == null) return false;
        try {
            SharedPreferences.Editor ed = prefs.edit();
            if (o.has("groceries")) ed.putString(KEY_GROCERIES, o.getJSONArray("groceries").toString());
            if (o.has("notes")) ed.putString(KEY_NOTES, o.getJSONArray("notes").toString());
            if (o.has("countdowns")) ed.putString(KEY_COUNTDOWNS, o.getJSONArray("countdowns").toString());
            if (o.has("deviceNames")) ed.putString(KEY_DEVICE_NAMES, o.getJSONObject("deviceNames").toString());
            if (o.has("accent")) ed.putString(KEY_ACCENT, o.optString("accent", "emerald"));
            ed.apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // --- FULL BOARD SNAPSHOT ---

    public synchronized String getBoardJson(String tvIp, int port) {
        JSONObject root = new JSONObject();
        try {
            root.put("groceries", loadArray(KEY_GROCERIES));
            root.put("notes", loadArray(KEY_NOTES));
            root.put("countdowns", loadArray(KEY_COUNTDOWNS));
            root.put("photos", listPhotosArray());
            root.put("castHistory", loadArray(KEY_CAST_HISTORY));
            root.put("pinnedLinks", loadArray(KEY_PINNED_LINKS));
            root.put("watchlist", loadArray(KEY_WATCHLIST));
            root.put("deviceNames", getDeviceNamesObject());
            root.put("accent", getAccent());
            root.put("tvIp", tvIp != null ? tvIp : "");
            root.put("port", port);
            root.put("url", (tvIp != null && !tvIp.isEmpty()) ? ("http://" + tvIp + ":" + port) : "");
            root.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {}
        return root.toString();
    }

    // --- CAST HISTORY, PINNED LINKS & FAMILY WATCHLIST ---

    public synchronized void recordCastHistory(String url) {
        String u = clean(url, 320);
        if (u.isEmpty()) return;
        try {
            String host = u;
            try {
                java.net.URI parsed = java.net.URI.create(u.startsWith("http") ? u : ("https://" + u));
                if (parsed.getHost() != null) host = parsed.getHost().replaceFirst("^www\\.", "");
            } catch (Exception ignored) {}
            JSONArray old = loadArray(KEY_CAST_HISTORY);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("id", makeId());
            item.put("url", u);
            item.put("host", clean(host, 48));
            item.put("ts", System.currentTimeMillis());
            next.put(item);
            for (int i = 0; i < old.length() && next.length() < MAX_CAST_HISTORY; i++) {
                JSONObject prev = old.optJSONObject(i);
                if (prev != null && !u.equalsIgnoreCase(prev.optString("url"))) {
                    next.put(prev);
                }
            }
            saveArray(KEY_CAST_HISTORY, next);
        } catch (Exception ignored) {}
    }

    public synchronized boolean pinLink(String title, String url) {
        String u = clean(url, 320);
        if (u.isEmpty()) return false;
        String t = clean(title, 48);
        if (t.isEmpty()) {
            try {
                java.net.URI parsed = java.net.URI.create(u.startsWith("http") ? u : ("https://" + u));
                t = parsed.getHost() != null ? parsed.getHost().replaceFirst("^www\\.", "") : u;
            } catch (Exception e) { t = u; }
        }
        try {
            JSONArray old = loadArray(KEY_PINNED_LINKS);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("id", makeId());
            item.put("title", clean(t, 48));
            item.put("url", u);
            next.put(item);
            for (int i = 0; i < old.length() && next.length() < MAX_PINNED_LINKS; i++) {
                JSONObject prev = old.optJSONObject(i);
                if (prev != null && !u.equalsIgnoreCase(prev.optString("url"))) next.put(prev);
            }
            saveArray(KEY_PINNED_LINKS, next);
            return true;
        } catch (Exception e) { return false; }
    }

    public synchronized boolean unpinLink(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_PINNED_LINKS);
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) removed = true;
                else next.put(o);
            }
            if (removed) saveArray(KEY_PINNED_LINKS, next);
            return removed;
        } catch (Exception e) { return false; }
    }

    public synchronized boolean addWatchlistItem(String title, String kind, String poster, String by) {
        String t = clean(title, 90);
        if (t.isEmpty()) return false;
        try {
            JSONArray old = loadArray(KEY_WATCHLIST);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("id", makeId());
            item.put("title", t);
            item.put("kind", clean(kind, 24));
            item.put("poster", clean(poster, 320));
            item.put("by", clean(by, 24));
            item.put("ts", System.currentTimeMillis());
            next.put(item);
            for (int i = 0; i < old.length() && next.length() < MAX_WATCHLIST; i++) {
                JSONObject prev = old.optJSONObject(i);
                if (prev != null && !t.equalsIgnoreCase(prev.optString("title"))) next.put(prev);
            }
            saveArray(KEY_WATCHLIST, next);
            return true;
        } catch (Exception e) { return false; }
    }

    public synchronized boolean deleteWatchlistItem(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_WATCHLIST);
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) removed = true;
                else next.put(o);
            }
            if (removed) saveArray(KEY_WATCHLIST, next);
            return removed;
        } catch (Exception e) { return false; }
    }

    // --- GROCERIES / ERRANDS ---

    public synchronized boolean addGrocery(String text, String by, String desc) {
        String t = clean(text, 80);
        if (t.isEmpty()) return false;
        String author = clean(by, 24);
        String dsc = clean(desc, 220);
        try {
            JSONArray old = loadArray(KEY_GROCERIES);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("id", makeId());
            item.put("text", t);
            item.put("desc", dsc);
            item.put("by", author);
            item.put("done", false);
            item.put("ts", System.currentTimeMillis());
            next.put(item);
            for (int i = 0; i < old.length() && next.length() < MAX_GROCERIES; i++) {
                next.put(old.get(i));
            }
            saveArray(KEY_GROCERIES, next);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean toggleGrocery(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_GROCERIES);
            boolean changed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) {
                    o.put("done", !o.optBoolean("done", false));
                    changed = true;
                    break;
                }
            }
            if (changed) saveArray(KEY_GROCERIES, arr);
            return changed;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean deleteGrocery(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_GROCERIES);
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) {
                    removed = true;
                } else {
                    next.put(o);
                }
            }
            if (removed) saveArray(KEY_GROCERIES, next);
            return removed;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized int clearDoneGroceries() {
        try {
            JSONArray arr = loadArray(KEY_GROCERIES);
            JSONArray next = new JSONArray();
            int removed = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (o.optBoolean("done", false)) {
                    removed++;
                } else {
                    next.put(o);
                }
            }
            if (removed > 0) saveArray(KEY_GROCERIES, next);
            return removed;
        } catch (Exception e) {
            return 0;
        }
    }

    // --- STICKY NOTES ---

    public synchronized boolean addNote(String text, String author, String desc) {
        String t = clean(text, 160);
        if (t.isEmpty()) return false;
        String by = clean(author, 24);
        String dsc = clean(desc, 260);
        try {
            JSONArray old = loadArray(KEY_NOTES);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("id", makeId());
            item.put("text", t);
            item.put("desc", dsc);
            item.put("author", by.isEmpty() ? "Family" : by);
            item.put("ts", System.currentTimeMillis());
            next.put(item);
            for (int i = 0; i < old.length() && next.length() < MAX_NOTES; i++) {
                next.put(old.get(i));
            }
            saveArray(KEY_NOTES, next);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean deleteNote(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_NOTES);
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) {
                    removed = true;
                } else {
                    next.put(o);
                }
            }
            if (removed) saveArray(KEY_NOTES, next);
            return removed;
        } catch (Exception e) {
            return false;
        }
    }

    // --- COUNTDOWNS ---

    public synchronized boolean addCountdown(String title, String date, String desc) {
        String t = clean(title, 60);
        String d = clean(date, 16);
        String dsc = clean(desc, 220);
        if (t.isEmpty() || !d.matches("\\d{4}-\\d{2}-\\d{2}")) return false;
        try {
            JSONArray old = loadArray(KEY_COUNTDOWNS);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("id", makeId());
            item.put("title", t);
            item.put("date", d);
            item.put("desc", dsc);
            item.put("ts", System.currentTimeMillis());
            next.put(item);
            for (int i = 0; i < old.length() && next.length() < MAX_COUNTDOWNS; i++) {
                next.put(old.get(i));
            }
            saveArray(KEY_COUNTDOWNS, next);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean deleteCountdown(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_COUNTDOWNS);
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) {
                    removed = true;
                } else {
                    next.put(o);
                }
            }
            if (removed) saveArray(KEY_COUNTDOWNS, next);
            return removed;
        } catch (Exception e) {
            return false;
        }
    }

    // --- SINRIC PRO ALEXA CLOUD CONFIG ---

    public synchronized JSONObject getSinricConfig() {
        String raw = prefs.getString(KEY_SINRIC, "{}");
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    public synchronized JSONObject setSinricConfig(String appKey, String appSecret, String tvDeviceId, String movieDeviceId, String ambientDeviceId, String notifyDeviceId) {
        try {
            JSONObject cur = getSinricConfig();
            JSONObject next = new JSONObject();
            String k = clean(appKey, 128);
            String s = clean(appSecret, 256);
            // Keep existing secret if caller left it blank while updating IDs
            if (s.isEmpty() && !k.isEmpty()) {
                s = cur.optString("appSecret", "");
            }
            next.put("appKey", k);
            next.put("appSecret", s);
            next.put("tvDeviceId", clean(tvDeviceId, 64));
            next.put("movieDeviceId", clean(movieDeviceId, 64));
            next.put("ambientDeviceId", clean(ambientDeviceId, 64));
            next.put("notifyDeviceId", clean(notifyDeviceId, 64));
            prefs.edit().putString(KEY_SINRIC, next.toString()).apply();
            return next;
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
