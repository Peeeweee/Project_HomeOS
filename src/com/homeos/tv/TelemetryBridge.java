package com.homeos.tv;

import android.app.ActivityManager;
import android.content.Context;
import android.net.TrafficStats;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Real-time Android TV hardware telemetry, Cloudflare Download Speed Test,
 * Private DNS status check, and Local Wi-Fi File Dropzone manager.
 */
public class TelemetryBridge {
    public interface JsonCallback {
        void onResult(String json);
    }

    private final Context context;
    private final File dropDir;

    private long lastRxBytes = -1;
    private long lastTxBytes = -1;
    private long lastTrafficMs = 0;

    public TelemetryBridge(Context context) {
        this.context = context.getApplicationContext();
        File ext = this.context.getExternalFilesDir("Dropzone");
        this.dropDir = ext != null ? ext : new File(this.context.getFilesDir(), "Dropzone");
        if (!this.dropDir.exists()) this.dropDir.mkdirs();
    }

    public String getPrivateDnsStatus() {
        try {
            String mode = Settings.Global.getString(context.getContentResolver(), "private_dns_mode");
            String host = Settings.Global.getString(context.getContentResolver(), "private_dns_specifier");
            if ("hostname".equals(mode) && host != null && !host.isEmpty()) {
                return host;
            }
            if ("opportunistic".equals(mode)) return "Auto";
            return "Off";
        } catch (Exception e) {
            return "Unknown";
        }
    }

    private long readLongFile(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            String line = br.readLine();
            if (line != null) return Long.parseLong(line.trim());
        } catch (Exception ignored) {}
        return -1;
    }

    public String getTelemetrySampleJson() {
        JSONObject obj = new JSONObject();
        try {
            // 1. RAM usage
            long freeRam = 0, totalRam = 2048;
            ActivityManager am = (ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                freeRam = mi.availMem / (1024L * 1024L);
                totalRam = Math.max(1, mi.totalMem / (1024L * 1024L));
            }
            int ramPct = (int) Math.min(100, Math.max(0, Math.round(((totalRam - freeRam) * 100.0) / totalRam)));

            // 2. CPU frequency (kHz -> MHz) & percentage of max clock
            long curKhz = readLongFile("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq");
            long maxKhz = readLongFile("/sys/devices/system/cpu/cpu0/cpufreq/scaling_max_freq");
            int cpuMhz = curKhz > 0 ? (int) (curKhz / 1000L) : 0;
            int maxMhz = maxKhz > 0 ? (int) (maxKhz / 1000L) : 1500;
            int cpuPct = curKhz > 0 ? (int) Math.min(100, Math.max(5, Math.round((curKhz * 100.0) / Math.max(1, maxKhz)))) : 0;

            // 3. Real-time Network Rx/Tx throughput via TrafficStats
            long now = System.currentTimeMillis();
            long rx = TrafficStats.getTotalRxBytes();
            long tx = TrafficStats.getTotalTxBytes();
            double rxKbps = 0.0;
            double txKbps = 0.0;
            if (lastTrafficMs > 0 && now > lastTrafficMs && rx >= lastRxBytes && tx >= lastTxBytes) {
                double dtSec = (now - lastTrafficMs) / 1000.0;
                rxKbps = ((rx - lastRxBytes) / 1024.0) / dtSec;
                txKbps = ((tx - lastTxBytes) / 1024.0) / dtSec;
            }
            lastRxBytes = rx;
            lastTxBytes = tx;
            lastTrafficMs = now;

            obj.put("ramPct", ramPct);
            obj.put("freeRamMb", freeRam);
            obj.put("totalRamMb", totalRam);
            obj.put("cpuMhz", cpuMhz);
            obj.put("cpuMaxMhz", maxMhz);
            obj.put("cpuPct", cpuPct);
            obj.put("cores", Runtime.getRuntime().availableProcessors());
            obj.put("rxKbps", Math.round(rxKbps * 10.0) / 10.0);
            obj.put("txKbps", Math.round(txKbps * 10.0) / 10.0);
            obj.put("privateDns", getPrivateDnsStatus());
        } catch (Exception ignored) {}
        return obj.toString();
    }

    public void runDownloadSpeedTestAsync(JsonCallback cb) {
        new Thread(() -> {
            JSONObject res = new JSONObject();
            HttpURLConnection conn = null;
            try {
                URL url = new URL("https://speed.cloudflare.com/__down?bytes=5000000");
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(8000);
                conn.setUseCaches(false);
                conn.setRequestProperty("User-Agent", "HomeOS-TV/3.0");

                long startNs = System.nanoTime();
                long totalBytes = 0;
                byte[] buf = new byte[16384];
                try (InputStream is = conn.getInputStream()) {
                    int n;
                    while ((n = is.read(buf)) > 0) {
                        totalBytes += n;
                        if ((System.nanoTime() - startNs) > 7_000_000_000L) break;
                    }
                }
                double sec = Math.max(0.05, (System.nanoTime() - startNs) / 1_000_000_000.0);
                double mbps = (totalBytes * 8.0) / (sec * 1_000_000.0);
                res.put("ok", true);
                res.put("mbps", Math.round(mbps * 10.0) / 10.0);
                res.put("bytes", totalBytes);
                res.put("seconds", Math.round(sec * 10.0) / 10.0);
            } catch (Exception e) {
                try {
                    res.put("ok", false);
                    res.put("mbps", 0);
                    res.put("error", "Speed test unreachable");
                } catch (Exception ignored) {}
            } finally {
                if (conn != null) conn.disconnect();
            }
            if (cb != null) cb.onResult(res.toString());
        }, "HomeOS-SpeedTest").start();
    }

    // --- LOCAL WI-FI FILE DROPZONE ---

    public synchronized String sanitizeFileName(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "file_" + System.currentTimeMillis();
        String base = raw.replace("\\", "/");
        int slash = base.lastIndexOf('/');
        if (slash >= 0) base = base.substring(slash + 1);
        base = base.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (base.length() > 72) base = base.substring(base.length() - 72);
        return base.isEmpty() ? ("file_" + System.currentTimeMillis()) : base;
    }

    public synchronized boolean saveDroppedStream(String rawName, InputStream in, long contentLength) {
        if (contentLength <= 0 || contentLength > 80L * 1024L * 1024L) return false;
        String safeName = sanitizeFileName(rawName);
        File target = new File(dropDir, safeName);
        try (FileOutputStream fos = new FileOutputStream(target)) {
            byte[] buf = new byte[16384];
            long remaining = contentLength;
            while (remaining > 0) {
                int toRead = (int) Math.min(buf.length, remaining);
                int n = in.read(buf, 0, toRead);
                if (n <= 0) break;
                fos.write(buf, 0, n);
                remaining -= n;
            }
            fos.flush();
            return target.length() > 0;
        } catch (Exception e) {
            target.delete();
            return false;
        }
    }

    public synchronized String listDroppedFilesJson() {
        JSONArray arr = new JSONArray();
        File[] files = dropDir.listFiles();
        if (files != null && files.length > 0) {
            Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
            for (File f : files) {
                if (!f.isFile()) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("name", f.getName());
                    o.put("sizeKb", Math.max(1, f.length() / 1024L));
                    o.put("ts", f.lastModified());
                    o.put("path", f.getAbsolutePath());
                    arr.put(o);
                } catch (Exception ignored) {}
            }
        }
        return arr.toString();
    }

    public synchronized boolean deleteDroppedFile(String name) {
        String safe = sanitizeFileName(name);
        File f = new File(dropDir, safe);
        return f.exists() && f.isFile() && f.delete();
    }
}
