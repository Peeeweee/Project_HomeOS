package com.homeos.tv;

import android.content.Context;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.FileReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Native Android TV network diagnostics:
 * 1. Live Wi-Fi signal strength (dBm), band (2.4/5 GHz), and link speed (Mbps)
 * 2. Real TCP round-trip ping to Google DNS (8.8.8.8), Cloudflare (1.1.1.1), and Router
 * 3. Parallel 32-thread LAN subnet scanner (x.x.x.1 - x.x.x.254)
 */
public class NetworkScanner {
    public interface JsonCallback {
        void onResult(String json);
    }

    private final Context context;
    private final HomeStore store;
    private final AtomicBoolean scanning = new AtomicBoolean(false);
    private volatile String lastScanJson = "{\"subnet\":\"\",\"count\":0,\"devices\":[]}";

    public NetworkScanner(Context context, HomeStore store) {
        this.context = context.getApplicationContext();
        this.store = store;
    }

    public String getLastScanJson() {
        return lastScanJson;
    }

    public JSONObject getWifiStatusObject() {
        JSONObject obj = new JSONObject();
        try {
            String ip = HomeServer.getLocalIpAddress();
            obj.put("ip", ip);
            WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                WifiInfo info = wm.getConnectionInfo();
                if (info != null) {
                    int rssi = info.getRssi();
                    int speed = info.getLinkSpeed();
                    int freq = info.getFrequency();
                    obj.put("rssi", rssi);
                    obj.put("linkSpeedMbps", speed);
                    obj.put("band", freq >= 4900 ? "5 GHz" : (freq >= 2400 ? "2.4 GHz" : "LAN"));
                    obj.put("quality", rssiToQuality(rssi));
                    return obj;
                }
            }
            obj.put("rssi", 0);
            obj.put("linkSpeedMbps", 0);
            obj.put("band", "Wi-Fi");
            obj.put("quality", "Connected");
        } catch (Exception ignored) {}
        return obj;
    }

    private String rssiToQuality(int rssi) {
        if (rssi == 0 || rssi <= -127) return "Ethernet";
        if (rssi >= -55) return "Excellent";
        if (rssi >= -67) return "Good";
        if (rssi >= -77) return "Fair";
        return "Weak";
    }

    private long tcpPingMs(String host, int port, int timeoutMs) {
        long start = System.nanoTime();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            return Math.max(1, (System.nanoTime() - start) / 1_000_000L);
        } catch (Exception e) {
            return -1;
        }
    }

    private long reachablePingMs(String host, int timeoutMs) {
        long start = System.nanoTime();
        try {
            if (InetAddress.getByName(host).isReachable(timeoutMs)) {
                return Math.max(1, (System.nanoTime() - start) / 1_000_000L);
            }
        } catch (Exception ignored) {}
        return tcpPingMs(host, 80, timeoutMs);
    }

    public void runPingTestAsync(JsonCallback cb) {
        new Thread(() -> {
            JSONObject res = new JSONObject();
            try {
                String myIp = HomeServer.getLocalIpAddress();
                String gateway = "";
                if (myIp != null && myIp.lastIndexOf('.') > 0) {
                    gateway = myIp.substring(0, myIp.lastIndexOf('.') + 1) + "1";
                }
                long googleMs = tcpPingMs("8.8.8.8", 53, 2000);
                long cfMs = tcpPingMs("1.1.1.1", 53, 2000);
                long gwMs = gateway.isEmpty() ? -1 : reachablePingMs(gateway, 1200);

                res.put("googleMs", googleMs);
                res.put("cloudflareMs", cfMs);
                res.put("gatewayMs", gwMs);
                res.put("gatewayIp", gateway);
                res.put("ts", System.currentTimeMillis());
            } catch (Exception ignored) {}
            if (cb != null) cb.onResult(res.toString());
        }, "HomeOS-Ping").start();
    }

    public void scanLanAsync(JsonCallback cb) {
        if (!scanning.compareAndSet(false, true)) return;
        new Thread(() -> {
            JSONObject out = new JSONObject();
            try {
                String myIp = HomeServer.getLocalIpAddress();
                if (myIp == null || myIp.lastIndexOf('.') < 0) {
                    out.put("subnet", "");
                    out.put("devices", new JSONArray());
                    if (cb != null) cb.onResult(out.toString());
                    return;
                }

                final String prefix = myIp.substring(0, myIp.lastIndexOf('.') + 1);
                final Map<String, Long> found = new ConcurrentHashMap<>();
                found.put(myIp, 0L);

                ExecutorService pool = Executors.newFixedThreadPool(32);
                for (int i = 1; i <= 254; i++) {
                    final String target = prefix + i;
                    if (target.equals(myIp)) continue;
                    pool.execute(() -> {
                        try {
                            long t0 = System.nanoTime();
                            InetAddress addr = InetAddress.getByName(target);
                            if (addr.isReachable(280)) {
                                long ms = Math.max(1, (System.nanoTime() - t0) / 1_000_000L);
                                found.put(target, ms);
                            }
                        } catch (Exception ignored) {}
                    });
                }
                pool.shutdown();
                pool.awaitTermination(8, TimeUnit.SECONDS);

                // Merge any extra entries present in /proc/net/arp
                Map<String, String> arpMacs = readArpTable(prefix);
                for (String arpIp : arpMacs.keySet()) {
                    if (!found.containsKey(arpIp)) {
                        found.put(arpIp, -1L);
                    }
                }

                List<String> ips = new ArrayList<>(found.keySet());
                Collections.sort(ips, Comparator.comparingInt(ip -> {
                    try {
                        return Integer.parseInt(ip.substring(ip.lastIndexOf('.') + 1));
                    } catch (Exception e) {
                        return 999;
                    }
                }));

                JSONObject customNames = store != null ? store.getDeviceNamesObject() : new JSONObject();
                JSONArray arr = new JSONArray();
                for (String ip : ips) {
                    JSONObject dev = new JSONObject();
                    dev.put("ip", ip);
                    dev.put("ms", found.get(ip));
                    String mac = arpMacs.getOrDefault(ip, "");
                    dev.put("mac", mac);

                    String custom = customNames.optString(ip, "");
                    String label;
                    boolean unknown = false;
                    if (!custom.isEmpty()) {
                        label = custom;
                    } else if (ip.equals(myIp)) {
                        label = "This TV (TCL Smart TV Pro)";
                    } else if (ip.equals(prefix + "1")) {
                        label = "Home Router / Gateway";
                    } else {
                        String host = resolveShortName(ip);
                        if (!host.isEmpty() && !host.equals(ip)) {
                            label = host;
                        } else {
                            label = "Unknown Device";
                            unknown = true;
                        }
                    }
                    dev.put("label", label);
                    dev.put("custom", !custom.isEmpty());
                    dev.put("unknown", unknown);
                    dev.put("isSelf", ip.equals(myIp));
                    arr.put(dev);
                }

                out.put("subnet", prefix + "0/24");
                out.put("count", arr.length());
                out.put("devices", arr);
                out.put("ts", System.currentTimeMillis());
                lastScanJson = out.toString();
            } catch (Exception ignored) {
            } finally {
                scanning.set(false);
            }
            if (cb != null) cb.onResult(out.toString());
        }, "HomeOS-LanScan").start();
    }

    private String resolveShortName(String ip) {
        try {
            String host = InetAddress.getByName(ip).getHostName();
            if (host == null || host.equals(ip)) return "";
            int dot = host.indexOf('.');
            return dot > 0 ? host.substring(0, dot) : host;
        } catch (Exception e) {
            return "";
        }
    }

    private Map<String, String> readArpTable(String prefix) {
        Map<String, String> map = new HashMap<>();
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/net/arp"))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith(prefix)) continue;
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 4 && !"00:00:00:00:00:00".equals(parts[3])) {
                    map.put(parts[0], parts[3].toUpperCase());
                }
            }
        } catch (Exception ignored) {}
        return map;
    }
}
