package com.homeos.tv;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/**
 * HomeOS Adaptive Cast Viewer.
 * Renders any link cast from Phone/Laptop (:3850) in an adaptive TV-ready stage:
 *  - Portrait 9:16 Cinema Theatre (TikTok, Instagram, Facebook Reels/Share, YT Shorts)
 *  - Desktop 16:9 Full-Bleed Cinema (Google Maps, YouTube, websites, menus, articles)
 * Includes a sleek auto-hiding HomeOS floating HUD for instant Layout/Zoom/Reload/Close.
 */
public class CastWebActivity extends Activity {
    public static final String EXTRA_URL = "cast_url";
    private static volatile CastWebActivity activeInstance;

    private static final String UA_DESKTOP =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";
    private static final String UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36";

    private FrameLayout root;
    private FrameLayout stageWrap;
    private WebView webView;
    private View cursorView;
    private ProgressBar progressBar;
    private LinearLayout hudBar;
    private TextView hudDomain;
    private TextView btnMode;
    private TextView btnZoomOut;
    private TextView btnZoomIn;
    private TextView btnReload;
    private TextView btnClose;
    private TextView[] hudButtons;

    private String currentUrl = "";
    private boolean portraitMode = false;
    private int textZoom = 110;
    private boolean hudVisible = true;
    private int hudFocusIdx = 0;
    private float cursorX = -1f;
    private float cursorY = -1f;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable hideHudTask = () -> setHudVisible(false);
    private final Runnable hideCursorTask = () -> {
        if (cursorView != null) cursorView.animate().alpha(0f).setDuration(250).start();
    };

    public static org.json.JSONObject getStatusJson() {
        org.json.JSONObject obj = new org.json.JSONObject();
        CastWebActivity act = activeInstance;
        try {
            boolean active = act != null && !act.isFinishing();
            obj.put("active", active);
            if (active) {
                obj.put("url", act.currentUrl);
                obj.put("portrait", act.portraitMode);
                obj.put("zoom", act.textZoom);
            }
        } catch (Exception ignored) {}
        return obj;
    }

    public static org.json.JSONObject dispatchRemoteControl(org.json.JSONObject cmd) {
        CastWebActivity act = activeInstance;
        if (act != null && !act.isFinishing() && cmd != null) {
            act.runOnUiThread(() -> act.handleRemoteControlOnUi(cmd));
        }
        return getStatusJson();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        activeInstance = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        buildUi();
        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    private void handleIncomingIntent(Intent intent) {
        String url = intent != null ? intent.getStringExtra(EXTRA_URL) : null;
        if (url == null || url.trim().isEmpty()) {
            finish();
            return;
        }
        currentUrl = url.trim();
        portraitMode = isPortraitPreferred(currentUrl);
        textZoom = portraitMode ? 100 : 115;
        applyStageLayout();
        configureUserAgentAndLoad(currentUrl);
        showHudTemporarily();
    }

    private boolean isPortraitPreferred(String url) {
        String u = url.toLowerCase();
        return u.contains("tiktok.com")
            || u.contains("instagram.com")
            || u.contains("fb.watch")
            || u.contains("m.facebook.com")
            || u.contains("facebook.com/reel")
            || u.contains("facebook.com/share")
            || u.contains("facebook.com/watch")
            || u.contains("facebook.com/stories")
            || u.contains("youtube.com/shorts");
    }

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#06080C"));

        // Adaptive Stage Container (either full 16:9 or centered 9:16 cinema phone frame)
        stageWrap = new FrameLayout(this);
        root.addView(stageWrap, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#080B10"));
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(false);
        ws.setDisplayZoomControls(false);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        CookieManager.getInstance().setAcceptCookie(true);
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onProgressChanged(WebView view, int newProgress) {
                if (progressBar != null) {
                    progressBar.setProgress(newProgress);
                    progressBar.setVisibility(newProgress < 100 ? View.VISIBLE : View.GONE);
                }
            }
        });

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request != null ? request.getUrl() : null;
                if (uri == null) return false;
                String scheme = uri.getScheme();
                if ("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme)) {
                    String nextUrl = uri.toString();
                    currentUrl = nextUrl;
                    updateHudLabels();
                    return false; // Keep inside HomeOS Cast Viewer
                }
                // Block intent:// or fb:// app-store hijack popups so playback stays smooth on TV
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                if (url != null && !url.isEmpty()) {
                    currentUrl = url;
                    updateHudLabels();
                }
                injectAdaptiveTvCss(view);
            }
        });

        stageWrap.addView(webView, new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // HomeOS Branded Virtual Trackpad Cursor (auto-fades when idle)
        cursorView = new View(this);
        GradientDrawable curBg = new GradientDrawable();
        curBg.setShape(GradientDrawable.OVAL);
        curBg.setColor(Color.parseColor("#CC10B981"));
        curBg.setStroke(dp(2), Color.WHITE);
        cursorView.setBackground(curBg);
        cursorView.setAlpha(0f);
        cursorView.setElevation(dp(22));
        stageWrap.addView(cursorView, new FrameLayout.LayoutParams(dp(18), dp(18)));

        // Slim top progress indicator
        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        FrameLayout.LayoutParams pbLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(3), Gravity.TOP);
        root.addView(progressBar, pbLp);

        // Floating HomeOS Branded Top HUD
        hudBar = new LinearLayout(this);
        hudBar.setOrientation(LinearLayout.HORIZONTAL);
        hudBar.setGravity(Gravity.CENTER_VERTICAL);
        hudBar.setPadding(dp(14), dp(8), dp(10), dp(8));

        GradientDrawable hudBg = new GradientDrawable();
        hudBg.setColor(Color.parseColor("#E60B0F16"));
        hudBg.setCornerRadius(dp(16));
        hudBg.setStroke(dp(1), Color.parseColor("#29FFFFFF"));
        hudBar.setBackground(hudBg);
        hudBar.setElevation(dp(14));

        // Brand dot + Domain info
        TextView brandTag = new TextView(this);
        brandTag.setText("HomeOS Cast");
        brandTag.setTextColor(Color.parseColor("#10B981"));
        brandTag.setTextSize(11.5f);
        brandTag.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        hudBar.addView(brandTag);

        hudDomain = new TextView(this);
        hudDomain.setTextColor(Color.parseColor("#D5DCE4"));
        hudDomain.setTextSize(11.5f);
        hudDomain.setSingleLine(true);
        hudDomain.setPadding(dp(10), 0, dp(14), 0);
        hudBar.addView(hudDomain);

        btnMode = makeHudButton("9:16 Portrait", () -> {
            portraitMode = !portraitMode;
            textZoom = portraitMode ? 100 : 115;
            applyStageLayout();
            configureUserAgentAndLoad(currentUrl);
            showHudTemporarily();
        });
        btnZoomOut = makeHudButton("Zoom −", () -> {
            textZoom = Math.max(80, textZoom - 10);
            webView.getSettings().setTextZoom(textZoom);
            updateHudLabels();
            showHudTemporarily();
        });
        btnZoomIn = makeHudButton("Zoom +", () -> {
            textZoom = Math.min(160, textZoom + 10);
            webView.getSettings().setTextZoom(textZoom);
            updateHudLabels();
            showHudTemporarily();
        });
        btnReload = makeHudButton("Reload", () -> {
            webView.reload();
            showHudTemporarily();
        });
        btnClose = makeHudButton("Close", this::finish);

        hudButtons = new TextView[] { btnMode, btnZoomOut, btnZoomIn, btnReload, btnClose };
        for (TextView b : hudButtons) {
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = dp(6);
            hudBar.addView(b, blp);
        }

        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        hudLp.topMargin = dp(18);
        root.addView(hudBar, hudLp);

        setContentView(root);
        renderHudFocus();
    }

    private TextView makeHudButton(String label, Runnable onClick) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(Color.parseColor("#F1F5F9"));
        tv.setTextSize(11.5f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        tv.setPadding(dp(11), dp(6), dp(11), dp(6));
        tv.setOnClickListener(v -> onClick.run());
        return tv;
    }

    private void applyStageLayout() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int screenW = dm.widthPixels;
        int screenH = dm.heightPixels;

        FrameLayout.LayoutParams lp;
        if (portraitMode) {
            int padV = dp(16);
            int targetH = Math.max(dp(300), screenH - padV * 2);
            int targetW = Math.min((int) (screenW * 0.56f), (int) (targetH * 9f / 16f));
            lp = new FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER);
            GradientDrawable frameBg = new GradientDrawable();
            frameBg.setColor(Color.parseColor("#0B0E14"));
            frameBg.setCornerRadius(dp(16));
            frameBg.setStroke(dp(1), Color.parseColor("#2AFFFFFF"));
            stageWrap.setBackground(frameBg);
            stageWrap.setPadding(dp(2), dp(2), dp(2), dp(2));
            stageWrap.setElevation(dp(18));
        } else {
            lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
            stageWrap.setBackground(null);
            stageWrap.setPadding(0, 0, 0, 0);
            stageWrap.setElevation(0);
        }
        stageWrap.setLayoutParams(lp);
        webView.getSettings().setTextZoom(textZoom);
        updateHudLabels();
    }

    private void configureUserAgentAndLoad(String url) {
        WebSettings ws = webView.getSettings();
        ws.setUserAgentString(portraitMode ? UA_MOBILE : UA_DESKTOP);
        ws.setTextZoom(textZoom);
        webView.loadUrl(url);
        updateHudLabels();
    }

    private void injectAdaptiveTvCss(WebView view) {
        String css = portraitMode
            ? "html,body{max-width:100vw!important;overflow-x:hidden!important;background:#080B10!important;}"
              + "video{max-width:100%!important;max-height:100vh!important;object-fit:contain!important;}"
              + "[data-e2e='download-app-banner'],[role='dialog'] a[href*='play.google.com']{display:none!important;}"
            : "html,body{overflow-x:hidden!important;} video{max-width:100%!important;object-fit:contain!important;}";
        String js = "(function(){try{"
            + "var s=document.getElementById('homeos-adapt-css');"
            + "if(!s){s=document.createElement('style');s.id='homeos-adapt-css';document.head.appendChild(s);}"
            + "s.textContent=" + org.json.JSONObject.quote(css) + ";"
            + "}catch(e){}})();";
        view.evaluateJavascript(js, null);
    }

    private void updateHudLabels() {
        String host = "Web";
        try {
            Uri u = Uri.parse(currentUrl);
            if (u.getHost() != null) host = u.getHost().replaceFirst("^www\\.", "");
        } catch (Exception ignored) {}
        if (hudDomain != null) {
            hudDomain.setText(host + " · " + (portraitMode ? "9:16 Theatre" : "16:9 Wide") + " · " + textZoom + "%");
        }
        if (btnMode != null) {
            btnMode.setText(portraitMode ? "Switch 16:9" : "Switch 9:16");
        }
    }

    private void setHudVisible(boolean visible) {
        hudVisible = visible;
        if (hudBar != null) {
            hudBar.animate().alpha(visible ? 1f : 0f).setDuration(180).withEndAction(() -> {
                if (!hudVisible) hudBar.setVisibility(View.GONE);
            }).start();
            if (visible) {
                hudBar.setVisibility(View.VISIBLE);
                renderHudFocus();
            }
        }
    }

    private void showHudTemporarily() {
        handler.removeCallbacks(hideHudTask);
        setHudVisible(true);
        handler.postDelayed(hideHudTask, 5000);
    }

    private void renderHudFocus() {
        if (hudButtons == null) return;
        for (int i = 0; i < hudButtons.length; i++) {
            boolean focused = hudVisible && (i == hudFocusIdx);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(9));
            if (focused) {
                bg.setColor(Color.parseColor("#10B981"));
                hudButtons[i].setTextColor(Color.parseColor("#06140F"));
            } else {
                bg.setColor(Color.parseColor("#18FFFFFF"));
                hudButtons[i].setTextColor(Color.parseColor("#F1F5F9"));
            }
            hudButtons[i].setBackground(bg);
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        int action = event.getAction();

        if (code == KeyEvent.KEYCODE_BACK) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                } else {
                    finish();
                }
            }
            return true;
        }

        if (action == KeyEvent.ACTION_DOWN) {
            if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_INFO || code == KeyEvent.KEYCODE_SETTINGS) {
                if (hudVisible) setHudVisible(false);
                else showHudTemporarily();
                return true;
            }
            if (hudVisible) {
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    hudFocusIdx = (hudFocusIdx + hudButtons.length - 1) % hudButtons.length;
                    renderHudFocus();
                    showHudTemporarily();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    hudFocusIdx = (hudFocusIdx + 1) % hudButtons.length;
                    renderHudFocus();
                    showHudTemporarily();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                    hudButtons[hudFocusIdx].performClick();
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    setHudVisible(false);
                    return true;
                }
            } else {
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    webView.evaluateJavascript("window.scrollBy({top:280,behavior:'smooth'});", null);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_UP) {
                    webView.evaluateJavascript(
                        "(function(){if(window.scrollY<=10)return 'top';window.scrollBy({top:-280,behavior:'smooth'});return 'ok';})()",
                        val -> { if ("\"top\"".equals(val)) showHudTemporarily(); });
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                    webView.evaluateJavascript("window.scrollBy({left:-220,behavior:'smooth'});", null);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    webView.evaluateJavascript("window.scrollBy({left:220,behavior:'smooth'});", null);
                    return true;
                }
                if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER) {
                    // Tap video play/pause on page, or reveal HUD if no video present
                    webView.evaluateJavascript(
                        "(function(){var v=document.querySelector('video');if(v){if(v.paused)v.play();else v.pause();return 'vid';}return 'hud';})()",
                        val -> { if ("\"hud\"".equals(val)) showHudTemporarily(); });
                    return true;
                }
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void handleRemoteControlOnUi(org.json.JSONObject cmd) {
        if (webView == null) return;
        String act = cmd.optString("action", "");
        if ("move".equals(act)) {
            int w = Math.max(1, webView.getWidth());
            int h = Math.max(1, webView.getHeight());
            if (cursorX < 0 || cursorY < 0) {
                cursorX = w * 0.5f;
                cursorY = h * 0.5f;
            }
            float dx = (float) cmd.optDouble("dx", 0);
            float dy = (float) cmd.optDouble("dy", 0);
            cursorX = Math.max(8f, Math.min(w - 8f, cursorX + dx));
            cursorY = Math.max(8f, Math.min(h - 8f, cursorY + dy));
            showCursorAt(cursorX, cursorY);
        } else if ("click".equals(act)) {
            int w = Math.max(1, webView.getWidth());
            int h = Math.max(1, webView.getHeight());
            if (cursorX < 0 || cursorY < 0) {
                cursorX = w * 0.5f;
                cursorY = h * 0.5f;
            }
            showCursorAt(cursorX, cursorY);
            long downTime = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, cursorX, cursorY, 0);
            MotionEvent up = MotionEvent.obtain(downTime, downTime + 45, MotionEvent.ACTION_UP, cursorX, cursorY, 0);
            webView.dispatchTouchEvent(down);
            webView.dispatchTouchEvent(up);
            down.recycle();
            up.recycle();
        } else if ("scroll".equals(act)) {
            int dy = cmd.optInt("dy", 0);
            int dx = cmd.optInt("dx", 0);
            webView.evaluateJavascript("window.scrollBy({left:" + dx + ",top:" + dy + ",behavior:'smooth'});", null);
        } else if ("text".equals(act)) {
            String txt = cmd.optString("text", "");
            boolean submit = cmd.optBoolean("enter", true);
            String js = "(function(t,sub){try{"
                + "var el=document.activeElement;"
                + "if(!el||(!('value' in el)&&!el.isContentEditable)){el=document.querySelector('input[type=search],input[type=text],input:not([type=hidden]),textarea');if(el)el.focus();}"
                + "if(el){"
                + "if('value' in el){var desc=Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el),'value');if(desc&&desc.set)desc.set.call(el,t);else el.value=t;el.dispatchEvent(new Event('input',{bubbles:true}));el.dispatchEvent(new Event('change',{bubbles:true}));}"
                + "else if(el.isContentEditable){el.textContent=t;el.dispatchEvent(new Event('input',{bubbles:true}));}"
                + "if(sub){var f=el.form;if(f)f.submit();else el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true}));}"
                + "}"
                + "}catch(e){}})(" + org.json.JSONObject.quote(txt) + "," + submit + ");";
            webView.evaluateJavascript(js, null);
        } else if ("mode".equals(act)) {
            portraitMode = !portraitMode;
            textZoom = portraitMode ? 100 : 115;
            cursorX = -1f;
            cursorY = -1f;
            applyStageLayout();
            configureUserAgentAndLoad(currentUrl);
            showHudTemporarily();
        } else if ("zoom_in".equals(act)) {
            textZoom = Math.min(160, textZoom + 10);
            webView.getSettings().setTextZoom(textZoom);
            updateHudLabels();
            showHudTemporarily();
        } else if ("zoom_out".equals(act)) {
            textZoom = Math.max(80, textZoom - 10);
            webView.getSettings().setTextZoom(textZoom);
            updateHudLabels();
            showHudTemporarily();
        } else if ("back".equals(act)) {
            if (webView.canGoBack()) webView.goBack();
            else finish();
        } else if ("close".equals(act)) {
            finish();
        }
    }

    private void showCursorAt(float x, float y) {
        if (cursorView == null) return;
        cursorView.setTranslationX(x - dp(9));
        cursorView.setTranslationY(y - dp(9));
        cursorView.animate().cancel();
        cursorView.setAlpha(1f);
        handler.removeCallbacks(hideCursorTask);
        handler.postDelayed(hideCursorTask, 5000);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    protected void onDestroy() {
        if (activeInstance == this) activeInstance = null;
        handler.removeCallbacksAndMessages(null);
        if (webView != null) {
            try {
                webView.stopLoading();
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Exception ignored) {}
            webView = null;
        }
        super.onDestroy();
    }
}
