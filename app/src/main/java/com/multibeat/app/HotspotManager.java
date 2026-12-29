package com.multibeat.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

/**
 * Manages LocalOnlyHotspot (Android 8+) with duplicate-start guard,
 * spec-compliant Wi-Fi QR escaping, and stop notifications.
 */
public final class HotspotManager {

    public interface HotspotCallback {
        void onHotspotReady(String ssid, String password, String qrPayload);
        void onHotspotFailed(String reason);
        default void onHotspotStopped() {}
    }

    private final WifiManager wifiManager;
    private WifiManager.LocalOnlyHotspotReservation reservation;
    private boolean starting = false;

    public HotspotManager(Context context) {
        this.wifiManager = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
    }

    @SuppressLint("MissingPermission")
    public void startLocalHotspot(HotspotCallback callback) {
        if (callback == null) return;
        if (wifiManager == null) {
            callback.onHotspotFailed("Wi-Fi service unavailable");
            return;
        }
        // Return existing active hotspot instead of leaking or throwing
        if (reservation != null) {
            deliverReservation(reservation, callback);
            return;
        }
        if (starting) return;
        starting = true;

        try {
            wifiManager.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation res) {
                    starting = false;
                    reservation = res;
                    deliverReservation(res, callback);
                }

                @Override
                public void onFailed(int reason) {
                    starting = false;
                    callback.onHotspotFailed("Hotspot code " + reason + " — enable system hotspot manually or grant Location permission.");
                }

                @Override
                public void onStopped() {
                    starting = false;
                    reservation = null;
                    callback.onHotspotStopped();
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (SecurityException se) {
            starting = false;
            callback.onHotspotFailed("Grant Location / Nearby Wi-Fi permission to read hotspot SSID & password.");
        } catch (Exception e) {
            starting = false;
            callback.onHotspotFailed(e.getMessage() != null ? e.getMessage() : "Hotspot start error");
        }
    }

    @SuppressWarnings("deprecation")
    private void deliverReservation(WifiManager.LocalOnlyHotspotReservation res, HotspotCallback callback) {
        String ssid = "MULTI-BEAT-HOST";
        String pass = "";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            SoftApConfiguration cfg = res.getSoftApConfiguration();
            if (cfg != null) {
                if (cfg.getSsid() != null) ssid = cfg.getSsid();
                if (cfg.getPassphrase() != null) pass = cfg.getPassphrase();
            }
        } else {
            WifiConfiguration cfg = res.getWifiConfiguration();
            if (cfg != null) {
                if (cfg.SSID != null) ssid = cfg.SSID;
                if (cfg.preSharedKey != null) pass = cfg.preSharedKey;
            }
        }
        callback.onHotspotReady(ssid, pass, buildWifiQrString(ssid, pass));
    }

    public void stopLocalHotspot() {
        starting = false;
        if (reservation != null) {
            try {
                reservation.close();
            } catch (Exception ignored) {}
            reservation = null;
        }
    }

    private static String escapeQr(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\")
                .replace(";", "\\;")
                .replace(",", "\\,")
                .replace(":", "\\:");
    }

    public static String buildWifiQrString(String ssid, String password) {
        String safeSsid = escapeQr(ssid);
        String safePass = escapeQr(password);
        if (safePass.isEmpty()) {
            return "WIFI:T:nopass;S:" + safeSsid + ";;";
        }
        return "WIFI:T:WPA;S:" + safeSsid + ";P:" + safePass + ";;";
    }

    public static String getLocalHotspotIp() {
        try {
            String fallback = "";
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = nif.getName().toLowerCase();
                if (!nif.isUp() || nif.isLoopback()) continue;
                if (name.contains("ap") || name.contains("wlan") || name.contains("rndis") || name.contains("swlan")) {
                    for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                        if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                            String ip = addr.getHostAddress();
                            if (ip != null) {
                                if (name.contains("ap") || name.contains("swlan") || ip.endsWith(".1")) {
                                    return ip;
                                }
                                if (fallback.isEmpty()) fallback = ip;
                            }
                        }
                    }
                }
            }
            return fallback;
        } catch (Exception e) {
            return "";
        }
    }
}
