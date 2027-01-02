package com.homeos.tv;

import android.util.Base64;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Pure-Java TLS WebSocket client for Sinric Pro (wss://ws.sinric.pro:443).
 * Gives HomeOS TV native 24/7 Amazon Alexa Smart TV voice control without
 * needing Port 80 or a PC relay:
 *   - Power On/Off (Wake / Blackout Sleep)
 *   - Volume 0-100%, Relative Volume (+/-), Mute/Unmute
 *   - Media Control (Play, Pause, Next, Previous)
 *   - Input/App Switching (Netflix, YouTube, Brave, Spotify, HomeOS)
 *   - Optional Switch/Scene devices (Movie Night, Ambient Wall / Bedtime)
 */
public class SinricProClient {
    private static final String TAG = "HomeOS-Sinric";
    private static final String HOST = "ws.sinric.pro";
    private static final int PORT = 443;

    public interface Handler {
        void onPower(String deviceId, boolean on);
        void onSetVolume(String deviceId, int volume);
        void onAdjustVolume(String deviceId, int delta);
        void onSetMute(String deviceId, boolean mute);
        void onMediaControl(String deviceId, String control);
        void onSelectInput(String deviceId, String input);
    }

    private final Handler handler;
    private final SecureRandom rng = new SecureRandom();
    private final Object writeLock = new Object();

    private volatile boolean running = false;
    private volatile boolean connected = false;
    private volatile String lastStatus = "Not configured";

    private volatile String appKey = "";
    private volatile String appSecret = "";
    private volatile String tvDeviceId = "";
    private volatile String movieDeviceId = "";
    private volatile String ambientDeviceId = "";
    private volatile String notifyDeviceId = "";

    private volatile SSLSocket socket;
    private volatile OutputStream out;
    private Thread workerThread;
    private Thread pingThread;
    private volatile long serverTimeOffsetSec = 0;
    private volatile String lastReplyToken = "";

    public SinricProClient(Handler handler) {
        this.handler = handler;
    }

    public boolean isConnected() {
        return connected;
    }

    public String getStatusText() {
        return lastStatus;
    }

    public boolean isConfigured() {
        return !appKey.isEmpty() && !appSecret.isEmpty() && !buildDeviceIdList().isEmpty();
    }

    public int getConfiguredDeviceCount() {
        return buildDeviceIdList().size();
    }

    public synchronized void configureAndRestart(String key, String secret, String tvId, String movieId, String ambientId, String notifyId) {
        stop();
        this.appKey = safe(key);
        this.appSecret = safe(secret);
        this.tvDeviceId = safe(tvId);
        this.movieDeviceId = safe(movieId);
        this.ambientDeviceId = safe(ambientId);
        this.notifyDeviceId = safe(notifyId);

        if (!isConfigured()) {
            lastStatus = "Not configured";
            return;
        }
        start();
    }

    public synchronized void start() {
        if (running || !isConfigured()) return;
        running = true;
        lastStatus = "Connecting...";
        workerThread = new Thread(this::connectionLoop, "HomeOS-SinricWS");
        workerThread.setDaemon(true);
        workerThread.start();
    }

    public synchronized void stop() {
        running = false;
        connected = false;
        closeSocketQuietly();
        if (workerThread != null) {
            workerThread.interrupt();
            workerThread = null;
        }
        if (pingThread != null) {
            pingThread.interrupt();
            pingThread = null;
        }
    }

    private String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private List<String> buildDeviceIdList() {
        List<String> ids = new ArrayList<>();
        if (!tvDeviceId.isEmpty()) ids.add(tvDeviceId);
        if (!movieDeviceId.isEmpty() && !ids.contains(movieDeviceId)) ids.add(movieDeviceId);
        if (!ambientDeviceId.isEmpty() && !ids.contains(ambientDeviceId)) ids.add(ambientDeviceId);
        if (!notifyDeviceId.isEmpty() && !ids.contains(notifyDeviceId)) ids.add(notifyDeviceId);
        return ids;
    }

    /**
     * Pushes a real-time notification event to Sinric Pro & Amazon Alexa Echo Dot:
     * 1) Always sends a Sinric Pro pushNotification event on tvDeviceId.
     * 2) If a Doorbell Notify Device ID is configured, sends a DoorbellPress event
     *    so the Amazon Echo Dot chimes / announces immediately via Alexa!
     */
    public void notifyAlexaAsync(final String sender, final String message) {
        if (!connected || appSecret.isEmpty()) return;
        new Thread(() -> {
            try {
                if (!tvDeviceId.isEmpty()) {
                    JSONObject val = new JSONObject();
                    val.put("alert", (sender != null && !sender.isEmpty() ? (sender + ": ") : "") + message);
                    sendEvent(tvDeviceId, "pushNotification", val);
                }
                if (!notifyDeviceId.isEmpty()) {
                    JSONObject dv = new JSONObject();
                    dv.put("state", "pressed");
                    sendEvent(notifyDeviceId, "DoorbellPress", dv);
                }
            } catch (Exception e) {
                Log.w(TAG, "notifyAlexa error: " + e.getMessage());
            }
        }, "HomeOS-SinricNotify").start();
    }

    private void sendEvent(String deviceId, String action, JSONObject value) throws Exception {
        long nowSec = (System.currentTimeMillis() / 1000L) + serverTimeOffsetSec;
        JSONObject cause = new JSONObject();
        cause.put("type", "PHYSICAL_INTERACTION");
        JSONObject payload = new JSONObject();
        payload.put("action", action);
        payload.put("cause", cause);
        payload.put("createdAt", nowSec);
        payload.put("deviceId", deviceId);
        payload.put("replyToken", java.util.UUID.randomUUID().toString());
        payload.put("type", "event");
        payload.put("value", value != null ? value : new JSONObject());

        String payloadStr = payload.toString();
        String hmac = computeHmacBase64(payloadStr, appSecret);
        String envelope = "{\"header\":{\"payloadVersion\":2,\"signatureVersion\":1},"
            + "\"payload\":" + payloadStr + ","
            + "\"signature\":{\"HMAC\":\"" + hmac + "\"}}";

        sendFrame(0x1, envelope.getBytes(StandardCharsets.UTF_8));
        Log.i(TAG, "Sinric event sent: " + action + " -> " + deviceId);
    }

    private void connectionLoop() {
        int backoffMs = 3000;
        while (running) {
            try {
                connectAndRead();
                backoffMs = 3000;
            } catch (Exception e) {
                connected = false;
                if (!running) break;
                String msg = e.getMessage();
                lastStatus = "Retrying (" + (msg != null && msg.length() < 42 ? msg : "disconnected") + ")";
                Log.w(TAG, "Sinric WS error: " + msg);
                closeSocketQuietly();
                try {
                    Thread.sleep(backoffMs);
                } catch (InterruptedException ie) {
                    break;
                }
                backoffMs = Math.min(30000, backoffMs * 2);
            }
        }
        connected = false;
        closeSocketQuietly();
    }

    private void connectAndRead() throws Exception {
        List<String> ids = buildDeviceIdList();
        if (ids.isEmpty()) throw new IOException("No device IDs");

        StringBuilder idHeader = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            if (i > 0) idHeader.append(";");
            idHeader.append(ids.get(i));
        }

        lastStatus = "Connecting to Sinric Pro...";
        SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
        SSLSocket s = (SSLSocket) factory.createSocket();
        s.connect(new InetSocketAddress(HOST, PORT), 12000);
        s.setSoTimeout(75000);
        s.startHandshake();
        this.socket = s;

        BufferedInputStream in = new BufferedInputStream(s.getInputStream());
        this.out = s.getOutputStream();

        // RFC 6455 Opening Handshake with Sinric Pro headers
        byte[] keyBytes = new byte[16];
        rng.nextBytes(keyBytes);
        String wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP);

        String req = "GET / HTTP/1.1\r\n"
            + "Host: " + HOST + "\r\n"
            + "Upgrade: websocket\r\n"
            + "Connection: Upgrade\r\n"
            + "Sec-WebSocket-Key: " + wsKey + "\r\n"
            + "Sec-WebSocket-Version: 13\r\n"
            + "appkey: " + appKey + "\r\n"
            + "deviceids: " + idHeader + "\r\n"
            + "restoredevicestates: false\r\n"
            + "platform: AndroidTV\r\n"
            + "sdkversion: 3.1.0\r\n\r\n";

        synchronized (writeLock) {
            out.write(req.getBytes(StandardCharsets.UTF_8));
            out.flush();
        }

        String statusLine = readHttpLine(in);
        if (statusLine == null || !statusLine.contains("101")) {
            throw new IOException("Handshake rejected: " + (statusLine != null ? statusLine : "EOF"));
        }
        String line;
        while ((line = readHttpLine(in)) != null && !line.isEmpty()) {
            // drain headers
        }

        connected = true;
        lastStatus = "Connected (" + ids.size() + " device" + (ids.size() == 1 ? "" : "s") + ")";
        Log.i(TAG, "Connected to wss://" + HOST + " with " + ids.size() + " device(s)");

        startPingLoop(s);

        // Read WebSocket frames until closed
        while (running && !s.isClosed()) {
            int b1 = in.read();
            if (b1 == -1) throw new IOException("EOF");
            int b2 = in.read();
            if (b2 == -1) throw new IOException("EOF");

            int opcode = b1 & 0x0F;
            boolean masked = (b2 & 0x80) != 0;
            long len = b2 & 0x7F;
            if (len == 126) {
                int h = in.read();
                int l = in.read();
                if (h < 0 || l < 0) throw new IOException("EOF");
                len = ((h & 0xFF) << 8) | (l & 0xFF);
            } else if (len == 127) {
                len = 0;
                for (int i = 0; i < 8; i++) {
                    int x = in.read();
                    if (x < 0) throw new IOException("EOF");
                    len = (len << 8) | (x & 0xFFL);
                }
            }

            if (len > 1024 * 1024) throw new IOException("Frame too large");

            byte[] mask = new byte[4];
            if (masked) readFully(in, mask, 4);

            byte[] payload = new byte[(int) len];
            if (len > 0) readFully(in, payload, (int) len);
            if (masked) {
                for (int i = 0; i < payload.length; i++) {
                    payload[i] = (byte) (payload[i] ^ mask[i & 3]);
                }
            }

            if (opcode == 0x8) { // Close
                throw new IOException("Server closed");
            } else if (opcode == 0x9) { // Ping -> Pong
                sendFrame(0xA, payload);
            } else if (opcode == 0xA) { // Pong
                // keepalive ok
            } else if (opcode == 0x1) { // Text
                String text = new String(payload, StandardCharsets.UTF_8);
                handleMessage(text);
            }
        }
    }

    private void startPingLoop(final SSLSocket currentSocket) {
        if (pingThread != null) pingThread.interrupt();
        pingThread = new Thread(() -> {
            while (running && connected && socket == currentSocket && !currentSocket.isClosed()) {
                try {
                    Thread.sleep(30000);
                    if (running && connected && socket == currentSocket) {
                        sendFrame(0x9, new byte[0]);
                    }
                } catch (InterruptedException ie) {
                    break;
                } catch (Exception e) {
                    closeSocketQuietly();
                    break;
                }
            }
        }, "HomeOS-SinricPing");
        pingThread.setDaemon(true);
        pingThread.start();
    }

    private void handleMessage(String raw) {
        try {
            JSONObject root = new JSONObject(raw);
            // Sync clock offset if server sends initial timestamp packet
            if (root.has("timestamp") && !root.has("payload")) {
                long srv = root.optLong("timestamp", 0);
                if (srv > 1000000000L) {
                    serverTimeOffsetSec = srv - (System.currentTimeMillis() / 1000L);
                }
                return;
            }

            JSONObject payload = root.optJSONObject("payload");
            if (payload == null) return;
            if (!"request".equalsIgnoreCase(payload.optString("type"))) return;

            String action = payload.optString("action", "");
            String deviceId = payload.optString("deviceId", "");
            String replyToken = payload.optString("replyToken", "");
            String clientId = payload.optString("clientId", "alexa-skill");
            String instanceId = payload.optString("instanceId", "");
            long createdAtSec = payload.optLong("createdAt", 0L);
            if (!replyToken.isEmpty() && replyToken.equals(lastReplyToken)) {
                Log.i(TAG, "Ignoring duplicate Sinric replyToken=" + replyToken);
                return;
            }
            if (createdAtSec > 1000000000L) {
                long nowSrvSec = (System.currentTimeMillis() / 1000L) + serverTimeOffsetSec;
                if (Math.abs(nowSrvSec - createdAtSec) > 45L) {
                    Log.i(TAG, "Ignoring stale Sinric command (" + action + ", age=" + (nowSrvSec - createdAtSec) + "s)");
                    return;
                }
            }
            if (!replyToken.isEmpty()) lastReplyToken = replyToken;
            JSONObject value = payload.optJSONObject("value");
            if (value == null) value = new JSONObject();

            Log.i(TAG, "Sinric command: action=" + action + " clientId=" + clientId + " deviceId=" + deviceId + " value=" + value);

            if (handler != null) {
                switch (action) {
                    case "setPowerState": {
                        boolean on = "On".equalsIgnoreCase(value.optString("state", "On"));
                        handler.onPower(deviceId, on);
                        break;
                    }
                    case "setVolume": {
                        int vol = value.optInt("volume", 30);
                        handler.onSetVolume(deviceId, vol);
                        break;
                    }
                    case "adjustVolume": {
                        int delta = value.optInt("volume", 5);
                        handler.onAdjustVolume(deviceId, delta);
                        break;
                    }
                    case "setMute": {
                        boolean mute = value.optBoolean("mute", true);
                        handler.onSetMute(deviceId, mute);
                        break;
                    }
                    case "mediaControl": {
                        String ctrl = value.optString("control", "Play");
                        handler.onMediaControl(deviceId, ctrl);
                        break;
                    }
                    case "selectInput": {
                        String inp = value.optString("input", "");
                        handler.onSelectInput(deviceId, inp);
                        break;
                    }
                    case "changeChannel": {
                        JSONObject ch = value.optJSONObject("channel");
                        String num = ch != null ? ch.optString("number", "") : value.optString("channelNumber", "");
                        String name = ch != null ? ch.optString("name", "") : value.optString("channelName", "");
                        String target = !num.isEmpty() ? ("ch:" + num) : name;
                        if (!target.isEmpty()) handler.onSelectInput(deviceId, target);
                        break;
                    }
                    default:
                        Log.i(TAG, "Unhandled Sinric action: " + action);
                        break;
                }
            }

            sendCommandResponse(clientId, deviceId, instanceId, action, replyToken, value, true);
        } catch (Exception e) {
            Log.e(TAG, "Failed to handle Sinric message: " + e.getMessage());
        }
    }

    private void sendCommandResponse(String clientId, String deviceId, String instanceId, String action, String replyToken, JSONObject value, boolean success) {
        try {
            long nowSec = (System.currentTimeMillis() / 1000L) + serverTimeOffsetSec;
            JSONObject payload = new JSONObject();
            payload.put("action", action);
            payload.put("clientId", (clientId != null && !clientId.isEmpty()) ? clientId : "alexa-skill");
            payload.put("createdAt", nowSec);
            payload.put("deviceId", deviceId);
            if (instanceId != null && !instanceId.isEmpty()) {
                payload.put("instanceId", instanceId);
            }
            payload.put("message", success ? "OK" : "Error");
            payload.put("replyToken", replyToken);
            payload.put("success", success);
            payload.put("type", "response");
            payload.put("value", value != null ? value : new JSONObject());

            String payloadStr = payload.toString();
            String hmac = computeHmacBase64(payloadStr, appSecret);

            // Build envelope keeping exact serialized payload string so HMAC matches byte-for-byte
            String envelope = "{\"header\":{\"payloadVersion\":2,\"signatureVersion\":1},"
                + "\"payload\":" + payloadStr + ","
                + "\"signature\":{\"HMAC\":\"" + hmac + "\"}}";

            sendFrame(0x1, envelope.getBytes(StandardCharsets.UTF_8));
            Log.i(TAG, "Sinric response sent for " + action + " -> clientId=" + clientId);
        } catch (Exception e) {
            Log.e(TAG, "Failed to send Sinric response: " + e.getMessage());
        }
    }

    private String computeHmacBase64(String data, String secret) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        return Base64.encodeToString(raw, Base64.NO_WRAP);
    }

    private void sendFrame(int opcode, byte[] data) throws IOException {
        OutputStream o = this.out;
        if (o == null) throw new IOException("Not connected");
        ByteArrayOutputStream frame = new ByteArrayOutputStream(data.length + 14);
        frame.write(0x80 | (opcode & 0x0F));
        int len = data.length;
        if (len <= 125) {
            frame.write(0x80 | len);
        } else if (len <= 65535) {
            frame.write(0x80 | 126);
            frame.write((len >> 8) & 0xFF);
            frame.write(len & 0xFF);
        } else {
            frame.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) {
                frame.write((int) ((len >>> (i * 8)) & 0xFF));
            }
        }
        byte[] mask = new byte[4];
        rng.nextBytes(mask);
        frame.write(mask);
        for (int i = 0; i < data.length; i++) {
            frame.write(data[i] ^ mask[i & 3]);
        }
        synchronized (writeLock) {
            o.write(frame.toByteArray());
            o.flush();
        }
    }

    private void readFully(InputStream in, byte[] buf, int len) throws IOException {
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) throw new IOException("EOF");
            off += n;
        }
    }

    private String readHttpLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') bos.write(b);
        }
        return (!any && bos.size() == 0) ? null : new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private void closeSocketQuietly() {
        SSLSocket s = this.socket;
        this.socket = null;
        this.out = null;
        if (s != null) {
            try { s.close(); } catch (Exception ignored) {}
        }
    }

    public static String normalizeInput(String input) {
        return input == null ? "" : input.trim().toLowerCase(Locale.US);
    }
}
