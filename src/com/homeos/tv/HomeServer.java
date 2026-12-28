package com.homeos.tv;

import android.content.Context;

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
    }

    private final Context context;
    private final HomeStore store;
    private final TvActions actions;
    private final byte[] remoteHtmlBytes;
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
        pool = Executors.newFixedThreadPool(8);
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
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        if (pool != null) pool.shutdownNow();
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
