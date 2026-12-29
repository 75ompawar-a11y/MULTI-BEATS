package com.multibeat.app;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public final class SyncAudioService extends Service {

    private static final String TAG = "MultiBeatSync";
    public static final String CHANNEL_ID = "multibeat_sync_silent";
    public static final int NOTIF_ID = 2026;

    public static final String ACTION_START_HOST = "com.multibeat.START_HOST";
    public static final String ACTION_START_CLIENT = "com.multibeat.START_CLIENT";
    public static final String ACTION_SET_PLAY = "com.multibeat.SET_PLAY";
    public static final String ACTION_SET_MUTE = "com.multibeat.SET_MUTE";
    public static final String ACTION_STOP = "com.multibeat.STOP";

    public static final int DISCOVERY_PORT = 45678;
    public static final int AUDIO_PORT = 45680;

    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNEL_CONFIG_IN = AudioFormat.CHANNEL_IN_STEREO;
    private static final int CHANNEL_CONFIG_OUT = AudioFormat.CHANNEL_OUT_STEREO;
    private static final int PCM_FORMAT = AudioFormat.ENCODING_PCM_16BIT;
    private static final int FRAME_MS = 5;
    private static final int FRAME_BYTES = 960;
    private static final long JITTER_BUDGET_MS = 50;
    private static final int MAX_JITTER_FRAMES = 40;
    private static final long STALE_TIMEOUT_MS = 15000;

    public static final DeviceRegistry registry = new DeviceRegistry();
    public static final AtomicBoolean isRunning = new AtomicBoolean(false);
    public static final AtomicBoolean isHostMode = new AtomicBoolean(false);
    public static final AtomicBoolean playEnabled = new AtomicBoolean(true);
    public static volatile String userName = "Student";
    public static volatile String deviceId = "dev-unknown";
    public static volatile long currentRttMs = 0;
    public static volatile long currentOffsetMs = 0;
    public static volatile SyncAudioService instance;

    private final Object sessionLock = new Object();
    private final AtomicInteger sessionGen = new AtomicInteger(0);
    private final AtomicLong highestAudioSeq = new AtomicLong(-1);

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private ExecutorService executor;
    private MediaProjection mediaProjection;
    private AudioRecord audioRecord;
    private AudioTrack audioTrack;
    private volatile DatagramSocket discoverySocket;
    private volatile DatagramSocket audioSocket;
    private volatile CryptoEngine cryptoEngine;
    private volatile byte[] sessionKeyBytes;
    private volatile InetAddress hostAddress;
    private volatile boolean approvedByHost = false;
    private volatile boolean offsetInitialized = false;
    private volatile boolean mutedByCall = false;
    private TelephonyManager telephonyManager;
    private PhoneStateListener phoneListener;

    private static final class AudioPacket {
        final long seq;
        final long hostTargetMs;
        final byte[] pcm;
        AudioPacket(long seq, long hostTargetMs, byte[] pcm) {
            this.seq = seq;
            this.hostTargetMs = hostTargetMs;
            this.pcm = pcm;
        }
    }

    private final ConcurrentSkipListMap<Long, AudioPacket> jitterBuffer = new ConcurrentSkipListMap<>();

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createSilentChannel();
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MultiBeat::SyncWake");
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm != null) wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "MultiBeat::WifiLock");
        registerCallAutoMute();
    }

    @SuppressWarnings("deprecation")
    private void registerCallAutoMute() {
        try {
            telephonyManager = (TelephonyManager) getSystemService(Context.TELEPHONY_SERVICE);
            if (telephonyManager != null) {
                phoneListener = new PhoneStateListener() {
                    @Override
                    public void onCallStateChanged(int state, String incomingNumber) {
                        mutedByCall = (state != TelephonyManager.CALL_STATE_IDLE);
                        updateNotification();
                    }
                };
                telephonyManager.listen(phoneListener, PhoneStateListener.LISTEN_CALL_STATE);
            }
        } catch (SecurityException e) {
            Log.w(TAG, "READ_PHONE_STATE missing; call auto-mute disabled");
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_STICKY;
        String action = intent.getAction();
        if (ACTION_SET_PLAY.equals(action)) { setPlayState(true); return START_STICKY; }
        if (ACTION_SET_MUTE.equals(action)) { setPlayState(false); return START_STICKY; }
        if (ACTION_STOP.equals(action)) { stopSession(); stopSelf(); return START_NOT_STICKY; }

        if (ACTION_START_HOST.equals(action)) {
            synchronized (sessionLock) {
                stopSession();
                int gen = sessionGen.incrementAndGet();
                isHostMode.set(true); playEnabled.set(true); isRunning.set(true);
                startAsForeground(true); acquireLocks();
                sessionKeyBytes = CryptoEngine.generateSessionKey();
                cryptoEngine = new CryptoEngine(sessionKeyBytes);
                int resCode = intent.getIntExtra("resultCode", 0);
                Intent resData = intent.getParcelableExtra("resultData");
                if (resData != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
                    if (mpm != null) mediaProjection = mpm.getMediaProjection(resCode, resData);
                } else {
                    Log.e(TAG, "Missing MediaProjection resultData");
                }
                executor = Executors.newCachedThreadPool();
                executor.submit(() -> runHostDiscoveryAndControl(gen));
                executor.submit(() -> runHostAudioBroadcast(gen));
            }
        } else if (ACTION_START_CLIENT.equals(action)) {
            synchronized (sessionLock) {
                stopSession();
                int gen = sessionGen.incrementAndGet();
                isHostMode.set(false); playEnabled.set(true); isRunning.set(true);
                approvedByHost = false; offsetInitialized = false; hostAddress = null;
                currentRttMs = 0; currentOffsetMs = 0; highestAudioSeq.set(-1);
                jitterBuffer.clear();
                startAsForeground(false); acquireLocks();
                executor = Executors.newCachedThreadPool();
                try {
                    discoverySocket = new DatagramSocket();
                    discoverySocket.setBroadcast(true);
                    discoverySocket.setReuseAddress(true);
                } catch (Exception e) {
                    Log.e(TAG, "Client discovery socket bind failed", e);
                }
                executor.submit(() -> runClientControlListener(gen));
                executor.submit(() -> runClientControlSender(gen));
                executor.submit(() -> runClientAudioReceiver(gen));
                executor.submit(() -> runClientAudioPlayout(gen));
            }
        }
        return START_STICKY;
    }

    public void setPlayState(boolean enabled) { playEnabled.set(enabled); updateNotification(); }

    private void startAsForeground(boolean host) {
        Notification notif = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int type = host
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION | ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
            startForeground(NOTIF_ID, notif, type);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void createSilentChannel() {
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "MULTI-BEAT Active Sync", NotificationManager.IMPORTANCE_LOW);
        ch.setSound(null, null); ch.enableVibration(false); ch.setShowBadge(false);
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.createNotificationChannel(ch);
    }

    private Notification buildNotification() {
        PendingIntent openPi = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent playPi = PendingIntent.getService(this, 1, new Intent(this, SyncAudioService.class).setAction(ACTION_SET_PLAY), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent mutePi = PendingIntent.getService(this, 2, new Intent(this, SyncAudioService.class).setAction(ACTION_SET_MUTE), PendingIntent.FLAG_IMMUTABLE);
        String role = isHostMode.get() ? "HOST / ADMIN" : "SOUNDBOX";
        String state = mutedByCall ? "Auto-muted (Call Active)" : (playEnabled.get() ? "Synced & Playing" : "Connected (Muted Break)");
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("MULTI-BEAT • " + role)
                .setContentText(state).setOngoing(true).setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW).setContentIntent(openPi)
                .addAction(android.R.drawable.ic_media_play, "Stay & Play", playPi)
                .addAction(android.R.drawable.ic_lock_silent_mode, "Stay & Mute", mutePi)
                .build();
    }

    private void updateNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && isRunning.get()) nm.notify(NOTIF_ID, buildNotification());
    }

    private void acquireLocks() {
        if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire(6 * 60 * 60 * 1000L);
        if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
    }

    private boolean isActive(int gen) { return isRunning.get() && sessionGen.get() == gen; }

    private void runHostDiscoveryAndControl(int gen) {
        try {
            DatagramSocket ds = new DatagramSocket(DISCOVERY_PORT);
            ds.setReuseAddress(true);
            discoverySocket = ds;
            byte[] buf = new byte[2048];
            long lastPrune = System.currentTimeMillis();
            while (isActive(gen)) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                ds.receive(pkt);
                JSONObject json = new JSONObject(new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8));
                String type = json.optString("type");
                String senderId = json.optString("id");
                String senderName = json.optString("name", "Soundbox");
                InetAddress addr = pkt.getAddress();
                int port = pkt.getPort();
                if ("HELLO".equals(type)) {
                    registry.registerAvailable(senderId, senderName, addr, port, AUDIO_PORT);
                } else if ("PING".equals(type)) {
                    long t1 = json.optLong("t1");
                    long t2 = System.currentTimeMillis();
                    registry.touchDevice(senderId, addr, port);
                    JSONObject pong = new JSONObject();
                    pong.put("type", "PONG"); pong.put("t1", t1); pong.put("t2", t2);
                    pong.put("t3", System.currentTimeMillis());
                    byte[] raw = pong.toString().getBytes(StandardCharsets.UTF_8);
                    ds.send(new DatagramPacket(raw, raw.length, addr, port));
                } else if ("STATS".equals(type)) {
                    registry.updateSyncStats(senderId, json.optLong("rttMs"), json.optLong("offsetMs"), json.optBoolean("muted"));
                }
                long now = System.currentTimeMillis();
                if (now - lastPrune > 3000) { registry.pruneStale(STALE_TIMEOUT_MS); lastPrune = now; }
            }
        } catch (Exception e) {
            if (isActive(gen)) Log.e(TAG, "Host discovery error", e);
        }
    }

    @SuppressLint("MissingPermission")
    private void runHostAudioBroadcast(int gen) {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}

        try {
            DatagramSocket as = new DatagramSocket();
            audioSocket = as;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && mediaProjection != null) {
                AudioPlaybackCaptureConfiguration config = new AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA).addMatchingUsage(AudioAttributes.USAGE_GAME).build();
                AudioFormat format = new AudioFormat.Builder()
                        .setEncoding(PCM_FORMAT).setSampleRate(SAMPLE_RATE).setChannelMask(CHANNEL_CONFIG_IN).build();
                int minBuf = Math.max(FRAME_BYTES * 4, AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG_IN, PCM_FORMAT));
                audioRecord = new AudioRecord.Builder()
                        .setAudioPlaybackCaptureConfig(config).setAudioFormat(format).setBufferSizeInBytes(minBuf).build();
                audioRecord.startRecording();
            } else {
                Log.e(TAG, "AudioPlaybackCapture unavailable");
                return;
            }
            byte[] pcm = new byte[FRAME_BYTES];
            long seq = 0;
            while (isActive(gen)) {
                int read = audioRecord.read(pcm, 0, pcm.length);
                CryptoEngine ce = cryptoEngine;
                if (read > 0 && ce != null) {
                    if (registry.getConnectedMap().isEmpty()) { seq++; continue; }
                    long targetPlayMs = System.currentTimeMillis() + JITTER_BUDGET_MS;
                    ByteBuffer frame = ByteBuffer.allocate(16 + read);
                    frame.putLong(seq++); frame.putLong(targetPlayMs); frame.put(pcm, 0, read);
                    byte[] encrypted = ce.encrypt(frame.array());
                    for (DeviceRegistry.DeviceInfo d : registry.getConnectedMap().values()) {
                        InetAddress dest = d.address;
                        if (dest == null) continue;
                        try { as.send(new DatagramPacket(encrypted, encrypted.length, dest, d.audioPort)); }
                        catch (Exception se) { Log.w(TAG, "Send failed " + d.ip); }
                    }
                } else {
                    Thread.sleep(FRAME_MS);
                }
            }
        } catch (Exception e) {
            if (isActive(gen)) Log.e(TAG, "Host audio broadcast error", e);
        }
    }

    private void runClientControlListener(int gen) {
        DatagramSocket ds = discoverySocket;
        if (ds == null) return;
        byte[] buf = new byte[2048];
        try {
            while (isActive(gen)) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                ds.receive(pkt);
                hostAddress = pkt.getAddress();
                JSONObject json = new JSONObject(new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8));
                String type = json.optString("type");
                if ("APPROVED".equals(type)) {
                    String keyB64 = json.optString("key");
                    if (!keyB64.isEmpty()) {
                        cryptoEngine = new CryptoEngine(CryptoEngine.decodeKey(keyB64));
                        approvedByHost = true;
                        Log.i(TAG, "Approved by host " + hostAddress.getHostAddress());
                    }
                } else if ("PONG".equals(type)) {
                    long t1 = json.optLong("t1"), t2 = json.optLong("t2"), t3 = json.optLong("t3");
                    long t4 = System.currentTimeMillis();
                    currentRttMs = Math.max(0, (t4 - t1) - (t3 - t2));
                    long sample = ((t2 - t1) + (t3 - t4)) / 2;
                    currentOffsetMs = offsetInitialized ? Math.round(currentOffsetMs * 0.75 + sample * 0.25) : sample;
                    offsetInitialized = true;
                } else if ("REMOVED".equals(type)) {
                    CryptoEngine ce = cryptoEngine;
                    byte[] payload = ("REMOVED:" + deviceId + ":" + json.optLong("ts")).getBytes(StandardCharsets.UTF_8);
                    if (ce == null || ce.verifyBase64(payload, json.optString("sig"))) {
                        cryptoEngine = null; approvedByHost = false; jitterBuffer.clear();
                    }
                }
            }
        } catch (Exception e) {
            if (isActive(gen)) Log.e(TAG, "Client control listener error", e);
        }
    }

    private void runClientControlSender(int gen) {
        long tick = 0;
        try {
            InetAddress broadcast = InetAddress.getByName("255.255.255.255");
            while (isActive(gen)) {
                DatagramSocket ds = discoverySocket;
                if (ds != null && !ds.isClosed()) {
                    InetAddress target = (hostAddress != null) ? hostAddress : broadcast;
                    if ((!approvedByHost && tick % 2 == 0) || (approvedByHost && tick % 4 == 0)) {
                        JSONObject hello = new JSONObject();
                        hello.put("type", "HELLO"); hello.put("id", deviceId); hello.put("name", userName);
                        byte[] raw = hello.toString().getBytes(StandardCharsets.UTF_8);
                        ds.send(new DatagramPacket(raw, raw.length, broadcast, DISCOVERY_PORT));
                    }
                    if (hostAddress != null) {
                        JSONObject ping = new JSONObject();
                        ping.put("type", "PING"); ping.put("id", deviceId); ping.put("t1", System.currentTimeMillis());
                        byte[] raw = ping.toString().getBytes(StandardCharsets.UTF_8);
                        ds.send(new DatagramPacket(raw, raw.length, target, DISCOVERY_PORT));
                    }
                    if (approvedByHost && hostAddress != null && tick % 2 == 0) {
                        JSONObject stats = new JSONObject();
                        stats.put("type", "STATS"); stats.put("id", deviceId);
                        stats.put("rttMs", currentRttMs); stats.put("offsetMs", currentOffsetMs);
                        stats.put("muted", !playEnabled.get() || mutedByCall);
                        byte[] raw = stats.toString().getBytes(StandardCharsets.UTF_8);
                        ds.send(new DatagramPacket(raw, raw.length, target, DISCOVERY_PORT));
                    }
                }
                tick++; Thread.sleep(1000);
            }
        } catch (Exception e) {
            if (isActive(gen)) Log.e(TAG, "Client control sender error", e);
        }
    }

    private void runClientAudioReceiver(int gen) {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}

        try {
            DatagramSocket as = new DatagramSocket(AUDIO_PORT);
            as.setReuseAddress(true);
            as.setReceiveBufferSize(64 * 1024);
            audioSocket = as;
            byte[] buf = new byte[2048];
            while (isActive(gen)) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                as.receive(pkt);
                CryptoEngine ce = cryptoEngine;
                if (ce == null || !approvedByHost) continue;
                byte[] encrypted = new byte[pkt.getLength()];
                System.arraycopy(pkt.getData(), 0, encrypted, 0, pkt.getLength());
                byte[] plain;
                try { plain = ce.decrypt(encrypted); } catch (Exception de) { continue; }
                if (plain.length <= 16) continue;
                ByteBuffer bb = ByteBuffer.wrap(plain);
                long seq = bb.getLong(), hostTargetMs = bb.getLong();
                long latest = highestAudioSeq.get();
                if (latest >= 0 && seq + MAX_JITTER_FRAMES < latest) continue;
                if (seq > latest) highestAudioSeq.set(seq);
                byte[] pcm = new byte[bb.remaining()];
                bb.get(pcm);
                jitterBuffer.put(seq, new AudioPacket(seq, hostTargetMs, pcm));
                while (jitterBuffer.size() > MAX_JITTER_FRAMES) jitterBuffer.pollFirstEntry();
            }
        } catch (Exception e) {
            if (isActive(gen)) Log.e(TAG, "Client audio receiver error", e);
        }
    }

    private void runClientAudioPlayout(int gen) {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); } catch (Throwable ignored) {}

        try {
            int minBuf = Math.max(FRAME_BYTES * 6, AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG_OUT, PCM_FORMAT));
            audioTrack = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                    .setAudioFormat(new AudioFormat.Builder().setEncoding(PCM_FORMAT).setSampleRate(SAMPLE_RATE).setChannelMask(CHANNEL_CONFIG_OUT).build())
                    .setBufferSizeInBytes(minBuf).setTransferMode(AudioTrack.MODE_STREAM).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build();
            audioTrack.play();
            byte[] silence = new byte[FRAME_BYTES];
            Long expectedSeq = null;
            while (isActive(gen)) {
                if (!approvedByHost || !playEnabled.get() || mutedByCall) { jitterBuffer.clear(); expectedSeq = null; Thread.sleep(20); continue; }
                if (expectedSeq == null) {
                    if (jitterBuffer.size() < 6) { Thread.sleep(FRAME_MS); continue; }
                    Map.Entry<Long, AudioPacket> first = jitterBuffer.pollFirstEntry();
                    if (first != null) {
                        AudioPacket ap = first.getValue();
                        long waitMs = ap.hostTargetMs - (System.currentTimeMillis() + currentOffsetMs);
                        if (waitMs > 0 && waitMs < 150) Thread.sleep(waitMs);
                        audioTrack.write(ap.pcm, 0, ap.pcm.length);
                        expectedSeq = ap.seq + 1;
                    }
                    continue;
                }
                AudioPacket ap = jitterBuffer.remove(expectedSeq);
                if (ap != null) {
                    long driftMs = ap.hostTargetMs - (System.currentTimeMillis() + currentOffsetMs);
                    if (driftMs < -35) { expectedSeq++; continue; }
                    if (driftMs > 10 && driftMs < 120) Thread.sleep(driftMs - 5);
                    audioTrack.write(ap.pcm, 0, ap.pcm.length);
                    expectedSeq++;
                } else if (!jitterBuffer.isEmpty() && jitterBuffer.firstKey() > expectedSeq) {
                    audioTrack.write(silence, 0, silence.length);
                    expectedSeq++;
                } else {
                    Thread.sleep(2);
                }
            }
        } catch (Exception e) {
            if (isActive(gen)) Log.e(TAG, "Client audio playout error", e);
        }
    }

    public static void DeviceRegistry_approveBridge(String targetId) {
        SyncAudioService svc = instance;
        if (svc != null) svc.approveAndSendKey(targetId);
    }

    public static void DeviceRegistry_removeBridge(String targetId) {
        SyncAudioService svc = instance;
        if (svc != null) svc.removeAndNotify(targetId);
        else registry.removeDevice(targetId, true);
    }

    public void approveAndSendKey(String targetId) {
        DeviceRegistry.DeviceInfo info = registry.approveDevice(targetId);
        byte[] key = sessionKeyBytes;
        ExecutorService exec = executor;
        if (info == null || info.address == null || key == null || exec == null || exec.isShutdown()) return;
        exec.submit(() -> {
            try (DatagramSocket s = new DatagramSocket()) {
                JSONObject approved = new JSONObject();
                approved.put("type", "APPROVED"); approved.put("key", CryptoEngine.encodeKey(key));
                byte[] raw = approved.toString().getBytes(StandardCharsets.UTF_8);
                s.send(new DatagramPacket(raw, raw.length, info.address, info.controlPort));
            } catch (Exception e) { Log.e(TAG, "APPROVED send failed", e); }
        });
    }

    public void removeAndNotify(String targetId) {
        DeviceRegistry.DeviceInfo info = registry.removeDevice(targetId, true);
        ExecutorService exec = executor;
        if (info == null || info.address == null || exec == null || exec.isShutdown()) return;
        exec.submit(() -> {
            try (DatagramSocket s = new DatagramSocket()) {
                long ts = System.currentTimeMillis();
                JSONObject removed = new JSONObject();
                removed.put("type", "REMOVED"); removed.put("ts", ts);
                CryptoEngine ce = cryptoEngine;
                if (ce != null) {
                    byte[] payload = ("REMOVED:" + targetId + ":" + ts).getBytes(StandardCharsets.UTF_8);
                    removed.put("sig", ce.signBase64(payload));
                }
                byte[] raw = removed.toString().getBytes(StandardCharsets.UTF_8);
                s.send(new DatagramPacket(raw, raw.length, info.address, info.controlPort));
            } catch (Exception e) { Log.e(TAG, "REMOVED send failed", e); }
        });
    }

    private void stopSession() {
        isRunning.set(false); sessionGen.incrementAndGet();
        approvedByHost = false; hostAddress = null;
        jitterBuffer.clear(); registry.clearAll();
        try { if (discoverySocket != null) { discoverySocket.close(); discoverySocket = null; } } catch (Exception ignored) {}
        try { if (audioSocket != null) { audioSocket.close(); audioSocket = null; } } catch (Exception ignored) {}
        try { if (audioRecord != null) { audioRecord.stop(); audioRecord.release(); audioRecord = null; } } catch (Exception ignored) {}
        try { if (audioTrack != null) { audioTrack.stop(); audioTrack.release(); audioTrack = null; } } catch (Exception ignored) {}
        try { if (mediaProjection != null) { mediaProjection.stop(); mediaProjection = null; } } catch (Exception ignored) {}
        if (executor != null) { executor.shutdownNow(); executor = null; }
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Exception ignored) {}
    }

    @Override
    public void onDestroy() {
        stopSession();
        if (telephonyManager != null && phoneListener != null) {
            try { telephonyManager.listen(phoneListener, PhoneStateListener.LISTEN_NONE); } catch (Exception ignored) {}
        }
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
