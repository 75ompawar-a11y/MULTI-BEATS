package com.multibeat.app;

import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.net.InetAddress;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe registry separating Available and Connected devices.
 * Caches InetAddress + exact client controlPort for reliable UDP delivery.
 */
public final class DeviceRegistry {

    public static final class DeviceInfo {
        public final String id;
        public volatile String name;
        public volatile String ip;
        public volatile InetAddress address;
        public volatile int controlPort;
        public volatile int audioPort;
        public volatile long lastSeenElapsedMs;
        public volatile long rttMs;
        public volatile long clockOffsetMs;
        public volatile boolean mutedByUser;

        public DeviceInfo(String id, String name, InetAddress address, int controlPort, int audioPort) {
            this.id = id;
            this.name = name;
            this.address = address;
            this.ip = address != null ? address.getHostAddress() : "";
            this.controlPort = controlPort;
            this.audioPort = audioPort;
            this.lastSeenElapsedMs = SystemClock.elapsedRealtime();
        }

        public JSONObject toJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("id", id);
                obj.put("name", name);
                obj.put("ip", ip);
                obj.put("rttMs", rttMs);
                obj.put("offsetMs", clockOffsetMs);
                obj.put("muted", mutedByUser);
            } catch (Exception ignored) {}
            return obj;
        }
    }

    private final Object stateLock = new Object();
    private final ConcurrentHashMap<String, DeviceInfo> available = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, DeviceInfo> connected = new ConcurrentHashMap<>();
    private final Set<String> blockedIds = Collections.newSetFromMap(new ConcurrentHashMap<>());

    public void registerAvailable(String id, String name, InetAddress address, int controlPort, int audioPort) {
        if (id == null || id.isEmpty() || address == null) return;
        long now = SystemClock.elapsedRealtime();
        synchronized (stateLock) {
            if (blockedIds.contains(id)) return;
            DeviceInfo conn = connected.get(id);
            if (conn != null) {
                conn.name = name;
                conn.address = address;
                conn.ip = address.getHostAddress();
                conn.controlPort = controlPort;
                conn.audioPort = audioPort;
                conn.lastSeenElapsedMs = now;
                return;
            }
            DeviceInfo existing = available.get(id);
            if (existing != null) {
                existing.name = name;
                existing.address = address;
                existing.ip = address.getHostAddress();
                existing.controlPort = controlPort;
                existing.audioPort = audioPort;
                existing.lastSeenElapsedMs = now;
            } else {
                available.put(id, new DeviceInfo(id, name, address, controlPort, audioPort));
            }
        }
    }

    public DeviceInfo approveDevice(String id) {
        if (id == null || id.isEmpty()) return null;
        synchronized (stateLock) {
            if (blockedIds.contains(id)) return null;
            DeviceInfo info = available.remove(id);
            if (info != null) {
                info.lastSeenElapsedMs = SystemClock.elapsedRealtime();
                connected.put(id, info);
                return info;
            }
            // Already connected (e.g., retry approval)
            return connected.get(id);
        }
    }

    public DeviceInfo removeDevice(String id, boolean blockForSession) {
        if (id == null || id.isEmpty()) return null;
        synchronized (stateLock) {
            DeviceInfo avail = available.remove(id);
            DeviceInfo conn = connected.remove(id);
            if (blockForSession) {
                blockedIds.add(id);
            }
            return conn != null ? conn : avail;
        }
    }

    public void touchDevice(String id, InetAddress address, int controlPort) {
        if (id == null || id.isEmpty()) return;
        DeviceInfo info = connected.get(id);
        if (info == null) info = available.get(id);
        if (info != null) {
            if (address != null) {
                info.address = address;
                info.ip = address.getHostAddress();
            }
            if (controlPort > 0) info.controlPort = controlPort;
            info.lastSeenElapsedMs = SystemClock.elapsedRealtime();
        }
    }

    public void updateSyncStats(String id, long rttMs, long offsetMs, boolean muted) {
        DeviceInfo info = connected.get(id);
        if (info != null) {
            info.rttMs = rttMs;
            info.clockOffsetMs = offsetMs;
            info.mutedByUser = muted;
            info.lastSeenElapsedMs = SystemClock.elapsedRealtime();
        }
    }

    public void pruneStale(long timeoutMs) {
        long now = SystemClock.elapsedRealtime();
        available.entrySet().removeIf(e -> now - e.getValue().lastSeenElapsedMs > timeoutMs);
        connected.entrySet().removeIf(e -> now - e.getValue().lastSeenElapsedMs > timeoutMs * 2);
    }

    public boolean isBlocked(String id) {
        return id != null && blockedIds.contains(id);
    }

    public DeviceInfo getConnected(String id) {
        return id == null ? null : connected.get(id);
    }

    public ConcurrentHashMap<String, DeviceInfo> getConnectedMap() {
        return connected;
    }

    public void clearAll() {
        synchronized (stateLock) {
            available.clear();
            connected.clear();
            blockedIds.clear();
        }
    }

    public JSONObject snapshotJson() {
        JSONObject root = new JSONObject();
        JSONArray availArr = new JSONArray();
        JSONArray connArr = new JSONArray();
        for (DeviceInfo d : available.values()) availArr.put(d.toJson());
        for (DeviceInfo d : connected.values()) connArr.put(d.toJson());
        try {
            root.put("available", availArr);
            root.put("connected", connArr);
        } catch (Exception ignored) {}
        return root;
    }
}
