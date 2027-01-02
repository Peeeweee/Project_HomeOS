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
    private static final String KEY_BILLS = "bills";
    private static final String KEY_HALL_OF_FAME = "hall_of_fame";
    private static final String KEY_ACTIVE_PHOTO = "active_ambient_photo";
    private static final String KEY_PHOTO_CYCLE = "ambient_photo_cycle";
    private static final String KEY_KARAOKE = "karaoke_queue";
    private static final String KEY_AUTOMATIONS = "daily_automations";
    private static final String KEY_AMBIENT_WIDGET = "ambient_widget_mode";
    private static final String KEY_PARENT_PIN = "parent_pin";

    private static final int MAX_GROCERIES = 40;
    private static final int MAX_NOTES = 12;
    private static final int MAX_COUNTDOWNS = 10;
    private static final int MAX_PHOTOS = 8;
    private static final int MAX_CAST_HISTORY = 10;
    private static final int MAX_PINNED_LINKS = 12;
    private static final int MAX_WATCHLIST = 24;
    private static final int MAX_BILLS = 24;

    private final SharedPreferences prefs;
    private final File photosDir;
    private final File billsDir;

    // In-memory live state for the 3 Family Mini-Games (zero disk wear, instant TV <-> Phone sync)
    private final JSONObject gameState = new JSONObject();

    public HomeStore(Context context) {
        Context app = context.getApplicationContext();
        this.prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        this.photosDir = new File(app.getFilesDir(), "photos");
        if (!this.photosDir.exists()) this.photosDir.mkdirs();
        this.billsDir = new File(app.getFilesDir(), "bills");
        if (!this.billsDir.exists()) this.billsDir.mkdirs();
        initDefaultGameState();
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
            prefs.edit().putString(KEY_ACTIVE_PHOTO, id).apply();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized String getActivePhotoId() {
        return prefs.getString(KEY_ACTIVE_PHOTO, "");
    }

    public synchronized void setActivePhotoId(String id) {
        prefs.edit().putString(KEY_ACTIVE_PHOTO, clean(id, 32)).apply();
    }

    public synchronized boolean isPhotoAutoCycle() {
        return prefs.getBoolean(KEY_PHOTO_CYCLE, true);
    }

    public synchronized void setPhotoAutoCycle(boolean cycle) {
        prefs.edit().putBoolean(KEY_PHOTO_CYCLE, cycle).apply();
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
            o.put("watchlist", loadArray(KEY_WATCHLIST));
            o.put("bills", loadArray(KEY_BILLS));
            o.put("pinnedLinks", loadArray(KEY_PINNED_LINKS));
            o.put("karaoke", loadArray(KEY_KARAOKE));
            o.put("automations", getAutomationsObject());
            o.put("ambientWidget", getAmbientWidgetMode());
            o.put("hallOfFame", new JSONObject(prefs.getString(KEY_HALL_OF_FAME, "{}")));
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
            if (o.has("watchlist")) ed.putString(KEY_WATCHLIST, o.getJSONArray("watchlist").toString());
            if (o.has("bills")) ed.putString(KEY_BILLS, o.getJSONArray("bills").toString());
            if (o.has("pinnedLinks")) ed.putString(KEY_PINNED_LINKS, o.getJSONArray("pinnedLinks").toString());
            if (o.has("karaoke")) ed.putString(KEY_KARAOKE, o.getJSONArray("karaoke").toString());
            if (o.has("automations")) ed.putString(KEY_AUTOMATIONS, o.getJSONObject("automations").toString());
            if (o.has("ambientWidget")) ed.putString(KEY_AMBIENT_WIDGET, clean(o.optString("ambientWidget", "frame"), 16));
            if (o.has("hallOfFame")) ed.putString(KEY_HALL_OF_FAME, o.getJSONObject("hallOfFame").toString());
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
            root.put("activePhotoId", getActivePhotoId());
            root.put("photoAutoCycle", isPhotoAutoCycle());
            root.put("ambientWidget", getAmbientWidgetMode());
            root.put("karaoke", loadArray(KEY_KARAOKE));
            root.put("automations", getAutomationsObject());
            root.put("hasParentPin", !getParentPin().isEmpty());
            root.put("castHistory", loadArray(KEY_CAST_HISTORY));
            root.put("pinnedLinks", loadArray(KEY_PINNED_LINKS));
            root.put("watchlist", loadArray(KEY_WATCHLIST));
            root.put("bills", loadArray(KEY_BILLS));
            root.put("hallOfFame", getHallOfFameArray());
            root.put("game", new JSONObject(gameState.toString()));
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
        return addWatchlistItem(title, kind, poster, by, "");
    }

    public synchronized boolean addWatchlistItem(String title, String kind, String poster, String by, String year) {
        String t = clean(title, 90);
        if (t.isEmpty()) return false;
        try {
            JSONArray old = loadArray(KEY_WATCHLIST);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("id", makeId());
            item.put("title", t);
            item.put("kind", clean(kind, 24));
            item.put("year", clean(year, 12));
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

    // --- HOUSEHOLD BILLS & CHORES (WITH OPTIONAL RECEIPT PHOTO) ---

    public synchronized boolean addBill(String title, String amountPhp, String dueDate, String cycle, String notes, String receiptBase64) {
        String t = clean(title, 64);
        if (t.isEmpty()) return false;
        String amt = clean(amountPhp, 20).replaceAll("[^0-9.,]", "");
        String due = clean(dueDate, 16);
        String cyc = clean(cycle, 16).toLowerCase();
        if (!"monthly".equals(cyc) && !"weekly".equals(cyc) && !"once".equals(cyc)) cyc = "monthly";
        String nt = clean(notes, 220);
        try {
            String id = makeId();
            boolean hasReceipt = false;
            if (receiptBase64 != null && receiptBase64.length() > 80) {
                String cleanB64 = receiptBase64;
                int comma = cleanB64.indexOf(',');
                if (comma >= 0) cleanB64 = cleanB64.substring(comma + 1);
                byte[] bytes = Base64.decode(cleanB64, Base64.DEFAULT);
                if (bytes != null && bytes.length >= 200 && bytes.length <= 2_500_000) {
                    File out = new File(billsDir, id + ".jpg");
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        fos.write(bytes);
                    }
                    hasReceipt = true;
                }
            }
            JSONArray old = loadArray(KEY_BILLS);
            JSONArray next = new JSONArray();
            JSONObject item = new JSONObject();
            item.put("id", id);
            item.put("title", t);
            item.put("amount", amt);
            item.put("dueDate", due);
            item.put("cycle", cyc);
            item.put("notes", nt);
            item.put("paid", false);
            item.put("hasReceipt", hasReceipt);
            item.put("ts", System.currentTimeMillis());
            next.put(item);
            for (int i = 0; i < old.length() && next.length() < MAX_BILLS; i++) {
                next.put(old.get(i));
            }
            saveArray(KEY_BILLS, next);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean toggleBillPaid(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_BILLS);
            boolean changed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) {
                    boolean nextPaid = !o.optBoolean("paid", false);
                    o.put("paid", nextPaid);
                    o.put("paidAt", nextPaid ? System.currentTimeMillis() : 0);
                    changed = true;
                    break;
                }
            }
            if (changed) saveArray(KEY_BILLS, arr);
            return changed;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean deleteBill(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_BILLS);
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) {
                    removed = true;
                    File f = new File(billsDir, id + ".jpg");
                    if (f.exists()) f.delete();
                } else {
                    next.put(o);
                }
            }
            if (removed) saveArray(KEY_BILLS, next);
            return removed;
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized byte[] getBillReceiptBytes(String id) {
        if (id == null || !id.matches("[a-zA-Z0-9_-]{4,24}")) return null;
        File f = new File(billsDir, id + ".jpg");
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

    // --- LIVING-ROOM MINI-GAMES (PINOY HENYO, ANONG ULAM ROULETTE, FAMILY TRIVIA) ---

    private synchronized void initDefaultGameState() {
        try {
            JSONObject henyo = new JSONObject();
            henyo.put("word", "");
            henyo.put("category", "General");
            henyo.put("setter", "");
            henyo.put("status", "idle"); // idle | playing | won | timeout
            henyo.put("endsAt", 0L);
            henyo.put("oo", 0);
            henyo.put("hindi", 0);
            henyo.put("pwede", 0);
            henyo.put("queue", new JSONArray());

            JSONObject ulam = new JSONObject();
            JSONArray defaults = new JSONArray();
            String[] starters = new String[]{ "Sinigang", "Adobo", "Sisig", "Fried Chicken", "Kare-Kare", "Ramen" };
            for (String s : starters) {
                JSONObject u = new JSONObject();
                u.put("id", makeId());
                u.put("text", s);
                u.put("by", "House");
                defaults.put(u);
            }
            ulam.put("items", defaults);
            ulam.put("winner", "");
            ulam.put("spinId", 0);

            JSONObject trivia = new JSONObject();
            trivia.put("status", "idle"); // idle | question | revealed | finished
            trivia.put("setId", "ph");
            trivia.put("qIdx", 0);
            trivia.put("startedAt", 0L);
            trivia.put("endsAt", 0L);
            trivia.put("answers", new JSONObject());
            trivia.put("nextVotes", new JSONObject());
            trivia.put("allAnswered", false);
            trivia.put("lastCorrectIdx", -1);
            trivia.put("lastCorrectPlayers", new JSONArray());
            trivia.put("fastestPlayer", new JSONObject());
            trivia.put("streaks", new JSONObject());
            trivia.put("playedSets", new JSONArray());
            trivia.put("reactions", new JSONArray());
            trivia.put("scores", new JSONObject());
            trivia.put("players", new JSONObject());

            JSONObject impostor = new JSONObject();
            impostor.put("status", "idle"); // idle | playing | revealed
            impostor.put("players", new JSONObject());
            impostor.put("impostor", "");
            impostor.put("location", "");
            impostor.put("endsAt", 0L);
            impostor.put("votes", new JSONObject());
            impostor.put("round", 0);

            JSONObject wyr = new JSONObject();
            wyr.put("status", "voting"); // voting | revealed
            wyr.put("setId", "pinoy");   // pinoy | money | powers | chaos | wild
            wyr.put("qIdx", 0);
            wyr.put("votes", new JSONObject());

            gameState.put("activeGame", "henyo"); // henyo | ulam | trivia | impostor | wyr
            gameState.put("henyo", henyo);
            gameState.put("ulam", ulam);
            gameState.put("trivia", trivia);
            gameState.put("impostor", impostor);
            gameState.put("wyr", wyr);
            gameState.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {}
    }

    public synchronized String getGameStateJson() {
        return gameState.toString();
    }

    public synchronized String handleGameAction(JSONObject req) {
        if (req == null) return gameState.toString();
        String game = clean(req.optString("game", ""), 16).toLowerCase();
        String act = clean(req.optString("action", ""), 24).toLowerCase();
        try {
            if ("switch".equals(act) && ("henyo".equals(game) || "ulam".equals(game) || "trivia".equals(game))) {
                gameState.put("activeGame", game);
            } else if ("henyo".equals(game)) {
                gameState.put("activeGame", "henyo");
                JSONObject h = gameState.getJSONObject("henyo");
                if (!h.has("queue")) h.put("queue", new JSONArray());
                JSONArray q = h.getJSONArray("queue");
                if ("start".equals(act)) {
                    String word = clean(req.optString("word", ""), 48);
                    String cat = clean(req.optString("category", "General"), 24);
                    String by = clean(req.optString("by", "Phone"), 20);
                    int durSec = Math.max(30, Math.min(300, req.optInt("seconds", 120)));
                    if (!word.isEmpty()) {
                        h.put("word", word);
                        h.put("category", cat.isEmpty() ? "General" : cat);
                        h.put("setter", by.isEmpty() ? "Phone" : by);
                        h.put("status", "playing");
                        h.put("endsAt", System.currentTimeMillis() + (durSec * 1000L));
                        h.put("oo", 0);
                        h.put("hindi", 0);
                        h.put("pwede", 0);
                    }
                } else if ("suggest".equals(act)) {
                    String word = clean(req.optString("word", ""), 48);
                    String cat = clean(req.optString("category", "General"), 24);
                    String by = clean(req.optString("by", "Phone"), 20);
                    if (!word.isEmpty() && q.length() < 20) {
                        JSONObject item = new JSONObject();
                        item.put("id", makeId());
                        item.put("word", word);
                        item.put("category", cat.isEmpty() ? "General" : cat);
                        item.put("by", by.isEmpty() ? "Phone" : by);
                        q.put(item);
                    }
                } else if ("pop_queue".equals(act)) {
                    if (q.length() > 0) {
                        JSONObject first = q.getJSONObject(0);
                        JSONArray nextQ = new JSONArray();
                        for (int i = 1; i < q.length(); i++) nextQ.put(q.get(i));
                        h.put("queue", nextQ);
                        h.put("word", first.optString("word", ""));
                        h.put("category", first.optString("category", "General"));
                        h.put("setter", first.optString("by", "Phone"));
                        h.put("status", "playing");
                        h.put("endsAt", System.currentTimeMillis() + 120_000L);
                        h.put("oo", 0);
                        h.put("hindi", 0);
                        h.put("pwede", 0);
                    }
                } else if ("oo".equals(act)) {
                    h.put("oo", h.optInt("oo", 0) + 1);
                } else if ("hindi".equals(act)) {
                    h.put("hindi", h.optInt("hindi", 0) + 1);
                } else if ("pwede".equals(act)) {
                    h.put("pwede", h.optInt("pwede", 0) + 1);
                } else if ("won".equals(act)) {
                    h.put("status", "won");
                } else if ("timeout".equals(act)) {
                    h.put("status", "timeout");
                } else if ("reset".equals(act)) {
                    h.put("word", "");
                    h.put("status", "idle");
                    h.put("endsAt", 0L);
                    h.put("oo", 0);
                    h.put("hindi", 0);
                    h.put("pwede", 0);
                }
            } else if ("ulam".equals(game)) {
                gameState.put("activeGame", "ulam");
                JSONObject u = gameState.getJSONObject("ulam");
                JSONArray items = u.getJSONArray("items");
                if ("add".equals(act)) {
                    String txt = clean(req.optString("text", ""), 32);
                    String by = clean(req.optString("by", "Family"), 20);
                    if (!txt.isEmpty() && items.length() < 16) {
                        JSONObject entry = new JSONObject();
                        entry.put("id", makeId());
                        entry.put("text", txt);
                        entry.put("by", by.isEmpty() ? "Family" : by);
                        items.put(entry);
                    }
                } else if ("delete".equals(act)) {
                    String id = req.optString("id", "");
                    JSONArray next = new JSONArray();
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.getJSONObject(i);
                        if (!id.equals(it.optString("id"))) next.put(it);
                    }
                    u.put("items", next);
                } else if ("clear".equals(act)) {
                    u.put("items", new JSONArray());
                    u.put("winner", "");
                } else if ("spin".equals(act)) {
                    if (items.length() > 0) {
                        int pick = new java.util.Random().nextInt(items.length());
                        u.put("winner", items.getJSONObject(pick).optString("text", ""));
                        u.put("winnerIdx", pick);
                        u.put("spinId", u.optInt("spinId", 0) + 1);
                    }
                }
            } else if ("trivia".equals(game)) {
                gameState.put("activeGame", "trivia");
                JSONObject tr = gameState.getJSONObject("trivia");
                JSONObject scores = tr.getJSONObject("scores");
                if (!tr.has("answers")) tr.put("answers", new JSONObject());
                if (!tr.has("players")) tr.put("players", new JSONObject());
                JSONObject answers = tr.getJSONObject("answers");
                JSONObject players = tr.getJSONObject("players");

                if (!tr.has("nextVotes")) tr.put("nextVotes", new JSONObject());
                if (!tr.has("streaks")) tr.put("streaks", new JSONObject());
                if (!tr.has("playedSets")) tr.put("playedSets", new JSONArray());
                if (!tr.has("reactions")) tr.put("reactions", new JSONArray());
                JSONObject nextVotes = tr.getJSONObject("nextVotes");
                JSONObject streaks = tr.getJSONObject("streaks");

                if ("set".equals(act)) {
                    String sid = clean(req.optString("setId", "ph"), 24).toLowerCase();
                    if (!sid.matches("[a-z0-9_-]{1,24}")) sid = "ph";
                    tr.put("setId", sid);
                    tr.put("qIdx", 0);
                    tr.put("status", "idle");
                    tr.put("answers", new JSONObject());
                    tr.put("nextVotes", new JSONObject());
                    tr.put("allAnswered", false);
                    tr.put("lastCorrectIdx", -1);
                    tr.put("lastCorrectPlayers", new JSONArray());
                    tr.put("fastestPlayer", new JSONObject());
                } else if ("lobby".equals(act)) {
                    tr.put("status", "idle");
                    tr.put("qIdx", 0);
                    tr.put("answers", new JSONObject());
                    tr.put("nextVotes", new JSONObject());
                    tr.put("allAnswered", false);
                    tr.put("lastCorrectIdx", -1);
                    tr.put("lastCorrectPlayers", new JSONArray());
                    tr.put("fastestPlayer", new JSONObject());
                } else if ("join".equals(act)) {
                    String p = clean(req.optString("player", ""), 22);
                    if (!p.isEmpty()) {
                        players.put(p, System.currentTimeMillis());
                        if (!scores.has(p)) scores.put(p, 0);
                    }
                } else if ("start".equals(act) || "next".equals(act)) {
                    int nextIdx = "start".equals(act) ? 0 : (tr.optInt("qIdx", 0) + 1);
                    if ("next".equals(act) && nextIdx >= 10) {
                        // Set finished! Stop cleanly instead of looping back to Q1!
                        finishTriviaSetLocked(tr, scores);
                    } else {
                        // Reset every player's match score & streak to 0 at the start of every new game!
                        if ("start".equals(act)) {
                            JSONObject freshScores = new JSONObject();
                            Iterator<String> pk = players.keys();
                            while (pk.hasNext()) freshScores.put(pk.next(), 0);
                            tr.put("scores", freshScores);
                            scores = freshScores;
                            tr.put("streaks", new JSONObject());
                        }
                        long now = System.currentTimeMillis();
                        tr.put("qIdx", nextIdx);
                        tr.put("status", "question");
                        tr.put("startedAt", now);
                        tr.put("endsAt", now + 15_000L);
                        tr.put("answers", new JSONObject());
                        tr.put("nextVotes", new JSONObject());
                        tr.put("allAnswered", false);
                        tr.put("lastCorrectIdx", -1);
                        tr.put("lastCorrectPlayers", new JSONArray());
                        tr.put("fastestPlayer", new JSONObject());
                    }
                } else if ("answer".equals(act)) {
                    String player = clean(req.optString("player", "Player"), 22);
                    int choice = req.optInt("choice", -1);
                    if ("question".equals(tr.optString("status")) && !player.isEmpty() && choice >= 0 && choice <= 3 && !answers.has(player)) {
                        JSONObject aObj = new JSONObject();
                        aObj.put("choice", choice);
                        aObj.put("ms", Math.max(0L, System.currentTimeMillis() - tr.optLong("startedAt", System.currentTimeMillis())));
                        answers.put(player, aObj);
                        players.put(player, System.currentTimeMillis());
                        if (!scores.has(player)) scores.put(player, 0);
                        int pCount = Math.max(players.length(), scores.length());
                        tr.put("allAnswered", pCount > 0 && answers.length() >= pCount);
                    }
                } else if ("reveal_score".equals(act)) {
                    if ("question".equals(tr.optString("status"))) {
                        int correctIdx = req.optInt("correctIdx", -1);
                        boolean isBonus = (tr.optInt("qIdx", 0) == 9) || req.optBoolean("bonus", false);
                        int ptsAward = isBonus ? 5 : 1;
                        tr.put("lastCorrectIdx", correctIdx);
                        tr.put("lastPointsAwarded", ptsAward);
                        tr.put("nextVotes", new JSONObject());

                        JSONArray correctList = new JSONArray();
                        String fastName = "";
                        long fastMs = Long.MAX_VALUE;
                        Iterator<String> keys = answers.keys();
                        while (keys.hasNext()) {
                            String pName = keys.next();
                            JSONObject aObj = answers.optJSONObject(pName);
                            if (aObj != null && aObj.optInt("choice", -1) == correctIdx) {
                                scores.put(pName, scores.optInt(pName, 0) + ptsAward);
                                streaks.put(pName, streaks.optInt(pName, 0) + 1);
                                correctList.put(pName);
                                long ms = aObj.optLong("ms", 15000L);
                                if (ms < fastMs) { fastMs = ms; fastName = pName; }
                                bankHallOfFamePoints(pName, ptsAward, false);
                            } else {
                                streaks.put(pName, 0);
                            }
                        }
                        tr.put("lastCorrectPlayers", correctList);
                        JSONObject fastObj = new JSONObject();
                        if (!fastName.isEmpty()) {
                            fastObj.put("name", fastName);
                            fastObj.put("ms", fastMs);
                        }
                        tr.put("fastestPlayer", fastObj);
                        tr.put("status", "revealed");
                    }
                } else if ("vote_next".equals(act)) {
                    String player = clean(req.optString("player", "Player"), 22);
                    if ("revealed".equals(tr.optString("status")) && !player.isEmpty()) {
                        nextVotes.put(player, true);
                        int totalPlayers = Math.max(1, Math.max(players.length(), scores.length()));
                        int needed = Math.max(1, (int) Math.ceil(totalPlayers / 2.0));
                        if (nextVotes.length() >= needed) {
                            int nextIdx = tr.optInt("qIdx", 0) + 1;
                            if (nextIdx >= 10) {
                                finishTriviaSetLocked(tr, scores);
                            } else {
                                long now = System.currentTimeMillis();
                                tr.put("qIdx", nextIdx);
                                tr.put("status", "question");
                                tr.put("startedAt", now);
                                tr.put("endsAt", now + 15_000L);
                                tr.put("answers", new JSONObject());
                                tr.put("nextVotes", new JSONObject());
                                tr.put("allAnswered", false);
                                tr.put("lastCorrectIdx", -1);
                                tr.put("lastCorrectPlayers", new JSONArray());
                                tr.put("fastestPlayer", new JSONObject());
                            }
                        }
                    }
                } else if ("react".equals(act)) {
                    String emoji = clean(req.optString("emoji", ""), 8);
                    String by = clean(req.optString("player", "Player"), 22);
                    if (!emoji.isEmpty()) {
                        JSONArray reacts = tr.getJSONArray("reactions");
                        JSONObject rObj = new JSONObject();
                        rObj.put("id", makeId());
                        rObj.put("emoji", emoji);
                        rObj.put("by", by);
                        rObj.put("ts", System.currentTimeMillis());
                        reacts.put(rObj);
                        while (reacts.length() > 10) {
                            JSONArray trimmed = new JSONArray();
                            for (int i = 1; i < reacts.length(); i++) trimmed.put(reacts.get(i));
                            tr.put("reactions", trimmed);
                            reacts = trimmed;
                        }
                    }
                } else if ("reset".equals(act)) {
                    tr.put("status", "idle");
                    tr.put("qIdx", 0);
                    tr.put("answers", new JSONObject());
                    tr.put("nextVotes", new JSONObject());
                    tr.put("allAnswered", false);
                    tr.put("scores", new JSONObject());
                    tr.put("streaks", new JSONObject());
                    tr.put("players", new JSONObject());
                    tr.put("lastCorrectIdx", -1);
                    tr.put("lastCorrectPlayers", new JSONArray());
                    tr.put("fastestPlayer", new JSONObject());
                }
            } else if ("impostor".equals(game)) {
                gameState.put("activeGame", "impostor");
                if (!gameState.has("impostor")) initDefaultGameState();
                JSONObject imp = gameState.getJSONObject("impostor");
                if (!imp.has("players")) imp.put("players", new JSONObject());
                if (!imp.has("votes")) imp.put("votes", new JSONObject());
                JSONObject players = imp.getJSONObject("players");
                JSONObject votes = imp.getJSONObject("votes");

                if ("join".equals(act)) {
                    String p = clean(req.optString("player", ""), 22);
                    if (!p.isEmpty()) players.put(p, System.currentTimeMillis());
                } else if ("start".equals(act)) {
                    java.util.List<String> plist = new java.util.ArrayList<>();
                    Iterator<String> pk = players.keys();
                    while (pk.hasNext()) plist.add(pk.next());
                    if (plist.size() >= 2) {
                        String[] locs = new String[]{
                            "SM Lanang Premier", "Jollibee", "Samal Island", "Jeepney",
                            "Roxas Night Market", "Hospital", "Davao Airport", "School Canteen",
                            "Beach Resort", "Palengke (Wet Market)", "Cinema", "Karaoke Bar",
                            "Church", "Mall Food Court", "Gym", "Bakery / Panaderia",
                            "Barber Shop", "Airplane", "Supermarket", "Coffee Shop",
                            "Library", "Barangay Hall", "Cruise Ship", "Water Park"
                        };
                        java.util.Random rnd = new java.util.Random();
                        imp.put("impostor", plist.get(rnd.nextInt(plist.size())));
                        imp.put("location", locs[rnd.nextInt(locs.length)]);
                        imp.put("status", "playing");
                        imp.put("endsAt", System.currentTimeMillis() + (4 * 60 * 1000L));
                        imp.put("votes", new JSONObject());
                        imp.put("round", imp.optInt("round", 0) + 1);
                    }
                } else if ("vote".equals(act)) {
                    String voter = clean(req.optString("player", ""), 22);
                    String suspect = clean(req.optString("suspect", ""), 22);
                    if ("playing".equals(imp.optString("status")) && !voter.isEmpty() && !suspect.isEmpty()) {
                        votes.put(voter, suspect);
                        if (players.length() >= 2 && votes.length() >= players.length()) {
                            imp.put("status", "revealed");
                        }
                    }
                } else if ("reveal".equals(act)) {
                    imp.put("status", "revealed");
                } else if ("reset".equals(act)) {
                    imp.put("status", "idle");
                    imp.put("impostor", "");
                    imp.put("location", "");
                    imp.put("endsAt", 0L);
                    imp.put("votes", new JSONObject());
                } else if ("clear".equals(act)) {
                    imp.put("status", "idle");
                    imp.put("players", new JSONObject());
                    imp.put("impostor", "");
                    imp.put("location", "");
                    imp.put("endsAt", 0L);
                    imp.put("votes", new JSONObject());
                }
            } else if ("wyr".equals(game)) {
                gameState.put("activeGame", "wyr");
                if (!gameState.has("wyr")) initDefaultGameState();
                JSONObject wyr = gameState.getJSONObject("wyr");
                if (!wyr.has("votes")) wyr.put("votes", new JSONObject());
                JSONObject votes = wyr.getJSONObject("votes");

                if ("set".equals(act)) {
                    String sid = clean(req.optString("setId", "pinoy"), 16).toLowerCase();
                    if (!sid.matches("[a-z0-9_-]{1,16}")) sid = "pinoy";
                    wyr.put("setId", sid);
                    wyr.put("qIdx", 0);
                    wyr.put("status", "voting");
                    wyr.put("votes", new JSONObject());
                } else if ("vote".equals(act)) {
                    String voter = clean(req.optString("player", ""), 22);
                    String pick = "B".equalsIgnoreCase(req.optString("pick", "A")) ? "B" : "A";
                    if (!voter.isEmpty() && "voting".equals(wyr.optString("status", "voting"))) {
                        votes.put(voter, pick);
                    }
                } else if ("reveal".equals(act)) {
                    wyr.put("status", "revealed");
                } else if ("next".equals(act)) {
                    wyr.put("qIdx", (wyr.optInt("qIdx", 0) + 1) % 50);
                    wyr.put("status", "voting");
                    wyr.put("votes", new JSONObject());
                } else if ("reset".equals(act)) {
                    wyr.put("status", "voting");
                    wyr.put("votes", new JSONObject());
                }
            }
            gameState.put("ts", System.currentTimeMillis());
        } catch (Exception ignored) {}
        return gameState.toString();
    }

    private void finishTriviaSetLocked(JSONObject tr, JSONObject scores) throws Exception {
        tr.put("status", "finished");
        tr.put("nextVotes", new JSONObject());
        String sid = tr.optString("setId", "ph");
        JSONArray played = tr.optJSONArray("playedSets");
        if (played == null) { played = new JSONArray(); tr.put("playedSets", played); }
        boolean seen = false;
        for (int i = 0; i < played.length(); i++) {
            if (sid.equals(played.optString(i))) { seen = true; break; }
        }
        if (!seen) played.put(sid);
        // Crown #1 winner in Hall of Fame Vault
        String bestName = "";
        int bestPts = 0;
        Iterator<String> sk = scores.keys();
        while (sk.hasNext()) {
            String pn = sk.next();
            int pv = scores.optInt(pn, 0);
            if (pv > bestPts) { bestPts = pv; bestName = pn; }
        }
        if (!bestName.isEmpty() && bestPts > 0) {
            bankHallOfFamePoints(bestName, 0, true);
        }
    }

    /** Atomically renames a player across active Trivia lobby, scores, streaks, answers, AND permanent Hall of Fame Vault */
    public synchronized boolean renamePlayer(String rawOld, String rawNew) {
        String oldN = clean(rawOld, 22);
        String newN = clean(rawNew, 22);
        if (newN.isEmpty() || oldN.equals(newN)) return false;
        try {
            JSONObject tr = gameState.optJSONObject("trivia");
            if (tr != null) {
                renameKeyInObj(tr.optJSONObject("players"), oldN, newN, false);
                renameKeyInObj(tr.optJSONObject("scores"), oldN, newN, true);
                renameKeyInObj(tr.optJSONObject("streaks"), oldN, newN, true);
                renameKeyInObj(tr.optJSONObject("answers"), oldN, newN, false);
                renameKeyInObj(tr.optJSONObject("nextVotes"), oldN, newN, false);
                JSONObject players = tr.optJSONObject("players");
                if (players != null) players.put(newN, System.currentTimeMillis());
                JSONObject scores = tr.optJSONObject("scores");
                if (scores != null && !scores.has(newN)) scores.put(newN, 0);
                JSONArray lc = tr.optJSONArray("lastCorrectPlayers");
                if (lc != null) {
                    for (int i = 0; i < lc.length(); i++) {
                        if (oldN.equals(lc.optString(i))) lc.put(i, newN);
                    }
                }
                JSONObject fast = tr.optJSONObject("fastestPlayer");
                if (fast != null && oldN.equals(fast.optString("name"))) fast.put("name", newN);
            }
            // Also transfer/merge permanent Hall of Fame Vault record!
            if (!oldN.isEmpty()) {
                JSONObject vault = new JSONObject(prefs.getString(KEY_HALL_OF_FAME, "{}"));
                if (vault.has(oldN)) {
                    JSONObject oldRec = vault.getJSONObject(oldN);
                    JSONObject newRec = vault.optJSONObject(newN);
                    if (newRec == null) newRec = new JSONObject();
                    newRec.put("pts", newRec.optInt("pts", 0) + oldRec.optInt("pts", 0));
                    newRec.put("wins", newRec.optInt("wins", 0) + oldRec.optInt("wins", 0));
                    newRec.put("lastTs", System.currentTimeMillis());
                    vault.remove(oldN);
                    vault.put(newN, newRec);
                    prefs.edit().putString(KEY_HALL_OF_FAME, vault.toString()).apply();
                }
            }
            gameState.put("ts", System.currentTimeMillis());
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void renameKeyInObj(JSONObject obj, String oldK, String newK, boolean sumInts) throws Exception {
        if (obj == null || oldK.isEmpty() || !obj.has(oldK)) return;
        Object val = obj.remove(oldK);
        if (sumInts && obj.has(newK) && val instanceof Number) {
            obj.put(newK, obj.optInt(newK, 0) + ((Number) val).intValue());
        } else {
            obj.put(newK, val);
        }
    }

    // --- PERMANENT HALL OF FAME VAULT (ALL-TIME POINTS & ROYAL CROWN WINS) ---

    private synchronized void bankHallOfFamePoints(String player, int addPts, boolean addWin) {
        String p = clean(player, 22);
        if (p.isEmpty()) return;
        try {
            JSONObject vault = new JSONObject(prefs.getString(KEY_HALL_OF_FAME, "{}"));
            JSONObject rec = vault.optJSONObject(p);
            if (rec == null) rec = new JSONObject();
            rec.put("pts", rec.optInt("pts", 0) + Math.max(0, addPts));
            rec.put("wins", rec.optInt("wins", 0) + (addWin ? 1 : 0));
            rec.put("lastTs", System.currentTimeMillis());
            vault.put(p, rec);
            prefs.edit().putString(KEY_HALL_OF_FAME, vault.toString()).apply();
        } catch (Exception ignored) {}
    }

    public synchronized JSONArray getHallOfFameArray() {
        JSONArray out = new JSONArray();
        try {
            JSONObject vault = new JSONObject(prefs.getString(KEY_HALL_OF_FAME, "{}"));
            java.util.List<JSONObject> list = new java.util.ArrayList<>();
            Iterator<String> keys = vault.keys();
            while (keys.hasNext()) {
                String name = keys.next();
                JSONObject rec = vault.optJSONObject(name);
                if (rec == null) continue;
                JSONObject item = new JSONObject();
                item.put("name", name);
                item.put("pts", rec.optInt("pts", 0));
                item.put("wins", rec.optInt("wins", 0));
                list.add(item);
            }
            list.sort((a, b) -> {
                int cmp = Integer.compare(b.optInt("pts", 0), a.optInt("pts", 0));
                return cmp != 0 ? cmp : Integer.compare(b.optInt("wins", 0), a.optInt("wins", 0));
            });
            for (int i = 0; i < list.size() && i < 15; i++) out.put(list.get(i));
        } catch (Exception ignored) {}
        return out;
    }

    // --- FAMILY KARAOKE QUEUE ---

    public synchronized JSONArray addKaraokeSong(String title, String singer) {
        String t = clean(title, 90);
        String s = clean(singer, 24);
        if (s.isEmpty()) s = "Family";
        if (t.isEmpty()) return loadArray(KEY_KARAOKE);
        try {
            JSONArray arr = loadArray(KEY_KARAOKE);
            JSONObject item = new JSONObject();
            item.put("id", "k_" + System.currentTimeMillis() + "_" + (int) (Math.random() * 900));
            item.put("title", t);
            item.put("singer", s);
            item.put("ts", System.currentTimeMillis());
            arr.put(item);
            // Keep max 30 songs in queue
            JSONArray trimmed = new JSONArray();
            int start = Math.max(0, arr.length() - 30);
            for (int i = start; i < arr.length(); i++) trimmed.put(arr.get(i));
            saveArray(KEY_KARAOKE, trimmed);
            return trimmed;
        } catch (Exception e) {
            return loadArray(KEY_KARAOKE);
        }
    }

    public synchronized JSONObject popKaraokeSong() {
        try {
            JSONArray arr = loadArray(KEY_KARAOKE);
            if (arr.length() == 0) return null;
            JSONObject first = arr.getJSONObject(0);
            JSONArray next = new JSONArray();
            for (int i = 1; i < arr.length(); i++) next.put(arr.get(i));
            saveArray(KEY_KARAOKE, next);
            return first;
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized boolean deleteKaraokeSong(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            JSONArray arr = loadArray(KEY_KARAOKE);
            JSONArray next = new JSONArray();
            boolean removed = false;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                if (id.equals(o.optString("id"))) { removed = true; continue; }
                next.put(o);
            }
            if (removed) saveArray(KEY_KARAOKE, next);
            return removed;
        } catch (Exception e) { return false; }
    }

    public synchronized void clearKaraokeQueue() {
        saveArray(KEY_KARAOKE, new JSONArray());
    }

    // --- DAILY AUTOMATIONS (MORNING BRIEFING & NIGHT CINEMA DIM) ---

    public synchronized JSONObject getAutomationsObject() {
        JSONObject def = new JSONObject();
        try {
            JSONObject saved = new JSONObject(prefs.getString(KEY_AUTOMATIONS, "{}"));
            def.put("morningEnabled", saved.optBoolean("morningEnabled", true));
            def.put("morningTime", clean(saved.optString("morningTime", "07:00"), 5));
            def.put("nightEnabled", saved.optBoolean("nightEnabled", false));
            def.put("nightTime", clean(saved.optString("nightTime", "23:30"), 5));
            def.put("quakeAlerts", saved.optBoolean("quakeAlerts", true));
        } catch (Exception ignored) {}
        return def;
    }

    public synchronized JSONObject saveAutomations(JSONObject req) {
        try {
            JSONObject cur = getAutomationsObject();
            if (req.has("morningEnabled")) cur.put("morningEnabled", req.optBoolean("morningEnabled"));
            if (req.has("morningTime")) {
                String mt = clean(req.optString("morningTime", "07:00"), 5);
                if (mt.matches("\\d{2}:\\d{2}")) cur.put("morningTime", mt);
            }
            if (req.has("nightEnabled")) cur.put("nightEnabled", req.optBoolean("nightEnabled"));
            if (req.has("nightTime")) {
                String nt = clean(req.optString("nightTime", "23:30"), 5);
                if (nt.matches("\\d{2}:\\d{2}")) cur.put("nightTime", nt);
            }
            if (req.has("quakeAlerts")) cur.put("quakeAlerts", req.optBoolean("quakeAlerts"));
            prefs.edit().putString(KEY_AUTOMATIONS, cur.toString()).apply();
            return cur;
        } catch (Exception e) {
            return getAutomationsObject();
        }
    }

    // --- AMBIENT WALL WIDGET MODE (clock | frame | vinyl) ---

    public synchronized String getAmbientWidgetMode() {
        String m = prefs.getString(KEY_AMBIENT_WIDGET, "frame");
        if (!"clock".equals(m) && !"frame".equals(m) && !"vinyl".equals(m)) return "frame";
        return m;
    }

    public synchronized String setAmbientWidgetMode(String mode) {
        String m = clean(mode, 12).toLowerCase();
        if (!"clock".equals(m) && !"frame".equals(m) && !"vinyl".equals(m)) m = "frame";
        prefs.edit().putString(KEY_AMBIENT_WIDGET, m).apply();
        return m;
    }

    // --- OPTIONAL 4-DIGIT PARENT PIN ---

    public synchronized String getParentPin() {
        return prefs.getString(KEY_PARENT_PIN, "");
    }

    public synchronized boolean setParentPin(String pin) {
        String p = clean(pin, 6);
        if (p.isEmpty()) {
            prefs.edit().remove(KEY_PARENT_PIN).apply();
            return true;
        }
        if (!p.matches("\\d{4}")) return false;
        prefs.edit().putString(KEY_PARENT_PIN, p).apply();
        return true;
    }
}
