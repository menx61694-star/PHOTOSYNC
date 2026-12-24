package com.photosync.uploader

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class PeerActivity : AppCompatActivity() {

    companion object {
        private const val DISCOVERY_PORT = 47777
        private const val PROTOCOL = "PHOTOSYNC_PEER_V1"
        private const val DISCOVERY_INTERVAL_MS = 4000L
        private const val DISCOVERY_WINDOW_MS = 2500L
        private const val PEER_TTL_MS = 15_000L
        private const val SOCKET_TIMEOUT_MS = 60_000
        private const val CONNECT_TIMEOUT_MS = 7_000
        private const val PROGRESS_INTERVAL_MS = 150L
        private const val MAX_RECEIVE_WORKERS = 4
    }

    private lateinit var status: TextView
    private lateinit var transferStatus: TextView
    private lateinit var devicesContainer: LinearLayout
    private lateinit var sentFilesContainer: LinearLayout
    private lateinit var receivedFilesContainer: LinearLayout
    private lateinit var progressBar: ProgressBar

    private val handler = Handler(Looper.getMainLooper())
    private val devices = ConcurrentHashMap<String, Peer>()
    private val discoveryRunning = AtomicBoolean(false)
    private val sendExecutor = Executors.newSingleThreadExecutor()
    private val receiveExecutor = Executors.newFixedThreadPool(MAX_RECEIVE_WORKERS)

    @Volatile private var running = false
    private var tcpServer: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var selectedPeer: Peer? = null

    private data class Peer(
        val name: String,
        val address: String,
        val port: Int,
        val lastSeen: Long = System.currentTimeMillis()
    ) {
        val key: String get() = "$address:$port"
    }

    private val picker = registerForActivityResult(
        ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        val peer = selectedPeer
        if (peer == null) {
            Toast.makeText(this, "Select a phone first", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        if (uris.isEmpty()) return@registerForActivityResult
        uris.forEach { uri -> sendFile(peer, uri) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_peer)

        status = findViewById(R.id.peerStatus)
        transferStatus = findViewById(R.id.peerTransferStatus)
        devicesContainer = findViewById(R.id.peerDevices)
        sentFilesContainer = findViewById(R.id.peerSentFiles)
        receivedFilesContainer = findViewById(R.id.peerReceivedFiles)
        progressBar = findViewById(R.id.peerProgress)

        showEmptyState(sentFilesContainer, "No files sent yet")
        showEmptyState(receivedFilesContainer, "No files received yet")

        findViewById<Button>(R.id.peerBack).setOnClickListener { finish() }
        findViewById<Button>(R.id.peerRefresh).setOnClickListener { discover() }
        findViewById<Button>(R.id.peerSend).setOnClickListener {
            if (selectedPeer == null) {
                Toast.makeText(this, "Select a phone first", Toast.LENGTH_SHORT).show()
            } else {
                picker.launch("*/*")
            }
        }
    }

    override fun onStart() {
        super.onStart()
        running = true
        startServers()
        handler.postDelayed({ if (running) discover() }, 600L)
        handler.postDelayed(discoveryLoop, DISCOVERY_INTERVAL_MS)
    }

    override fun onStop() {
        running = false
        handler.removeCallbacks(discoveryLoop)
        try { tcpServer?.close() } catch (_: Exception) {}
        try { udpSocket?.close() } catch (_: Exception) {}
        tcpServer = null
        udpSocket = null
        discoveryRunning.set(false)
        super.onStop()
    }

    override fun onDestroy() {
        running = false
        handler.removeCallbacksAndMessages(null)
        sendExecutor.shutdownNow()
        receiveExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun uiIfAlive(action: () -> Unit) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) action()
        }
    }

    private val discoveryLoop = object : Runnable {
        override fun run() {
            if (!running) return
            discover()
            handler.postDelayed(this, DISCOVERY_INTERVAL_MS)
        }
    }

    private fun startServers() {
        Thread({
            try {
                val server = ServerSocket()
                server.reuseAddress = true
                server.bind(InetSocketAddress(0))
                tcpServer = server

                uiIfAlive {
                    if (running) status.text = "Ready • Direct transfer enabled"
                }

                while (running && !server.isClosed) {
                    val client = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    try {
                        receiveExecutor.execute { receiveFile(client) }
                    } catch (_: Throwable) {
                        try { client.close() } catch (_: Exception) {}
                    }
                }
            } catch (_: Exception) {
                if (running) {
                    uiIfAlive { status.text = "Direct transfer server unavailable" }
                }
            }
        }, "Peer-TCP-Accept").start()

        Thread({
            try {
                val socket = DatagramSocket(null)
                socket.reuseAddress = true
                socket.broadcast = true
                socket.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), DISCOVERY_PORT))
                socket.soTimeout = 1000
                udpSocket = socket

                val buffer = ByteArray(1024)
                while (running && !socket.isClosed) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        socket.receive(packet)
                        val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                        if (text != PROTOCOL) continue

                        val port = tcpServer?.localPort ?: continue
                        val response = JSONObject().apply {
                            put("protocol", PROTOCOL)
                            put("name", android.os.Build.MODEL ?: "Android")
                            put("port", port)
                        }.toString().toByteArray(Charsets.UTF_8)

                        socket.send(
                            DatagramPacket(
                                response,
                                response.size,
                                packet.address,
                                packet.port
                            )
                        )
                    } catch (_: java.net.SocketTimeoutException) {
                    }
                }
            } catch (_: Exception) {
                if (running) {
                    uiIfAlive { status.text = "Phone discovery unavailable" }
                }
            }
        }, "Peer-UDP-Listen").start()
    }

    private fun discover() {
        if (!running || !discoveryRunning.compareAndSet(false, true)) return

        Thread({
            try {
                val found = mutableMapOf<String, Peer>()
                val selfIps = localIpv4Addresses()
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 700
                    val request = PROTOCOL.toByteArray(Charsets.UTF_8)

                    for (address in broadcastAddresses()) {
                        try {
                            socket.send(DatagramPacket(request, request.size, address, DISCOVERY_PORT))
                        } catch (_: Exception) {}
                    }

                    val deadline = System.currentTimeMillis() + DISCOVERY_WINDOW_MS
                    while (running && System.currentTimeMillis() < deadline) {
                        try {
                            val packet = DatagramPacket(ByteArray(1024), 1024)
                            socket.receive(packet)
                            val json = JSONObject(String(packet.data, 0, packet.length, Charsets.UTF_8))
                            if (json.optString("protocol") != PROTOCOL) continue

                            val address = packet.address.hostAddress ?: continue
                            val port = json.optInt("port", 0)
                            if (port <= 0 || selfIps.contains(address)) continue

                            val peer = Peer(
                                json.optString("name", "Android"),
                                address,
                                port,
                                System.currentTimeMillis()
                            )
                            found[peer.key] = peer
                        } catch (_: java.net.SocketTimeoutException) {
                        } catch (_: Exception) {}
                    }
                }

                uiIfAlive {
                    if (running) mergeDevices(found.values.toList())
                }
            } finally {
                discoveryRunning.set(false)
            }
        }, "Peer-Discover").start()
    }

    private fun broadcastAddresses(): List<InetAddress> {
        val result = mutableListOf<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp || networkInterface.isLoopback) continue
                for (interfaceAddress in networkInterface.interfaceAddresses) {
                    if (interfaceAddress.address is Inet4Address && interfaceAddress.broadcast != null) {
                        result.add(interfaceAddress.broadcast)
                    }
                }
            }
        } catch (_: Exception) {}
        return result.distinctBy { it.hostAddress }
    }

    private fun localIpv4Addresses(): Set<String> {
        val result = mutableSetOf<String>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val networkInterface = interfaces.nextElement()
                if (!networkInterface.isUp) continue
                for (interfaceAddress in networkInterface.interfaceAddresses) {
                    val addr = interfaceAddress.address
                    if (addr is Inet4Address && !addr.hostAddress.isNullOrBlank()) {
                        result.add(addr.hostAddress!!)
                    }
                }
            }
        } catch (_: Exception) {}
        return result
    }

    private fun mergeDevices(found: List<Peer>) {
        val now = System.currentTimeMillis()
        found.forEach { peer -> devices[peer.key] = peer }
        devices.entries.removeIf { (_, peer) -> now - peer.lastSeen > PEER_TTL_MS }

        val selectedKey = selectedPeer?.key
        if (selectedKey != null) {
            selectedPeer = devices[selectedKey]
        }

        devicesContainer.removeAllViews()
        val current = devices.values.sortedWith(compareBy({ it.name.lowercase() }, { it.address }))

        if (current.isEmpty()) {
            devicesContainer.addView(TextView(this).apply {
                text = "No nearby PhotoSync phones found\nKeep both phones on the same Wi-Fi network."
                setPadding(8, 16, 8, 16)
                setTextColor(0xFFB9C7D9.toInt())
            })
            if (selectedPeer == null) status.text = "Searching local network…"
            return
        }

        if (selectedPeer == null) {
            status.text = "${current.size} phone${if (current.size == 1) "" else "s"} found"
        }

        current.forEach { peer ->
            val button = Button(this).apply {
                text = "${peer.name}\n${peer.address}:${peer.port}"
                tag = peer.key
                isAllCaps = false
                setOnClickListener {
                    selectedPeer = peer
                    status.text = "Selected target: ${peer.name} (${peer.address})"
                    refreshSelection(peer)
                }
            }
            button.alpha = if (selectedPeer?.key == peer.key) 1f else 0.72f
            devicesContainer.addView(button)
        }
    }

    private fun refreshSelection(selected: Peer) {
        for (i in 0 until devicesContainer.childCount) {
            val child = devicesContainer.getChildAt(i) as? Button ?: continue
            child.alpha = if (child.tag == selected.key) 1f else 0.72f
        }
    }

    private fun sanitizeFileName(raw: String?): String =
        File(raw ?: "received_file").name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_').take(180).ifBlank { "received_file" }

    private fun fileName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) {
                return sanitizeFileName(cursor.getString(0))
            }
        }
        return "file_${System.currentTimeMillis()}"
    }

    private fun queryFileSize(uri: Uri): Long {
        return try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    cursor.getLong(0).takeIf { it >= 0L } ?: -1L
                } else -1L
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes B"
        if (bytes < 1024L * 1024L) return "${bytes / 1024L} KB"
        if (bytes < 1024L * 1024L * 1024L) return "${bytes / (1024L * 1024L)} MB"
        return "${bytes / (1024L * 1024L * 1024L)} GB"
    }

    private fun showEmptyState(container: LinearLayout, text: String) {
        container.removeAllViews()
        container.addView(TextView(this).apply {
            this.text = text
            textSize = 13f
            setTextColor(0xFFB9C7D9.toInt())
            setPadding(8, 12, 8, 12)
        })
    }

    private fun addTransferRow(container: LinearLayout, direction: String, name: String, size: Long) {
        if (container.childCount == 1 && container.getChildAt(0) is TextView) {
            container.removeAllViews()
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(10, 10, 10, 10)
            setBackgroundColor(0xFF172235.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = 6 }
        }
        row.addView(TextView(this).apply {
            text = if (direction == "Sent") "↑" else "↓"
            textSize = 24f
            setTextColor(0xFFBDA4FF.toInt())
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(42, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        row.addView(TextView(this).apply {
            text = "$name\n$direction • ${formatSize(size)}"
            textSize = 14f
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        container.addView(row, 0)
    }

    private fun writeUtf8Line(output: OutputStream, line: String) {
        output.write((line + "\n").toByteArray(Charsets.UTF_8))
        output.flush()
    }

    private fun readUtf8Line(input: InputStream): String {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) error("Connection closed")
            if (b == '\n'.code) {
                val bytes = buffer.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.UTF_8)
            }
            if (buffer.size() > 64 * 1024) error("Header too large")
            buffer.write(b)
        }
    }

    private fun sendFile(peer: Peer, uri: Uri) {
        try {
            sendExecutor.execute {
                val name = fileName(uri)
                var tempFile: File? = null
                try {
                    val knownSize = queryFileSize(uri)
                    val totalSize: Long
                    if (knownSize >= 0L) {
                        totalSize = knownSize
                    } else {
                        val localFile = File(cacheDir, "peer_${System.currentTimeMillis()}_$name")
                        tempFile = localFile
                        contentResolver.openInputStream(uri).use { input ->
                            requireNotNull(input) { "Unable to open file" }
                            localFile.outputStream().use { output -> input.copyTo(output) }
                        }
                        totalSize = localFile.length()
                    }

                    var lastError: Exception? = null
                    for (attempt in 0 until 2) {
                        try {
                            sendFileOnce(peer, uri, tempFile, totalSize, name)
                            lastError = null
                            uiIfAlive {
                                addTransferRow(sentFilesContainer, "Sent", name, totalSize)
                                progressBar.progress = 100
                                transferStatus.text = "Sent ✓ $name"
                                status.text = "Sent ✓ $name"
                            }
                            break
                        } catch (e: Exception) {
                            lastError = e
                            if (attempt == 0) Thread.sleep(500L)
                        }
                    }
                    if (lastError != null) throw lastError
                } catch (e: Exception) {
                    uiIfAlive {
                        progressBar.progress = 0
                        transferStatus.text = "Send failed: ${e.message ?: "connection lost"}"
                        status.text = "Direct send failed — retry discovery"
                    }
                } finally {
                    tempFile?.delete()
                }
            }
        } catch (_: Throwable) {
            uiIfAlive { status.text = "Unable to queue file transfer" }
        }
    }

    private fun sendFileOnce(peer: Peer, sourceUri: Uri, cachedFile: File?, size: Long, name: String) {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.sendBufferSize = 2 * 1024 * 1024
            socket.receiveBufferSize = 2 * 1024 * 1024
            socket.soTimeout = SOCKET_TIMEOUT_MS
            socket.connect(InetSocketAddress(peer.address, peer.port), CONNECT_TIMEOUT_MS)

            val mime = contentResolver.getType(sourceUri) ?: "application/octet-stream"
            val output = java.io.BufferedOutputStream(socket.getOutputStream(), 1024 * 1024)

            writeUtf8Line(
                output,
                JSONObject().apply {
                    put("protocol", PROTOCOL)
                    put("filename", name)
                    put("size", size)
                    put("mime", mime)
                }.toString()
            )

            val response = readUtf8Line(socket.getInputStream())
            if (response != "READY") error("Peer rejected transfer")

            val inputStream = if (cachedFile != null) cachedFile.inputStream() else contentResolver.openInputStream(sourceUri)
            inputStream.use { input ->
                requireNotNull(input) { "Unable to open file" }
                var sent = 0L
                var lastUiUpdate = 0L
                val buffer = ByteArray(1024 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    sent += read

                    val now = System.currentTimeMillis()
                    if (now - lastUiUpdate >= PROGRESS_INTERVAL_MS || (size > 0L && sent >= size)) {
                        lastUiUpdate = now
                        val percent = if (size > 0L) ((sent * 100L) / size).toInt().coerceIn(0, 100) else 100
                        uiIfAlive {
                            progressBar.progress = percent
                            transferStatus.text = "Sending $name • $percent%"
                            status.text = "Sending $name • $percent%"
                        }
                    }
                }
                output.flush()
            }
        }
    }

    private fun receiveFile(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.receiveBufferSize = 2 * 1024 * 1024
            socket.sendBufferSize = 2 * 1024 * 1024
            socket.soTimeout = SOCKET_TIMEOUT_MS

            socket.use { s ->
                val input = java.io.BufferedInputStream(s.getInputStream(), 1024 * 1024)
                val header = JSONObject(readUtf8Line(input))
                if (header.optString("protocol") != PROTOCOL) error("Unsupported protocol")

                val name = sanitizeFileName(header.optString("filename", "received_file"))
                val size = header.optLong("size", -1L)
                val mime = header.optString("mime", "application/octet-stream")
                if (size < 0L) error("Invalid size")

                writeUtf8Line(s.getOutputStream(), "READY")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/PhotoSync")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val destination = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: error("Cannot create destination")
                    try {
                        contentResolver.openOutputStream(destination).use { output ->
                            requireNotNull(output) { "Cannot open destination" }
                            copyFixedBytesWithProgress(input, output, name, size)
                        }
                        contentResolver.update(
                            destination,
                            ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) },
                            null,
                            null
                        )
                    } catch (e: Exception) {
                        contentResolver.delete(destination, null, null)
                        throw e
                    }
                } else {
                    val dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: filesDir
                    dir.mkdirs()
                    var dest = File(dir, name)
                    var n = 1
                    while (dest.exists()) dest = File(dir, "${n++}_$name")
                    try {
                        FileOutputStream(dest).use { output ->
                            copyFixedBytesWithProgress(input, output, name, size)
                        }
                    } catch (e: Exception) {
                        dest.delete()
                        throw e
                    }
                }

                uiIfAlive {
                    addTransferRow(receivedFilesContainer, "Received", name, size)
                    progressBar.progress = 100
                    transferStatus.text = "Received ✓ $name"
                    status.text = "Received ✓ $name"
                }
            }
        } catch (e: Exception) {
            uiIfAlive {
                progressBar.progress = 0
                transferStatus.text = "Receive failed: ${e.message ?: "connection lost"}"
                status.text = "Direct receive failed"
            }
        }
    }

    private fun copyFixedBytesWithProgress(input: InputStream, output: OutputStream, name: String, size: Long) {
        var received = 0L
        var lastUiUpdate = 0L
        val buffer = ByteArray(1024 * 1024)
        while (received < size) {
            val toRead = minOf(buffer.size.toLong(), size - received).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read <= 0) error("Connection closed during transfer")
            output.write(buffer, 0, read)
            received += read

            val now = System.currentTimeMillis()
            if (now - lastUiUpdate >= PROGRESS_INTERVAL_MS || received >= size) {
                lastUiUpdate = now
                val percent = if (size > 0L) ((received * 100L) / size).toInt().coerceIn(0, 100) else 100
                uiIfAlive {
                    progressBar.progress = percent
                    transferStatus.text = "Receiving $name • $percent%"
                    status.text = "Receiving $name • $percent%"
                }
            }
        }
        output.flush()
    }
}
