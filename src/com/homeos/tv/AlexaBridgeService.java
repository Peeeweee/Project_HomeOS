package com.homeos.tv;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Zero-cloud Local Amazon Alexa Echo Dot Bridge (Philips Hue / UPnP SSDP emulator).
 * Echo Dot discovers these virtual smart-home devices directly over local Wi-Fi:
 *  1: TV Volume (brightness 0-254 maps to 0-100% TV speaker volume)
 *  2: Netflix   3: YouTube   4: Brave   5: Spotify
 *  6: Ambient Wall   7: Movie Night   8: Bedtime
 */
public class AlexaBridgeService {
    private static final String TAG = "HomeOS-Alexa";
    public static final int HTTP_PORT = 3851;
    private static final String SSDP_ADDR = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String BRIDGE_UUID = "2f402f80-da50-11e1-9b23-001788255ac1";

    public interface AlexaHandler {
        void onAlexaCommand(int deviceId, boolean on, int brightnessPct);
    }

    private final Context context;
    private final AlexaHandler handler;
    private final Map<Integer, String> devices = new LinkedHashMap<>();

    private volatile boolean running = false;
    private MulticastSocket ssdpSocket;
    private ServerSocket httpServer;
    private WifiManager.MulticastLock multicastLock;
    private ExecutorService pool;

    public AlexaBridgeService(Context context, AlexaHandler handler) {
        this.context = context.getApplicationContext();
        this.handler = handler;
        devices.put(1, "TV Volume");
        devices.put(2, "Netflix");
        devices.put(3, "YouTube");
        devices.put(4, "Brave");
        devices.put(5, "Spotify");
        devices.put(6, "Ambient Wall");
        devices.put(7, "Movie Night");
        devices.put(8, "Bedtime");
    }

    public int getDeviceCount() {
        return devices.size();
    }

    public boolean isRunning() {
        return running;
    }

    public void start() {
        if (running) return;
        running = true;
        pool = Executors.newFixedThreadPool(4);

        try {
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("HomeOS-AlexaSSDP");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {}

        // 1. SSDP Discovery Thread
        Thread ssdpThread = new Thread(this::runSsdpLoop, "HomeOS-AlexaSSDP");
        ssdpThread.setDaemon(true);
        ssdpThread.start();

        // 2. Hue Local HTTP API Thread
        Thread httpThread = new Thread(this::runHttpLoop, "HomeOS-AlexaHTTP");
        httpThread.setDaemon(true);
        httpThread.start();
    }

    public void stop() {
        running = false;
        try { if (ssdpSocket != null) ssdpSocket.close(); } catch (Exception ignored) {}
        try { if (httpServer != null) httpServer.close(); } catch (Exception ignored) {}
        try { if (multicastLock != null && multicastLock.isHeld()) multicastLock.release(); } catch (Exception ignored) {}
        if (pool != null) pool.shutdownNow();
    }

    private void runSsdpLoop() {
        try {
            ssdpSocket = new MulticastSocket(null);
            ssdpSocket.setReuseAddress(true);
            ssdpSocket.bind(new InetSocketAddress(SSDP_PORT));
            ssdpSocket.joinGroup(InetAddress.getByName(SSDP_ADDR));
            Log.i(TAG, "SSDP listening on " + SSDP_ADDR + ":" + SSDP_PORT + " -> HTTP :" + HTTP_PORT);

            byte[] buf = new byte[2048];
            while (running) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                ssdpSocket.receive(pkt);
                String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                String lower = msg.toLowerCase(Locale.US);
                if (lower.contains("m-search") && (lower.contains("ssdp:all") || lower.contains("upnp:rootdevice") || lower.contains("basic:1") || lower.contains("hue"))) {
                    String ip = HomeServer.getLocalIpAddress();
                    if (ip == null || ip.isEmpty()) continue;
                    String sender = pkt.getAddress().getHostAddress() + ":" + pkt.getPort();
                    Log.i(TAG, "SSDP M-SEARCH from " + sender + " -> replying with http://" + ip + ":" + HTTP_PORT + "/description.xml");
                    String[][] stUsnPairs = new String[][] {
                        { "upnp:rootdevice", "uuid:" + BRIDGE_UUID + "::upnp:rootdevice" },
                        { "uuid:" + BRIDGE_UUID, "uuid:" + BRIDGE_UUID },
                        { "urn:schemas-upnp-org:device:basic:1", "uuid:" + BRIDGE_UUID }
                    };
                    for (String[] pair : stUsnPairs) {
                        String resp = "HTTP/1.1 200 OK\r\n"
                            + "EXT:\r\n"
                            + "CACHE-CONTROL: max-age=100\r\n"
                            + "LOCATION: http://" + ip + ":" + HTTP_PORT + "/description.xml\r\n"
                            + "SERVER: FreeRTOS/6.0.5, UPnP/1.0, IpBridge/1.17.0\r\n"
                            + "hue-bridgeid: 001788FFFE255AC1\r\n"
                            + "ST: " + pair[0] + "\r\n"
                            + "USN: " + pair[1] + "\r\n\r\n";
                        byte[] rBytes = resp.getBytes(StandardCharsets.UTF_8);
                        DatagramPacket reply = new DatagramPacket(rBytes, rBytes.length, pkt.getAddress(), pkt.getPort());
                        ssdpSocket.send(reply);
                    }
                }
            }
        } catch (Exception e) {
            if (running) Log.e(TAG, "SSDP loop error: " + e.getMessage(), e);
        }
    }

    private void runHttpLoop() {
        try {
            httpServer = new ServerSocket();
            httpServer.setReuseAddress(true);
            httpServer.bind(new InetSocketAddress(HTTP_PORT));
            Log.i(TAG, "Hue HTTP bridge listening on :" + HTTP_PORT);
            while (running) {
                Socket client = httpServer.accept();
                pool.execute(() -> handleHttp(client));
            }
        } catch (Exception e) {
            if (running) Log.e(TAG, "HTTP loop error: " + e.getMessage(), e);
        }
    }

    private void handleHttp(Socket socket) {
        try {
            socket.setSoTimeout(4000);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();

            String reqLine = readLine(in);
            if (reqLine == null || reqLine.isEmpty()) { socket.close(); return; }
            String[] parts = reqLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String path = parts.length > 1 ? parts[1] : "/";
            String remoteIp = socket.getInetAddress() != null ? socket.getInetAddress().getHostAddress() : "?";
            Log.i(TAG, "HTTP " + method + " " + path + " from " + remoteIp);

            int contentLen = 0;
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("content-length:")) {
                    try { contentLen = Integer.parseInt(line.substring(15).trim()); } catch (Exception ignored) {}
                }
            }

            String body = "";
            if (contentLen > 0 && contentLen < 16384) {
                byte[] b = new byte[contentLen];
                int r = 0;
                while (r < contentLen) {
                    int n = in.read(b, r, contentLen - r);
                    if (n <= 0) break;
                    r += n;
                }
                body = new String(b, 0, r, StandardCharsets.UTF_8);
            }

            if ("/description.xml".equals(path)) {
                String ip = HomeServer.getLocalIpAddress();
                String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\" ?>\n"
                    + "<root xmlns=\"urn:schemas-upnp-org:device-1-0\">\n"
                    + "<specVersion><major>1</major><minor>0</minor></specVersion>\n"
                    + "<URLBase>http://" + ip + ":" + HTTP_PORT + "/</URLBase>\n"
                    + "<device>\n"
                    + "<deviceType>urn:schemas-upnp-org:device:Basic:1</deviceType>\n"
                    + "<friendlyName>Philips hue (" + ip + ")</friendlyName>\n"
                    + "<manufacturer>Royal Philips Electronics</manufacturer>\n"
                    + "<manufacturerURL>http://www.philips.com</manufacturerURL>\n"
                    + "<modelDescription>Philips hue Personal Wireless Lighting</modelDescription>\n"
                    + "<modelName>Philips hue bridge 2012</modelName>\n"
                    + "<modelNumber>929000226503</modelNumber>\n"
                    + "<modelURL>http://www.meethue.com</modelURL>\n"
                    + "<serialNumber>001788255ac1</serialNumber>\n"
                    + "<UDN>uuid:" + BRIDGE_UUID + "</UDN>\n"
                    + "<presentationURL>index.html</presentationURL>\n"
                    + "</device>\n</root>";
                send(out, "text/xml; charset=utf-8", xml);
                socket.close();
                return;
            }

            if ("POST".equalsIgnoreCase(method) && (path.equals("/api") || path.equals("/api/"))) {
                send(out, "application/json", "[{\"success\":{\"username\":\"homeos-alexa-user\"}}]");
                socket.close();
                return;
            }

            // GET /api/<user>/lights or /api/<user>
            if ("GET".equalsIgnoreCase(method) && path.startsWith("/api/")) {
                if (path.matches("/api/[^/]+/lights/\\d+/?")) {
                    int id = parseLightId(path);
                    send(out, "application/json", buildSingleLightJson(id).toString());
                } else if (path.contains("/lights")) {
                    send(out, "application/json", buildAllLightsJson().toString());
                } else {
                    JSONObject root = new JSONObject();
                    root.put("lights", buildAllLightsJson());
                    send(out, "application/json", root.toString());
                }
                socket.close();
                return;
            }

            // PUT /api/<user>/lights/<id>/state
            if ("PUT".equalsIgnoreCase(method) && path.contains("/lights/") && path.endsWith("/state")) {
                int id = parseLightId(path);
                JSONObject st = body.isEmpty() ? new JSONObject() : new JSONObject(body);
                boolean on = st.optBoolean("on", true);
                int bri = st.has("bri") ? st.optInt("bri", 128) : -1;
                int pct = bri >= 0 ? Math.min(100, Math.max(0, Math.round((bri * 100f) / 254f))) : -1;

                if (handler != null && devices.containsKey(id)) {
                    handler.onAlexaCommand(id, on, pct);
                }

                String resp = "[{\"success\":{\"/lights/" + id + "/state/on\":" + on + "}}"
                    + (bri >= 0 ? ",{\"success\":{\"/lights/" + id + "/state/bri\":" + bri + "}}" : "") + "]";
                send(out, "application/json", resp);
                socket.close();
                return;
            }

            send(out, "application/json", "{}");
            socket.close();
        } catch (Exception e) {
            try { socket.close(); } catch (Exception ignored) {}
        }
    }

    private int parseLightId(String path) {
        try {
            String[] segs = path.split("/");
            for (int i = 0; i < segs.length; i++) {
                if ("lights".equals(segs[i]) && i + 1 < segs.length) {
                    return Integer.parseInt(segs[i + 1]);
                }
            }
        } catch (Exception ignored) {}
        return 1;
    }

    private JSONObject buildAllLightsJson() {
        JSONObject all = new JSONObject();
        for (Integer id : devices.keySet()) {
            try { all.put(String.valueOf(id), buildSingleLightJson(id)); } catch (Exception ignored) {}
        }
        return all;
    }

    private JSONObject buildSingleLightJson(int id) {
        JSONObject o = new JSONObject();
        try {
            JSONObject state = new JSONObject();
            state.put("on", false);
            state.put("bri", 100);
            state.put("alert", "none");
            state.put("mode", "homeautomation");
            state.put("reachable", true);
            o.put("state", state);
            o.put("type", "Dimmable light");
            o.put("name", devices.getOrDefault(id, "TV Device " + id));
            o.put("modelid", "LWB010");
            o.put("manufacturername", "Philips");
            o.put("uniqueid", "00:17:88:01:00:bd:c7:b" + id + "-0b");
            o.put("swversion", "5.105.0.21169");
        } catch (Exception ignored) {}
        return o;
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
        return (!any && bos.size() == 0) ? null : new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private void send(OutputStream out, String type, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String h = "HTTP/1.1 200 OK\r\n"
            + "Content-Type: " + type + "\r\n"
            + "Content-Length: " + bytes.length + "\r\n"
            + "Connection: close\r\n\r\n";
        out.write(h.getBytes(StandardCharsets.UTF_8));
        out.write(bytes);
        out.flush();
    }
}
