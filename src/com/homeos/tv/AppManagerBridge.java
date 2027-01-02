package com.homeos.tv;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PaintFlagsDrawFilter;
import android.graphics.drawable.Drawable;
import android.media.tv.TvContract;
import android.media.tv.TvInputInfo;
import android.media.tv.TvInputManager;
import android.net.Uri;
import android.provider.Settings;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Discovers real installed Android TV (Leanback + standard) apps via PackageManager,
 * caches compact 72x72 icons in memory, and manages pinned favorites & hidden apps.
 */
public class AppManagerBridge {
    private static final String PREFS = "homeos_prefs";
    private static final String KEY_FAVS = "favorite_pkgs";
    private static final String KEY_HIDDEN = "hidden_pkgs";

    private final Context context;
    private final SharedPreferences prefs;
    private final Map<String, String> iconCache = new ConcurrentHashMap<>();

    public AppManagerBridge(Context context) {
        this.context = context.getApplicationContext();
        this.prefs = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        ensureDefaultFavorites();
    }

    private void ensureDefaultFavorites() {
        if (prefs.contains(KEY_FAVS)) return;
        Set<String> defaults = new HashSet<>();
        defaults.add("com.bravetv.apple");
        defaults.add("com.aura.tv");
        defaults.add("com.google.android.youtube.tv");
        defaults.add("com.spotify.tv.android");
        defaults.add("com.netflix.ninja");
        prefs.edit().putStringSet(KEY_FAVS, defaults).apply();
    }

    public Set<String> getFavoritePackages() {
        return new HashSet<>(prefs.getStringSet(KEY_FAVS, Collections.emptySet()));
    }

    public Set<String> getHiddenPackages() {
        return new HashSet<>(prefs.getStringSet(KEY_HIDDEN, Collections.emptySet()));
    }

    public boolean toggleFavorite(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        Set<String> favs = getFavoritePackages();
        boolean nowFav;
        if (favs.contains(pkg)) {
            favs.remove(pkg);
            nowFav = false;
        } else {
            favs.add(pkg);
            nowFav = true;
            // Pinning an app automatically unhides it
            Set<String> hidden = getHiddenPackages();
            if (hidden.remove(pkg)) {
                prefs.edit().putStringSet(KEY_HIDDEN, hidden).apply();
            }
        }
        prefs.edit().putStringSet(KEY_FAVS, favs).apply();
        return nowFav;
    }

    public boolean toggleHidden(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        Set<String> hidden = getHiddenPackages();
        boolean nowHidden;
        if (hidden.contains(pkg)) {
            hidden.remove(pkg);
            nowHidden = false;
        } else {
            hidden.add(pkg);
            nowHidden = true;
            // Hiding an app also removes it from favorites
            Set<String> favs = getFavoritePackages();
            if (favs.remove(pkg)) {
                prefs.edit().putStringSet(KEY_FAVS, favs).apply();
            }
        }
        prefs.edit().putStringSet(KEY_HIDDEN, hidden).apply();
        return nowHidden;
    }

    public int unhideAllApps() {
        Set<String> hidden = getHiddenPackages();
        int count = hidden.size();
        prefs.edit().remove(KEY_HIDDEN).apply();
        return count;
    }

    public void importLists(JSONArray favArr, JSONArray hiddenArr) {
        SharedPreferences.Editor ed = prefs.edit();
        if (favArr != null) {
            Set<String> s = new HashSet<>();
            for (int i = 0; i < favArr.length(); i++) {
                String p = favArr.optString(i, "");
                if (!p.isEmpty()) s.add(p);
            }
            ed.putStringSet(KEY_FAVS, s);
        }
        if (hiddenArr != null) {
            Set<String> s = new HashSet<>();
            for (int i = 0; i < hiddenArr.length(); i++) {
                String p = hiddenArr.optString(i, "");
                if (!p.isEmpty()) s.add(p);
            }
            ed.putStringSet(KEY_HIDDEN, s);
        }
        ed.apply();
    }

    public String getInstalledAppsJson() {
        PackageManager pm = context.getPackageManager();
        Map<String, ResolveInfo> found = new HashMap<>();

        // 1. Android TV Leanback apps (primary)
        Intent tvIntent = new Intent(Intent.ACTION_MAIN, null);
        tvIntent.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
        List<ResolveInfo> tvApps = pm.queryIntentActivities(tvIntent, 0);
        if (tvApps != null) {
            for (ResolveInfo ri : tvApps) {
                String pkg = ri.activityInfo.packageName;
                if (!context.getPackageName().equals(pkg)) {
                    found.put(pkg, ri);
                }
            }
        }

        // 2. Also include standard launcher apps (for sideloaded utilities)
        Intent stdIntent = new Intent(Intent.ACTION_MAIN, null);
        stdIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> stdApps = pm.queryIntentActivities(stdIntent, 0);
        if (stdApps != null) {
            for (ResolveInfo ri : stdApps) {
                String pkg = ri.activityInfo.packageName;
                if (!context.getPackageName().equals(pkg) && !found.containsKey(pkg)) {
                    found.put(pkg, ri);
                }
            }
        }

        Set<String> favs = getFavoritePackages();
        Set<String> hidden = getHiddenPackages();
        List<ResolveInfo> list = new ArrayList<>(found.values());
        Collections.sort(list, Comparator.comparing(ri -> {
            String pkg = ri.activityInfo.packageName;
            String prefix = favs.contains(pkg) ? "0_" : "1_";
            CharSequence lbl = ri.loadLabel(pm);
            return prefix + (lbl != null ? lbl.toString().toLowerCase() : pkg);
        }));

        JSONArray arr = new JSONArray();
        for (ResolveInfo ri : list) {
            try {
                String pkg = ri.activityInfo.packageName;
                CharSequence lbl = ri.loadLabel(pm);
                String name = (lbl != null && lbl.length() > 0) ? lbl.toString() : pkg;

                String cachedIcon = iconCache.get(pkg);
                if (cachedIcon == null) {
                    cachedIcon = encodeIcon(ri.loadIcon(pm));
                    iconCache.put(pkg, cachedIcon);
                }

                JSONObject obj = new JSONObject();
                obj.put("pkg", pkg);
                obj.put("name", name);
                obj.put("fav", favs.contains(pkg));
                obj.put("hidden", hidden.contains(pkg));
                boolean isSys = ri.activityInfo != null && ri.activityInfo.applicationInfo != null
                    && (ri.activityInfo.applicationInfo.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
                obj.put("canUninstall", !isSys);
                String ver = "";
                try {
                    android.content.pm.PackageInfo pi = pm.getPackageInfo(pkg, 0);
                    if (pi != null && pi.versionName != null) ver = pi.versionName;
                } catch (Exception ignored) {}
                obj.put("ver", ver);
                obj.put("icon", cachedIcon);
                arr.put(obj);
            } catch (Exception ignored) {}
        }
        return arr.toString();
    }

    public String getLightweightAppsJson() {
        try {
            JSONArray full = new JSONArray(getInstalledAppsJson());
            JSONArray light = new JSONArray();
            for (int i = 0; i < full.length(); i++) {
                JSONObject o = full.getJSONObject(i);
                if (o.optBoolean("hidden", false)) continue;
                JSONObject slim = new JSONObject();
                slim.put("pkg", o.optString("pkg"));
                slim.put("name", o.optString("name"));
                slim.put("fav", o.optBoolean("fav", false));
                light.put(slim);
            }
            return light.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    /**
     * Searches directly inside the native YouTube TV app (used by Karaoke & Phone Keyboard).
     */
    public boolean searchYouTubeTv(String queryText) {
        if (queryText == null || queryText.trim().isEmpty()) return false;
        String q = queryText.trim();
        PackageManager pm = context.getPackageManager();
        // 1. Native YouTube TV ACTION_SEARCH intent
        try {
            Intent ytSearch = new Intent(Intent.ACTION_SEARCH);
            ytSearch.setPackage("com.google.android.youtube.tv");
            ytSearch.putExtra("query", q);
            ytSearch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (ytSearch.resolveActivity(pm) != null) {
                context.startActivity(ytSearch);
                return true;
            }
        } catch (Exception ignored) {}
        // 2. Native YouTube TV ACTION_VIEW search deep link
        try {
            String enc = java.net.URLEncoder.encode(q, "UTF-8");
            Intent ytView = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + enc));
            ytView.setPackage("com.google.android.youtube.tv");
            ytView.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (ytView.resolveActivity(pm) != null) {
                context.startActivity(ytView);
                return true;
            }
        } catch (Exception ignored) {}
        // 3. Fallback to Brave Search in HomeOS Adaptive Cast Viewer
        try {
            String enc = java.net.URLEncoder.encode(q, "UTF-8");
            return openUrlOnTv("https://www.youtube.com/results?search_query=" + enc);
        } catch (Exception ignored) {}
        return false;
    }

    /**
     * Opens a movie/series/anime trailer directly inside the TV's native YouTube TV app.
     */
    public boolean openTrailerInNativeApp(String title) {
        if (title == null || title.trim().isEmpty()) return false;
        return searchYouTubeTv(title.trim() + " official trailer");
    }

    /**
     * Smart TV Link Router:
     * 1. Detects links belonging to REAL installed native TV apps (YouTube TV, Netflix,
     *    Spotify, Disney+, Crunchyroll, Prime Video, Max/HBO, iQIYI, WeTV, Apple TV)
     *    and deep-links straight into the native app!
     * 2. Converts plain search phrases into ad-free Brave Search (search.brave.com).
     * 3. Opens non-native links & Brave Search in HomeOS Adaptive Cast Viewer
     *    (auto 9:16 Portrait Theatre for TikTok/FB/Reels, 16:9 TV-reactive Cinema for sites).
     */
    public boolean openUrlOnTv(String rawUrl) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) return false;
        String trimmed = rawUrl.trim();
        String url = extractUrl(trimmed);
        if (url.isEmpty()) return false;

        boolean looksLikeUrl = url.startsWith("http://") || url.startsWith("https://")
            || (!url.contains(" ") && url.contains("."));
        if (!looksLikeUrl) {
            try {
                url = "https://search.brave.com/search?q=" + java.net.URLEncoder.encode(trimmed, "UTF-8");
            } catch (Exception e) {
                return false;
            }
        } else if (!url.startsWith("http://") && !url.startsWith("https://")) {
            url = "https://" + url;
        }

        Uri uri = Uri.parse(url);
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(java.util.Locale.US) : "";
        PackageManager pm = context.getPackageManager();

        // 1. Try REAL installed native TV apps first!
        String[] nativePkgs = resolveNativeAppPackagesForHost(host, url.toLowerCase(java.util.Locale.US));
        if (nativePkgs != null) {
            for (String pkg : nativePkgs) {
                if (tryDeepLinkPackage(pm, pkg, uri)) {
                    return true;
                }
            }
        }

        // 2. Non-native links & Brave Search -> HomeOS TV-Reactive Adaptive Cast Viewer
        try {
            Intent cast = new Intent(context, CastWebActivity.class);
            cast.putExtra(CastWebActivity.EXTRA_URL, url);
            cast.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            context.startActivity(cast);
            return true;
        } catch (Exception ignored) {}

        // 3. Fallback to installed TV browsers
        String[] preferredBrowsers = new String[] {
            "com.tcl.browser",
            "com.android.chrome",
            "com.brave.browser",
            "org.chromium.webview_shell"
        };
        for (String pkg : preferredBrowsers) {
            if (tryDeepLinkPackage(pm, pkg, uri)) return true;
        }
        return false;
    }

    private String[] resolveNativeAppPackagesForHost(String host, String lowerUrl) {
        if (host.isEmpty()) return null;
        if (host.equals("music.youtube.com")) {
            return new String[] { "com.google.android.youtube.tvmusic", "com.google.android.youtube.tv" };
        }
        if (host.endsWith("youtube.com") || host.equals("youtu.be") || host.endsWith(".youtu.be")) {
            return new String[] { "com.google.android.youtube.tv" };
        }
        if (host.endsWith("netflix.com")) {
            return new String[] { "com.netflix.ninja" };
        }
        if (host.endsWith("spotify.com") || host.equals("spoti.fi")) {
            return new String[] { "com.spotify.tv.android" };
        }
        if (host.endsWith("disneyplus.com") || host.endsWith("hotstar.com")) {
            return new String[] { "com.disneyplus.ph" };
        }
        if (host.endsWith("crunchyroll.com")) {
            return new String[] { "com.crunchyroll.crunchyroid" };
        }
        if (host.endsWith("primevideo.com") || (host.endsWith("amazon.com") && lowerUrl.contains("/video"))) {
            return new String[] { "com.amazon.amazonvideo.livingroom" };
        }
        if (host.endsWith("max.com") || host.endsWith("hbomax.com") || host.endsWith("hbogoasia.com")) {
            return new String[] { "com.wbd.stream", "com.hbo.asia.androidtv" };
        }
        if (host.equals("iq.com") || host.endsWith(".iq.com") || host.endsWith("iqiyi.com")) {
            return new String[] { "com.iqiyi.i18n.tv" };
        }
        if (host.endsWith("wetv.vip")) {
            return new String[] { "com.tencent.qqlivei18n" };
        }
        if (host.equals("tv.apple.com")) {
            return new String[] { "com.apple.atve.androidtv.appletv" };
        }
        return null;
    }

    private boolean tryDeepLinkPackage(PackageManager pm, String pkg, Uri uri) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, uri);
            i.setPackage(pkg);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            if (i.resolveActivity(pm) != null) {
                context.startActivity(i);
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    /** Extracts an http(s) URL even when pasted from a Share sheet like "SM Lanang https://maps.app.goo.gl/..." */
    private String extractUrl(String input) {
        int idx = input.indexOf("https://");
        if (idx < 0) idx = input.indexOf("http://");
        if (idx >= 0) {
            String sub = input.substring(idx);
            int end = sub.length();
            for (int i = 0; i < sub.length(); i++) {
                char c = sub.charAt(i);
                if (Character.isWhitespace(c)) { end = i; break; }
            }
            return sub.substring(0, end);
        }
        return input;
    }

    public boolean launchApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        PackageManager pm = context.getPackageManager();
        try {
            Intent intent = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (intent == null) {
                intent = pm.getLaunchIntentForPackage(pkg);
            }
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(intent);
                return true;
            }
        } catch (Exception ignored) {}
        return false;
    }

    public void openAppDetails(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Exception ignored) {}
    }

    public boolean uninstallApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        try {
            Intent i = new Intent(Intent.ACTION_DELETE, Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return true;
        } catch (Exception e) {
            openAppDetails(pkg);
            return false;
        }
    }

    public void openSystemSettings() {
        try {
            Intent i = new Intent(Settings.ACTION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
        } catch (Exception ignored) {}
    }

    /** Lists real physical TV inputs (HDMI 1/2/3, AV, Live TV Tuner) via Android TV TvInputManager */
    public String getTvInputsJson() {
        JSONArray arr = new JSONArray();
        try {
            TvInputManager tim = (TvInputManager) context.getSystemService(Context.TV_INPUT_SERVICE);
            if (tim != null) {
                List<TvInputInfo> list = tim.getTvInputList();
                if (list != null) {
                    for (TvInputInfo info : list) {
                        if (info == null) continue;
                        int type = info.getType();
                        boolean isHardware = info.isPassthroughInput()
                            || type == TvInputInfo.TYPE_HDMI
                            || type == TvInputInfo.TYPE_COMPOSITE
                            || type == TvInputInfo.TYPE_COMPONENT
                            || type == TvInputInfo.TYPE_VGA
                            || type == TvInputInfo.TYPE_TUNER;
                        if (!isHardware) continue;
                        String id = info.getId();
                        if (id == null) continue;
                        // Skip virtual preview/app channels (Play Movies, VLC, etc.)
                        if (id.contains("google.android.videos") || id.contains("videolan.vlc") || id.contains("channelplus")) continue;

                        CharSequence customLbl = null;
                        try { customLbl = info.loadCustomLabel(context); } catch (Exception ignored) {}
                        CharSequence defLbl = null;
                        try { defLbl = info.loadLabel(context); } catch (Exception ignored) {}
                        String label = (customLbl != null && customLbl.length() > 0) ? customLbl.toString()
                            : ((defLbl != null && defLbl.length() > 0) ? defLbl.toString() : "");
                        if (label.isEmpty()) {
                            if (type == TvInputInfo.TYPE_HDMI) label = "HDMI";
                            else if (type == TvInputInfo.TYPE_COMPOSITE) label = "AV / Composite";
                            else if (type == TvInputInfo.TYPE_TUNER) label = "Live TV";
                            else label = "External Input";
                        }

                        int state = TvInputManager.INPUT_STATE_CONNECTED;
                        try { state = tim.getInputState(id); } catch (Exception ignored) {}
                        String kind = (type == TvInputInfo.TYPE_HDMI) ? "hdmi"
                            : (type == TvInputInfo.TYPE_TUNER ? "tv" : "av");

                        JSONObject obj = new JSONObject();
                        obj.put("id", id);
                        obj.put("label", label);
                        obj.put("kind", kind);
                        obj.put("passthrough", info.isPassthroughInput());
                        obj.put("connected", state == TvInputManager.INPUT_STATE_CONNECTED);
                        obj.put("state", state == TvInputManager.INPUT_STATE_CONNECTED ? "Connected"
                            : (state == TvInputManager.INPUT_STATE_CONNECTED_STANDBY ? "Standby" : "No Signal"));
                        arr.put(obj);
                    }
                }
            }
        } catch (Exception ignored) {}
        return arr.toString();
    }

    /** Switches directly to a real physical HDMI / AV / Live TV source */
    public boolean switchTvInput(String inputId, boolean isPassthrough) {
        try {
            if (inputId == null || inputId.isEmpty() || !isPassthrough) {
                Intent tv = new Intent();
                tv.setClassName("com.tcl.tv", "com.tcl.tv.TVActivity");
                tv.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                if (tv.resolveActivity(context.getPackageManager()) != null) {
                    context.startActivity(tv);
                    return true;
                }
            }
            if (inputId != null && !inputId.isEmpty()) {
                Uri uri = TvContract.buildChannelUriForPassthroughInput(inputId);
                Intent i = new Intent(Intent.ACTION_VIEW, uri);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(i);
                return true;
            }
        } catch (Exception ignored) {}
        return launchApp("com.tcl.tv");
    }

    public boolean openStockGoogleTv() {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.setClassName("com.google.android.apps.tv.launcherx",
                "com.google.android.apps.tv.launcherx.home.HomeActivity");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(i);
            return true;
        } catch (Exception e) {
            return launchApp("com.google.android.apps.tv.launcherx");
        }
    }

    public boolean isDefaultHomeLauncher() {
        try {
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = context.getPackageManager().resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null
                && context.getPackageName().equals(ri.activityInfo.packageName);
        } catch (Exception e) {
            return false;
        }
    }

    private String encodeIcon(Drawable drawable) {
        if (drawable == null) return "";
        try {
            int size = 192;
            Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bmp);
            canvas.setDrawFilter(new PaintFlagsDrawFilter(0, Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG));
            drawable.setBounds(0, 0, size, size);
            drawable.draw(canvas);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, baos);
            bmp.recycle();
            return "data:image/png;base64," + Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }
}
