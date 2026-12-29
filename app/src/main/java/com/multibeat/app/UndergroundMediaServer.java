package com.multibeat.app;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class UndergroundMediaServer {
    public static final int CHUNK_BYTES = 64 * 1024;
    public static final long MAX_CACHE_BYTES = 150L * 1024 * 1024; // Strict 150 MB rolling cap

    private final Context ctx;
    private final File cacheDir;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final LinkedHashMap<Integer, File> chunkCache = new LinkedHashMap<>();
    private final AtomicLong currentCacheBytes = new AtomicLong(0);
    private volatile Uri currentUri = null;
    private volatile String currentName = "";
    private ServerSocket serverSocket;

    public interface ControlListener { void onControl(String cmd, long hostTargetMs, long posMs); }

    public UndergroundMediaServer(Context context) {
        this.ctx = context.getApplicationContext();
        this.cacheDir = new File(ctx.getCacheDir(), "mb_ring");
        wipeCache();
    }

    public synchronized void wipeCache() {
        chunkCache.clear();
        currentCacheBytes.set(0);
        if (!cacheDir.exists()) { cacheDir.mkdirs(); return; }
        File[] files = cacheDir.listFiles();
        if (files != null) for (File f : files) try { f.delete(); } catch (Exception ignored) {}
    }

    public synchronized void saveChunk(int index, byte[] data) throws IOException {
        if (!cacheDir.exists()) cacheDir.mkdirs();
        // Enforce strict 150 MB rolling cap by evicting oldest played/unplayed chunks
        while (currentCacheBytes.get() + data.length > MAX_CACHE_BYTES && !chunkCache.isEmpty()) {
            Iterator<Map.Entry<Integer, File>> it = chunkCache.entrySet().iterator();
            Map.Entry<Integer, File> oldest = it.next();
            long len = oldest.getValue().length();
            try { oldest.getValue().delete(); } catch (Exception ignored) {}
            currentCacheBytes.addAndGet(-len);
            it.remove();
        }
        File out = new File(cacheDir, "c_" + index + ".bin");
        try (FileOutputStream fos = new FileOutputStream(out)) { fos.write(data); }
        chunkCache.put(index, out);
        currentCacheBytes.addAndGet(data.length);
    }

    // RAM-like cleanup: immediately delete each chunk right after it finishes playing
    public synchronized void deletePlayedChunk(int index) {
        File f = chunkCache.remove(index);
        if (f != null && f.exists()) {
            long len = f.length();
            try { f.delete(); } catch (Exception ignored) {}
            currentCacheBytes.addAndGet(-len);
        }
    }

    public long getCacheUsedBytes() { return currentCacheBytes.get(); }

    public void setMediaUri(Uri uri, String displayName) {
        this.currentUri = uri;
        this.currentName = displayName == null ? "Track" : displayName;
    }

    public void startStreamerServer() {
        stop(); running.set(true);
        pool.submit(() -> {
            try {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(MultiPathSyncManager.PORT_TCP));
                while (running.get()) {
                    Socket s = serverSocket.accept();
                    pool.submit(() -> handleClient(s));
                }
            } catch (Exception ignored) {}
        });
    }

    private void handleClient(Socket s) {
        try (Socket sock = s;
             BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
             DataOutputStream out = new DataOutputStream(new BufferedOutputStream(sock.getOutputStream()))) {
            String req = in.readLine();
            if ("PROBE".equals(req)) { out.writeBytes("OK\n"); out.flush(); return; }
            Uri uri = currentUri;
            if (uri == null || req == null || !req.startsWith("GET")) { out.writeInt(0); out.flush(); return; }
            try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
                if (is == null) { out.writeInt(0); out.flush(); return; }
                byte[] buf = new byte[CHUNK_BYTES];
                int n, idx = 0;
                while (running.get() && (n = is.read(buf)) != -1) {
                    out.writeInt(n);
                    out.writeInt(idx++);
                    out.write(buf, 0, n);
                    out.flush();
                }
                out.writeInt(-1); out.flush(); // EOF marker
            }
        } catch (Exception ignored) {}
    }

    // Streamer broadcasts tight timeline commands over UDP (Port 45103)
    public void broadcastControl(String cmd, long hostTargetMs, long posMs, String subnetBroadcastIp) {
        pool.submit(() -> {
            try (DatagramSocket ds = new DatagramSocket()) {
                ds.setBroadcast(true); ds.setTrafficClass(0xB8);
                byte[] msg = (cmd + "|" + hostTargetMs + "|" + posMs).getBytes(StandardCharsets.UTF_8);
                ds.send(new DatagramPacket(msg, msg.length, InetAddress.getByName("255.255.255.255"), MultiPathSyncManager.PORT_CTRL));
                if (subnetBroadcastIp != null && !subnetBroadcastIp.isEmpty()) {
                    ds.send(new DatagramPacket(msg, msg.length, InetAddress.getByName(subnetBroadcastIp), MultiPathSyncManager.PORT_CTRL));
                }
            } catch (Exception ignored) {}
        });
    }

    public void startControlListener(ControlListener listener) {
        pool.submit(() -> {
            try (DatagramSocket ds = new DatagramSocket(null)) {
                ds.setReuseAddress(true);
                ds.bind(new InetSocketAddress(MultiPathSyncManager.PORT_CTRL));
                ds.setSoTimeout(2000);
                byte[] buf = new byte[256];
                while (running.get()) {
                    try {
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        ds.receive(p);
                        String[] k = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).split("\\|");
                        if (k.length >= 3) {
                            listener.onControl(k[0], Long.parseLong(k[1]), Long.parseLong(k[2]));
                        }
                    } catch (SocketTimeoutException ignored) {}
                }
            } catch (Exception ignored) {}
        });
    }

    public void stop() {
        running.set(false);
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) {}
        serverSocket = null;
        wipeCache();
    }
}
