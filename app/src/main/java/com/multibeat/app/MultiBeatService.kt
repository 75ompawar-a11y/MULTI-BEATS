package com.multibeat.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max

class MultiBeatService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val io: ExecutorService = Executors.newCachedThreadPool()
    private val scheduler: ScheduledExecutorService = Executors.newScheduledThreadPool(2)

    @Volatile private var running = false
    @Volatile private var hostMode = false
    @Volatile private var localOutputEnabled = true
    @Volatile private var playing = false
    @Volatile private var currentHostStartMs = 0L
    @Volatile private var roomName = "MULTI-BEAT"
    @Volatile private var roomPin = ""
    @Volatile private var myName = "Speaker"
    @Volatile private var myDeviceId = ""
    @Volatile private var trackFile: File? = null
    @Volatile private var hostPrepared = false
    @Volatile private var clientPrepared = false

    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var beaconTask: ScheduledFuture<*>? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var hostPlayer: MediaPlayer? = null
    private var clientPlayer: MediaPlayer? = null
    private var clientPeer: PeerConnection? = null

    private val available = ConcurrentHashMap<String, Candidate>()
    private val pending = ConcurrentHashMap<String, PeerConnection>()
    private val connected = ConcurrentHashMap<String, PeerConnection>()

    private data class Candidate(val id: String, val name: String, val ip: String, @Volatile var lastSeen: Long)

    private class PeerConnection(
        val id: String,
        val name: String,
        val ip: String,
        val socket: Socket,
        val channel: SecureChannel
    ) {
        val approval = CountDownLatch(1)
        @Volatile var approved = false
        @Volatile var ready = false
        @Volatile var clockOffsetMs = 0L
        @Volatile var pingTask: ScheduledFuture<*>? = null
        fun send(message: String) {
            channel.sendText(message)
        }

        fun close() {
            try { pingTask?.cancel(true) } catch (_: Exception) { }
            try { socket.close() } catch (_: Exception) { }
        }
    }

    override fun onCreate() {
        super.onCreate()
        myName = getSharedPreferences("multibeat", MODE_PRIVATE)
            .getString("display_name", "Speaker") ?: "Speaker"
        myDeviceId = getSharedPreferences("multibeat", MODE_PRIVATE)
            .getString("device_id", null) ?: UUID.randomUUID().toString().also {
                getSharedPreferences("multibeat", MODE_PRIVATE).edit().putString("device_id", it).apply()
            }
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY
        ensureForeground()
        when (action) {
            ACTION_START_HOST -> {
                myName = intent.getStringExtra(EXTRA_NAME) ?: myName
                roomPin = intent.getStringExtra(EXTRA_PIN).orEmpty()
                roomName = "$myName's room"
                startHostNetwork()
            }
            ACTION_SCAN -> startClientDiscovery()
            ACTION_JOIN -> {
                val ip = intent.getStringExtra(EXTRA_IP).orEmpty()
                val pin = intent.getStringExtra(EXTRA_PIN).orEmpty()
                myName = intent.getStringExtra(EXTRA_NAME) ?: myName
                joinHost(ip, pin)
            }
            ACTION_ACCEPT -> approvePeer(intent.getStringExtra(EXTRA_PEER_ID).orEmpty(), true)
            ACTION_REJECT -> approvePeer(intent.getStringExtra(EXTRA_PEER_ID).orEmpty(), false)
            ACTION_SET_TRACK -> setTrack(intent.getStringExtra(EXTRA_PATH).orEmpty())
            ACTION_PLAY -> playOnAll()
            ACTION_PAUSE -> pauseOnAll()
            ACTION_STOP_AUDIO -> stopAudioOnAll()
            ACTION_OUTPUT -> setLocalOutput(intent.getBooleanExtra(EXTRA_ENABLED, true))
            ACTION_DISCONNECT -> disconnectThisDevice()
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun ensureForeground() {
        val openIntent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        )
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("MULTI-BEAT is connected")
                .setContentText("Local audio session is running")
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .build()
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("MULTI-BEAT is connected")
                .setContentText("Local audio session is running")
                .setContentIntent(pendingIntent)
                .setOngoing(true)
                .build()
        }
        startForeground(NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "MULTI-BEAT playback connection",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Silent persistent notification while connected to a MULTI-BEAT session"
                setSound(null, null)
                enableVibration(false)
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun acquireLocks() {
        try {
            val power = getSystemService(POWER_SERVICE) as PowerManager
            if (wakeLock?.isHeld != true) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MULTI-BEAT:AudioSession").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) { }
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            if (wifiLock?.isHeld != true) {
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wifi.createWifiLock(mode, "MULTI-BEAT:WiFiSession").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (_: Exception) { }
    }

    private fun startHostNetwork() {
        if (roomPin.length < 8) {
            emit(EVENT_MESSAGE, message = "Invalid room code. Reopen the app and create a new code.")
            return
        }
        if (hostMode && running) {
            emit(EVENT_MESSAGE, message = "Admin session is already running")
            return
        }
        cleanupNetworkOnly()
        hostMode = true
        running = true
        acquireLocks()
        try {
            serverSocket = ServerSocket().apply {
                reuseAddress = true
                soTimeout = 0
                bind(InetSocketAddress(TCP_PORT))
            }
            startUdpSocket()
            beaconTask = scheduler.scheduleAtFixedRate({
                sendUdp("HOST|$myDeviceId|${encode(myName)}")
                expireOldCandidates()
            }, 0, 1200, TimeUnit.MILLISECONDS)
            io.execute { acceptLoop() }
            emit(EVENT_MESSAGE, message = "Admin session active. Waiting for nearby users.")
        } catch (e: Exception) {
            emit(EVENT_MESSAGE, message = "Could not start local network: ${e.message}")
            cleanupNetworkOnly()
        }
    }

    private fun startClientDiscovery() {
        if (clientPeer != null) {
            emit(EVENT_MESSAGE, message = "Already connected to an admin")
            return
        }
        cleanupNetworkOnly()
        hostMode = false
        running = true
        acquireLocks()
        try {
            startUdpSocket()
            beaconTask = scheduler.scheduleAtFixedRate({
                sendUdp("CLIENT|$myDeviceId|${encode(myName)}")
            }, 0, 1200, TimeUnit.MILLISECONDS)
            emit(EVENT_MESSAGE, message = "Searching for MULTI-BEAT admins on this Wi-Fi network")
        } catch (e: Exception) {
            emit(EVENT_MESSAGE, message = "Network discovery failed: ${e.message}")
        }
    }

    private fun startUdpSocket() {
        udpSocket?.close()
        val socket = DatagramSocket(null)
        socket.reuseAddress = true
        socket.broadcast = true
        socket.bind(InetSocketAddress(DISCOVERY_PORT))
        udpSocket = socket
        io.execute {
            val buffer = ByteArray(2048)
            while (running && !socket.isClosed) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val message = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
                    val address = packet.address.hostAddress ?: continue
                    handleUdpMessage(message, address)
                } catch (_: SocketException) {
                    break
                } catch (_: Exception) {
                    if (running) emit(EVENT_MESSAGE, message = "Local discovery packet error")
                }
            }
        }
    }

    private fun handleUdpMessage(message: String, ip: String) {
        val parts = message.split('|')
        when (parts.firstOrNull()) {
            "CLIENT" -> if (hostMode && parts.size >= 3) {
                val id = parts[1]
                val name = decode(parts[2]).ifBlank { "Nearby user" }
                val candidate = Candidate(id, name, ip, SystemClock.elapsedRealtime())
                available[id] = candidate
                if (!pending.containsKey(id) && !connected.containsKey(id)) {
                    emit(EVENT_AVAILABLE, id, name, ip)
                }
            }
            "HOST" -> if (!hostMode && parts.size >= 3) {
                val id = parts[1]
                val name = decode(parts[2]).ifBlank { "MULTI-BEAT admin" }
                emit(EVENT_HOST, id, name, ip)
            }
        }
    }

    private fun expireOldCandidates() {
        val now = SystemClock.elapsedRealtime()
        available.entries.removeIf { (_, value) -> now - value.lastSeen > 12_000L }
    }

    private fun sendUdp(message: String) {
        val socket = udpSocket ?: return
        if (socket.isClosed) return
        val payload = message.toByteArray(StandardCharsets.UTF_8)
        val targets = linkedSetOf<InetAddress>()
        targets.add(InetAddress.getByName("255.255.255.255"))
        try {
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            interfaces.filter { iface ->
                try { iface.isUp && !iface.isLoopback } catch (_: Exception) { false }
            }.forEach { iface ->
                iface.interfaceAddresses.mapNotNull { it.broadcast }.forEach { targets.add(it) }
            }
        } catch (_: Exception) { }
        for (target in targets) {
            try {
                socket.send(DatagramPacket(payload, payload.size, target, DISCOVERY_PORT))
            } catch (_: Exception) { }
        }
    }

    private fun acceptLoop() {
        while (running && hostMode) {
            try {
                val socket = serverSocket?.accept() ?: break
                socket.tcpNoDelay = true
                socket.keepAlive = true
                io.execute { handleIncomingPeer(socket) }
            } catch (_: SocketException) {
                break
            } catch (e: Exception) {
                if (running) emit(EVENT_MESSAGE, message = "Connection accept error: ${e.message}")
            }
        }
    }

    private fun handleIncomingPeer(socket: Socket) {
        var peer: PeerConnection? = null
        try {
            socket.soTimeout = 60_000
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
            val nonce = UUID.randomUUID().toString()
            output.writeUTF("CHALLENGE|$nonce")
            output.flush()
            val request = input.readUTF().split('|', limit = 4)
            if (request.size != 4 || request[0] != "JOIN") {
                output.writeUTF("AUTH_FAILED"); output.flush(); socket.close(); return
            }
            val id = request[1]
            val nameEncoded = request[2]
            val suppliedProof = request[3]
            val expectedProof = hmac(roomPin, "$nonce|$id|$nameEncoded")
            if (!MessageDigest.isEqual(
                    expectedProof.toByteArray(StandardCharsets.UTF_8),
                    suppliedProof.toByteArray(StandardCharsets.UTF_8)
                )) {
                output.writeUTF("AUTH_FAILED"); output.flush(); socket.close(); return
            }
            val name = decode(nameEncoded).ifBlank { "Speaker" }.take(24)
            output.writeUTF("AUTH_OK")
            output.flush()
            val secure = SecureChannel(input, output, deriveSessionKey(roomPin, nonce, id))
            val activePeer = PeerConnection(id, name, socket.inetAddress.hostAddress ?: "", socket, secure)
            peer = activePeer
            pending[id] = activePeer
            secure.sendText("PENDING")
            emit(EVENT_PENDING, id, name, socket.inetAddress.hostAddress ?: "")
            val accepted = activePeer.approval.await(60, TimeUnit.SECONDS) && activePeer.approved
            if (!accepted) {
                secure.sendText("REJECTED")
                pending.remove(id)
                emit(EVENT_DISCONNECTED, id, name, socket.inetAddress.hostAddress ?: "")
                activePeer.close()
                return
            }
            secure.sendText("ACCEPTED")
            socket.soTimeout = 0
            pending.remove(id)
            connected[id] = activePeer
            available.remove(id)
            emit(EVENT_CONNECTED, id, name, socket.inetAddress.hostAddress ?: "")
            if (trackFile?.exists() == true) sendTrackToPeer(activePeer)
            activePeer.pingTask = scheduler.scheduleAtFixedRate({
                try { activePeer.send("PING|${SystemClock.elapsedRealtime()}") } catch (_: Exception) { }
            }, 300, 2000, TimeUnit.MILLISECONDS)
            while (running && !socket.isClosed) {
                val message = activePeer.channel.readText()
                when {
                    message == "READY" -> {
                        activePeer.ready = true
                        emit(EVENT_MESSAGE, message = "${activePeer.name} is ready for synchronized playback")
                    }
                    message.startsWith("PONG|") -> {
                        val p = message.split('|')
                        if (p.size == 4) {
                            val t1 = p[1].toLongOrNull()
                            val t2 = p[2].toLongOrNull()
                            val t3 = p[3].toLongOrNull()
                            if (t1 != null && t2 != null && t3 != null) {
                                val t4 = SystemClock.elapsedRealtime()
                                activePeer.clockOffsetMs = ((t2 - t1) + (t3 - t4)) / 2L
                                try { activePeer.send("OFFSET|${activePeer.clockOffsetMs}") } catch (_: Exception) { }
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Socket closure is normal when a speaker leaves or Wi-Fi changes.
        } finally {
            val p = peer
            if (p != null) {
                pending.remove(p.id)
                connected.remove(p.id)
                emit(EVENT_DISCONNECTED, p.id, p.name, p.ip)
                p.close()
            } else {
                try { socket.close() } catch (_: Exception) { }
            }
        }
    }

    private fun approvePeer(id: String, approve: Boolean) {
        val peer = pending[id] ?: return
        peer.approved = approve
        peer.approval.countDown()
        if (!approve) emit(EVENT_MESSAGE, message = "Rejected ${peer.name}")
    }

    private fun joinHost(ip: String, pin: String) {
        if (ip.isBlank() || pin.length < 8) {
            emit(EVENT_MESSAGE, message = "Choose an admin and enter the room code")
            return
        }
        if (clientPeer != null) {
            emit(EVENT_MESSAGE, message = "Already connected")
            return
        }
        hostMode = false
        running = true
        roomPin = pin
        io.execute {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(ip, TCP_PORT), 7000)
                val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
                val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
                val challenge = input.readUTF().split('|')
                if (challenge.size != 2 || challenge[0] != "CHALLENGE") throw IllegalStateException("Invalid admin challenge")
                val nameEncoded = encode(myName)
                val proof = hmac(pin, "${challenge[1]}|$myDeviceId|$nameEncoded")
                output.writeUTF("JOIN|$myDeviceId|$nameEncoded|$proof")
                output.flush()
                val authStatus = input.readUTF()
                if (authStatus == "AUTH_FAILED") throw SecurityException("Room code was not accepted")
                if (authStatus != "AUTH_OK") throw IllegalStateException("Unexpected admin response")
                val secure = SecureChannel(input, output, deriveSessionKey(pin, challenge[1], myDeviceId))
                val first = secure.readText()
                if (first != "PENDING") throw IllegalStateException("Unexpected encrypted admin response")
                emit(EVENT_MESSAGE, message = "Request sent. Waiting for admin approval...")
                val second = secure.readText()
                if (second != "ACCEPTED") throw SecurityException("Admin rejected or timed out")
                socket.soTimeout = 0
                val peer = PeerConnection("admin", "Admin", ip, socket, secure)
                clientPeer = peer
                emit(EVENT_CONNECTED, "admin", "Connected to admin", ip)
                clientReadLoop(peer)
            } catch (e: Exception) {
                try { socket?.close() } catch (_: Exception) { }
                emit(EVENT_MESSAGE, message = "Could not join: ${e.message ?: "connection failed"}")
            } finally {
                if (clientPeer?.socket === socket) {
                    clientPeer = null
                    releaseClientPlayer()
                    emit(EVENT_DISCONNECTED, "admin", "Admin", ip)
                }
            }
        }
    }

    private fun clientReadLoop(peer: PeerConnection) {
        while (running && !peer.socket.isClosed) {
            val message = peer.channel.readText()
            when {
                message.startsWith("OFFSET|") -> {
                    peer.clockOffsetMs = message.substringAfter('|').toLongOrNull() ?: 0L
                }
                message.startsWith("PING|") -> {
                    val t1 = message.substringAfter('|').toLongOrNull() ?: continue
                    val t2 = SystemClock.elapsedRealtime()
                    val t3 = SystemClock.elapsedRealtime()
                    peer.send("PONG|$t1|$t2|$t3")
                }
                message.startsWith("FILE|") -> receiveTrack(peer, message)
                message.startsWith("PLAY_AT|") -> {
                    currentHostStartMs = message.substringAfter('|').toLongOrNull() ?: 0L
                    playing = true
                    scheduleClientPlayback(peer.clockOffsetMs)
                }
                message == "PAUSE" -> {
                    playing = false
                    handler.post { try { clientPlayer?.pause() } catch (_: Exception) { } }
                }
                message.startsWith("RESUME_AT|") -> {
                    currentHostStartMs = message.substringAfter('|').toLongOrNull() ?: 0L
                    playing = true
                    scheduleClientPlayback(peer.clockOffsetMs)
                }
                message == "STOP" -> {
                    playing = false
                    currentHostStartMs = 0L
                    handler.post { releaseClientPlayer() }
                }
            }
        }
    }

    private fun receiveTrack(peer: PeerConnection, header: String) {
        val fields = header.split('|', limit = 3)
        if (fields.size != 3) throw IllegalStateException("Bad audio header")
        val originalName = fields[1].replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "shared.audio" }
        val length = fields[2].toLongOrNull() ?: throw IllegalStateException("Bad audio length")
        if (length <= 0 || length > MAX_TRACK_BYTES) throw IllegalStateException("Audio file is too large")
        val destination = File(cacheDir, "received_$originalName")
        destination.outputStream().buffered().use { output ->
            var remaining = length
            while (remaining > 0) {
                val chunk = peer.channel.readBytes()
                if (chunk.isEmpty() || chunk.size.toLong() > remaining) throw IllegalStateException("Invalid encrypted audio block")
                output.write(chunk)
                remaining -= chunk.size.toLong()
            }
        }
        prepareClientTrack(destination, peer)
    }

    private fun prepareClientTrack(file: File, peer: PeerConnection) {
        handler.post {
            try {
                releaseClientPlayer()
                val player = MediaPlayer()
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
                player.setOnPreparedListener {
                    clientPrepared = true
                    try { peer.send("READY") } catch (_: Exception) { }
                    emit(EVENT_MESSAGE, message = "Song received and ready")
                    if (playing && localOutputEnabled) scheduleClientPlayback(peer.clockOffsetMs)
                }
                player.setOnErrorListener { _, what, extra ->
                    emit(EVENT_MESSAGE, message = "This phone could not decode this audio ($what/$extra)")
                    true
                }
                player.setDataSource(file.absolutePath)
                clientPlayer = player
                clientPrepared = false
                player.prepareAsync()
            } catch (e: Exception) {
                emit(EVENT_MESSAGE, message = "Audio preparation failed: ${e.message}")
            }
        }
    }

    private fun setTrack(path: String) {
        if (!hostMode) {
            emit(EVENT_MESSAGE, message = "Only the admin can select the song")
            return
        }
        val file = File(path)
        if (!file.exists() || !file.isFile || file.length() <= 0 || file.length() > MAX_TRACK_BYTES) {
            emit(EVENT_MESSAGE, message = "Audio file is missing, empty, or over 150 MB")
            return
        }
        trackFile = file
        handler.post {
            try {
                releaseHostPlayer()
                val player = MediaPlayer()
                player.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK)
                player.setOnPreparedListener {
                    hostPrepared = true
                    emit(EVENT_MESSAGE, message = "Admin song ready. Sending it to connected phones.")
                }
                player.setOnErrorListener { _, what, extra ->
                    emit(EVENT_MESSAGE, message = "Admin phone cannot decode this audio ($what/$extra)")
                    true
                }
                player.setDataSource(file.absolutePath)
                hostPlayer = player
                hostPrepared = false
                player.prepareAsync()
            } catch (e: Exception) {
                emit(EVENT_MESSAGE, message = "Could not prepare selected audio: ${e.message}")
            }
        }
        connected.values.forEach { sendTrackToPeer(it) }
    }

    private fun sendTrackToPeer(peer: PeerConnection) {
        val file = trackFile ?: return
        io.execute {
            try {
                if (!file.exists() || file.length() > MAX_TRACK_BYTES) return@execute
                peer.ready = false
                synchronized(peer.channel.writeLock) {
                    peer.channel.sendText("FILE|${file.name}|${file.length()}")
                    file.inputStream().buffered().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            peer.channel.sendBytes(buffer.copyOf(count))
                        }
                    }
                }
            } catch (_: Exception) {
                peer.close()
            }
        }
    }

    private fun playOnAll() {
        if (!hostMode) {
            emit(EVENT_MESSAGE, message = "Only the admin controls playback")
            return
        }
        if (!hostPrepared || hostPlayer == null) {
            emit(EVENT_MESSAGE, message = "Choose a song and wait until it is prepared")
            return
        }
        val notReady = connected.values.filter { !it.ready }
        if (notReady.isNotEmpty()) {
            emit(EVENT_MESSAGE, message = "Waiting for: ${notReady.joinToString { it.name }}")
            return
        }
        val startAt = SystemClock.elapsedRealtime() + 3000L
        currentHostStartMs = startAt
        playing = true
        connected.values.forEach { peer ->
            try { peer.send("PLAY_AT|$startAt") } catch (_: Exception) { }
        }
        scheduleHostPlayback(startAt)
        emit(EVENT_MESSAGE, message = "Synchronized start scheduled")
    }

    private fun scheduleHostPlayback(startAt: Long) {
        val delay = max(0L, startAt - SystemClock.elapsedRealtime())
        handler.postDelayed({
            if (playing) {
                try { hostPlayer?.start() } catch (e: Exception) {
                    emit(EVENT_MESSAGE, message = "Playback start failed: ${e.message}")
                }
            }
        }, delay)
    }

    private fun scheduleClientPlayback(offsetMs: Long) {
        handler.post {
            if (!localOutputEnabled || !clientPrepared || !playing) return@post
            val targetClientTime = currentHostStartMs + offsetMs
            val delay = max(0L, targetClientTime - SystemClock.elapsedRealtime())
            handler.postDelayed({
                if (!localOutputEnabled || !playing) return@postDelayed
                try {
                    val elapsedOnTrack = max(0L, SystemClock.elapsedRealtime() - offsetMs - currentHostStartMs)
                    clientPlayer?.seekTo(elapsedOnTrack.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    clientPlayer?.start()
                } catch (e: Exception) {
                    emit(EVENT_MESSAGE, message = "Speaker playback failed: ${e.message}")
                }
            }, delay)
        }
    }

    private fun pauseOnAll() {
        if (!hostMode) return
        playing = false
        connected.values.forEach { try { it.send("PAUSE") } catch (_: Exception) { } }
        handler.post { try { hostPlayer?.pause() } catch (_: Exception) { } }
        emit(EVENT_MESSAGE, message = "Paused on all connected phones")
    }

    private fun stopAudioOnAll() {
        if (!hostMode) return
        playing = false
        currentHostStartMs = 0L
        connected.values.forEach { try { it.send("STOP") } catch (_: Exception) { } }
        handler.post { releaseHostPlayer() }
        trackFile = null
        emit(EVENT_MESSAGE, message = "Playback stopped")
    }

    private fun setLocalOutput(enabled: Boolean) {
        localOutputEnabled = enabled
        handler.post {
            if (!enabled) {
                try { clientPlayer?.pause() } catch (_: Exception) { }
                emit(EVENT_MESSAGE, message = "Connected • local sound is off")
            } else if (playing && clientPrepared) {
                val offset = clientPeer?.clockOffsetMs ?: 0L
                val elapsed = max(0L, SystemClock.elapsedRealtime() - offset - currentHostStartMs)
                try {
                    clientPlayer?.seekTo(elapsed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                    clientPlayer?.start()
                    emit(EVENT_MESSAGE, message = "Connected • local sound is on")
                } catch (_: Exception) { }
            } else {
                emit(EVENT_MESSAGE, message = "Connected • local sound is on")
            }
        }
    }

    private fun disconnectThisDevice() {
        if (hostMode) {
            connected.values.forEach { try { it.send("STOP") } catch (_: Exception) { }; it.close() }
            pending.values.forEach { it.approved = false; it.approval.countDown(); it.close() }
            connected.clear()
            pending.clear()
            emit(EVENT_MESSAGE, message = "Admin session ended")
        } else {
            try { clientPeer?.send("LEAVE") } catch (_: Exception) { }
            clientPeer?.close()
            clientPeer = null
            releaseClientPlayer()
            emit(EVENT_MESSAGE, message = "Disconnected from admin")
        }
        cleanupNetworkOnly()
        releaseLocks()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanupNetworkOnly() {
        running = false
        try { beaconTask?.cancel(true) } catch (_: Exception) { }
        beaconTask = null
        try { udpSocket?.close() } catch (_: Exception) { }
        udpSocket = null
        try { serverSocket?.close() } catch (_: Exception) { }
        serverSocket = null
        connected.values.forEach { it.close() }
        pending.values.forEach { it.approved = false; it.approval.countDown(); it.close() }
        connected.clear()
        pending.clear()
        available.clear()
    }

    private fun releaseLocks() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) { }
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) { }
        wakeLock = null
        wifiLock = null
    }

    private fun releaseHostPlayer() {
        try { hostPlayer?.setOnPreparedListener(null); hostPlayer?.release() } catch (_: Exception) { }
        hostPlayer = null
        hostPrepared = false
    }

    private fun releaseClientPlayer() {
        try { clientPlayer?.setOnPreparedListener(null); clientPlayer?.release() } catch (_: Exception) { }
        clientPlayer = null
        clientPrepared = false
    }

    private fun hmac(secret: String, message: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return Base64.encodeToString(mac.doFinal(message.toByteArray(StandardCharsets.UTF_8)), Base64.NO_WRAP)
    }

    private fun deriveSessionKey(pin: String, nonce: String, deviceId: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(pin.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return mac.doFinal("MULTI-BEAT|V1|SESSION|$nonce|$deviceId".toByteArray(StandardCharsets.UTF_8))
    }

    private fun encode(value: String): String = Base64.encodeToString(value.toByteArray(StandardCharsets.UTF_8), Base64.NO_WRAP)
    private fun decode(value: String): String = try {
        String(Base64.decode(value, Base64.NO_WRAP), StandardCharsets.UTF_8)
    } catch (_: Exception) { "" }

    private fun emit(type: String, id: String = "", name: String = "", ip: String = "", message: String = "") {
        val intent = Intent(ACTION_EVENT).setPackage(packageName).apply {
            putExtra(EXTRA_EVENT_TYPE, type)
            putExtra(EXTRA_PEER_ID, id)
            putExtra(EXTRA_PEER_NAME, name)
            putExtra(EXTRA_PEER_IP, ip)
            putExtra(EXTRA_MESSAGE, message)
        }
        sendBroadcast(intent)
    }

    override fun onDestroy() {
        cleanupNetworkOnly()
        releaseLocks()
        handler.removeCallbacksAndMessages(null)
        releaseHostPlayer()
        releaseClientPlayer()
        try { io.shutdownNow() } catch (_: Exception) { }
        try { scheduler.shutdownNow() } catch (_: Exception) { }
        super.onDestroy()
    }

    companion object {
        const val ACTION_EVENT = "com.multibeat.app.EVENT"
        const val ACTION_START_HOST = "com.multibeat.app.START_HOST"
        const val ACTION_SCAN = "com.multibeat.app.SCAN"
        const val ACTION_JOIN = "com.multibeat.app.JOIN"
        const val ACTION_ACCEPT = "com.multibeat.app.ACCEPT"
        const val ACTION_REJECT = "com.multibeat.app.REJECT"
        const val ACTION_SET_TRACK = "com.multibeat.app.SET_TRACK"
        const val ACTION_PLAY = "com.multibeat.app.PLAY"
        const val ACTION_PAUSE = "com.multibeat.app.PAUSE"
        const val ACTION_STOP_AUDIO = "com.multibeat.app.STOP_AUDIO"
        const val ACTION_OUTPUT = "com.multibeat.app.OUTPUT"
        const val ACTION_DISCONNECT = "com.multibeat.app.DISCONNECT"

        const val EXTRA_NAME = "name"
        const val EXTRA_PIN = "pin"
        const val EXTRA_IP = "ip"
        const val EXTRA_PATH = "path"
        const val EXTRA_PEER_ID = "peer_id"
        const val EXTRA_ENABLED = "enabled"
        const val EXTRA_EVENT_TYPE = "event_type"
        const val EXTRA_PEER_NAME = "peer_name"
        const val EXTRA_PEER_IP = "peer_ip"
        const val EXTRA_MESSAGE = "message"

        const val EVENT_AVAILABLE = "available"
        const val EVENT_HOST = "host"
        const val EVENT_PENDING = "pending"
        const val EVENT_CONNECTED = "connected"
        const val EVENT_DISCONNECTED = "disconnected"
        const val EVENT_MESSAGE = "message"

        private const val CHANNEL_ID = "multibeat_audio"
        private const val NOTIFICATION_ID = 4812
        private const val TCP_PORT = 47821
        private const val DISCOVERY_PORT = 47822
        private const val MAX_TRACK_BYTES = 150L * 1024L * 1024L
    }
}
