package com.homeos.tv;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.util.Base64;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * AirPlay-style Full-Screen Family Gathering Photo Cast Stage.
 * Keeps photos on disk in cacheDir/cast_photos/ (capped at 25) and decodes
 * only the currently displayed image to protect 2 GB TV RAM.
 */
public class PhotoCastActivity extends Activity {
    private static final int MAX_CAST_PHOTOS = 25;

    private static volatile PhotoCastActivity activeInstance;
    private static final Object LOCK = new Object();
    private static final List<CastPhotoItem> gallery = new ArrayList<>();
    private static int currentIndex = 0;
    private static boolean autoPlay = false;
    private static boolean fillScreen = false;
    private static boolean hideHud = false;
    private static int rotationDeg = 0;

    private final android.os.Handler slideHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable autoAdvanceTask = new Runnable() {
        @Override
        public void run() {
            if (!autoPlay) return;
            handleControl("next", -1);
            slideHandler.postDelayed(this, 5000);
        }
    };

    private static class CastPhotoItem {
        final File file;
        final String sender;
        final String caption;
        CastPhotoItem(File f, String s, String c) { file = f; sender = s; caption = c; }
    }

    private ImageView imageView;
    private TextView metaPill;
    private Bitmap currentBitmap;

    public static JSONObject addPhotoAndLaunch(Context ctx, String dataUrl, String sender, String caption, boolean replace) {
        try {
            if (dataUrl == null || dataUrl.isEmpty()) return getStatusJson();
            int comma = dataUrl.indexOf(',');
            String b64 = comma >= 0 ? dataUrl.substring(comma + 1) : dataUrl;
            byte[] bytes = Base64.decode(b64, Base64.DEFAULT);

            File dir = new File(ctx.getCacheDir(), "cast_photos");
            if (!dir.exists()) dir.mkdirs();

            synchronized (LOCK) {
                if (replace) {
                    clearFilesLocked();
                }
                while (gallery.size() >= MAX_CAST_PHOTOS) {
                    CastPhotoItem old = gallery.remove(0);
                    try { old.file.delete(); } catch (Exception ignored) {}
                }
                File out = new File(dir, "cast_" + System.currentTimeMillis() + "_" + gallery.size() + ".jpg");
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    fos.write(bytes);
                }
                gallery.add(new CastPhotoItem(out, (sender == null || sender.isEmpty()) ? "Family" : sender, caption == null ? "" : caption));
                currentIndex = gallery.size() - 1;
            }

            PhotoCastActivity act = activeInstance;
            if (act != null && !act.isFinishing()) {
                act.runOnUiThread(act::renderCurrentPhoto);
            } else {
                Intent i = new Intent(ctx, PhotoCastActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                ctx.startActivity(i);
            }
        } catch (Exception ignored) {}
        return getStatusJson();
    }

    public static JSONObject handleControl(String action, int index) {
        synchronized (LOCK) {
            if ("prev".equals(action) && !gallery.isEmpty()) {
                currentIndex = (currentIndex - 1 + gallery.size()) % gallery.size();
                rotationDeg = 0;
            } else if ("next".equals(action) && !gallery.isEmpty()) {
                currentIndex = (currentIndex + 1) % gallery.size();
                rotationDeg = 0;
            } else if ("goto".equals(action) && index >= 0 && index < gallery.size()) {
                currentIndex = index;
                rotationDeg = 0;
            } else if ("rotate".equals(action)) {
                rotationDeg = (rotationDeg + 90) % 360;
            } else if ("fit".equals(action)) {
                fillScreen = !fillScreen;
            } else if ("hud".equals(action)) {
                hideHud = !hideHud;
            } else if ("autoplay".equals(action)) {
                autoPlay = !autoPlay;
            } else if ("delete".equals(action) && index >= 0 && index < gallery.size()) {
                CastPhotoItem rem = gallery.remove(index);
                try { rem.file.delete(); } catch (Exception ignored) {}
                if (gallery.isEmpty()) {
                    currentIndex = 0;
                    autoPlay = false;
                } else if (currentIndex >= gallery.size()) {
                    currentIndex = gallery.size() - 1;
                }
                rotationDeg = 0;
            } else if ("clear".equals(action)) {
                autoPlay = false;
                rotationDeg = 0;
                hideHud = false;
                clearFilesLocked();
            } else if ("close".equals(action)) {
                autoPlay = false;
            }
        }
        PhotoCastActivity act = activeInstance;
        if (act != null && !act.isFinishing()) {
            boolean emptyNow;
            synchronized (LOCK) { emptyNow = gallery.isEmpty(); }
            if ("close".equals(action) || "clear".equals(action) || emptyNow) {
                act.runOnUiThread(() -> {
                    act.slideHandler.removeCallbacks(act.autoAdvanceTask);
                    act.finish();
                });
            } else {
                act.runOnUiThread(() -> {
                    act.syncAutoPlayTimer();
                    act.renderCurrentPhoto();
                });
            }
        }
        return getStatusJson();
    }

    public static byte[] getPhotoBytes(int index) {
        File f;
        synchronized (LOCK) {
            if (index < 0 || index >= gallery.size()) return null;
            f = gallery.get(index).file;
        }
        if (f == null || !f.exists()) return null;
        try (java.io.FileInputStream fis = new java.io.FileInputStream(f);
             java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private void syncAutoPlayTimer() {
        slideHandler.removeCallbacks(autoAdvanceTask);
        if (autoPlay && gallery.size() > 1) {
            slideHandler.postDelayed(autoAdvanceTask, 5000);
        }
    }

    public static JSONObject getStatusJson() {
        JSONObject obj = new JSONObject();
        try {
            synchronized (LOCK) {
                obj.put("active", activeInstance != null && !activeInstance.isFinishing());
                obj.put("count", gallery.size());
                obj.put("index", gallery.isEmpty() ? 0 : currentIndex);
                obj.put("autoPlay", autoPlay);
                obj.put("fillScreen", fillScreen);
                obj.put("hideHud", hideHud);
                obj.put("rotation", rotationDeg);
                org.json.JSONArray arr = new org.json.JSONArray();
                for (int i = 0; i < gallery.size(); i++) {
                    CastPhotoItem it = gallery.get(i);
                    JSONObject io = new JSONObject();
                    io.put("index", i);
                    io.put("sender", it.sender);
                    io.put("caption", it.caption);
                    io.put("ts", it.file.lastModified());
                    arr.put(io);
                }
                obj.put("items", arr);
                if (!gallery.isEmpty() && currentIndex < gallery.size()) {
                    CastPhotoItem item = gallery.get(currentIndex);
                    obj.put("sender", item.sender);
                    obj.put("caption", item.caption);
                }
            }
        } catch (Exception ignored) {}
        return obj;
    }

    private static void clearFilesLocked() {
        for (CastPhotoItem item : gallery) {
            try { item.file.delete(); } catch (Exception ignored) {}
        }
        gallery.clear();
        currentIndex = 0;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeInstance = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        try {
            getWindow().getDecorView().setSystemUiVisibility(
                android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | android.view.View.SYSTEM_UI_FLAG_FULLSCREEN
                | android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                | android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        } catch (Exception ignored) {}

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#05070B"));

        imageView = new ImageView(this);
        imageView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        root.addView(imageView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        metaPill = new TextView(this);
        metaPill.setTextColor(Color.parseColor("#F1F5F9"));
        metaPill.setTextSize(12.5f);
        metaPill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        metaPill.setPadding(dp(14), dp(8), dp(14), dp(8));
        GradientDrawable pillBg = new GradientDrawable();
        pillBg.setColor(Color.parseColor("#CC0A0D14"));
        pillBg.setCornerRadius(dp(99));
        pillBg.setStroke(dp(1), Color.parseColor("#24FFFFFF"));
        metaPill.setBackground(pillBg);

        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.START);
        plp.leftMargin = dp(38);
        plp.bottomMargin = dp(28);
        root.addView(metaPill, plp);

        setContentView(root);
        renderCurrentPhoto();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        renderCurrentPhoto();
    }

    private void renderCurrentPhoto() {
        CastPhotoItem item;
        int idx, total;
        synchronized (LOCK) {
            if (gallery.isEmpty()) { finish(); return; }
            if (currentIndex < 0 || currentIndex >= gallery.size()) currentIndex = 0;
            item = gallery.get(currentIndex);
            idx = currentIndex;
            total = gallery.size();
        }
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(item.file.getAbsolutePath(), opts);
            int sample = 1;
            while (opts.outWidth / sample > 1920 || opts.outHeight / sample > 1080) sample *= 2;
            opts.inJustDecodeBounds = false;
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(item.file.getAbsolutePath(), opts);
            if (bmp != null) {
                imageView.setScaleType(fillScreen ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
                imageView.setRotation(rotationDeg);
                imageView.setAlpha(0f);
                imageView.setImageBitmap(bmp);
                imageView.animate().alpha(1f).setDuration(240).start();
                if (currentBitmap != null && !currentBitmap.isRecycled()) {
                    currentBitmap.recycle();
                }
                currentBitmap = bmp;
            }
            String txt = "Photo Cast · " + (idx + 1) + " / " + total + " · " + item.sender;
            if (autoPlay) txt += " · Auto 5s";
            if (item.caption != null && !item.caption.isEmpty()) txt += " · " + item.caption;
            metaPill.setText(txt);
            metaPill.setVisibility(hideHud ? android.view.View.GONE : android.view.View.VISIBLE);
        } catch (Exception ignored) {}
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int code = event.getKeyCode();
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                handleControl("next", -1);
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                handleControl("prev", -1);
                return true;
            }
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                finish();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        slideHandler.removeCallbacks(autoAdvanceTask);
        if (activeInstance == this) activeInstance = null;
        if (currentBitmap != null && !currentBitmap.isRecycled()) {
            currentBitmap.recycle();
            currentBitmap = null;
        }
        super.onDestroy();
    }
}
