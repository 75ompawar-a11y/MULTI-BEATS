package com.multibeat.app

import android.Manifest
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.File
import java.security.SecureRandom

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("multibeat", MODE_PRIVATE) }
    private lateinit var page: LinearLayout
    private lateinit var myName: String
    private var wifiSsid: EditText? = null
    private var wifiPassword: EditText? = null
    private var roomCode: EditText? = null
    private var joinCode: EditText? = null
    private var qrImage: ImageView? = null
    private var statusText: TextView? = null
    private var selectedHostIp: String? = null
    private var selectedHostName: String? = null
    private var outputCheck: CheckBox? = null

    private data class Peer(val id: String, val name: String, val ip: String)
    private val availableClients = linkedMapOf<String, Peer>()
    private val pendingClients = linkedMapOf<String, Peer>()
    private val connectedClients = linkedMapOf<String, Peer>()
    private val foundHosts = linkedMapOf<String, Peer>()

    private val eventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != MultiBeatService.ACTION_EVENT) return
            val type = intent.getStringExtra(MultiBeatService.EXTRA_EVENT_TYPE) ?: return
            val id = intent.getStringExtra(MultiBeatService.EXTRA_PEER_ID) ?: ""
            val name = intent.getStringExtra(MultiBeatService.EXTRA_PEER_NAME) ?: "Nearby device"
            val ip = intent.getStringExtra(MultiBeatService.EXTRA_PEER_IP) ?: ""
            when (type) {
                MultiBeatService.EVENT_AVAILABLE -> availableClients[id] = Peer(id, name, ip)
                MultiBeatService.EVENT_HOST -> foundHosts[id] = Peer(id, name, ip)
                MultiBeatService.EVENT_PENDING -> {
                    availableClients.remove(id)
                    pendingClients[id] = Peer(id, name, ip)
                }
                MultiBeatService.EVENT_CONNECTED -> {
                    pendingClients.remove(id)
                    availableClients.remove(id)
                    connectedClients[id] = Peer(id, name, ip)
                }
                MultiBeatService.EVENT_DISCONNECTED -> {
                    pendingClients.remove(id)
                    connectedClients.remove(id)
                }
                MultiBeatService.EVENT_MESSAGE -> {
                    val message = intent.getStringExtra(MultiBeatService.EXTRA_MESSAGE).orEmpty()
                    setStatus(message)
                    if (message.isNotBlank()) Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
                }
            }
            renderPeerLists()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestNotificationPermissionIfNeeded()
        myName = prefs.getString("display_name", "").orEmpty()
        if (myName.isBlank()) showNameSetup() else showHome()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(MultiBeatService.ACTION_EVENT)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(eventReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(eventReceiver, filter)
        }
    }

    override fun onPause() {
        try { unregisterReceiver(eventReceiver) } catch (_: Exception) { }
        super.onPause()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 400)
        }
    }

    private fun showNameSetup() {
        val scroll = ScrollView(this)
        val column = verticalColumn()
        column.setPadding(dp(24), dp(32), dp(24), dp(32))
        scroll.addView(column)
        column.addView(title("MULTI-BEAT"))
        column.addView(body("One phone starts the session. Nearby phones join as synchronized speakers."))
        column.addView(spacer(18))
        column.addView(label("Your display name"))
        val nameInput = edit("Enter your name", false)
        column.addView(nameInput)
        column.addView(spacer(14))
        column.addView(actionButton("SAVE NAME") {
            val value = nameInput.text.toString().trim()
            if (value.length < 2) {
                toast("Please enter at least 2 characters")
            } else {
                myName = value.take(24)
                prefs.edit().putString("display_name", myName).apply()
                showHome()
            }
        })
        setContentView(scroll)
    }

    private fun showHome() {
        availableClients.clear()
        pendingClients.clear()
        connectedClients.clear()
        foundHosts.clear()
        selectedHostIp = null
        selectedHostName = null

        val scroll = ScrollView(this)
        page = verticalColumn()
        page.setPadding(dp(18), dp(24), dp(18), dp(36))
        scroll.addView(page)
        setContentView(scroll)

        page.addView(title("MULTI-BEAT"))
        page.addView(body("Hello, $myName  •  Local hostel audio network"))
        page.addView(spacer(12))
        statusText = body("Status: not connected")
        page.addView(statusText)

        addSection("1. ADMIN / HOST")
        page.addView(body("Turn on your phone's portable hotspot in Android Settings (or connect everyone to the same Wi-Fi). Enter its credentials below to show a scannable Wi-Fi QR."))
        page.addView(label("Hotspot / Wi-Fi name (SSID)"))
        wifiSsid = edit("Example: Om's Hotspot", false)
        page.addView(wifiSsid)
        page.addView(label("Hotspot password"))
        wifiPassword = edit("Wi-Fi password", true)
        page.addView(wifiPassword)
        page.addView(actionButton("SHOW WI-FI QR") { showWifiQr() })
        qrImage = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
            setBackgroundColor(Color.WHITE)
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        page.addView(qrImage, LinearLayout.LayoutParams(dp(220), dp(220)).apply { gravity = Gravity.CENTER })
        page.addView(label("MULTI-BEAT room code (share this privately)"))
        roomCode = edit("Room code", false).apply { setText(makeRoomCode()) }
        page.addView(roomCode)
        page.addView(actionButton("START AS ADMIN") {
            val pin = roomCode?.text?.toString()?.trim().orEmpty()
            if (pin.length < 8) toast("Use a room code with at least 8 characters")
            else {
                sendService(MultiBeatService.ACTION_START_HOST,
                    mapOf(MultiBeatService.EXTRA_NAME to myName, MultiBeatService.EXTRA_PIN to pin))
                setStatus("Admin session starting. Others must join the same Wi-Fi/hotspot.")
            }
        })
        page.addView(actionButton("CHOOSE SONG (MP3 / AUDIO)") { chooseAudio() })
        page.addView(actionButton("PLAY ON ALL CONNECTED PHONES") { sendService(MultiBeatService.ACTION_PLAY) })
        page.addView(actionButton("PAUSE ALL") { sendService(MultiBeatService.ACTION_PAUSE) })
        page.addView(actionButton("STOP SONG") { sendService(MultiBeatService.ACTION_STOP_AUDIO) })

        page.addView(spacer(10))
        page.addView(label("Available nearby users"))
        val availableBox = verticalColumn().apply { tag = "available" }
        page.addView(availableBox)
        page.addView(label("Waiting for admin approval"))
        val pendingBox = verticalColumn().apply { tag = "pending" }
        page.addView(pendingBox)
        page.addView(label("Connected devices"))
        val connectedBox = verticalColumn().apply { tag = "connected" }
        page.addView(connectedBox)

        addSection("2. JOIN AS A SPEAKER")
        page.addView(body("Connect to the admin's hotspot/Wi-Fi first. Then find the admin below and enter the room code shared by the admin."))
        page.addView(actionButton("FIND NEARBY ADMIN DEVICES") {
            sendService(MultiBeatService.ACTION_SCAN)
            setStatus("Searching on this Wi-Fi network...")
        })
        val hostsBox = verticalColumn().apply { tag = "hosts" }
        page.addView(hostsBox)
        page.addView(label("Room code from admin"))
        joinCode = edit("Enter room code", false)
        page.addView(joinCode)
        page.addView(actionButton("CONNECT TO SELECTED ADMIN") {
            val ip = selectedHostIp
            val pin = joinCode?.text?.toString()?.trim().orEmpty()
            if (ip.isNullOrBlank()) toast("Find and select an admin device first")
            else if (pin.length < 8) toast("Enter the room code")
            else sendService(MultiBeatService.ACTION_JOIN, mapOf(
                MultiBeatService.EXTRA_IP to ip,
                MultiBeatService.EXTRA_PIN to pin,
                MultiBeatService.EXTRA_NAME to myName
            ))
        })
        outputCheck = CheckBox(this).apply {
            text = "Stay connected and play sound on this phone"
            setTextColor(Color.WHITE)
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                sendService(MultiBeatService.ACTION_OUTPUT, mapOf(MultiBeatService.EXTRA_ENABLED to checked))
            }
        }
        page.addView(outputCheck)
        page.addView(body("Untick this to stay connected without local sound. The admin's music session continues."))
        page.addView(actionButton("DISCONNECT / END THIS DEVICE SESSION") {
            sendService(MultiBeatService.ACTION_DISCONNECT)
            setStatus("Disconnect requested")
        })
        page.addView(spacer(10))
        page.addView(body("MULTI-BEAT prototype v0.1 • Use only audio you have permission to play/share."))
        renderPeerLists()
    }

    private fun showWifiQr() {
        val ssid = wifiSsid?.text?.toString()?.trim().orEmpty()
        val password = wifiPassword?.text?.toString().orEmpty()
        if (ssid.isBlank()) {
            toast("Enter the hotspot/Wi-Fi name first")
            return
        }
        val escapedSsid = wifiEscape(ssid)
        val content = if (password.isBlank()) {
            "WIFI:T:nopass;S:$escapedSsid;;"
        } else {
            "WIFI:T:WPA;S:$escapedSsid;P:${wifiEscape(password)};;"
        }
        try {
            val hints = mapOf(EncodeHintType.MARGIN to 2)
            val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 600, 600, hints)
            val bitmap = Bitmap.createBitmap(600, 600, Bitmap.Config.RGB_565)
            for (x in 0 until 600) for (y in 0 until 600) {
                bitmap.setPixel(x, y, if (matrix[x, y]) Color.BLACK else Color.WHITE)
            }
            qrImage?.setImageBitmap(bitmap)
            qrImage?.visibility = View.VISIBLE
            toast("QR ready. Scan it from another phone's camera/Wi-Fi settings.")
        } catch (e: Exception) {
            toast("Could not create QR: ${e.message}")
        }
    }

    private fun wifiEscape(value: String): String = value
        .replace("\\", "\\\\")
        .replace(";", "\\;")
        .replace(",", "\\,")
        .replace(":", "\\:")
        .replace("\"", "\\\"")

    private fun chooseAudio() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQUEST_AUDIO)
    }

    @Deprecated("Android document picker callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_AUDIO || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            val safeName = queryDisplayName(uri).replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "track.audio" }
            val file = File(cacheDir, "shared_$safeName")
            contentResolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Unable to open selected audio" }.use { src ->
                    file.outputStream().use { dst -> src.copyTo(dst) }
                }
            }
            sendService(MultiBeatService.ACTION_SET_TRACK, mapOf(MultiBeatService.EXTRA_PATH to file.absolutePath))
            setStatus("Selected: $safeName • Preparing for connected phones")
        } catch (e: Exception) {
            toast("Audio import failed: ${e.message}")
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        var result = "track.audio"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) result = cursor.getString(0) ?: result
        }
        return result
    }

    private fun renderPeerLists() {
        if (!::page.isInitialized) return
        val availableBox = page.findViewWithTag<LinearLayout>("available") ?: return
        val pendingBox = page.findViewWithTag<LinearLayout>("pending") ?: return
        val connectedBox = page.findViewWithTag<LinearLayout>("connected") ?: return
        val hostsBox = page.findViewWithTag<LinearLayout>("hosts") ?: return

        availableBox.removeAllViews()
        if (availableClients.isEmpty()) availableBox.addView(body("No nearby app users detected yet."))
        availableClients.values.forEach { availableBox.addView(body("• ${it.name}  (${it.ip})")) }

        pendingBox.removeAllViews()
        if (pendingClients.isEmpty()) pendingBox.addView(body("No pending requests."))
        pendingClients.values.forEach { peer ->
            val row = horizontalRow()
            row.addView(body("${peer.name}  (${peer.ip})"), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(smallButton("ACCEPT") { sendService(MultiBeatService.ACTION_ACCEPT, mapOf(MultiBeatService.EXTRA_PEER_ID to peer.id)) })
            row.addView(smallButton("REJECT") { sendService(MultiBeatService.ACTION_REJECT, mapOf(MultiBeatService.EXTRA_PEER_ID to peer.id)) })
            pendingBox.addView(row)
        }

        connectedBox.removeAllViews()
        if (connectedClients.isEmpty()) connectedBox.addView(body("No connected phones."))
        connectedClients.values.forEach { connectedBox.addView(body("● ${it.name}  (${it.ip})")) }

        hostsBox.removeAllViews()
        if (foundHosts.isEmpty()) hostsBox.addView(body("No admin found yet. Ensure both phones are on the same hotspot/Wi-Fi."))
        foundHosts.values.forEach { host ->
            val row = horizontalRow()
            val marker = if (selectedHostIp == host.ip) "✓ " else ""
            row.addView(body("$marker${host.name}  (${host.ip})"), LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(smallButton("SELECT") {
                selectedHostIp = host.ip
                selectedHostName = host.name
                renderPeerLists()
                setStatus("Selected admin: ${host.name}")
            })
            hostsBox.addView(row)
        }
    }

    private fun sendService(action: String, extras: Map<String, Any> = emptyMap()) {
        val intent = Intent(this, MultiBeatService::class.java).setAction(action)
        extras.forEach { (key, value) ->
            when (value) {
                is String -> intent.putExtra(key, value)
                is Boolean -> intent.putExtra(key, value)
                is Int -> intent.putExtra(key, value)
                is Long -> intent.putExtra(key, value)
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= 26 && action in setOf(
                    MultiBeatService.ACTION_START_HOST,
                    MultiBeatService.ACTION_SCAN,
                    MultiBeatService.ACTION_JOIN
                )) startForegroundService(intent)
            else startService(intent)
        } catch (e: Exception) {
            toast("Could not start MULTI-BEAT: ${e.message}")
        }
    }

    private fun setStatus(message: String) {
        if (::page.isInitialized) statusText?.text = "Status: $message"
    }

    private fun addSection(text: String) {
        page.addView(spacer(18))
        page.addView(TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextColor(Color.rgb(0, 212, 180))
            setPadding(0, dp(8), 0, dp(8))
        })
    }

    private fun verticalColumn() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun horizontalRow() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(4), 0, dp(4))
    }
    private fun title(value: String) = TextView(this).apply {
        text = value
        textSize = 30f
        setTextColor(Color.WHITE)
        typeface = android.graphics.Typeface.DEFAULT_BOLD
    }
    private fun body(value: String) = TextView(this).apply {
        text = value
        textSize = 13.5f
        setTextColor(Color.rgb(210, 219, 230))
        setPadding(0, dp(5), 0, dp(5))
    }
    private fun label(value: String) = TextView(this).apply {
        text = value
        textSize = 13f
        setTextColor(Color.LTGRAY)
        setPadding(0, dp(9), 0, dp(4))
    }
    private fun edit(hintText: String, password: Boolean) = EditText(this).apply {
        hint = hintText
        textSize = 15f
        setSingleLine(true)
        setTextColor(Color.WHITE)
        setHintTextColor(Color.GRAY)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        setBackgroundColor(Color.rgb(35, 44, 56))
        if (password) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
    }
    private fun actionButton(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setOnClickListener { action() }
        setTextColor(Color.WHITE)
        setBackgroundTintList(android.content.res.ColorStateList.valueOf(Color.rgb(0, 125, 112)))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(7) }
    }
    private fun smallButton(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        textSize = 10f
        isAllCaps = false
        minWidth = dp(58)
        setPadding(dp(4), 0, dp(4), 0)
        setOnClickListener { action() }
    }
    private fun spacer(height: Int) = View(this).apply { layoutParams = LinearLayout.LayoutParams(1, dp(height)) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(value: String) = Toast.makeText(this, value, Toast.LENGTH_LONG).show()

    private fun makeRoomCode(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        val random = SecureRandom()
        return (1..12).map { chars[random.nextInt(chars.length)] }.joinToString("")
    }

    companion object { private const val REQUEST_AUDIO = 501 }
}
