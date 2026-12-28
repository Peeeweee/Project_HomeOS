package com.homeos.tv;

import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.service.notification.NotificationListenerService;
import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.List;

/**
 * Native Android TV MediaSession listener for HomeOS TV v5.0.
 * Reads live Now Playing metadata (album art, title, artist, app name,
 * progress, play/pause state) from Spotify, YouTube, Netflix, VLC, Apple TV, etc.
 */
public class HomeMediaListenerService extends NotificationListenerService {
    private static final String TAG = "HomeOS-Media";

    public interface MediaUpdateListener {
        void onMediaStateChanged(String json);
    }

    private static volatile HomeMediaListenerService instance;
    private static volatile MediaUpdateListener updateListener;

    private MediaSessionManager sessionManager;
    private MediaController activeController;
    private String lastArtKey = "";
    private String lastArtDataUrl = "";
    private String lastStateJson = "{\"active\":false}";

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
        controllers -> bindPrimaryController(controllers);

    private final MediaController.Callback controllerCallback = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            emitCurrentState();
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            emitCurrentState();
        }

        @Override
        public void onSessionDestroyed() {
            refreshSessions();
        }
    };

    public static void setUpdateListener(MediaUpdateListener l) {
        updateListener = l;
        HomeMediaListenerService inst = instance;
        if (inst != null && l != null) {
            l.onMediaStateChanged(inst.getCurrentStateJson());
        }
    }

    public static String getNowPlayingJson(Context ctx) {
        HomeMediaListenerService inst = instance;
        if (inst != null) {
            inst.refreshSessions();
            return inst.getCurrentStateJson();
        }
        // Fallback: query MediaSessionManager directly using our enabled listener ComponentName
        if (ctx != null) {
            try {
                MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (msm != null) {
                    ComponentName cn = new ComponentName(ctx, HomeMediaListenerService.class);
                    List<MediaController> list = msm.getActiveSessions(cn);
                    MediaController best = pickBestController(list);
                    if (best != null) {
                        return buildStateJsonStatic(ctx, best);
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Direct session query failed: " + e.getMessage());
            }
        }
        return "{\"active\":false}";
    }

    public static boolean controlActiveMedia(Context ctx, String action) {
        HomeMediaListenerService inst = instance;
        MediaController mc = (inst != null) ? inst.activeController : null;
        if (mc == null && ctx != null) {
            try {
                MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (msm != null) {
                    ComponentName cn = new ComponentName(ctx, HomeMediaListenerService.class);
                    mc = pickBestController(msm.getActiveSessions(cn));
                }
            } catch (Exception ignored) {}
        }
        if (mc == null) return false;
        try {
            MediaController.TransportControls tc = mc.getTransportControls();
            if ("playpause".equals(action)) {
                PlaybackState ps = mc.getPlaybackState();
                boolean playing = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
                if (playing) tc.pause();
                else tc.play();
            } else if ("next".equals(action)) {
                tc.skipToNext();
            } else if ("prev".equals(action)) {
                tc.skipToPrevious();
            } else {
                return false;
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static String getActiveMediaPackage(Context ctx) {
        HomeMediaListenerService inst = instance;
        MediaController mc = (inst != null) ? inst.activeController : null;
        if (mc == null && ctx != null) {
            try {
                MediaSessionManager msm = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
                if (msm != null) {
                    ComponentName cn = new ComponentName(ctx, HomeMediaListenerService.class);
                    mc = pickBestController(msm.getActiveSessions(cn));
                }
            } catch (Exception ignored) {}
        }
        if (mc == null) return "";
        String pkg = mc.getPackageName();
        return pkg != null ? pkg : "";
    }

    private static MediaController pickBestController(List<MediaController> controllers) {
        if (controllers == null) return null;
        for (MediaController mc : controllers) {
            PlaybackState ps = mc.getPlaybackState();
            if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                || ps.getState() == PlaybackState.STATE_BUFFERING)) {
                return mc;
            }
        }
        for (MediaController mc : controllers) {
            PlaybackState ps = mc.getPlaybackState();
            if (ps != null && ps.getState() != PlaybackState.STATE_NONE
                && ps.getState() != PlaybackState.STATE_STOPPED
                && mc.getMetadata() != null) {
                return mc;
            }
        }
        return null;
    }

    private static String staticLastArtKey = "";
    private static String staticLastArtUrl = "";

    private static synchronized String buildStateJsonStatic(Context ctx, MediaController mc) {
        try {
            PlaybackState ps = mc.getPlaybackState();
            MediaMetadata md = mc.getMetadata();
            if (ps == null || ps.getState() == PlaybackState.STATE_NONE || ps.getState() == PlaybackState.STATE_STOPPED) {
                return "{\"active\":false}";
            }
            String pkg = mc.getPackageName() != null ? mc.getPackageName() : "";
            String appName = pkg;
            try {
                PackageManager pm = ctx.getPackageManager();
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                CharSequence lbl = pm.getApplicationLabel(ai);
                if (lbl != null) appName = lbl.toString();
            } catch (Exception ignored) {}

            String title = "";
            String artist = "";
            String album = "";
            long durationMs = 0;
            Bitmap artBmp = null;
            if (md != null) {
                title = firstNonEmptyStatic(md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE), md.getString(MediaMetadata.METADATA_KEY_TITLE));
                artist = firstNonEmptyStatic(md.getString(MediaMetadata.METADATA_KEY_ARTIST), md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE), md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST));
                album = firstNonEmptyStatic(md.getString(MediaMetadata.METADATA_KEY_ALBUM), "");
                durationMs = Math.max(0, md.getLong(MediaMetadata.METADATA_KEY_DURATION));
                artBmp = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (artBmp == null) artBmp = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (artBmp == null) artBmp = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            }
            if (title.isEmpty()) title = appName.isEmpty() ? "Active Media" : appName;

            String artKey = pkg + "|" + title + "|" + artist;
            if (artBmp != null) {
                if (!artKey.equals(staticLastArtKey) || staticLastArtUrl.isEmpty()) {
                    staticLastArtUrl = encodeBitmapJpegStatic(artBmp);
                    staticLastArtKey = artKey;
                }
            } else if (!artKey.equals(staticLastArtKey)) {
                staticLastArtUrl = "";
                staticLastArtKey = artKey;
            }

            JSONObject o = new JSONObject();
            o.put("active", true);
            o.put("playing", ps.getState() == PlaybackState.STATE_PLAYING);
            o.put("pkg", pkg);
            o.put("appName", appName);
            o.put("title", title);
            o.put("artist", artist);
            o.put("album", album);
            o.put("positionMs", Math.max(0, ps.getPosition()));
            o.put("durationMs", durationMs);
            o.put("updatedAt", System.currentTimeMillis());
            o.put("art", staticLastArtUrl);
            return o.toString();
        } catch (Exception e) {
            return "{\"active\":false}";
        }
    }

    private static String firstNonEmptyStatic(String... vals) {
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private static String encodeBitmapJpegStatic(Bitmap bmp) {
        try {
            int maxDim = 600;
            int w = bmp.getWidth(), h = bmp.getHeight();
            if (w <= 0 || h <= 0) return "";
            float scale = Math.min(1f, (float) maxDim / Math.max(w, h));
            Bitmap scaled = scale < 1f
                ? Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true)
                : bmp;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 92, bos);
            if (scaled != bmp) scaled.recycle();
            return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        try {
            sessionManager = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
        } catch (Exception ignored) {}
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        instance = this;
        Log.i(TAG, "MediaSession listener connected");
        try {
            if (sessionManager == null) {
                sessionManager = (MediaSessionManager) getSystemService(Context.MEDIA_SESSION_SERVICE);
            }
            ComponentName cn = new ComponentName(this, HomeMediaListenerService.class);
            sessionManager.addOnActiveSessionsChangedListener(sessionsListener, cn);
            refreshSessions();
        } catch (Exception e) {
            Log.w(TAG, "Failed to register session listener: " + e.getMessage());
        }
    }

    @Override
    public void onListenerDisconnected() {
        cleanupController();
        try {
            if (sessionManager != null) {
                sessionManager.removeOnActiveSessionsChangedListener(sessionsListener);
            }
        } catch (Exception ignored) {}
        super.onListenerDisconnected();
    }

    @Override
    public void onDestroy() {
        cleanupController();
        try {
            if (sessionManager != null) {
                sessionManager.removeOnActiveSessionsChangedListener(sessionsListener);
            }
        } catch (Exception ignored) {}
        if (instance == this) instance = null;
        super.onDestroy();
    }

    private synchronized void refreshSessions() {
        if (sessionManager == null) return;
        try {
            ComponentName cn = new ComponentName(this, HomeMediaListenerService.class);
            List<MediaController> list = sessionManager.getActiveSessions(cn);
            bindPrimaryController(list);
        } catch (Exception ignored) {}
    }

    private synchronized void bindPrimaryController(List<MediaController> controllers) {
        MediaController best = null;
        if (controllers != null) {
            // Prefer actively playing session first, else first paused/buffering session with metadata
            for (MediaController mc : controllers) {
                PlaybackState ps = mc.getPlaybackState();
                if (ps != null && (ps.getState() == PlaybackState.STATE_PLAYING
                    || ps.getState() == PlaybackState.STATE_BUFFERING)) {
                    best = mc;
                    break;
                }
            }
            if (best == null) {
                for (MediaController mc : controllers) {
                    PlaybackState ps = mc.getPlaybackState();
                    if (ps != null && ps.getState() != PlaybackState.STATE_NONE
                        && ps.getState() != PlaybackState.STATE_STOPPED
                        && mc.getMetadata() != null) {
                        best = mc;
                        break;
                    }
                }
            }
        }

        if (activeController != best) {
            cleanupController();
            activeController = best;
            if (activeController != null) {
                try {
                    activeController.registerCallback(controllerCallback);
                } catch (Exception ignored) {}
            }
        }
        emitCurrentState();
    }

    private void cleanupController() {
        if (activeController != null) {
            try { activeController.unregisterCallback(controllerCallback); } catch (Exception ignored) {}
            activeController = null;
        }
    }

    public synchronized String getCurrentStateJson() {
        return lastStateJson;
    }

    private synchronized void emitCurrentState() {
        try {
            if (activeController == null) {
                lastStateJson = "{\"active\":false}";
                notifyListener(lastStateJson);
                return;
            }
            PlaybackState ps = activeController.getPlaybackState();
            MediaMetadata md = activeController.getMetadata();
            if (ps == null || ps.getState() == PlaybackState.STATE_NONE || ps.getState() == PlaybackState.STATE_STOPPED) {
                lastStateJson = "{\"active\":false}";
                notifyListener(lastStateJson);
                return;
            }

            String pkg = activeController.getPackageName();
            if (pkg == null) pkg = "";
            String appName = resolveAppName(pkg);

            String title = "";
            String artist = "";
            String album = "";
            long durationMs = 0;
            Bitmap artBmp = null;

            if (md != null) {
                title = firstNonEmpty(
                    md.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                    md.getString(MediaMetadata.METADATA_KEY_TITLE)
                );
                artist = firstNonEmpty(
                    md.getString(MediaMetadata.METADATA_KEY_ARTIST),
                    md.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
                    md.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                );
                album = firstNonEmpty(md.getString(MediaMetadata.METADATA_KEY_ALBUM), "");
                durationMs = Math.max(0, md.getLong(MediaMetadata.METADATA_KEY_DURATION));
                artBmp = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                if (artBmp == null) artBmp = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
                if (artBmp == null) artBmp = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            }

            if (title.isEmpty()) {
                title = appName.isEmpty() ? "Active Media" : appName;
            }

            String artKey = pkg + "|" + title + "|" + artist;
            if (artBmp != null) {
                if (!artKey.equals(lastArtKey) || lastArtDataUrl.isEmpty()) {
                    lastArtDataUrl = encodeBitmapJpeg(artBmp);
                    lastArtKey = artKey;
                }
            } else if (!artKey.equals(lastArtKey)) {
                lastArtDataUrl = "";
                lastArtKey = artKey;
            }

            boolean playing = ps.getState() == PlaybackState.STATE_PLAYING;
            long posMs = Math.max(0, ps.getPosition());

            JSONObject o = new JSONObject();
            o.put("active", true);
            o.put("playing", playing);
            o.put("pkg", pkg);
            o.put("appName", appName);
            o.put("title", title);
            o.put("artist", artist);
            o.put("album", album);
            o.put("positionMs", posMs);
            o.put("durationMs", durationMs);
            o.put("updatedAt", System.currentTimeMillis());
            o.put("art", lastArtDataUrl);

            lastStateJson = o.toString();
            notifyListener(lastStateJson);
        } catch (Exception e) {
            Log.w(TAG, "emitCurrentState error: " + e.getMessage());
        }
    }

    private void notifyListener(String json) {
        MediaUpdateListener l = updateListener;
        if (l != null) {
            try { l.onMediaStateChanged(json); } catch (Exception ignored) {}
        }
    }

    private String resolveAppName(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        try {
            PackageManager pm = getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence label = pm.getApplicationLabel(ai);
            return label != null ? label.toString() : pkg;
        } catch (Exception e) {
            return pkg;
        }
    }

    private String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private String encodeBitmapJpeg(Bitmap bmp) {
        try {
            int maxDim = 600;
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            if (w <= 0 || h <= 0) return "";
            float scale = Math.min(1f, (float) maxDim / Math.max(w, h));
            Bitmap scaled = scale < 1f
                ? Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(w * scale)), Math.max(1, Math.round(h * scale)), true)
                : bmp;
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 92, bos);
            if (scaled != bmp) scaled.recycle();
            return "data:image/jpeg;base64," + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }
}
