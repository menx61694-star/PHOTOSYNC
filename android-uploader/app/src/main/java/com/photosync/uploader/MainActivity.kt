package com.photosync.uploader

import android.app.AlertDialog
import android.content.ContentValues
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {
    private val client = OkHttpClient.Builder()
        .connectionPool(okhttp3.ConnectionPool(10, 5, TimeUnit.MINUTES))
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .writeTimeout(5, TimeUnit.MINUTES)
        .callTimeout(10, TimeUnit.MINUTES)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val ioExecutor = Executors.newFixedThreadPool(4)
    private val refreshInFlight = AtomicBoolean(false)

    private lateinit var status: TextView
    private lateinit var serverStatus: TextView
    private lateinit var connectionStatusDot: View
    private lateinit var pcDeviceRow: TextView
    private lateinit var serverUrlInput: EditText
    private lateinit var serverPinInput: EditText
    private lateinit var homeServerAddress: TextView
    private lateinit var sentFilesContainer: LinearLayout
    private lateinit var receivedFilesContainer: LinearLayout
    private lateinit var serverSentFilesContainer: LinearLayout
    private lateinit var serverReceivedFilesContainer: LinearLayout
    private lateinit var mainScroll: ScrollView
    private lateinit var serverScroll: ScrollView

    private val handler = Handler(Looper.getMainLooper())
    private val prefs by lazy { getSharedPreferences("photosync", MODE_PRIVATE) }
    @Volatile private var socketGeneration = 0L
    @Volatile private var socketConnected = false
    @Volatile private var socketConnecting = false
    @Volatile private var pinRejected = false

    private val deviceIdentity by lazy { DeviceIdentity(this) }
    private val thumbnailCache by lazy { ThumbnailCache(cacheDir) }
    private val localServer by lazy { (application as PhotoSyncApplication).localServer }

    private var socket: WebSocket? = null
    private var backendServerUrl = ""
    private var started = false
    private var connectionEnabled = false
    private var discoveryInProgress = false
    @Volatile private var embeddedStarting = false
    private var activePairDialogId: String? = null
    private var pendingQr: Pair<String, String>? = null

    private val activeProgressRows = mutableMapOf<String, View>()
    private val activeReceiveTransfers = mutableMapOf<String, String>()

    private val reconnectRunnable = Runnable {
        if (connectionEnabled && !pinRejected && !embeddedStarting && !localServer.isRunning() && backendServerUrl.isNotBlank() && socket == null) {
            connectSocket(backendServerUrl)
        }
    }

    private val pairRequestPoll = object : Runnable {
        override fun run() {
            if (!started) return
            if (localServer.isRunning()) checkPairRequests()
            handler.postDelayed(this, 2000)
        }
    }

    private val receiveRefreshRunnable = object : Runnable {
        override fun run() {
            if (!started) return
            if (!embeddedStarting) refreshLists()
            handler.postDelayed(this, 3000)
        }
    }

    private val picker = registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) uris.forEach { upload(it) }
    }

    private val qrScanner = registerForActivityResult(ScanContract()) { result ->
        val contents = result.contents?.trim().orEmpty()
        if (contents.isBlank()) return@registerForActivityResult
        try {
            val payload = JSONObject(contents)
            if (payload.optString("photosync") != "pc-server") {
                status.text = "Unsupported PhotoSync QR code"
                return@registerForActivityResult
            }
            val url = payload.optString("server_url", "").trim().removeSuffix("/")
            val pin = payload.optString("pairing_pin", "").trim()
            if (url.isBlank()) {
                status.text = "QR code does not contain a PC server URL"
                return@registerForActivityResult
            }
            if (pin.length == 6 && pin.all(Char::isDigit)) {
                pendingQr = url to pin
                if (started) consumePendingQr()
            } else {
                serverUrlInput.setText(url)
                fetchPcPairingPin(url, connectAfterFetch = true)
            }
        } catch (_: Exception) {
            status.text = "Invalid PhotoSync QR code"
        }
    }

    private fun consumePendingQr() {
        val pending = pendingQr ?: return
        pendingQr = null
        serverUrlInput.setText(pending.first)
        serverPinInput.setText(pending.second)
        saveAndConnect(pending.first, pending.second)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.statusText)
        serverStatus = findViewById(R.id.serverStatusText)
        connectionStatusDot = findViewById(R.id.connectionStatusDot)
        pcDeviceRow = findViewById(R.id.pcDeviceRow)
        serverUrlInput = findViewById(R.id.serverUrlInput)
        serverPinInput = findViewById(R.id.serverPinInput)
        sentFilesContainer = findViewById(R.id.sentFilesContainer)
        receivedFilesContainer = findViewById(R.id.receivedFilesContainer)
        serverSentFilesContainer = findViewById(R.id.serverSentFilesContainer)
        serverReceivedFilesContainer = findViewById(R.id.serverReceivedFilesContainer)
        mainScroll = findViewById(R.id.mainScroll)
        serverScroll = findViewById(R.id.serverScroll)
        homeServerAddress = findViewById(R.id.homeServerAddress)

        val savedServer = prefs.getString("server_url", "")?.trim()?.removeSuffix("/") ?: ""
        backendServerUrl = prefs.getString("backend_server_url", "")?.trim()?.removeSuffix("/") ?: ""
        val savedPin = prefs.getString("server_pin", "")?.trim().orEmpty()
        serverPinInput.setText(savedPin)
        if (savedServer.isNotBlank() && !isLocalServerUrl(savedServer)) backendServerUrl = savedServer
        serverUrlInput.setText(backendServerUrl.ifBlank { if (!isLocalServerUrl(savedServer)) savedServer else "" })
        if (backendServerUrl.isNotBlank() && savedPin.length == 6 && savedPin.all(Char::isDigit)) {
            connectionEnabled = true
        }
        applyThemeColor()

        findViewById<Button>(R.id.saveServerButton).setOnClickListener {
            val url = serverUrlInput.text.toString().trim().removeSuffix("/")
            if (url.isBlank()) {
                status.text = "Enter a PC server URL or use Find Server"
                return@setOnClickListener
            }
            val pin = serverPinInput.text.toString().trim()
            if (pin.length == 6 && pin.all(Char::isDigit)) saveAndConnect(url, pin)
            else {
                status.text = "Enter the 6-digit PC Server PIN or scan the QR code"
                serverPinInput.requestFocus()
            }
        }
        findViewById<Button>(R.id.fetchPinButton).setOnClickListener {
            fetchPcPairingPin(serverUrlInput.text.toString().trim().removeSuffix("/"), connectAfterFetch = false)
        }
        findViewById<Button>(R.id.refreshPcPinButton).setOnClickListener {
            refreshPcPairingPin()
        }
        findViewById<Button>(R.id.findServerButton).setOnClickListener { discoverServer() }
        findViewById<Button>(R.id.scanQrButton).setOnClickListener {
            val options = ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Scan the PhotoSync PC Server QR")
                .setBeepEnabled(true)
                .setOrientationLocked(false)
            qrScanner.launch(options)
        }
        findViewById<View>(R.id.seeAllButton).setOnClickListener {
            mainScroll.smoothScrollTo(0, sentFilesContainer.top)
        }
        findViewById<View>(R.id.sentCard).setOnClickListener {
            mainScroll.smoothScrollTo(0, sentFilesContainer.top)
        }
        findViewById<View>(R.id.receivedCard).setOnClickListener {
            mainScroll.smoothScrollTo(0, receivedFilesContainer.top)
        }
        findViewById<Button>(R.id.startEmbeddedButton).setOnClickListener { onEmbeddedStartRequested() }
        findViewById<Button>(R.id.stopEmbeddedButton).setOnClickListener { onEmbeddedStopRequested() }
        findViewById<Button>(R.id.connectServerButton).setOnClickListener {
            val url = serverUrlInput.text.toString().trim().removeSuffix("/")
            if (url.isBlank()) onConnectRequested()
            else {
                val pin = serverPinInput.text.toString().trim()
                if (pin.length == 6 && pin.all(Char::isDigit)) saveAndConnect(url, pin)
                else {
                    status.text = "Enter the 6-digit PC Server PIN or scan the QR code"
                    serverPinInput.requestFocus()
                }
            }
        }
        findViewById<Button>(R.id.disconnectServerButton).setOnClickListener { onDisconnectRequested() }
        findViewById<Button>(R.id.webPairingButton).setOnClickListener { showWebPairingDialog() }
        findViewById<Button>(R.id.refreshPinButton).setOnClickListener { refreshEmbeddedPin() }
        findViewById<View>(R.id.sendFilesAction).setOnClickListener { picker.launch("*/*") }
        findViewById<View>(R.id.receiveFilesAction).setOnClickListener {
            showHomePage()
            mainScroll.post { mainScroll.smoothScrollTo(0, receivedFilesContainer.top) }
            status.text = when {
                localServer.isRunning() -> "Receive area ready — files sent to this phone appear here"
                socketConnected -> "Receive area ready — files sent from the PC appear here"
                else -> "Connect to a PC server or start Embedded Server to receive files"
            }
        }
        findViewById<View>(R.id.showPinButton).setOnClickListener { showWebPairingDialog() }
        findViewById<View>(R.id.copyAddressButton).setOnClickListener {
            val address = if (localServer.isRunning()) localServer.url().orEmpty() else homeServerAddress.text.toString()
            if (address.isNotBlank() && address != "—" && !address.contains("Waiting")) {
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("PhotoSync server", address))
                Toast.makeText(this, "Server address copied", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "No active server address", Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<Button>(R.id.serverSendFilesButton).setOnClickListener {
            if (!localServer.isRunning()) {
                status.text = "Start Embedded Server first"
                return@setOnClickListener
            }
            picker.launch("*/*")
        }
        findViewById<Button>(R.id.serverReceiveFilesButton).setOnClickListener {
            if (!localServer.isRunning()) {
                status.text = "Start Embedded Server first"
                return@setOnClickListener
            }
            refreshEmbeddedServerLists()
            serverScroll.post {
                serverReceivedFilesContainer.requestFocus()
                serverScroll.smoothScrollTo(0, serverReceivedFilesContainer.top)
            }
            status.text = "Received files refreshed"
        }
        findViewById<View>(R.id.bottomHomeButton).setOnClickListener { showHomePage() }
        findViewById<View>(R.id.bottomFilesButton).setOnClickListener {
            if (localServer.isRunning()) {
                showServerPage()
                serverScroll.post { serverScroll.smoothScrollTo(0, serverSentFilesContainer.top) }
            } else {
                showHomePage()
                mainScroll.post { mainScroll.smoothScrollTo(0, sentFilesContainer.top) }
            }
        }
        findViewById<View>(R.id.bottomSendButton).setOnClickListener { picker.launch("*/*") }
        findViewById<View>(R.id.bottomServerButton).setOnClickListener { showServerPage() }
        findViewById<View>(R.id.bottomDevicesButton).setOnClickListener {
            showHomePage()
            mainScroll.post { mainScroll.smoothScrollTo(0, pcDeviceRow.top) }
        }
        findViewById<View>(R.id.clearHistoryButton).setOnClickListener {
            refreshLists()
            status.text = "Refreshed file list"
        }
        refreshHomeServerSummary()
    }

    override fun onStart() {
        super.onStart()
        started = true
        applyThemeColor()
        val storedUrl = prefs.getString("backend_server_url", "")?.trim()?.removeSuffix("/") ?: ""
        val storedPin = prefs.getString("server_pin", "")?.trim().orEmpty()
        if (storedUrl.isBlank() && backendServerUrl.isNotBlank()) {
            // User may have cleared saved server from SettingsActivity.
            disconnectPcSocket("Saved server cleared")
            backendServerUrl = ""
            serverUrlInput.setText("")
            serverPinInput.setText("")
            connectionEnabled = false
        } else if (storedUrl.isNotBlank() && backendServerUrl != storedUrl && !isLocalServerUrl(storedUrl)) {
            backendServerUrl = storedUrl
            serverUrlInput.setText(storedUrl)
            serverPinInput.setText(storedPin)
        }
        consumePendingQr()
        if (connectionEnabled && !pinRejected && !embeddedStarting && !localServer.isRunning() && backendServerUrl.isNotBlank() && socket == null) {
            connectSocket(backendServerUrl)
        }
        handler.removeCallbacks(receiveRefreshRunnable)
        handler.removeCallbacks(pairRequestPoll)
        handler.postDelayed(receiveRefreshRunnable, 1500)
        handler.postDelayed(pairRequestPoll, 1500)
        refreshHomeServerSummary()
    }

    override fun onStop() {
        started = false
        // Pause periodic UI polling while backgrounded, but keep the PC relay
        // WebSocket alive so picking a file, scanning a QR, or switching apps
        // does not drop the live session and cause HTTP 401 upload errors.
        handler.removeCallbacks(receiveRefreshRunnable)
        handler.removeCallbacks(pairRequestPoll)
        super.onStop()
    }

    override fun onDestroy() {
        started = false
        connectionEnabled = false
        handler.removeCallbacksAndMessages(null)
        disconnectPcSocket("Activity destroyed")
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun setStatusDot(color: Int) {
        val bg = connectionStatusDot.background?.mutate()
        if (bg is GradientDrawable) {
            bg.setColor(color)
        } else {
            connectionStatusDot.backgroundTintList = ColorStateList.valueOf(color)
        }
    }

    private fun refreshHomeServerSummary() {
        try {
            val localRunning = localServer.isRunning()
            val embeddedStatus = findViewById<TextView>(R.id.embeddedServerStatus)
            val embeddedAddress = findViewById<TextView>(R.id.embeddedAddressText)
            val otherStatus = findViewById<TextView>(R.id.otherServerStatus)
            val startButton = findViewById<Button>(R.id.startEmbeddedButton)
            val stopButton = findViewById<Button>(R.id.stopEmbeddedButton)
            val connectButton = findViewById<Button>(R.id.connectServerButton)
            val disconnectButton = findViewById<Button>(R.id.disconnectServerButton)

            if (localRunning) {
                val address = localServer.url() ?: "Waiting for network…"
                val pin = localServer.currentPin()
                homeServerAddress.text = address
                embeddedAddress.text = "Web address: $address"
                embeddedStatus.text = "Running • browsers can connect"
                findViewById<TextView>(R.id.showPinButton)?.text = "Pairing PIN: $pin"
                serverStatus.text = "Embedded server running"
                setStatusDot(Color.rgb(25, 195, 125))
                startButton.isEnabled = false
                stopButton.isEnabled = true
                connectButton.isEnabled = true
                disconnectButton.isEnabled = socket != null || socketConnected
                otherStatus.text = if (socketConnected) "PC connected • $backendServerUrl" else "Tap Connect to switch to PC server"
                pcDeviceRow.text = if (socketConnected) {
                    "▰   PC Server\n     ●  Connected ($backendServerUrl)"
                } else {
                    "▰   PC Server\n     ●  Disconnected (Embedded active)"
                }
            } else if (socketConnected && backendServerUrl.isNotBlank()) {
                homeServerAddress.text = backendServerUrl
                embeddedAddress.text = "Web address: unavailable"
                embeddedStatus.text = "Stopped"
                findViewById<TextView>(R.id.showPinButton)?.text = "Pairing PIN: —"
                serverStatus.text = "PC server connected"
                setStatusDot(Color.rgb(25, 195, 125))
                startButton.isEnabled = true
                stopButton.isEnabled = false
                connectButton.isEnabled = true
                disconnectButton.isEnabled = true
                otherStatus.text = "Connected • $backendServerUrl"
                pcDeviceRow.text = "▰   PC Server\n     ●  Connected ($backendServerUrl)"
            } else if (socketConnecting && backendServerUrl.isNotBlank()) {
                homeServerAddress.text = backendServerUrl
                embeddedAddress.text = "Web address: unavailable"
                embeddedStatus.text = "Stopped"
                findViewById<TextView>(R.id.showPinButton)?.text = "Pairing PIN: —"
                serverStatus.text = "Connecting to PC server…"
                setStatusDot(Color.rgb(245, 185, 66))
                startButton.isEnabled = true
                stopButton.isEnabled = false
                connectButton.isEnabled = true
                disconnectButton.isEnabled = true
                otherStatus.text = "Connecting • $backendServerUrl"
                pcDeviceRow.text = "▰   PC Server\n     ●  Connecting…"
            } else {
                homeServerAddress.text = backendServerUrl.ifBlank { "—" }
                embeddedAddress.text = "Web address: unavailable"
                embeddedStatus.text = "Stopped"
                findViewById<TextView>(R.id.showPinButton)?.text = "Pairing PIN: —"
                serverStatus.text = if (pinRejected) "PC Server PIN rejected" else if (backendServerUrl.isNotBlank()) "PC server disconnected" else "No server selected"
                setStatusDot(if (pinRejected) Color.rgb(235, 87, 87) else Color.rgb(150, 162, 180))
                startButton.isEnabled = true
                stopButton.isEnabled = false
                connectButton.isEnabled = true
                disconnectButton.isEnabled = backendServerUrl.isNotBlank() || socket != null
                otherStatus.text = if (pinRejected) "PIN rejected — re-enter PIN or rescan QR" else "Not connected"
                pcDeviceRow.text = "▰   PC Server\n     ●  Waiting for connection"
            }
        } catch (_: Throwable) {
            homeServerAddress.text = "—"
            findViewById<TextView>(R.id.showPinButton)?.text = "Pairing PIN: —"
            serverStatus.text = "No server selected"
        }
    }

    private fun checkPairRequests() {
        val requests = localServer.pendingPairRequests()
        if (requests.isEmpty()) {
            activePairDialogId = null
            return
        }
        val req = requests.first()
        if (activePairDialogId == req.id) return
        activePairDialogId = req.id
        AlertDialog.Builder(this)
            .setTitle("Web Pairing Request")
            .setMessage("A browser at ${req.ip} wants to connect to this phone.\n\nAllow this device to access PhotoSync files?")
            .setNegativeButton("Reject") { _, _ ->
                localServer.rejectPairRequest(req.id)
                activePairDialogId = null
            }
            .setPositiveButton("Allow") { _, _ ->
                if (localServer.approvePairRequest(req.id)) {
                    status.text = "Web device paired ✓"
                    Toast.makeText(this, "Web device connected", Toast.LENGTH_SHORT).show()
                } else {
                    status.text = "Pairing request expired"
                }
                activePairDialogId = null
                refreshHomeServerSummary()
            }
            .setOnCancelListener { activePairDialogId = null }
            .show()
    }

    private fun refreshEmbeddedPin() {
        if (!localServer.isRunning()) {
            status.text = "Start Embedded Server first"
            return
        }
        val newPin = localServer.refreshPin()
        if (newPin.length == 6) {
            status.text = "Embedded server PIN refreshed ✓"
            refreshHomeServerSummary()
        } else {
            status.text = "Unable to refresh Embedded Server PIN"
        }
    }

    private fun showWebPairingDialog() {
        val appServer = localServer
        if (!appServer.isRunning()) {
            AlertDialog.Builder(this)
                .setTitle("Web PIN Pairing")
                .setMessage("Embedded server is stopped. Start it to let browsers connect to this phone.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Start Server") { _, _ -> onEmbeddedStartRequested() }
                .show()
            return
        }

        val clients = appServer.webClients()
        val details = buildString {
            append("Web address: ").append(appServer.url() ?: "waiting for network…")
            append("\n\nPairing PIN: ").append(appServer.currentPin())
            append("\n\nConnected browsers: ").append(clients.size)
            clients.forEach { append("\n• ").append(it.ip).append("  (").append(it.id).append(")") }
        }

        val builder = AlertDialog.Builder(this)
            .setTitle("Web PIN Pairing")
            .setMessage(details)
            .setNegativeButton("Close", null)
            .setNeutralButton("Refresh PIN") { _, _ ->
                appServer.refreshPin()
                refreshHomeServerSummary()
                showWebPairingDialog()
            }

        if (clients.isNotEmpty()) {
            builder.setPositiveButton("Disconnect All") { _, _ ->
                clients.forEach { appServer.disconnectWebClient(it.id) }
                showWebPairingDialog()
            }
        } else {
            builder.setPositiveButton("Stop Server") { _, _ -> onEmbeddedStopRequested() }
        }
        builder.show()
    }

    private fun disconnectPcSocket(reason: String) {
        handler.removeCallbacks(reconnectRunnable)
        socketGeneration++
        socketConnected = false
        socketConnecting = false
        socket?.close(1000, reason)
        socket = null
    }

    fun onEmbeddedStartRequested() {
        try {
            embeddedStarting = true
            disconnectPcSocket("Embedded server selected")
            val appServer = localServer
            ioExecutor.execute {
                try {
                    val startedOk = appServer.start()
                    val url = if (startedOk) appServer.url() else null
                    runOnUiThread {
                        embeddedStarting = false
                        if (startedOk && !url.isNullOrBlank()) {
                            prefs.edit().putString("embedded_server_url", url).apply()
                            status.text = "Embedded server active ✓"
                            handler.postDelayed({
                                if (started && !embeddedStarting && appServer.isRunning()) {
                                    refreshLists()
                                }
                            }, 500)
                        } else {
                            try { appServer.stop() } catch (_: Throwable) {}
                            status.text = "Unable to start embedded server"
                        }
                        refreshHomeServerSummary()
                    }
                } catch (_: Throwable) {
                    try { appServer.stop() } catch (_: Throwable) {}
                    runOnUiThread {
                        embeddedStarting = false
                        status.text = "Embedded server start failed"
                        refreshHomeServerSummary()
                    }
                }
            }
        } catch (_: Throwable) {
            embeddedStarting = false
            status.text = "Unable to start embedded server"
            refreshHomeServerSummary()
        }
    }

    fun onEmbeddedStopRequested() {
        try {
            localServer.stop()
            prefs.edit().remove("embedded_server_url").apply()
            status.text = "Embedded server stopped"
            refreshHomeServerSummary()
        } catch (_: Throwable) {
            status.text = "Embedded server stopped"
            refreshHomeServerSummary()
        }
    }

    fun onConnectRequested() {
        try {
            val url = serverUrlInput.text?.toString()?.trim()?.removeSuffix("/") ?: ""
            if (url.isBlank()) {
                discoverServer()
                return
            }
            saveAndConnect(url)
        } catch (_: Throwable) {
            status.text = "Invalid or unavailable server URL"
            refreshHomeServerSummary()
        }
    }

    fun onDisconnectRequested() {
        connectionEnabled = false
        pinRejected = false
        disconnectPcSocket("User disconnected")
        prefs.edit().remove("server_url").remove("backend_server_url").remove("server_pin").apply()
        backendServerUrl = ""
        serverUrlInput.setText("")
        serverPinInput.setText("")
        status.text = "Disconnected from PC server"
        refreshHomeServerSummary()
    }

    private fun currentServerUrl(): String {
        if (localServer.isRunning()) {
            return localServer.url()?.trim()?.removeSuffix("/") ?: ""
        }
        return backendServerUrl.ifBlank {
            prefs.getString("server_url", serverUrlInput.text.toString().trim().removeSuffix("/"))
                ?.trim()?.removeSuffix("/") ?: ""
        }
    }

    private fun isLocalServerUrl(url: String): Boolean {
        val normalized = url.trim().removeSuffix("/")
        if (normalized.isBlank()) return false
        return try {
            val parsed = java.net.URI(if (normalized.contains("://")) normalized else "http://$normalized")
            val port = if (parsed.port == -1) 80 else parsed.port
            val localHost = localServer.localIpv4()
            port == 18000 && (
                parsed.host == "localhost" ||
                    parsed.host == "127.0.0.1" ||
                    parsed.host == "0.0.0.0" ||
                    (localHost != null && parsed.host == localHost)
                )
        } catch (_: Exception) {
            false
        }
    }

    private fun selectEmbeddedServer(url: String) {
        val normalized = url.trim().removeSuffix("/")
        disconnectPcSocket("Embedded server selected")
        prefs.edit().putString("embedded_server_url", normalized).apply()
        status.text = "Checking embedded server…"
        ioExecutor.execute {
            val running = try { localServer.isRunning() } catch (_: Throwable) { false }
            runOnUiThread {
                if (!started) return@runOnUiThread
                status.text = if (running) "Android local server ready ✓" else "Start Embedded Server from the Server tab"
                refreshHomeServerSummary()
            }
        }
    }

    private fun applyThemeColor() {
        val raw = prefs.getString("theme_color", "#3568EE") ?: "#3568EE"
        try {
            val color = Color.parseColor(raw)
            findViewById<View>(R.id.menuButton)?.backgroundTintList = ColorStateList.valueOf(color)
            findViewById<Button>(R.id.findServerButton)?.backgroundTintList = ColorStateList.valueOf(color)
            findViewById<Button>(R.id.saveServerButton)?.backgroundTintList = ColorStateList.valueOf(color)
        } catch (_: Exception) {}
    }

    private fun fetchPcPairingPin(url: String, connectAfterFetch: Boolean) {
        val normalized = url.trim().removeSuffix("/")
        if (normalized.isBlank()) {
            status.text = "Enter the PC server URL first"
            return
        }
        if (isLocalServerUrl(normalized)) {
            status.text = "Embedded Server uses its own PIN on the Server tab"
            return
        }
        status.text = "Fetching PC server pairing PIN…"
        ioExecutor.execute {
            try {
                val request = requestBuilder("$normalized/api/server-pin").get().build()
                client.newCall(request).execute().use { response ->
                    if (response.code == 403) {
                        runOnUiThread {
                            status.text = "PC Server PIN is protected — open the dashboard on the PC host (localhost) or scan the QR code"
                        }
                        return@use
                    }
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val body = response.body?.string().orEmpty()
                    val pin = JSONObject(body).optString("pairing_pin", "").trim()
                    if (pin.length != 6 || !pin.all(Char::isDigit)) error("PC server did not return a valid 6-digit PIN")
                    runOnUiThread {
                        serverPinInput.setText(pin)
                        status.text = if (connectAfterFetch) "PC pairing PIN received ✓ Connecting…" else "PC pairing PIN received ✓"
                        if (connectAfterFetch) saveAndConnect(normalized, pin)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Could not get PC pairing PIN: ${e.message ?: "server unavailable"}"
                }
            }
        }
    }

    private fun refreshPcPairingPin() {
        val normalized = serverUrlInput.text.toString().trim().removeSuffix("/")
        if (normalized.isBlank() || isLocalServerUrl(normalized)) {
            status.text = "Enter a PC server URL first"
            return
        }
        status.text = "Refreshing PC server PIN…"
        ioExecutor.execute {
            try {
                val request = requestBuilder("$normalized/api/server-pin/refresh")
                    .post("".toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.code == 403) {
                        runOnUiThread {
                            status.text = "PIN refresh requires being paired or using the PC host dashboard"
                        }
                        return@use
                    }
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val pin = JSONObject(response.body?.string().orEmpty()).optString("pairing_pin", "").trim()
                    if (pin.length != 6 || !pin.all(Char::isDigit)) error("PC server returned an invalid PIN")
                    runOnUiThread {
                        serverPinInput.setText(pin)
                        disconnectPcSocket("PC server PIN refreshed")
                        status.text = "PC server PIN refreshed ✓ Reconnecting…"
                        saveAndConnect(normalized, pin)
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    status.text = "Could not refresh PC server PIN: ${e.message ?: "server unavailable"}"
                }
            }
        }
    }

    private fun showHomePage() {
        serverScroll.visibility = View.GONE
        mainScroll.visibility = View.VISIBLE
    }

    private fun showServerPage() {
        mainScroll.visibility = View.GONE
        serverScroll.visibility = View.VISIBLE
        refreshHomeServerSummary()
    }

    private fun saveAndConnect(url: String, pairingPin: String = serverPinInput.text.toString().trim()) {
        try {
            val normalized = url.trim().removeSuffix("/")
            if (normalized.isBlank()) return
            if (isLocalServerUrl(normalized)) {
                selectEmbeddedServer(normalized)
                return
            }
            if (pairingPin.length != 6 || !pairingPin.all(Char::isDigit)) {
                status.text = "Enter the 6-digit PC Server PIN (or scan the QR code)"
                serverPinInput.requestFocus()
                return
            }

            if (localServer.isRunning()) {
                localServer.stop()
                prefs.edit().remove("embedded_server_url").apply()
            }

            backendServerUrl = normalized
            connectionEnabled = true
            pinRejected = false
            serverUrlInput.setText(normalized)
            serverPinInput.setText(pairingPin)
            prefs.edit()
                .putString("server_url", normalized)
                .putString("backend_server_url", normalized)
                .putString("server_pin", pairingPin)
                .apply()

            status.text = "Connecting to PC server…"
            reconnectSocket(normalized)
            refreshHomeServerSummary()
        } catch (_: Throwable) {
            status.text = "Invalid or unavailable server URL"
            refreshHomeServerSummary()
        }
    }

    private fun wsUrl(baseUrl: String = currentServerUrl()): String {
        val base = baseUrl.trim().removeSuffix("/")
        val id = URLEncoder.encode(deviceIdentity.id, "UTF-8")
        val phoneIp = localServer.localIpv4()?.trim().orEmpty()
        val ipParam = if (phoneIp.isNotBlank()) "&device_ip=" + URLEncoder.encode(phoneIp, "UTF-8") else ""
        val pairingPin = prefs.getString("server_pin", "")?.trim().orEmpty()
        val pinParam = if (pairingPin.length == 6 && pairingPin.all(Char::isDigit)) {
            "&pairing_pin=" + URLEncoder.encode(pairingPin, "UTF-8")
        } else ""
        return when {
            base.startsWith("https://") -> "wss://${base.removePrefix("https://")}/ws?device_id=$id$ipParam$pinParam"
            base.startsWith("http://") -> "ws://${base.removePrefix("http://")}/ws?device_id=$id$ipParam$pinParam"
            else -> "ws://$base/ws?device_id=$id$ipParam$pinParam"
        }
    }

    private fun requestBuilder(url: String): Request.Builder =
        Request.Builder().url(url).header("X-PhotoSync-Device-ID", deviceIdentity.id).apply {
            if (isLocalServerUrl(url)) {
                val token = localServer.localAppToken()
                if (token.isNotBlank()) header("X-PhotoSync-Local-Token", token)
            } else {
                val pin = prefs.getString("server_pin", "")?.trim().orEmpty()
                if (pin.isNotBlank()) header("X-PhotoSync-Server-PIN", pin)
            }
        }

    private fun reconnectSocket(serverUrl: String = backendServerUrl.ifBlank { currentServerUrl() }) {
        disconnectPcSocket("Reconnect")
        if (connectionEnabled && !pinRejected && serverUrl.isNotBlank() && !isLocalServerUrl(serverUrl)) {
            connectSocket(serverUrl)
        }
    }

    private fun connectSocket(serverUrl: String = backendServerUrl.ifBlank { currentServerUrl() }) {
        val base = serverUrl.trim().removeSuffix("/")
        if (!connectionEnabled || pinRejected || base.isBlank() || isLocalServerUrl(base)) return
        handler.removeCallbacks(reconnectRunnable)
        val generation = ++socketGeneration
        socket?.cancel()
        socketConnected = false
        socketConnecting = true
        refreshHomeServerSummary()

        socket = client.newWebSocket(requestBuilder(wsUrl(base)).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: okhttp3.Response) {
                runOnUiThread {
                    if (generation != socketGeneration || !connectionEnabled) {
                        webSocket.close(1000, "Stale socket")
                        return@runOnUiThread
                    }
                    socketConnected = true
                    socketConnecting = false
                    pinRejected = false
                    status.text = "Connected to PC server ✓"
                    refreshLists()
                    refreshHomeServerSummary()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val data = JSONObject(text)
                    when (data.optString("type")) {
                        "ping" -> {
                            webSocket.send("{\"type\":\"pong\"}")
                        }
                        "text_message" -> {
                            if (data.optString("sender") == "phone") return
                            val msgText = data.optString("text", "")
                            if (msgText.isNotBlank()) {
                                runOnUiThread {
                                    status.text = "New message: ${msgText.take(80)}"
                                    Toast.makeText(this@MainActivity, "Message received from PC/Web", Toast.LENGTH_SHORT).show()
                                }
                            }
                        }
                        "upload_progress" -> {
                            if (data.optString("source") != "web") return
                            val transferId = data.optString("transfer_id", data.optString("filename"))
                            val filename = data.optString("filename", "Receiving file")
                            val percent = data.optInt("percent", 0).coerceIn(0, 100)
                            runOnUiThread {
                                if (percent >= 100) {
                                    activeReceiveTransfers.remove(transferId)
                                    removeProgressRow(transferId)
                                } else {
                                    activeReceiveTransfers[transferId] = filename
                                    val row = ensureProgressRow(receivedFilesContainer, transferId, "Receiving $filename")
                                    row.second.progress = percent
                                }
                            }
                        }
                        "file_uploaded" -> {
                            val source = data.optString("source", "unknown")
                            val targetDevice = data.optString("device_id", "")
                            if (targetDevice.isNotBlank() && targetDevice != deviceIdentity.id) return
                            val transferId = data.optString("transfer_id", "")
                            runOnUiThread {
                                if (transferId.isNotBlank()) {
                                    activeReceiveTransfers.remove(transferId)
                                    removeProgressRow(transferId)
                                }
                                if (source == "app") addFile(data, sentFilesContainer, "No files sent from this app yet")
                                else addFile(data, receivedFilesContainer, "No files received from web yet")
                            }
                        }
                    }
                } catch (_: Exception) {}
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                val isCurrent = socket === webSocket && generation == socketGeneration
                val authFailure = code == 1008 && reason.contains("pairing PIN", ignoreCase = true)
                runOnUiThread {
                    if (isCurrent) {
                        socket = null
                        socketConnected = false
                        socketConnecting = false
                        if (authFailure) {
                            pinRejected = true
                            status.text = "PC Server PIN rejected — check the PIN on the PC host or rescan QR"
                        } else if (connectionEnabled) {
                            status.text = "Connection closed — reconnecting…"
                        }
                        refreshHomeServerSummary()
                    }
                }
                if (isCurrent && connectionEnabled && !authFailure) {
                    scheduleReconnect()
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: okhttp3.Response?) {
                val isCurrent = socket === webSocket && generation == socketGeneration
                val authFailure = response?.code == 401 || response?.code == 403 ||
                    t.message?.contains("pairing PIN", ignoreCase = true) == true
                runOnUiThread {
                    if (isCurrent) {
                        socket = null
                        socketConnected = false
                        socketConnecting = false
                        if (authFailure) {
                            pinRejected = true
                            status.text = "PC Server PIN rejected — check the PIN on the PC host or rescan QR"
                        } else if (connectionEnabled) {
                            status.text = "Connection failed (${t.message ?: "unreachable"}) — retrying…"
                        }
                        refreshHomeServerSummary()
                    }
                }
                if (isCurrent && connectionEnabled && !authFailure) {
                    scheduleReconnect()
                }
            }
        })
    }

    private fun scheduleReconnect(delayMs: Long = 2500L) {
        if (!connectionEnabled || pinRejected || embeddedStarting || localServer.isRunning() || backendServerUrl.isBlank()) return
        handler.removeCallbacks(reconnectRunnable)
        handler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun localBroadcastAddresses(): List<InetAddress> {
        val result = mutableListOf<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (interfaceAddress in networkInterface.interfaceAddresses) {
                    val address = interfaceAddress.address
                    val broadcast = interfaceAddress.broadcast
                    if (address is Inet4Address && broadcast != null) result.add(broadcast)
                }
            }
        } catch (_: Exception) {}
        return result.distinctBy { it.hostAddress }
    }

    private fun discoverServer() {
        if (discoveryInProgress) return
        discoveryInProgress = true
        status.text = "Searching local network for PhotoSync PC server…"
        ioExecutor.execute {
            var foundUrl: String? = null
            var discoveredPin = ""
            try {
                DatagramSocket().use { udp ->
                    udp.broadcast = true
                    udp.soTimeout = 600
                    val token = "PHOTOSYNC_DISCOVER_V1".toByteArray(Charsets.UTF_8)
                    for (address in localBroadcastAddresses()) {
                        try { udp.send(DatagramPacket(token, token.size, address, 8001)) } catch (_: Exception) {}
                    }
                    val buffer = ByteArray(1024)
                    val deadline = System.currentTimeMillis() + 2500
                    while (System.currentTimeMillis() < deadline) {
                        try {
                            val response = DatagramPacket(buffer, buffer.size)
                            udp.receive(response)
                            val data = JSONObject(String(response.data, 0, response.length, Charsets.UTF_8))
                            if (data.optString("service") == "PHOTOSYNC") {
                                foundUrl = "http://" + response.address.hostAddress + ":" + data.optInt("port", 8000)
                                discoveredPin = data.optString("pairing_pin", "")
                                break
                            }
                        } catch (_: java.net.SocketTimeoutException) {}
                    }
                }
            } catch (_: Exception) {}
            runOnUiThread {
                discoveryInProgress = false
                if (!started) return@runOnUiThread
                val discoveredUrl = foundUrl
                if (discoveredUrl != null) {
                    serverUrlInput.setText(discoveredUrl)
                    if (discoveredPin.length == 6 && discoveredPin.all(Char::isDigit)) {
                        serverPinInput.setText(discoveredPin)
                        saveAndConnect(discoveredUrl, discoveredPin)
                    } else {
                        val existingPin = serverPinInput.text.toString().trim()
                        if (existingPin.length == 6 && existingPin.all(Char::isDigit)) {
                            saveAndConnect(discoveredUrl, existingPin)
                        } else {
                            status.text = "Found PC server at $discoveredUrl — enter the 6-digit PC PIN or scan QR"
                            showFoundServerPinDialog(discoveredUrl)
                        }
                    }
                } else {
                    status.text = "No PC server found — enter URL manually or check firewall (UDP 8001)"
                }
            }
        }
    }

    private fun showFoundServerPinDialog(serverUrl: String) {
        val pinField = EditText(this).apply {
            hint = "6-digit PC Server PIN"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            setSingleLine(true)
            setPadding(dp(16), dp(12), dp(16), dp(12))
        }
        AlertDialog.Builder(this)
            .setTitle("PC Server Found")
            .setMessage("Found $serverUrl\n\nEnter the 6-digit PIN shown at the top of your PC dashboard (localhost), or tap Scan QR.")
            .setView(pinField)
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Scan QR") { _, _ ->
                val options = ScanOptions()
                    .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    .setPrompt("Scan the PhotoSync PC Server QR")
                    .setBeepEnabled(true)
                    .setOrientationLocked(false)
                qrScanner.launch(options)
            }
            .setPositiveButton("Connect") { _, _ ->
                val entered = pinField.text.toString().trim()
                if (entered.length == 6 && entered.all(Char::isDigit)) {
                    saveAndConnect(serverUrl, entered)
                } else {
                    status.text = "Enter the 6-digit PC Server PIN to connect"
                    serverPinInput.requestFocus()
                }
            }
            .show()
    }

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) return c.getString(0)
        }
        return "file_${System.currentTimeMillis()}"
    }

    private fun ensureProgressRow(container: LinearLayout, key: String, label: String): Pair<View, ProgressBar> {
        val existing = activeProgressRows[key]
        if (existing != null) {
            val bar = existing.findViewWithTag<ProgressBar>("progress_bar")
            if (bar != null) return existing to bar
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setBackgroundColor(0xFF172235.toInt())
        }
        val text = TextView(this).apply {
            this.text = label
            textSize = 13f
            setTextColor(Color.WHITE)
        }
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            tag = "progress_bar"
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8)).apply { topMargin = dp(6) }
        }
        row.addView(text)
        row.addView(bar)
        activeProgressRows[key] = row
        container.addView(row, 0)
        return row to bar
    }

    private fun removeProgressRow(key: String) {
        val row = activeProgressRows.remove(key) ?: return
        (row.parent as? ViewGroup)?.removeView(row)
    }

    private fun upload(uri: Uri) {
        val originalName = displayName(uri)

        if (localServer.isRunning()) {
            val progressKey = "embedded_app_${System.nanoTime()}"
            val targetContainer = if (serverScroll.visibility == View.VISIBLE) serverSentFilesContainer else sentFilesContainer
            runOnUiThread { ensureProgressRow(targetContainer, progressKey, "Sending $originalName") }
            ioExecutor.execute {
                try {
                    localServer.storeAppFile(contentResolver, uri, originalName) { sent, total ->
                        val percent = if (total > 0L) ((sent * 100L) / total).toInt().coerceIn(0, 100) else 0
                        handler.post {
                            activeProgressRows[progressKey]
                                ?.findViewWithTag<ProgressBar>("progress_bar")
                                ?.progress = percent
                        }
                    }
                    runOnUiThread {
                        removeProgressRow(progressKey)
                        status.text = "Sent to Embedded Server ✓ $originalName"
                    }
                    refreshLists()
                } catch (e: Exception) {
                    runOnUiThread {
                        removeProgressRow(progressKey)
                        status.text = "Embedded send failed: ${e.message}"
                    }
                }
            }
            return
        }

        val serverUrl = backendServerUrl.ifBlank {
            val current = currentServerUrl()
            if (isLocalServerUrl(current)) "" else current
        }
        if (serverUrl.isBlank() || isLocalServerUrl(serverUrl)) {
            runOnUiThread { status.text = "Connect to the PC server or start Embedded Server first" }
            return
        }

        val progressKey = "app_${System.nanoTime()}"
        runOnUiThread { ensureProgressRow(sentFilesContainer, progressKey, "Sending $originalName") }

        ioExecutor.execute {
            try {
                val startMs = System.currentTimeMillis()
                runOnUiThread { status.text = "Sending $originalName…" }
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                var lastUiMs = 0L
                val body = UriStreamRequestBody(contentResolver, uri, mime.toMediaType()) { sent, total ->
                    val now = System.currentTimeMillis()
                    if (now - lastUiMs >= 150L || (total > 0L && sent >= total)) {
                        lastUiMs = now
                        val percent = if (total > 0L) ((sent * 100L) / total).toInt().coerceIn(0, 100) else 0
                        val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                        val speed = if (elapsedSec > 0.2) formatSize((sent / elapsedSec).toLong()) + "/s" else ""
                        handler.post {
                            activeProgressRows[progressKey]
                                ?.findViewWithTag<ProgressBar>("progress_bar")
                                ?.progress = percent
                            if (speed.isNotBlank()) status.text = "Sending $originalName • $percent% ($speed)"
                        }
                    }
                }
                // Stream raw bytes directly to /upload-stream to bypass python-multipart
                // temp-file buffering on the PC server (~2x faster on large files).
                val encodedName = URLEncoder.encode(originalName, "UTF-8")
                val encodedDevice = URLEncoder.encode(deviceIdentity.id, "UTF-8")
                val request = requestBuilder("$serverUrl/upload-stream?source=app&filename=$encodedName&device_id=$encodedDevice")
                    .header("Content-Type", mime)
                    .post(body)
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val detail = response.body?.string().orEmpty().take(300)
                        error("HTTP ${response.code}${if (detail.isBlank()) "" else ": $detail"}")
                    }
                }
                runOnUiThread {
                    removeProgressRow(progressKey)
                    status.text = "Sent ✓ $originalName"
                }
                refreshLists()
            } catch (e: Exception) {
                runOnUiThread {
                    removeProgressRow(progressKey)
                    status.text = "Send failed: ${e.message}"
                }
            }
        }
    }

    private fun refreshLists() {
        if (embeddedStarting) return
        if (localServer.isRunning()) {
            refreshEmbeddedServerLists()
            return
        }
        if (!socketConnected && backendServerUrl.isBlank()) return
        if (!refreshInFlight.compareAndSet(false, true)) return
        val serverUrl = currentServerUrl()
        if (serverUrl.isBlank()) {
            refreshInFlight.set(false)
            return
        }
        ioExecutor.execute {
            try {
                val appFiles = fetchFileList(serverUrl, "app")
                val receivedFiles = fetchFileList(serverUrl, "received")
                runOnUiThread {
                    if (!started) return@runOnUiThread
                    if (appFiles != null) renderFiles(appFiles, sentFilesContainer, "No files sent from this app yet")
                    if (receivedFiles != null) {
                        renderFiles(receivedFiles, receivedFilesContainer, "No files received from web yet")
                        reconcileReceiveProgress(receivedFiles)
                    }
                }
            } finally {
                refreshInFlight.set(false)
            }
        }
    }

    private fun fetchFileList(serverUrl: String, source: String): JSONArray? {
        return try {
            val request = requestBuilder("$serverUrl/files?source=$source").get().build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val json = response.body?.string().orEmpty()
                JSONArray(if (json.isBlank()) "[]" else json)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun refreshEmbeddedServerLists() {
        if (!refreshInFlight.compareAndSet(false, true)) return
        ioExecutor.execute {
            try {
                val sent = localServer.listFilesForApp("app")
                val received = localServer.listFilesForApp("received")
                runOnUiThread {
                    if (!started) return@runOnUiThread
                    renderFiles(sent, sentFilesContainer, "No files sent from this app yet")
                    renderFiles(received, receivedFilesContainer, "No files received from web yet")
                    renderFiles(sent, serverSentFilesContainer, "No files sent from this phone yet")
                    renderFiles(received, serverReceivedFilesContainer, "No files received from web yet")
                }
            } finally {
                refreshInFlight.set(false)
            }
        }
    }

    private fun reconcileReceiveProgress(files: JSONArray) {
        if (activeReceiveTransfers.isEmpty()) return
        val completedNames = HashSet<String>()
        for (i in 0 until files.length()) {
            files.optJSONObject(i)?.optString("filename", "")?.takeIf { it.isNotBlank() }?.let(completedNames::add)
        }
        val completed = activeReceiveTransfers.filterValues { completedNames.contains(it) }.keys.toList()
        for (id in completed) {
            activeReceiveTransfers.remove(id)
            removeProgressRow(id)
        }
    }

    private fun addFile(item: JSONObject, container: LinearLayout, emptyText: String) {
        val stored = item.optString("stored_filename", "")
        if (stored.isBlank() || findRow(container, stored) != null) return
        removeEmptyMessage(container, emptyText)
        container.addView(createFileRow(item).apply { tag = stored }, 0)
    }

    private fun findRow(container: LinearLayout, stored: String): View? {
        for (i in 0 until container.childCount) {
            if (container.getChildAt(i).tag == stored) return container.getChildAt(i)
        }
        return null
    }

    private fun removeEmptyMessage(container: LinearLayout, emptyText: String) {
        for (i in container.childCount - 1 downTo 0) {
            val child = container.getChildAt(i)
            if (child is TextView && child.tag == "__empty__" && child.text == emptyText) {
                container.removeViewAt(i)
            }
        }
    }

    private fun renderFiles(files: JSONArray, container: LinearLayout, emptyText: String) {
        val incoming = LinkedHashMap<String, JSONObject>()
        for (i in 0 until files.length()) {
            files.optJSONObject(i)?.let { item ->
                item.optString("stored_filename", "").takeIf { it.isNotBlank() }?.let { incoming[it] = item }
            }
        }
        val existingRows = mutableMapOf<String, View>()
        for (i in container.childCount - 1 downTo 0) {
            val child = container.getChildAt(i)
            val stored = child.tag as? String
            if (stored != null && stored != "__empty__") {
                existingRows[stored] = child
                if (!incoming.containsKey(stored)) container.removeViewAt(i)
            }
        }
        if (incoming.isEmpty()) {
            if (existingRows.isEmpty() && container.childCount == 0) {
                container.addView(TextView(this).apply {
                    text = emptyText
                    tag = "__empty__"
                    setTextColor(Color.rgb(104, 116, 138))
                    setPadding(0, dp(8), 0, dp(8))
                })
            }
            return
        }
        removeEmptyMessage(container, emptyText)
        // Iterate reversed when inserting at index 0 so newest-first order is preserved.
        for ((stored, item) in incoming.entries.toList().asReversed()) {
            if (existingRows[stored] == null) {
                container.addView(createFileRow(item).apply { tag = stored }, 0)
            }
        }
    }

    private fun isViewableInFileViewer(name: String, mime: String, type: String): Boolean {
        val lower = name.lowercase()
        return type == "pdf" || type == "video" ||
            mime == "application/pdf" || lower.endsWith(".pdf") ||
            mime.startsWith("video/") || lower.matches(Regex(".*\\.(mp4|mkv|webm|3gp|mov|avi)$")) ||
            mime.startsWith("audio/") || lower.matches(Regex(".*\\.(mp3|wav|m4a|aac|ogg|flac)$"))
    }

    private fun createFileRow(item: JSONObject): LinearLayout {
        val name = item.optString("filename", "file")
        val path = item.optString("url", "")
        val size = item.optLong("size", 0L)
        val type = item.optString("type", "file")
        val source = if (path.contains("/received/")) "received" else "app"
        val storedName = item.optString("stored_filename", "")
        val mime = item.optString("content_type", "application/octet-stream")
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            setOnClickListener {
                when {
                    type == "image" -> showImagePreview(path, name, mime)
                    isViewableInFileViewer(name, mime, type) -> {
                        val fullUrl = buildFileUrl(path)
                        val isLocal = localServer.isRunning()
                        startActivity(
                            Intent(this@MainActivity, FileViewerActivity::class.java)
                                .putExtra("name", name)
                                .putExtra("url", fullUrl)
                                .putExtra("mime", mime)
                                .putExtra("local", isLocal)
                        )
                    }
                    else -> downloadFile(path, name, mime)
                }
            }
        }
        if (type == "image") {
            val fullUrl = buildFileUrl(path)
            val image = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(0xFF2B2B2B.toInt())
                contentDescription = name
                tag = "thumbnail:$fullUrl"
            }
            row.addView(image)
            val localFile = if (localServer.isRunning() && storedName.isNotBlank()) localServer.localFileForApp(source, storedName) else null
            loadThumbnail(fullUrl, image, localFile)
        } else {
            val iconText = when {
                type == "video" || mime.startsWith("video/") -> "🎬"
                type == "pdf" || name.lowercase().endsWith(".pdf") -> "PDF"
                mime.startsWith("audio/") -> "♪"
                else -> "📄"
            }
            row.addView(TextView(this).apply {
                text = iconText
                textSize = if (iconText == "PDF") 16f else 28f
                gravity = Gravity.CENTER
                setTextColor(Color.rgb(49, 91, 234))
                layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
            })
        }
        row.addView(TextView(this).apply {
            text = "$name\n${formatSize(size)}"
            textSize = 14f
            setTextColor(Color.rgb(23, 33, 58))
            setPadding(dp(12), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        return row
    }

    private fun buildFileUrl(path: String): String {
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        val base = currentServerUrl()
        if (base.isBlank()) return path
        return "$base${if (path.startsWith("/")) path else "/$path"}"
    }

    private fun calculateInSampleSize(options: BitmapFactory.Options, reqWidth: Int, reqHeight: Int): Int {
        val height = options.outHeight
        val width = options.outWidth
        var inSampleSize = 1
        if (height > reqHeight || width > reqWidth) {
            val halfHeight = height / 2
            val halfWidth = width / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        return inSampleSize.coerceAtLeast(1)
    }

    private fun decodeSampledBitmapFromFile(file: File, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds, maxDim, maxDim)
        }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    private fun decodeSampledBitmapFromBytes(bytes: ByteArray, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = calculateInSampleSize(bounds, maxDim, maxDim)
        }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    private fun loadThumbnail(url: String, image: ImageView, localFile: File? = null) {
        ioExecutor.execute {
            val cached = thumbnailCache.get(url)
            if (cached != null) {
                runOnUiThread {
                    if (image.tag == "thumbnail:$url" && image.parent != null) image.setImageBitmap(cached)
                }
                return@execute
            }
            try {
                val bitmap = if (localFile != null) {
                    decodeSampledBitmapFromFile(localFile, 240)
                } else {
                    client.newCall(requestBuilder(url).get().build()).execute().use { response ->
                        if (!response.isSuccessful) return@use null
                        val bytes = response.body?.bytes() ?: return@use null
                        decodeSampledBitmapFromBytes(bytes, 240)
                    }
                }
                if (bitmap != null) {
                    thumbnailCache.put(url, bitmap)
                    runOnUiThread {
                        if (image.tag == "thumbnail:$url" && image.parent != null) image.setImageBitmap(bitmap)
                    }
                }
            } catch (_: Exception) {}
        }
    }

    private fun showImagePreview(path: String, name: String, mime: String) {
        if (currentServerUrl().isBlank() || path.isBlank()) return
        val fullUrl = buildFileUrl(path)
        val imageView = ImageView(this).apply {
            adjustViewBounds = true
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(8), dp(8), dp(8), dp(8))
            minimumHeight = dp(220)
            contentDescription = name
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(name)
            .setView(imageView)
            .setNegativeButton("Close", null)
            .setPositiveButton("Download") { _, _ -> downloadFile(path, name, mime) }
            .create()
        dialog.show()
        val source = if (path.contains("/received/")) "received" else "app"
        val storedName = try {
            URLDecoder.decode(path.substringAfterLast("/"), "UTF-8")
        } catch (_: Exception) {
            path.substringAfterLast("/")
        }
        val localFile = if (localServer.isRunning()) localServer.localFileForApp(source, storedName) else null
        ioExecutor.execute {
            try {
                val bitmap = if (localFile != null) {
                    decodeSampledBitmapFromFile(localFile, 1600)
                } else {
                    client.newCall(requestBuilder(fullUrl).get().build()).execute().use { response ->
                        if (!response.isSuccessful) return@use null
                        val bytes = response.body?.bytes() ?: return@use null
                        decodeSampledBitmapFromBytes(bytes, 1600)
                    }
                }
                if (bitmap != null) runOnUiThread { if (dialog.isShowing) imageView.setImageBitmap(bitmap) }
            } catch (_: Exception) {}
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        if (bytes < 1024 * 1024) return "${bytes / 1024} KB"
        return "${bytes / (1024 * 1024)} MB"
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun downloadFile(path: String, name: String, mime: String) {
        if (currentServerUrl().isBlank() || path.isBlank()) {
            Toast.makeText(this, "Server not connected", Toast.LENGTH_SHORT).show()
            return
        }
        val fullUrl = buildFileUrl(path)
        val progressKey = "download_${System.nanoTime()}"
        val targetContainer = if (serverScroll.visibility == View.VISIBLE) serverReceivedFilesContainer else receivedFilesContainer
        runOnUiThread { ensureProgressRow(targetContainer, progressKey, "Downloading $name") }
        ioExecutor.execute {
            try {
                client.newCall(requestBuilder(fullUrl).get().build()).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val body = response.body ?: error("Empty file")
                    val total = body.contentLength()
                    var received = 0L
                    var lastPost = 0L
                    val safeFileName = File(name).name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "download" }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeFileName)
                            put(MediaStore.Downloads.MIME_TYPE, mime.ifBlank { "application/octet-stream" })
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PhotoSync")
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: error("Cannot create download")
                        try {
                            contentResolver.openOutputStream(uri).use { output ->
                                requireNotNull(output) { "Cannot open download" }
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(1024 * 1024)
                                    while (true) {
                                        val read = input.read(buffer)
                                        if (read <= 0) break
                                        output.write(buffer, 0, read)
                                        received += read
                                        val now = System.currentTimeMillis()
                                        if (total > 0 && (now - lastPost >= 150L || received >= total)) {
                                            lastPost = now
                                            val pct = ((received * 100L) / total).toInt().coerceIn(0, 100)
                                            handler.post {
                                                activeProgressRows[progressKey]?.findViewWithTag<ProgressBar>("progress_bar")?.progress = pct
                                            }
                                        }
                                    }
                                }
                            }
                            contentResolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                        } catch (e: Exception) {
                            contentResolver.delete(uri, null, null)
                            throw e
                        }
                    } else {
                        val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                        dir.mkdirs()
                        var dest = File(dir, safeFileName)
                        var n = 1
                        while (dest.exists()) dest = File(dir, "${n++}_$safeFileName")
                        try {
                            FileOutputStream(dest).use { output ->
                                body.byteStream().use { input ->
                                    val buffer = ByteArray(1024 * 1024)
                                    while (true) {
                                        val read = input.read(buffer)
                                        if (read <= 0) break
                                        output.write(buffer, 0, read)
                                        received += read
                                        val now = System.currentTimeMillis()
                                        if (total > 0 && (now - lastPost >= 150L || received >= total)) {
                                            lastPost = now
                                            val pct = ((received * 100L) / total).toInt().coerceIn(0, 100)
                                            handler.post {
                                                activeProgressRows[progressKey]?.findViewWithTag<ProgressBar>("progress_bar")?.progress = pct
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            dest.delete()
                            throw e
                        }
                    }
                    runOnUiThread { Toast.makeText(this, "Downloaded: $safeFileName", Toast.LENGTH_SHORT).show() }
                }
            } catch (e: Exception) {
                runOnUiThread { Toast.makeText(this, "Download failed: ${e.message}", Toast.LENGTH_LONG).show() }
            } finally {
                runOnUiThread { removeProgressRow(progressKey) }
            }
        }
    }

    private class UriStreamRequestBody(
        private val resolver: android.content.ContentResolver,
        private val uri: Uri,
        private val mediaType: MediaType,
        private val onProgress: (Long, Long) -> Unit
    ) : RequestBody() {
        private val cachedLength: Long by lazy {
            try {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it >= 0L } ?: -1L else -1L
                } ?: -1L
            } catch (_: Exception) {
                -1L
            }
        }

        override fun contentType(): MediaType = mediaType

        override fun contentLength(): Long = cachedLength

        override fun writeTo(sink: BufferedSink) {
            val total = cachedLength
            var written = 0L
            resolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Unable to open file" }
                val buffer = ByteArray(1024 * 1024)
                var nextProgress = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    sink.write(buffer, 0, read)
                    written += read
                    if (written >= nextProgress || (total > 0L && written >= total)) {
                        onProgress(written, total)
                        nextProgress = written + 512L * 1024L
                    }
                }
                if (total > 0L && written != total) {
                    throw java.io.EOFException("File changed or ended early during upload ($written/$total bytes)")
                }
            }
        }
    }
}
