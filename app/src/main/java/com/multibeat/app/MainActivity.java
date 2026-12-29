package com.multibeat.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.util.UUID;

/**
 * Hosts the embedded GTA 6 Vice City neon HTML5/CSS3/JS interface and bridges
 * hardware audio broadcast, Hotspot QR generation, DND shield, and device lists.
 */
public final class MainActivity extends AppCompatActivity {

    private static final String PREFS = "multibeat_prefs";
    private WebView webView;
    private HotspotManager hotspotManager;
    private SharedPreferences prefs;

    private final ActivityResultLauncher<Intent> projectionLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == Activity.RESULT_OK && result.getData() != null) {
                    Intent svc = new Intent(this, SyncAudioService.class);
                    svc.setAction(SyncAudioService.ACTION_START_HOST);
                    svc.putExtra("resultCode", result.getResultCode());
                    svc.putExtra("resultData", result.getData());
                    ContextCompat.startForegroundService(this, svc);
                    pushJs("window.onRoleStarted('host')");
                }
            });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (!prefs.contains("device_id")) {
            prefs.edit().putString("device_id", UUID.randomUUID().toString()).apply();
        }
        SyncAudioService.deviceId = prefs.getString("device_id", "dev-0");
        SyncAudioService.userName = prefs.getString("user_name", "");

        hotspotManager = new HotspotManager(this);

        webView = new WebView(this);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebViewClient(new WebViewClient());
        webView.addJavascriptInterface(new NativeBridge(), "MultiBeatNative");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/ui/index.html");

        requestEssentialPermissions();
    }

    private void requestEssentialPermissions() {
        String[] perms = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? new String[]{
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.POST_NOTIFICATIONS,
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.NEARBY_WIFI_DEVICES,
                        Manifest.permission.READ_PHONE_STATE
                }
                : new String[]{
                        Manifest.permission.RECORD_AUDIO,
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.READ_PHONE_STATE
                };
        ActivityCompat.requestPermissions(this, perms, 101);
    }

    private void pushJs(String script) {
        runOnUiThread(() -> {
            if (webView != null) webView.evaluateJavascript(script, null);
        });
    }

    private MultiPathSyncManager multiPathSync;
    private UndergroundMediaServer undergroundServer;

    private MultiPathSyncManager getMultiPath() {
        if (multiPathSync == null) multiPathSync = new MultiPathSyncManager(getApplicationContext());
        return multiPathSync;
    }

    private UndergroundMediaServer getUnderground() {
        if (undergroundServer == null) undergroundServer = new UndergroundMediaServer(getApplicationContext());
        return undergroundServer;
    }

    public final class NativeBridge {
        @JavascriptInterface
        public String getInitialState() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("userName", prefs.getString("user_name", ""));
                obj.put("deviceId", SyncAudioService.deviceId);
                obj.put("isRunning", SyncAudioService.isRunning.get());
                obj.put("isHost", SyncAudioService.isHostMode.get());
                obj.put("playEnabled", SyncAudioService.playEnabled.get());
                obj.put("hotspotIp", HotspotManager.getLocalHotspotIp());
            } catch (Exception ignored) {}
            return obj.toString();
        }

        @JavascriptInterface
        public void saveUserName(String name) {
            String clean = name == null ? "Student" : name.trim();
            if (clean.isEmpty()) clean = "Student";
            prefs.edit().putString("user_name", clean).apply();
            SyncAudioService.userName = clean;
        }

        @JavascriptInterface
        public void startHostMode() {
            getMultiPath().startStreamerBeacons();
            getUnderground().startStreamerServer();
            hotspotManager.startLocalHotspot(new HotspotManager.HotspotCallback() {
                @Override
                public void onHotspotReady(String ssid, String password, String qrPayload) {
                    JSONObject o = new JSONObject();
                    try {
                        o.put("ssid", ssid);
                        o.put("password", password);
                        o.put("qr", qrPayload);
                    } catch (Exception ignored) {}
                    pushJs("window.onHotspotInfo(" + o + ")");
                }

                @Override
                public void onHotspotFailed(String reason) {
                    pushJs("window.onHotspotError(" + JSONObject.quote(reason) + ")");
                }
            });

            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            if (mpm != null) {
                runOnUiThread(() -> projectionLauncher.launch(mpm.createScreenCaptureIntent()));
            }
        }

        @JavascriptInterface
        public void startSoundboxMode() {
            getMultiPath().startReceiverDiscovery();
            Intent svc = new Intent(MainActivity.this, SyncAudioService.class);
            svc.setAction(SyncAudioService.ACTION_START_CLIENT);
            ContextCompat.startForegroundService(MainActivity.this, svc);
            pushJs("window.onRoleStarted('soundbox')");
        }

        @JavascriptInterface
        public void setPlayEnabled(boolean enabled) {
            Intent svc = new Intent(MainActivity.this, SyncAudioService.class);
            svc.setAction(enabled ? SyncAudioService.ACTION_SET_PLAY : SyncAudioService.ACTION_SET_MUTE);
            if (SyncAudioService.instance != null) SyncAudioService.instance.setPlayState(enabled); else ContextCompat.startForegroundService(MainActivity.this, svc);
        }

        @JavascriptInterface
        public void toggleDndShield(boolean enable) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            if (!nm.isNotificationPolicyAccessGranted()) {
                startActivity(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
                return;
            }
            nm.setInterruptionFilter(enable
                    ? NotificationManager.INTERRUPTION_FILTER_PRIORITY
                    : NotificationManager.INTERRUPTION_FILTER_ALL);
        }

        @JavascriptInterface
        public void approveDevice(String id) {
            SyncAudioService.DeviceRegistry_approveBridge(id);
        }

        @JavascriptInterface
        public void removeDevice(String id) {
            SyncAudioService.DeviceRegistry_removeBridge(id);
        }

        @JavascriptInterface
        public String getDevicesSnapshot() {
            return SyncAudioService.registry.snapshotJson().toString();
        }
        @JavascriptInterface
        public void setKeepScreenOn(boolean on) {
            runOnUiThread(() -> {
                if (on) getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        private volatile boolean sosRunning = false;
        private Thread sosThread = null;

        @JavascriptInterface
        public void setSosLight(boolean on) {
            if (!on) {
                sosRunning = false;
                if (sosThread != null) { sosThread.interrupt(); sosThread = null; }
                setTorchSafe(false);
                return;
            }
            if (sosRunning) return;
            sosRunning = true;
            sosThread = new Thread(() -> {
                int[] p = {180,180,180,180,180,450, 550,180,550,180,550,450, 180,180,180,180,180,900};
                while (sosRunning) {
                    for (int i = 0; i < p.length && sosRunning; i++) {
                        setTorchSafe(i % 2 == 0);
                        try { Thread.sleep(p[i]); } catch (InterruptedException e) { break; }
                    }
                }
                setTorchSafe(false);
            });
            sosThread.start();
        }

        private void setTorchSafe(boolean on) {
            try {
                android.hardware.camera2.CameraManager cm =
                        (android.hardware.camera2.CameraManager) getSystemService(android.content.Context.CAMERA_SERVICE);
                if (cm == null) return;
                for (String id : cm.getCameraIdList()) {
                    Boolean f = cm.getCameraCharacteristics(id)
                            .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE);
                    if (Boolean.TRUE.equals(f)) { cm.setTorchMode(id, on); break; }
                }
            } catch (Exception ignored) {}
        }

        @JavascriptInterface
        public void setupStartupPermissions() {
            runOnUiThread(() -> {
                try {
                    android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
                    if (nm != null && !nm.isNotificationPolicyAccessGranted()) {
                        startActivity(new android.content.Intent(
                                android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS));
                    }
                } catch (Exception ignored) {}
            });
        }

        @JavascriptInterface
        public void stopSession() {
            getMultiPath().stop();
            getUnderground().stop();
            try {
                android.content.Intent svc = new android.content.Intent(MainActivity.this, SyncAudioService.class);
                svc.setAction("com.multibeat.STOP");
                startService(svc);
            } catch (Exception ignored) {}
            setSosLight(false);
            setKeepScreenOn(false);
        }

        @JavascriptInterface
        public String getSyncHealthJson() {
            MultiPathSyncManager m = getMultiPath();
            UndergroundMediaServer u = getUnderground();
            return "{\"healthy\":" + m.isHealthy()
                    + ",\"mask\":" + m.getHealthMask()
                    + ",\"hostIp\":\"" + m.getActiveHostIp() + "\""
                    + ",\"bestRttMs\":" + m.getBestRttMs()
                    + ",\"cacheBytes\":" + u.getCacheUsedBytes() + "}";
        }

        @JavascriptInterface
        public String generateQrDataUrl(String payload) {
            if (payload == null || payload.isEmpty()) return "";
            try {
                int size = 512;
                java.util.Map<com.google.zxing.EncodeHintType, Object> h = new java.util.EnumMap<>(com.google.zxing.EncodeHintType.class);
                h.put(com.google.zxing.EncodeHintType.ERROR_CORRECTION, com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.M);
                h.put(com.google.zxing.EncodeHintType.MARGIN, 2);
                com.google.zxing.common.BitMatrix m = new com.google.zxing.qrcode.QRCodeWriter().encode(payload, com.google.zxing.BarcodeFormat.QR_CODE, size, size, h);
                int[] px = new int[size * size];
                for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) px[y * size + x] = m.get(x, y) ? android.graphics.Color.BLACK : android.graphics.Color.WHITE;
                android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(px, size, size, android.graphics.Bitmap.Config.ARGB_8888);
                java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
                b.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, o);
                return "data:image/png;base64," + android.util.Base64.encodeToString(o.toByteArray(), android.util.Base64.NO_WRAP);
            } catch (Exception e) { return ""; }
        }
    }
    @Override
    protected void onDestroy() {
        if (hotspotManager != null) hotspotManager.stopLocalHotspot();
        if (webView != null) { webView.destroy(); webView = null; }
        super.onDestroy();
    }
}
