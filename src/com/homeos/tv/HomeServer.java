package com.homeos.tv;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Local Wi-Fi HTTP server on port 3850 for HomeOS TV v2.0.
 * Powers the Family Board, Phone TV Remote (launch apps, send links to Brave TV,
 * speaker volume), Live Family Alerts, Ambient Photo uploads, and Wi-Fi device naming.
 */
public class HomeServer {
    public static final int PORT = 3850;

    public interface TvActions {
        void onBoardChanged();
        void onAlert(String message, String from);
        void onLaunchApp(String pkg);
        void onOpenUrl(String url);
        String onVolume(String action);
        String getLightweightAppsJson();
        String getLanDevicesJson();
        void triggerLanRescan();
        boolean onSaveDroppedFile(String fileName, InputStream in, long contentLength);
        String getDroppedFilesJson();
        boolean onDeleteDroppedFile(String fileName);
        void onMediaKey(String key);
        void onPower(String action);
        void onRoutine(String name);
        String onSleepTimer(int minutes);
        String onExportBackup();
        boolean onImportBackup(JSONObject data);
        String getAlexaConfigJson();
        String onSaveAlexaConfig(JSONObject data);
        String getNowPlayingJson();
        String getWatchConfigJson();
        String onSaveWatchConfig(JSONObject data);
        void onTestWatchAlert();
        String getSpotifyConfigJson();
        String onSpotifyExchange(JSONObject data);
        String onSpotifyDisconnect();
        String getTimersJson();
        String onAddTimer(String label, int seconds);
        String onDeleteTimer(String id);
        String getAmbientOverlayStatusJson();
        String onSetAmbientOverlay(JSONObject data);
        String onKaraokeAction(JSONObject data);
        String onSaveAutomations(JSONObject data);
        void onPreviewMorningBriefing();
        String onSetAmbientWidget(String mode);
        String onRemoteKey(JSONObject data);
        String runSpeedTestSync();
        String getScreenTimeJson();
        String onParentalAction(JSONObject data);
        String onCheckOta();
        String onInstallOta(JSONObject data);
        String onSmartCommand(String text);
    }

    private static class SseClient {
        final Socket socket;
        final OutputStream out;
        SseClient(Socket s, OutputStream o) { this.socket = s; this.out = o; }
    }
    private final java.util.concurrent.CopyOnWriteArrayList<SseClient> sseClients = new java.util.concurrent.CopyOnWriteArrayList<>();
    private Thread ssePingThread;

    private final Context context;
    private final HomeStore store;
    private final TvActions actions;
    private final byte[] remoteHtmlBytes;
    private final byte[] wyrSetsJsBytes;
    private final byte[] faviconSvgBytes;
    private final byte[] faviconIcoBytes;
    private final byte[] appleTouchIconBytes;

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService pool;

    public HomeServer(Context context, HomeStore store, TvActions actions) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.actions = actions;
        this.remoteHtmlBytes = loadAssetBytes("family_remote.html");
        this.wyrSetsJsBytes = loadAssetBytes("wyr_sets.js");
        this.faviconSvgBytes = loadAssetBytes("favicon.svg");
        this.faviconIcoBytes = loadAssetBytes("favicon.ico");
        this.appleTouchIconBytes = loadAssetBytes("apple-touch-icon.png");
    }

    private byte[] loadAssetBytes(String name) {
        try (InputStream is = context.getAssets().open(name);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Exception e) {
            return "<h1>HomeOS Family Board</h1>".getBytes(StandardCharsets.UTF_8);
        }
    }

    public static String getLocalIpAddress() {
        String fallback = "";
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr.isLoopbackAddress()) continue;
                    String host = addr.getHostAddress();
                    if (host == null || host.indexOf(':') >= 0) continue;
                    if (host.startsWith("192.168.") || host.startsWith("10.")) return host;
                    if (fallback.isEmpty()) fallback = host;
                }
            }
        } catch (Exception ignored) {}
        return fallback;
    }

    public void start() {
        if (running) return;
        running = true;
        pool = Executors.newFixedThreadPool(24);
        acceptThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket(PORT);
                serverSocket.setReuseAddress(true);
                while (running) {
                    Socket client = serverSocket.accept();
                    pool.execute(() -> handleClient(client));
                }
            } catch (Exception ignored) {}
        }, "HomeOS-HTTP");
        acceptThread.setDaemon(true);
        acceptThread.start();
        startTrendingAutoRefresh();
        ssePingThread = new Thread(() -> {
            while (running) {
                try { Thread.sleep(25000); } catch (InterruptedException e) { break; }
                broadcastRawSse(": ping\n\n");
            }
        }, "HomeOS-SsePing");
        ssePingThread.setDaemon(true);
        ssePingThread.start();
    }

    public void broadcastSse(String eventName, String jsonData) {
        if (sseClients.isEmpty() || jsonData == null) return;
        String safe = jsonData.replace("\r", "").replace("\n", "");
        broadcastRawSse("event: " + eventName + "\ndata: " + safe + "\n\n");
    }

    private void broadcastRawSse(String frame) {
        if (sseClients.isEmpty()) return;
        byte[] bytes = frame.getBytes(StandardCharsets.UTF_8);
        for (SseClient c : sseClients) {
            try {
                synchronized (c.out) {
                    c.out.write(bytes);
                    c.out.flush();
                }
            } catch (Exception e) {
                sseClients.remove(c);
                try { c.socket.close(); } catch (Exception ignored) {}
            }
        }
    }

    private java.util.concurrent.ScheduledExecutorService trendScheduler;
    private void startTrendingAutoRefresh() {
        if (trendScheduler != null) return;
        trendScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "HomeOS-TrendPrewarm");
            t.setDaemon(true);
            return t;
        });
        trendScheduler.scheduleAtFixedRate(() -> {
            String[] kinds = new String[] { "movies", "series", "music", "global_music", "anime", "videos" };
            for (String k : kinds) {
                try { fetchTrendingCached(k, true); } catch (Exception ignored) {}
            }
        }, 1, 10 * 60, java.util.concurrent.TimeUnit.SECONDS);
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        if (pool != null) pool.shutdownNow();
        if (trendScheduler != null) { trendScheduler.shutdownNow(); trendScheduler = null; }
    }

    public boolean isRunning() {
        return running;
    }

    private void handleClient(Socket socket) {
        try {
            socket.setSoTimeout(8000);
            socket.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            String requestLine = readLine(in);
            if (requestLine == null || requestLine.isEmpty()) {
                socket.close();
                return;
            }
            String[] parts = requestLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String rawPath = parts.length > 1 ? parts[1] : "/";
            String path = rawPath;
            String query = "";
            int qIdx = rawPath.indexOf('?');
            if (qIdx >= 0) {
                path = rawPath.substring(0, qIdx);
                query = rawPath.substring(qIdx + 1);
            }

            long contentLength = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                String lower = line.toLowerCase();
                if (lower.startsWith("content-length:")) {
                    try {
                        contentLength = Long.parseLong(line.substring(15).trim());
                    } catch (Exception ignored) {}
                }
            }

            // Stream large binary uploads directly to disk without buffering in RAM
            if ("POST".equalsIgnoreCase(method) && "/api/file/upload".equals(path)) {
                socket.setSoTimeout(30000);
                String fileName = extractQueryParam(query, "name");
                boolean ok = actions != null && actions.onSaveDroppedFile(fileName, in, contentLength);
                if (ok && actions != null) actions.onBoardChanged();
                String filesJson = actions != null ? actions.getDroppedFilesJson() : "[]";
                sendResponse(out, ok ? 200 : 400, "application/json; charset=utf-8", filesJson.getBytes(StandardCharsets.UTF_8));
                socket.close();
                return;
            }

            String body = "";
            if (contentLength > 0 && contentLength <= 4_000_000) {
                int len = (int) contentLength;
                byte[] buf = new byte[len];
                int read = 0;
                while (read < len) {
                    int n = in.read(buf, read, len - read);
                    if (n <= 0) break;
                    read += n;
                }
                body = new String(buf, 0, read, StandardCharsets.UTF_8);
            }

            if ("OPTIONS".equalsIgnoreCase(method)) {
                sendResponse(out, 204, "text/plain", new byte[0]);
                socket.close();
                return;
            }

            if ("GET".equalsIgnoreCase(method)) {
                if ("/".equals(path) || "/index.html".equals(path)) {
                    sendResponse(out, 200, "text/html; charset=utf-8", remoteHtmlBytes);
                    socket.close();
                    return;
                }
                if ("/wyr_sets.js".equals(path)) {
                    sendResponse(out, 200, "application/javascript; charset=utf-8", wyrSetsJsBytes);
                    socket.close();
                    return;
                }
                if ("/favicon.svg".equals(path)) {
                    sendResponse(out, 200, "image/svg+xml", faviconSvgBytes);
                    socket.close();
                    return;
                }
                if ("/favicon.ico".equals(path)) {
                    sendResponse(out, 200, "image/x-icon", faviconIcoBytes);
                    socket.close();
                    return;
                }
                if ("/apple-touch-icon.png".equals(path)) {
                    sendResponse(out, 200, "image/png", appleTouchIconBytes);
                    socket.close();
                    return;
                }
                if ("/api/board".equals(path)) {
                    String json = store.getBoardJson(getLocalIpAddress(), PORT);
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/apps".equals(path)) {
                    String json = actions != null ? actions.getLightweightAppsJson() : "[]";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/lan".equals(path)) {
                    String json = actions != null ? actions.getLanDevicesJson() : "{\"devices\":[]}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/files".equals(path)) {
                    String json = actions != null ? actions.getDroppedFilesJson() : "[]";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/backup".equals(path)) {
                    String json = actions != null ? actions.onExportBackup() : "{}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/alexa/config".equals(path)) {
                    String json = actions != null ? actions.getAlexaConfigJson() : "{}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/now-playing".equals(path)) {
                    String json = actions != null ? actions.getNowPlayingJson() : "{\"active\":false}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/cast/status".equals(path)) {
                    String json = CastWebActivity.getStatusJson().toString();
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/photocast/status".equals(path)) {
                    String json = PhotoCastActivity.getStatusJson().toString();
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/ambient-overlay/status".equals(path)) {
                    String json = actions != null ? actions.getAmbientOverlayStatusJson() : "{\"mode\":\"off\"}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/speedtest".equals(path)) {
                    try { socket.setSoTimeout(15000); } catch (Exception ignored) {}
                    String json = actions != null ? actions.runSpeedTestSync() : "{\"ok\":false}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/events".equals(path)) {
                    try {
                        socket.setSoTimeout(0);
                        String hdr = "HTTP/1.1 200 OK\r\n"
                            + "Content-Type: text/event-stream; charset=utf-8\r\n"
                            + "Cache-Control: no-cache\r\n"
                            + "Connection: keep-alive\r\n"
                            + "Access-Control-Allow-Origin: *\r\n\r\n"
                            + "retry: 2500\n\n";
                        out.write(hdr.getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        while (sseClients.size() >= 20) {
                            SseClient old = sseClients.remove(0);
                            try { old.socket.close(); } catch (Exception ignored) {}
                        }
                        sseClients.add(new SseClient(socket, out));
                    } catch (Exception e) {
                        try { socket.close(); } catch (Exception ignored) {}
                    }
                    return; // Keep socket open for live SSE pushes without holding a pool thread!
                }
                if ("/api/ota/check".equals(path)) {
                    try { socket.setSoTimeout(12000); } catch (Exception ignored) {}
                    String json = actions != null ? actions.onCheckOta() : "{\"ok\":false}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/screentime".equals(path)) {
                    String json = actions != null ? actions.getScreenTimeJson() : "{}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if (path.startsWith("/api/photocast/image/")) {
                    int idx = -1;
                    try { idx = Integer.parseInt(path.substring("/api/photocast/image/".length())); } catch (Exception ignored) {}
                    byte[] img = PhotoCastActivity.getPhotoBytes(idx);
                    if (img != null) {
                        sendResponse(out, 200, "image/jpeg", img);
                    } else {
                        sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
                    }
                    socket.close();
                    return;
                }
                if ("/api/watch/config".equals(path)) {
                    String json = actions != null ? actions.getWatchConfigJson() : "{}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/spotify/config".equals(path)) {
                    String json = actions != null ? actions.getSpotifyConfigJson() : "{}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/timers".equals(path)) {
                    String json = actions != null ? actions.getTimersJson() : "[]";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/trending".equals(path)) {
                    String kind = extractQueryParam(query, "kind");
                    String json = fetchTrendingCached(kind);
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/tv/volume".equals(path)) {
                    String json = actions != null ? actions.onVolume("get") : "{\"percent\":0,\"muted\":false}";
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if (path.startsWith("/api/photo/")) {
                    String id = path.substring("/api/photo/".length());
                    byte[] img = store.getPhotoBytes(id);
                    if (img != null) {
                        sendResponse(out, 200, "image/jpeg", img);
                    } else {
                        sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
                    }
                    socket.close();
                    return;
                }
                if (path.startsWith("/api/bill/receipt/")) {
                    String id = path.substring("/api/bill/receipt/".length());
                    byte[] img = store.getBillReceiptBytes(id);
                    if (img != null) {
                        sendResponse(out, 200, "image/jpeg", img);
                    } else {
                        sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
                    }
                    socket.close();
                    return;
                }
                if ("/api/game/state".equals(path)) {
                    String json = store.getGameStateJson();
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
                if ("/api/movie/search".equals(path)) {
                    String q = extractQueryParam(query, "q");
                    String json = searchMediaMetadata(q);
                    sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                    socket.close();
                    return;
                }
            }

            if ("POST".equalsIgnoreCase(method)) {
                JSONObject req = body.isEmpty() ? new JSONObject() : new JSONObject(body);
                boolean mutated = false;

                switch (path) {
                    case "/api/grocery/add": {
                        String gTxt = req.optString("text");
                        String gBy = req.optString("by", "Family");
                        mutated = store.addGrocery(gTxt, gBy, req.optString("desc", ""));
                        if (mutated && actions != null) actions.onAlert("Added to list: " + gTxt, "List · " + (gBy.isEmpty() ? "Family" : gBy));
                        break;
                    }
                    case "/api/grocery/toggle":
                        mutated = store.toggleGrocery(req.optString("id"));
                        break;
                    case "/api/grocery/delete":
                        mutated = store.deleteGrocery(req.optString("id"));
                        break;
                    case "/api/grocery/clear-done":
                        mutated = store.clearDoneGroceries() > 0;
                        break;
                    case "/api/note/add": {
                        String nTxt = req.optString("text");
                        String nBy = req.optString("author", "Family");
                        mutated = store.addNote(nTxt, nBy, req.optString("desc", ""));
                        if (mutated && actions != null) actions.onAlert(nTxt, "Note · " + (nBy.isEmpty() ? "Family" : nBy));
                        break;
                    }
                    case "/api/note/delete":
                        mutated = store.deleteNote(req.optString("id"));
                        break;
                    case "/api/countdown/add": {
                        String cTitle = req.optString("title");
                        String cDate = req.optString("date");
                        mutated = store.addCountdown(cTitle, cDate, req.optString("desc", ""));
                        if (mutated && actions != null) actions.onAlert("New countdown: " + cTitle + " (" + cDate + ")", "Board · Family");
                        break;
                    }
                    case "/api/countdown/delete":
                        mutated = store.deleteCountdown(req.optString("id"));
                        break;
                    case "/api/link/pin":
                        mutated = store.pinLink(req.optString("title", ""), req.optString("url", ""));
                        break;
                    case "/api/link/unpin":
                        mutated = store.unpinLink(req.optString("id"));
                        break;
                    case "/api/watchlist/add": {
                        String wTitle = req.optString("title", "").trim();
                        String wKind = req.optString("kind", "Movie").trim();
                        String wPoster = req.optString("poster", "").trim();
                        String wYear = req.optString("year", "").trim();
                        String wBy = req.optString("by", "Family").trim();
                        // Auto-lookup official Title, Year, and Poster for ANY film/series/anime typed manually!
                        if (!wTitle.isEmpty() && wPoster.isEmpty()) {
                            try {
                                JSONArray hits = new JSONArray(searchMediaMetadata(wTitle));
                                if (hits.length() > 0) {
                                    JSONObject top = hits.getJSONObject(0);
                                    if (!top.optString("title", "").isEmpty()) wTitle = top.optString("title");
                                    if (!top.optString("poster", "").isEmpty()) wPoster = top.optString("poster");
                                    if (wYear.isEmpty()) wYear = top.optString("year", "");
                                    if (!top.optString("kind", "").isEmpty()) wKind = top.optString("kind");
                                }
                            } catch (Exception ignored) {}
                        }
                        mutated = store.addWatchlistItem(wTitle, wKind, wPoster, wBy, wYear);
                        if (mutated && actions != null) {
                            actions.onAlert("Added to Watchlist: " + wTitle + (wYear.isEmpty() ? "" : (" (" + wYear + ")")), "Watchlist · " + (wBy.isEmpty() ? "Family" : wBy));
                        }
                        break;
                    }
                    case "/api/watchlist/delete":
                        mutated = store.deleteWatchlistItem(req.optString("id"));
                        break;
                    case "/api/bill/add": {
                        String bTitle = req.optString("title", "");
                        String bAmt = req.optString("amount", "");
                        mutated = store.addBill(
                            bTitle, bAmt,
                            req.optString("dueDate", ""),
                            req.optString("cycle", "monthly"),
                            req.optString("notes", ""),
                            req.optString("receipt", ""));
                        if (mutated && actions != null) {
                            String amtTxt = bAmt.isEmpty() ? "" : (" · ₱" + bAmt);
                            actions.onAlert("New bill: " + bTitle + amtTxt, "Board · Bills");
                        }
                        break;
                    }
                    case "/api/bill/toggle":
                        mutated = store.toggleBillPaid(req.optString("id"));
                        break;
                    case "/api/bill/delete":
                        mutated = store.deleteBill(req.optString("id"));
                        break;
                    case "/api/game/action": {
                        String gJson = store.handleGameAction(req);
                        if (actions != null) actions.onBoardChanged();
                        sendResponse(out, 200, "application/json; charset=utf-8", gJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/player/rename": {
                        String oldN = req.optString("oldName", "").trim();
                        String newN = req.optString("newName", "").trim();
                        boolean ok = store.renamePlayer(oldN, newN);
                        if (ok && actions != null) {
                            actions.onBoardChanged();
                            if (!oldN.isEmpty() && !oldN.equals(newN)) {
                                actions.onAlert(oldN + " renamed to " + newN, "HomeOS");
                            }
                        }
                        String bJson = store.getBoardJson(getLocalIpAddress(), PORT);
                        sendResponse(out, 200, "application/json; charset=utf-8", bJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/timer/add": {
                        int secs = req.has("seconds") ? req.optInt("seconds", 60) : (req.optInt("minutes", 10) * 60);
                        String tJson = actions != null ? actions.onAddTimer(req.optString("label", ""), secs) : "[]";
                        sendResponse(out, 200, "application/json; charset=utf-8", tJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/timer/delete": {
                        String tJson = actions != null ? actions.onDeleteTimer(req.optString("id", "")) : "[]";
                        sendResponse(out, 200, "application/json; charset=utf-8", tJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/photo/upload":
                        mutated = store.savePhotoBase64(req.optString("data"));
                        break;
                    case "/api/photo/delete":
                        mutated = store.deletePhoto(req.optString("id"));
                        break;
                    case "/api/file/delete":
                        if (actions != null) actions.onDeleteDroppedFile(req.optString("name"));
                        String fJson = actions != null ? actions.getDroppedFilesJson() : "[]";
                        sendResponse(out, 200, "application/json; charset=utf-8", fJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/theme":
                        store.setAccent(req.optString("accent"));
                        mutated = true;
                        break;
                    case "/api/device/name":
                        mutated = store.setDeviceName(req.optString("ip"), req.optString("name"));
                        if (mutated && actions != null) actions.triggerLanRescan();
                        break;
                    case "/api/lan/scan":
                        if (actions != null) actions.triggerLanRescan();
                        sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/alert":
                        if (actions != null) {
                            actions.onAlert(req.optString("message"), req.optString("from"));
                        }
                        sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/tv/launch":
                        if (actions != null) actions.onLaunchApp(req.optString("pkg"));
                        sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/tv/open-url":
                        if (actions != null) actions.onOpenUrl(req.optString("url"));
                        sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/tv/volume":
                        String vJson = actions != null ? actions.onVolume(req.optString("action")) : "{}";
                        sendResponse(out, 200, "application/json", vJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/tv/media":
                        if (actions != null) actions.onMediaKey(req.optString("key"));
                        sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/tv/power":
                        if (actions != null) actions.onPower(req.optString("action"));
                        sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/routine":
                        if (actions != null) actions.onRoutine(req.optString("name"));
                        sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/sleep-timer":
                        String stJson = actions != null ? actions.onSleepTimer(req.optInt("minutes", 0)) : "{\"minutes\":0}";
                        sendResponse(out, 200, "application/json", stJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/restore":
                        boolean restored = actions != null && actions.onImportBackup(req);
                        sendResponse(out, restored ? 200 : 400, "application/json", ("{\"ok\":" + restored + "}").getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/alexa/config":
                        String axJson = actions != null ? actions.onSaveAlexaConfig(req) : "{}";
                        sendResponse(out, 200, "application/json; charset=utf-8", axJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    case "/api/cast/control": {
                        String cJson = CastWebActivity.dispatchRemoteControl(req).toString();
                        sendResponse(out, 200, "application/json; charset=utf-8", cJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/photocast/upload": {
                        String pJson = PhotoCastActivity.addPhotoAndLaunch(
                            context,
                            req.optString("data", ""),
                            req.optString("sender", "Family"),
                            req.optString("caption", ""),
                            req.optBoolean("replace", false)
                        ).toString();
                        sendResponse(out, 200, "application/json; charset=utf-8", pJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/photocast/control": {
                        String pcJson = PhotoCastActivity.handleControl(
                            req.optString("action", ""),
                            req.optInt("index", -1)
                        ).toString();
                        sendResponse(out, 200, "application/json; charset=utf-8", pcJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/ambient-overlay/set": {
                        String aoJson = actions != null ? actions.onSetAmbientOverlay(req) : "{\"mode\":\"off\"}";
                        sendResponse(out, 200, "application/json; charset=utf-8", aoJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/karaoke": {
                        String kJson = actions != null ? actions.onKaraokeAction(req) : "{\"ok\":false}";
                        sendResponse(out, 200, "application/json; charset=utf-8", kJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/automations": {
                        if ("preview_morning".equals(req.optString("action"))) {
                            if (actions != null) actions.onPreviewMorningBriefing();
                            sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        } else {
                            String auJson = actions != null ? actions.onSaveAutomations(req) : "{}";
                            sendResponse(out, 200, "application/json; charset=utf-8", auJson.getBytes(StandardCharsets.UTF_8));
                        }
                        socket.close();
                        return;
                    }
                    case "/api/ambient-widget": {
                        String mJson = actions != null ? actions.onSetAmbientWidget(req.optString("mode", "frame")) : "{\"mode\":\"frame\"}";
                        sendResponse(out, 200, "application/json; charset=utf-8", mJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/remote/key": {
                        String rJson = actions != null ? actions.onRemoteKey(req) : "{\"ok\":false}";
                        sendResponse(out, 200, "application/json; charset=utf-8", rJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/parental": {
                        String pJson = actions != null ? actions.onParentalAction(req) : "{\"ok\":false}";
                        sendResponse(out, 200, "application/json; charset=utf-8", pJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/ota/install": {
                        try { socket.setSoTimeout(30000); } catch (Exception ignored) {}
                        String oJson = actions != null ? actions.onInstallOta(req) : "{\"ok\":false}";
                        sendResponse(out, 200, "application/json; charset=utf-8", oJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/command": {
                        String cmdJson = actions != null ? actions.onSmartCommand(req.optString("text", "")) : "{\"ok\":false}";
                        sendResponse(out, 200, "application/json; charset=utf-8", cmdJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/watch/config": {
                        String wJson = actions != null ? actions.onSaveWatchConfig(req) : "{}";
                        sendResponse(out, 200, "application/json; charset=utf-8", wJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/watch/test": {
                        if (actions != null) actions.onTestWatchAlert();
                        sendResponse(out, 200, "application/json", "{\"ok\":true}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/spotify/exchange": {
                        String spJson = actions != null ? actions.onSpotifyExchange(req) : "{}";
                        sendResponse(out, 200, "application/json; charset=utf-8", spJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    case "/api/spotify/disconnect": {
                        String spJson = actions != null ? actions.onSpotifyDisconnect() : "{}";
                        sendResponse(out, 200, "application/json; charset=utf-8", spJson.getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                    }
                    default:
                        sendResponse(out, 404, "application/json", "{\"error\":\"not_found\"}".getBytes(StandardCharsets.UTF_8));
                        socket.close();
                        return;
                }

                if (mutated && actions != null) {
                    actions.onBoardChanged();
                }

                String json = store.getBoardJson(getLocalIpAddress(), PORT);
                sendResponse(out, 200, "application/json; charset=utf-8", json.getBytes(StandardCharsets.UTF_8));
                socket.close();
                return;
            }

            sendResponse(out, 404, "text/plain", "Not Found".getBytes(StandardCharsets.UTF_8));
            socket.close();
        } catch (Exception e) {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private final java.util.Map<String, String> trendCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, Long> trendTs = new java.util.concurrent.ConcurrentHashMap<>();

    private String fetchTrendingCached(String rawKind) {
        return fetchTrendingCached(rawKind, false);
    }

    private String fetchTrendingCached(String rawKind, boolean forceRefresh) {
        String kind = (rawKind == null || rawKind.isEmpty()) ? "movies" : rawKind.toLowerCase();
        Long ts = trendTs.get(kind);
        String cached = trendCache.get(kind);
        if (!forceRefresh && cached != null && ts != null && (System.currentTimeMillis() - ts) < 10 * 60_000L) {
            return cached;
        }
        org.json.JSONArray out = new org.json.JSONArray();
        try {
            if ("movies".equals(kind) || "series".equals(kind)) {
                String u = "https://v3-cinemeta.strem.io/catalog/" + ("movies".equals(kind) ? "movie" : "series") + "/top.json";
                String body = simpleHttp("GET", u, null);
                if (body != null) {
                    org.json.JSONArray metas = new JSONObject(body).optJSONArray("metas");
                    if (metas != null) {
                        for (int i = 0; i < Math.min(10, metas.length()); i++) {
                            JSONObject m = metas.optJSONObject(i);
                            if (m == null) continue;
                            String name = m.optString("name", "");
                            JSONObject item = new JSONObject();
                            item.put("rank", i + 1);
                            item.put("title", name);
                            String yr = m.optString("releaseInfo", "");
                            String rt = m.optString("imdbRating", "");
                            item.put("sub", yr + (rt.isEmpty() ? "" : (" · ★ " + rt)));
                            item.put("img", m.optString("poster", ""));
                            item.put("kind", "movies".equals(kind) ? "Movie" : "Show");
                            item.put("url", "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(name + " official trailer", "UTF-8"));
                            out.put(item);
                        }
                    }
                }
            } else if ("anime".equals(kind)) {
                String q = "{\"query\":\"{ Page(page:1,perPage:10){ media(type:ANIME,sort:TRENDING_DESC){ title{english romaji} coverImage{large} averageScore siteUrl } } }\"}";
                String body = simpleHttp("POST", "https://graphql.anilist.co", q);
                if (body != null) {
                    JSONObject data = new JSONObject(body).optJSONObject("data");
                    JSONObject page = data != null ? data.optJSONObject("Page") : null;
                    org.json.JSONArray media = page != null ? page.optJSONArray("media") : null;
                    if (media != null) {
                        for (int i = 0; i < media.length(); i++) {
                            JSONObject a = media.optJSONObject(i);
                            if (a == null) continue;
                            JSONObject t = a.optJSONObject("title");
                            String name = t != null ? (t.optString("english", "").isEmpty() ? t.optString("romaji", "Anime") : t.optString("english")) : "Anime";
                            JSONObject cov = a.optJSONObject("coverImage");
                            int score = a.optInt("averageScore", 0);
                            JSONObject item = new JSONObject();
                            item.put("rank", i + 1);
                            item.put("title", name);
                            item.put("sub", score > 0 ? ("Crunchyroll · " + score + "%") : "Trending Anime");
                            item.put("img", cov != null ? cov.optString("large", "") : "");
                            item.put("kind", "Anime");
                            item.put("url", "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(name + " anime trailer", "UTF-8"));
                            out.put(item);
                        }
                    }
                }
            } else if ("music".equals(kind) || "global_music".equals(kind)) {
                String region = "global_music".equals(kind) ? "us" : "ph";
                String tag = "global_music".equals(kind) ? "Global Top" : "PH Top";
                String body = simpleHttp("GET", "https://rss.applemarketingtools.com/api/v2/" + region + "/music/most-played/10/songs.json", null);
                if (body != null) {
                    JSONObject feed = new JSONObject(body).optJSONObject("feed");
                    org.json.JSONArray res = feed != null ? feed.optJSONArray("results") : null;
                    if (res != null) {
                        for (int i = 0; i < res.length(); i++) {
                            JSONObject s = res.optJSONObject(i);
                            if (s == null) continue;
                            String name = s.optString("name", "");
                            String art = s.optString("artistName", "");
                            JSONObject item = new JSONObject();
                            item.put("rank", i + 1);
                            item.put("title", name);
                            item.put("sub", art + " · " + tag);
                            item.put("img", s.optString("artworkUrl100", "").replace("100x100bb", "400x400bb"));
                            item.put("kind", tag);
                            item.put("sq", true);
                            item.put("url", "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(name + " " + art + " official music video", "UTF-8"));
                            out.put(item);
                        }
                    }
                }
            } else if ("videos".equals(kind)) {
                String body = simpleHttp("GET", "https://itunes.apple.com/ph/rss/topmovies/limit=10/json", null);
                if (body != null) {
                    JSONObject feed = new JSONObject(body).optJSONObject("feed");
                    org.json.JSONArray entries = feed != null ? feed.optJSONArray("entry") : null;
                    if (entries != null) {
                        for (int i = 0; i < Math.min(10, entries.length()); i++) {
                            JSONObject e = entries.optJSONObject(i);
                            if (e == null) continue;
                            JSONObject nm = e.optJSONObject("im:name");
                            String name = nm != null ? nm.optString("label", "") : "";
                            org.json.JSONArray imgs = e.optJSONArray("im:image");
                            String img = (imgs != null && imgs.length() > 0) ? imgs.optJSONObject(imgs.length() - 1).optString("label", "") : "";
                            JSONObject item = new JSONObject();
                            item.put("rank", i + 1);
                            item.put("title", name);
                            item.put("sub", "YouTube Trailer · PH #" + (i + 1));
                            item.put("img", img);
                            item.put("kind", "Video");
                            item.put("url", "https://www.youtube.com/results?search_query=" + java.net.URLEncoder.encode(name + " official trailer 4K", "UTF-8"));
                            out.put(item);
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        String json = out.toString();
        if (out.length() > 0) {
            trendCache.put(kind, json);
            trendTs.put(kind, System.currentTimeMillis());
        }
        return json;
    }

    /** Resolves ANY film, series, or anime worldwide into Official Title, Year, Kind, and High-Res Poster (zero API keys) */
    private String searchMediaMetadata(String rawQuery) {
        JSONArray out = new JSONArray();
        if (rawQuery == null || rawQuery.trim().length() < 2) return "[]";
        try {
            String enc = java.net.URLEncoder.encode(rawQuery.trim(), "UTF-8").replace("+", "%20");
            String[] endpoints = new String[] {
                "https://v3-cinemeta.strem.io/catalog/movie/top/search=" + enc + ".json",
                "https://v3-cinemeta.strem.io/catalog/series/top/search=" + enc + ".json"
            };
            String[] kinds = new String[] { "Movie", "Series" };
            for (int e = 0; e < endpoints.length && out.length() < 8; e++) {
                String raw = simpleHttp("GET", endpoints[e], null);
                if (raw == null) continue;
                JSONArray metas = new JSONObject(raw).optJSONArray("metas");
                if (metas == null) continue;
                for (int i = 0; i < metas.length() && out.length() < 8; i++) {
                    JSONObject m = metas.optJSONObject(i);
                    if (m == null) continue;
                    String name = m.optString("name", "").trim();
                    String poster = m.optString("poster", "").trim();
                    if (name.isEmpty()) continue;
                    String yr = m.optString("releaseInfo", m.optString("year", "")).trim();
                    if (yr.length() > 9) yr = yr.substring(0, 9);
                    JSONObject item = new JSONObject();
                    item.put("title", name);
                    item.put("year", yr);
                    item.put("kind", kinds[e]);
                    item.put("poster", poster);
                    out.put(item);
                }
            }
            if (out.length() < 4) {
                String qEsc = rawQuery.trim().replace("\\", "\\\\").replace("\"", "\\\"");
                String gql = "{\"query\":\"{ Page(perPage:4){ media(search:\\\"" + qEsc + "\\\", type:ANIME){ title{english romaji} seasonYear coverImage{large} } } }\"}";
                String aRaw = simpleHttp("POST", "https://graphql.anilist.co", gql);
                if (aRaw != null) {
                    JSONArray list = new JSONObject(aRaw).getJSONObject("data").getJSONObject("Page").getJSONArray("media");
                    for (int i = 0; i < list.length() && out.length() < 8; i++) {
                        JSONObject m = list.getJSONObject(i);
                        JSONObject tt = m.getJSONObject("title");
                        String name = tt.optString("english", "");
                        if (name.isEmpty() || "null".equals(name)) name = tt.optString("romaji", "");
                        if (name.isEmpty()) continue;
                        JSONObject item = new JSONObject();
                        item.put("title", name);
                        item.put("year", m.optInt("seasonYear", 0) > 0 ? String.valueOf(m.optInt("seasonYear")) : "");
                        item.put("kind", "Anime");
                        item.put("poster", m.getJSONObject("coverImage").optString("large", ""));
                        out.put(item);
                    }
                }
            }
        } catch (Exception ignored) {}
        return out.toString();
    }

    private String simpleHttp(String method, String urlStr, String jsonBody) {
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new java.net.URL(urlStr).openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestProperty("User-Agent", "HomeOS-TV/6.0");
            if (jsonBody != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                try (OutputStream os = conn.getOutputStream()) { os.write(jsonBody.getBytes(StandardCharsets.UTF_8)); }
            }
            if (conn.getResponseCode() != 200) return null;
            try (InputStream is = conn.getInputStream(); ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                return bos.toString("UTF-8");
            }
        } catch (Exception e) { return null; }
        finally { if (conn != null) conn.disconnect(); }
    }

    private String extractQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) return "";
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && key.equals(pair.substring(0, eq))) {
                try {
                    return java.net.URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                } catch (Exception e) {
                    return pair.substring(eq + 1);
                }
            }
        }
        return "";
    }

    private String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        if (!any && bos.size() == 0) return null;
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private void sendResponse(OutputStream out, int code, String contentType, byte[] body) throws Exception {
        String status = code == 200 ? "OK" : (code == 204 ? "No Content" : "Not Found");
        String headers = "HTTP/1.1 " + code + " " + status + "\r\n"
            + "Content-Type: " + contentType + "\r\n"
            + "Content-Length: " + body.length + "\r\n"
            + "Access-Control-Allow-Origin: *\r\n"
            + "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
            + "Access-Control-Allow-Headers: Content-Type\r\n"
            + "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n"
            + "Pragma: no-cache\r\n"
            + "Expires: 0\r\n"
            + "Connection: close\r\n\r\n";
        out.write(headers.getBytes(StandardCharsets.UTF_8));
        if (body.length > 0) out.write(body);
        out.flush();
    }
}
