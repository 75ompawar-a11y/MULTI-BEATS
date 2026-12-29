package com.multibeat.app;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class MultiPathSyncManager {
    public static final int PORT_BCAST = 45101;
    public static final int PORT_MCAST = 45102;
    public static final int PORT_CTRL  = 45103;
    public static final int PORT_TCP   = 45105;
    public static final String MCAST_GROUP = "239.255.77.77";

    private final Context ctx;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicInteger healthMask = new AtomicInteger(0);
    private final AtomicReference<String> activeHostIp = new AtomicReference<>("");
    private final AtomicLong lastHostSeenMs = new AtomicLong(0);
    private final ArrayDeque<long[]> rttWindow = new ArrayDeque<>(); // [rtt, offset]
    private volatile long bestOffsetMs = 0, bestRttMs = 9999;
    private volatile String role = "none";

    private WifiManager.WifiLock wifiLock;
    private WifiManager.MulticastLock mcastLock;
    private PowerManager.WakeLock wakeLock;

    public MultiPathSyncManager(Context context) { this.ctx = context.getApplicationContext(); }

    public synchronized void acquireLocks() {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                int mode = Build.VERSION.SDK_INT >= 29
                        ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
                if (wifiLock == null) wifiLock = wm.createWifiLock(mode, "MB::WifiLL");
                if (!wifiLock.isHeld()) wifiLock.acquire();
                if (mcastLock == null) mcastLock = wm.createMulticastLock("MB::Mcast");
                mcastLock.setReferenceCounted(false);
                if (!mcastLock.isHeld()) mcastLock.acquire();
            }
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                if (wakeLock == null) wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MB::Wake");
                if (!wakeLock.isHeld()) wakeLock.acquire(4 * 60 * 60 * 1000L);
            }
            setBit(8, true); // L9 Locks active
        } catch (Exception ignored) {}
    }

    public synchronized void releaseLocks() {
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
        try { if (mcastLock != null && mcastLock.isHeld()) mcastLock.release(); } catch (Exception ignored) {}
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        setBit(8, false);
    }

    private void setBit(int idx, boolean up) {
        healthMask.updateAndGet(m -> up ? (m | (1 << idx)) : (m & ~(1 << idx)));
    }

    // Logical-OR health: 1+0+1+0 = 1, 0+0+0+0 = 0
    public boolean isHealthy() { return healthMask.get() != 0; }
    public int getHealthMask() { return healthMask.get(); }
    public String getActiveHostIp() { return activeHostIp.get(); }
    public long getBestOffsetMs() { return bestOffsetMs; }
    public long getBestRttMs() { return bestRttMs; }

    public void recordRttSample(long t1, long t2, long t3, long t4) {
        long rtt = Math.max(0, (t4 - t1) - (t3 - t2));
        long offset = ((t2 - t1) + (t3 - t4)) / 2;
        synchronized (rttWindow) {
            rttWindow.addLast(new long[]{rtt, offset});
            while (rttWindow.size() > 10) rttWindow.removeFirst();
            long minR = Long.MAX_VALUE, pickO = offset;
            for (long[] s : rttWindow) if (s[0] < minR) { minR = s[0]; pickO = s[1]; }
            bestRttMs = minR; bestOffsetMs = pickO;
            setBit(7, true); // L8 Best-RTT synced
        }
    }

    public static String findLocalHotspotIp() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface nif = ifs.nextElement();
                String nm = nif.getName().toLowerCase(Locale.US);
                if (!nif.isUp() || nif.isLoopback()) continue;
                if (nm.contains("ap") || nm.contains("swlan") || nm.contains("rndis") || nm.contains("wlan")) {
                    Enumeration<InetAddress> addrs = nif.getInetAddresses();
                    while (addrs.hasMoreElements()) {
                        InetAddress a = addrs.nextElement();
                        if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                            String ip = a.getHostAddress();
                            if (ip != null && (ip.startsWith("192.168.") || ip.startsWith("172.") || ip.startsWith("10."))) return ip;
                        }
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    public static String findSubnetGatewayIp(String myIp) {
        if (myIp == null || myIp.isEmpty()) return "192.168.43.1";
        int last = myIp.lastIndexOf('.');
        return last > 0 ? myIp.substring(0, last + 1) + "1" : "192.168.43.1";
    }

    public void startStreamerBeacons() {
        stop(); running.set(true); role = "streamer"; acquireLocks();
        pool.submit(this::runBroadcastBeacon); // L3
        pool.submit(this::runMulticastBeacon); // L4
        pool.submit(this::runWatchdog);        // L10
    }

    public void startReceiverDiscovery() {
        stop(); running.set(true); role = "receiver"; acquireLocks();
        pool.submit(this::runBroadcastListener); // L3
        pool.submit(this::runMulticastListener); // L4
        pool.submit(this::runTcpGatewayProbe);   // L5
        pool.submit(this::runWatchdog);          // L10
    }

    private void runBroadcastBeacon() {
        try (DatagramSocket ds = new DatagramSocket()) {
            ds.setBroadcast(true); ds.setTrafficClass(0xB8);
            while (running.get()) {
                String ip = findLocalHotspotIp();
                if (!ip.isEmpty()) {
                    setBit(1, true); activeHostIp.set(ip);
                    byte[] msg = ("MB_HOST|" + ip + "|" + PORT_TCP + "|" + SystemClock.elapsedRealtime()).getBytes(StandardCharsets.UTF_8);
                    try { ds.send(new DatagramPacket(msg, msg.length, InetAddress.getByName("255.255.255.255"), PORT_BCAST)); setBit(2, true); } catch (Exception ignored) { setBit(2, false); }
                    int dot = ip.lastIndexOf('.');
                    if (dot > 0) try { ds.send(new DatagramPacket(msg, msg.length, InetAddress.getByName(ip.substring(0, dot + 1) + "255"), PORT_BCAST)); } catch (Exception ignored) {}
                }
                Thread.sleep(700);
            }
        } catch (Exception ignored) { setBit(2, false); }
    }

    private void runMulticastBeacon() {
        try (MulticastSocket ms = new MulticastSocket()) {
            InetAddress grp = InetAddress.getByName(MCAST_GROUP); ms.setTimeToLive(2);
            while (running.get()) {
                String ip = findLocalHotspotIp();
                if (!ip.isEmpty()) {
                    byte[] msg = ("MB_MHOST|" + ip + "|" + PORT_TCP).getBytes(StandardCharsets.UTF_8);
                    ms.send(new DatagramPacket(msg, msg.length, grp, PORT_MCAST));
                    setBit(3, true);
                }
                Thread.sleep(900);
            }
        } catch (Exception ignored) { setBit(3, false); }
    }

    private void runBroadcastListener() {
        try (DatagramSocket ds = new DatagramSocket(null)) {
            ds.setReuseAddress(true); ds.bind(new InetSocketAddress(PORT_BCAST)); ds.setSoTimeout(2000);
            byte[] buf = new byte[256];
            while (running.get()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length); ds.receive(p);
                    String s = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    if (s.startsWith("MB_HOST|")) { String[] k = s.split("\\|"); if (k.length >= 2) { activeHostIp.set(k[1]); lastHostSeenMs.set(SystemClock.elapsedRealtime()); setBit(2, true); } }
                } catch (SocketTimeoutException ignored) {}
            }
        } catch (Exception ignored) { setBit(2, false); }
    }

    private void runMulticastListener() {
        try (MulticastSocket ms = new MulticastSocket(PORT_MCAST)) {
            InetAddress grp = InetAddress.getByName(MCAST_GROUP); ms.joinGroup(grp); ms.setSoTimeout(2000);
            byte[] buf = new byte[256];
            while (running.get()) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length); ms.receive(p);
                    String s = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8);
                    if (s.startsWith("MB_MHOST|")) { String[] k = s.split("\\|"); if (k.length >= 2) { activeHostIp.set(k[1]); lastHostSeenMs.set(SystemClock.elapsedRealtime()); setBit(3, true); } }
                } catch (SocketTimeoutException ignored) {}
            }
        } catch (Exception ignored) { setBit(3, false); }
    }

    private void runTcpGatewayProbe() {
        while (running.get()) {
            String ip = findLocalHotspotIp();
            String last = activeHostIp.get();
            String[] targets = last.isEmpty() ? new String[]{findSubnetGatewayIp(ip), "192.168.43.1", "192.168.49.1"} : new String[]{last, findSubnetGatewayIp(ip)};
            boolean ok = false;
            for (String t : targets) {
                if (t == null || t.isEmpty()) continue;
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(t, PORT_TCP), 450);
                    activeHostIp.set(t); lastHostSeenMs.set(SystemClock.elapsedRealtime()); ok = true; break;
                } catch (Exception ignored) {}
            }
            setBit(4, ok);
            try { Thread.sleep(ok ? 2000 : 800); } catch (InterruptedException e) { break; }
        }
    }

    private void runWatchdog() {
        while (running.get()) {
            long age = SystemClock.elapsedRealtime() - lastHostSeenMs.get();
            if ("receiver".equals(role) && age > 2500) { setBit(2, false); setBit(3, false); }
            setBit(9, true); // L10 Watchdog alive
            try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
        }
    }

    public void stop() {
        running.set(false);
        healthMask.set(0);
        releaseLocks();
    }
}
