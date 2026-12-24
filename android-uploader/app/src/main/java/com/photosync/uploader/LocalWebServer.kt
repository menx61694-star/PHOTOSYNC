package com.photosync.uploader

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class LocalWebServer(private val context: Context, private val port: Int) {
    private companion object {
        const val MAX_HEADERS = 100
        const val MAX_HEADER_LINE = 8192
        const val MAX_WORKERS = 16
        const val PAIR_REQUEST_TTL_MS = 120_000L
        const val RATE_WINDOW_MS = 60_000L
        const val MAX_PIN_ATTEMPTS = 5
    }

    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    @Volatile private var executor: ExecutorService? = null
    @Volatile private var acceptThread: Thread? = null
    private val random = SecureRandom()
    @Volatile private var pin = generatePin()
    @Volatile private var appToken = generateToken()
    private val sessions = ConcurrentHashMap<String, Long>()
    private data class WebClient(val token: String, val ip: String, val connectedAt: Long, @Volatile var lastSeen: Long)
    private val webClients = ConcurrentHashMap<String, WebClient>()
    private val attempts = ConcurrentHashMap<String, MutableList<Long>>()
    private data class PairRequest(
        val id: String,
        val ip: String,
        val createdAt: Long,
        @Volatile var state: String = "pending",
        @Volatile var sessionToken: String? = null
    )
    private val pairRequests = ConcurrentHashMap<String, PairRequest>()
    private val lifetime = 30 * 60 * 1000L
    private val root = File(context.filesDir, "photosync_local_server")
    private val uploads = File(root, "uploads")
    private val downloads = File(root, "downloads")
    private val messagesFile = File(root, "messages.json")
    private val messagesLock = Any()

    init {
        uploads.mkdirs()
        downloads.mkdirs()
    }

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        return try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.receiveBufferSize = 1024 * 1024
            s.bind(java.net.InetSocketAddress("0.0.0.0", port), 50)
            serverSocket = s
            sessions.clear()
            webClients.clear()
            attempts.clear()
            pairRequests.clear()
            running = true
            executor?.shutdownNow()
            executor = Executors.newFixedThreadPool(MAX_WORKERS)
            val acceptor = Thread({ acceptLoop() }, "PhotoSync-Embedded-Acceptor")
            acceptThread = acceptor
            acceptor.start()
            true
        } catch (_: Throwable) {
            running = false
            try { serverSocket?.close() } catch (_: Throwable) {}
            serverSocket = null
            try { acceptThread?.interrupt() } catch (_: Throwable) {}
            acceptThread = null
            try { executor?.shutdownNow() } catch (_: Throwable) {}
            executor = null
            false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        sessions.clear()
        webClients.clear()
        attempts.clear()
        pairRequests.clear()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
        try { acceptThread?.interrupt() } catch (_: Throwable) {}
        acceptThread = null
        executor?.shutdownNow()
        executor = null
    }

    fun refreshPin(): String {
        pin = generatePin()
        appToken = generateToken()
        sessions.clear()
        webClients.clear()
        attempts.clear()
        pairRequests.clear()
        return pin
    }

    fun isRunning() = running && serverSocket?.isClosed == false
    fun currentPin() = pin
    fun localAppToken() = appToken
    fun isAuthorized(token: String?) = token != null && sessions[token]?.let { System.currentTimeMillis() < it } == true

    data class WebClientInfo(val id: String, val ip: String, val connectedAt: Long, val lastSeen: Long)
    fun webClients(): List<WebClientInfo> = webClients.values
        .sortedByDescending { it.lastSeen }
        .map { WebClientInfo(it.token.take(8), it.ip, it.connectedAt, it.lastSeen) }

    fun disconnectWebClient(id: String): Boolean {
        val key = webClients.keys.firstOrNull { it.take(8) == id } ?: return false
        webClients.remove(key)
        sessions.remove(key)
        return true
    }

    fun localIpv4(): String? {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
            if (cm != null) {
                val wifiNetworks = cm.allNetworks.filter { network ->
                    cm.getNetworkCapabilities(network)
                        ?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true
                }
                for (network in wifiNetworks) {
                    val links = cm.getLinkProperties(network)?.linkAddresses.orEmpty()
                    val address = links.asSequence()
                        .map { it.address }
                        .filterIsInstance<Inet4Address>()
                        .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                    if (address != null) return address.hostAddress
                }
                val active = cm.activeNetwork
                val links = active?.let { cm.getLinkProperties(it)?.linkAddresses }.orEmpty()
                val address = links.asSequence()
                    .map { it.address }
                    .filterIsInstance<Inet4Address>()
                    .firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                if (address != null) return address.hostAddress
            }
            val ns = NetworkInterface.getNetworkInterfaces()
            while (ns.hasMoreElements()) {
                val n = ns.nextElement()
                if (!n.isUp || n.isLoopback || n.isVirtual) continue
                val addrs = n.inetAddresses
                while (addrs.hasMoreElements()) {
                    val a = addrs.nextElement()
                    if (a is Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) return a.hostAddress
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    fun url() = localIpv4()?.let { "http://$it:$port" }

    private fun generatePin() = (100000 + random.nextInt(900000)).toString()
    private fun generateToken() = buildString(32) {
        val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        repeat(32) { append(chars[random.nextInt(chars.length)]) }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
    }

    private fun htmlEscape(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&#39;")

    private fun readLine(input: InputStream): String? {
        val out = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val end = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, Charsets.UTF_8)
            }
            if (out.size() >= MAX_HEADER_LINE) throw IllegalArgumentException("Header line too large")
            out.write(b)
        }
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val socket = serverSocket?.accept() ?: break
                val workers = executor
                if (workers != null && !workers.isShutdown) {
                    try {
                        workers.execute { handle(socket) }
                    } catch (_: Throwable) {
                        try { socket.close() } catch (_: Throwable) {}
                    }
                } else {
                    try { socket.close() } catch (_: Throwable) {}
                }
            } catch (_: Exception) {
                if (!running) break
            }
        }
    }

    private fun handle(socket: Socket) {
        socket.use {
            try {
                it.soTimeout = 5 * 60 * 1000
                it.tcpNoDelay = true
                it.receiveBufferSize = 2 * 1024 * 1024
                it.sendBufferSize = 2 * 1024 * 1024
                val input = BufferedInputStream(it.getInputStream(), 1024 * 1024)
                val request = try {
                    readLine(input)
                } catch (_: IllegalArgumentException) {
                    write(it, json("{\"detail\":\"Request header too large\"}", "431 Request Header Fields Too Large"))
                    return
                } ?: return

                val headers = mutableMapOf<String, String>()
                var headerCount = 0
                while (true) {
                    val line = try {
                        readLine(input)
                    } catch (_: IllegalArgumentException) {
                        write(it, json("{\"detail\":\"Request header too large\"}", "431 Request Header Fields Too Large"))
                        return
                    } ?: break
                    if (line.isEmpty()) break
                    headerCount++
                    if (headerCount > MAX_HEADERS) {
                        write(it, json("{\"detail\":\"Too many headers\"}", "431 Request Header Fields Too Large"))
                        return
                    }
                    val c = line.indexOf(':')
                    if (c > 0) headers[line.substring(0, c).trim().lowercase()] = line.substring(c + 1).trim()
                }
                val parts = request.split(' ')
                val method = parts.getOrNull(0) ?: ""
                val raw = parts.getOrNull(1) ?: "/"
                val path = raw.substringBefore('?')
                val query = parseQuery(raw.substringAfter('?', ""))
                val clientIp = it.inetAddress?.hostAddress ?: "unknown"
                val token = parseCookie(headers["cookie"])
                val suppliedLocalToken = headers["x-photosync-local-token"].orEmpty()
                val appTrusted = suppliedLocalToken.isNotEmpty() && constantTimeEquals(suppliedLocalToken, appToken)
                if (token != null && isAuthorized(token)) webClients[token]?.lastSeen = System.currentTimeMillis()
                val authorized = isAuthorized(token) || appTrusted

                val response = when {
                    path == "/" || path == "/dashboard" || path == "/dashboard/" -> html(page())
                    path == "/health" && method == "GET" -> json("{\"ok\":true,\"running\":" + isRunning() + "}")
                    path == "/api/pair" && method == "POST" -> pair(clientIp, query["pin"] ?: "")
                    path == "/api/pair/status" && method == "GET" -> pairStatus(query["id"], clientIp)
                    path == "/api/pair/requests" && method == "GET" && appTrusted -> pairRequestsResponse()
                    path == "/api/pair/approve" && method == "POST" && appTrusted ->
                        if (approvePairRequest(query["id"] ?: "")) json("{\"ok\":true}") else json("{\"ok\":false}", "404 Not Found")
                    path == "/api/pair/reject" && method == "POST" && appTrusted ->
                        if (rejectPairRequest(query["id"] ?: "")) json("{\"ok\":true}") else json("{\"ok\":false}", "404 Not Found")
                    path == "/api/session" -> if (authorized) json("{\"authorized\":true,\"expires_in_seconds\":1800}") else json("{\"authorized\":false}", "401 Unauthorized")
                    path == "/api/logout" && method == "POST" -> logout(token)
                    path == "/api/web-clients" && method == "GET" && authorized -> webClientsResponse()
                    path == "/api/web-clients/disconnect" && method == "POST" && authorized -> disconnectWebClientResponse(query["id"])
                    !authorized -> json("{\"detail\":\"PIN pairing required\"}", "401 Unauthorized")
                    path == "/files" && method == "GET" -> files(query["source"])
                    path.startsWith("/files/") && method == "GET" -> file(path, query["download"] == "1", headers["range"])
                    path == "/upload" && method == "POST" -> upload(input, headers, query)
                    path == "/api/messages" && method == "GET" -> json(readMessagesArray().toString())
                    path == "/api/messages" && method == "POST" -> postMessage(input, headers, if (appTrusted) "phone" else "web")
                    path == "/api/messages" && method == "DELETE" -> clearMessagesResponse()
                    path == "/text" && method == "POST" -> receiveText(input, headers, if (appTrusted) "phone" else "web")
                    path == "/api/info" -> info()
                    path == "/api/qr" && method == "GET" -> qr()
                    else -> Response("404 Not Found", "text/plain; charset=utf-8", "Not found")
                }
                write(it, response)
            } catch (_: Exception) {
                try { write(it, json("{\"detail\":\"Server error\"}", "500 Internal Server Error")) } catch (_: Exception) {}
            }
        }
    }

    private data class Response(
        val status: String,
        val type: String,
        val body: String = "",
        val bytes: ByteArray? = null,
        val file: File? = null,
        val rangeStart: Long = 0L,
        val rangeLength: Long = -1L,
        val cookie: String? = null,
        val extra: String = ""
    )

    private fun json(body: String, status: String = "200 OK") = Response(status, "application/json; charset=utf-8", body)
    private fun Response.withCookie(cookie: String) = copy(cookie = cookie)
    private fun html(body: String) = Response("200 OK", "text/html; charset=utf-8", body)

    private fun write(socket: Socket, response: Response) {
        val body = response.bytes ?: response.body.toByteArray(Charsets.UTF_8)
        val file = response.file
        val length = when {
            file != null && response.rangeLength >= 0L -> response.rangeLength
            file != null -> file.length()
            else -> body.size.toLong()
        }
        val cookie = response.cookie?.let { "Set-Cookie: $it\r\n" } ?: ""
        // Every header line ends with \r\n; add exactly one blank line (\r\n)
        // before the body so Content-Length matches the body bytes accurately.
        val headers =
            "HTTP/1.1 ${response.status}\r\n" +
                "Content-Type: ${response.type}\r\n" +
                "Content-Length: $length\r\n" +
                "Connection: close\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate\r\n" +
                "Pragma: no-cache\r\n" +
                response.extra +
                cookie +
                "\r\n"

        socket.getOutputStream().use { out ->
            out.write(headers.toByteArray(Charsets.US_ASCII))
            if (file != null) {
                if (response.rangeLength >= 0L) {
                    RandomAccessFile(file, "r").use { raf ->
                        raf.seek(response.rangeStart)
                        var remaining = response.rangeLength
                        val buffer = ByteArray(1024 * 1024)
                        while (remaining > 0L) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val read = raf.read(buffer, 0, toRead)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            remaining -= read
                        }
                    }
                } else {
                    file.inputStream().use { input ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                        }
                    }
                }
            } else {
                out.write(body)
            }
            out.flush()
        }
    }

    private fun cleanupPairRequests(now: Long = System.currentTimeMillis()) {
        pairRequests.entries.removeIf { (_, req) ->
            now - req.createdAt > PAIR_REQUEST_TTL_MS
        }
    }

    private fun pair(ip: String, supplied: String): Response {
        val now = System.currentTimeMillis()
        cleanupPairRequests(now)
        var rateLimited = false
        var matched = false
        attempts.compute(ip) { _, old ->
            val recent = (old ?: mutableListOf()).filter { now - it < RATE_WINDOW_MS }.toMutableList()
            if (recent.size >= MAX_PIN_ATTEMPTS) {
                rateLimited = true
                return@compute recent
            }
            if (supplied.length == 6 && supplied.all(Char::isDigit) && constantTimeEquals(supplied, pin)) {
                matched = true
                recent.clear()
            } else {
                recent.add(now)
            }
            recent
        }
        if (rateLimited) {
            return json("{\"paired\":false,\"message\":\"Too many attempts; try again later\"}", "429 Too Many Requests")
        }
        if (matched) {
            pairRequests.values.removeIf { it.ip == ip && now - it.createdAt > 5_000 }
            val id = generateToken().take(16)
            pairRequests[id] = PairRequest(id, ip, now)
            return json(JSONObject().apply {
                put("paired", false)
                put("pending", true)
                put("request_id", id)
                put("message", "Pairing request sent to phone")
            }.toString(), "202 Accepted")
        }
        return json("{\"paired\":false,\"message\":\"Invalid PIN\"}", "403 Forbidden")
    }

    data class PairRequestInfo(val id: String, val ip: String, val createdAt: Long)
    fun pendingPairRequests(): List<PairRequestInfo> {
        val now = System.currentTimeMillis()
        cleanupPairRequests(now)
        return pairRequests.values
            .filter { it.state == "pending" && now - it.createdAt < PAIR_REQUEST_TTL_MS }
            .sortedByDescending { it.createdAt }
            .map { PairRequestInfo(it.id, it.ip, it.createdAt) }
    }

    fun approvePairRequest(id: String): Boolean {
        val req = pairRequests[id] ?: return false
        if (req.state != "pending" || System.currentTimeMillis() - req.createdAt > PAIR_REQUEST_TTL_MS) return false
        val now = System.currentTimeMillis()
        val t = generateToken()
        req.sessionToken = t
        req.state = "approved"
        sessions[t] = now + lifetime
        webClients[t] = WebClient(t, req.ip, now, now)
        return true
    }

    fun rejectPairRequest(id: String): Boolean {
        val req = pairRequests[id] ?: return false
        if (req.state != "pending") return false
        req.state = "rejected"
        return true
    }

    private fun pairRequestsResponse(): Response = json(JSONArray(pendingPairRequests().map {
        JSONObject().apply {
            put("id", it.id)
            put("ip", it.ip)
            put("created_at", it.createdAt)
        }
    }).toString())

    private fun pairStatus(id: String?, clientIp: String): Response {
        cleanupPairRequests()
        val req = if (id.isNullOrBlank()) null else pairRequests[id]
        if (req == null) return json("{\"paired\":false,\"pending\":false,\"message\":\"Pairing request not found\"}", "404 Not Found")
        if (req.ip != clientIp) {
            return json("{\"paired\":false,\"pending\":false,\"message\":\"Pairing request belongs to another client\"}", "403 Forbidden")
        }
        return when (req.state) {
            "approved" -> {
                val t = req.sessionToken ?: return json("{\"paired\":false,\"pending\":true}")
                pairRequests.remove(req.id)
                json("{\"paired\":true,\"pending\":false,\"expires_in_seconds\":1800}")
                    .withCookie("photosync_session=$t; Max-Age=1800; Path=/; HttpOnly; SameSite=Lax")
            }
            "rejected" -> {
                pairRequests.remove(req.id)
                json("{\"paired\":false,\"pending\":false,\"message\":\"Pairing request rejected\"}", "403 Forbidden")
            }
            else -> json("{\"paired\":false,\"pending\":true}")
        }
    }

    private fun logout(token: String?): Response {
        if (token != null) {
            sessions.remove(token)
            webClients.remove(token)
        }
        return Response(
            "200 OK",
            "application/json; charset=utf-8",
            "{\"ok\":true}",
            cookie = "photosync_session=; Max-Age=0; Path=/; HttpOnly; SameSite=Lax"
        )
    }

    private fun parseCookie(h: String?): String? =
        h?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("photosync_session=") }?.substringAfter('=')

    private fun parseQuery(q: String): Map<String, String> {
        if (q.isBlank()) return emptyMap()
        return q.split('&').mapNotNull { p ->
            val x = p.split('=', limit = 2)
            if (x.size == 2) {
                try {
                    URLDecoder.decode(x[0], "UTF-8") to URLDecoder.decode(x[1], "UTF-8")
                } catch (_: Exception) {
                    null
                }
            } else null
        }.toMap()
    }

    private fun safeName(v: String?) = File(v ?: "file").name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_').take(180).ifBlank { "file" }

    private fun displayNameForStored(storedName: String): String {
        val parts = storedName.split("__")
        return if (parts.size >= 2) parts.last().ifBlank { storedName } else storedName
    }

    private fun contentTypeForExt(ext: String): String = when (ext) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "bmp" -> "image/bmp"
        "mp4" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "mov" -> "video/quicktime"
        "avi" -> "video/x-msvideo"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        "aac" -> "audio/aac"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "pdf" -> "application/pdf"
        "txt" -> "text/plain; charset=utf-8"
        else -> "application/octet-stream"
    }

    private fun fileJson(file: File, source: String): JSONObject {
        val name = displayNameForStored(file.name)
        val ext = name.substringAfterLast('.', "").lowercase()
        val type = when {
            ext in setOf("jpg", "jpeg", "png", "webp", "gif", "bmp") -> "image"
            ext in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp") -> "video"
            ext == "pdf" -> "pdf"
            else -> "file"
        }
        val encoded = URLEncoder.encode(file.name, "UTF-8").replace("+", "%20")
        return JSONObject().apply {
            put("filename", name)
            put("stored_filename", file.name)
            put("source", source)
            put("url", "/files/$source/$encoded")
            put("download_url", "/files/$source/$encoded?download=1")
            put("size", file.length())
            put("type", type)
            put("content_type", contentTypeForExt(ext))
        }
    }

    private fun fileArray(source: String?): JSONArray {
        val dir = if (source == "app") uploads else downloads
        val a = JSONArray()
        dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() }?.forEach {
            a.put(fileJson(it, if (dir == uploads) "app" else "received"))
        }
        return a
    }

    private fun files(source: String?): Response = json(fileArray(source).toString())

    fun listFilesForApp(source: String): JSONArray = fileArray(source)

    fun localFileForApp(source: String, storedName: String): File? {
        val dir = if (source == "app") uploads else downloads
        val safe = safeName(storedName)
        return dir.listFiles()?.firstOrNull { it.isFile && it.name == safe }
    }

    private fun file(path: String, download: Boolean, rangeHeader: String?): Response {
        val bits = path.removePrefix("/files/").split('/', limit = 2)
        if (bits.size != 2 || bits[0] !in setOf("app", "received")) return Response("404 Not Found", "text/plain", "Not found")
        val dir = if (bits[0] == "app") uploads else downloads
        val decoded = try {
            URLDecoder.decode(bits[1], "UTF-8")
        } catch (_: Exception) {
            return Response("400 Bad Request", "text/plain", "Invalid filename")
        }
        val name = safeName(decoded)
        val target = dir.listFiles()?.firstOrNull { it.isFile && it.name == name }
            ?: return Response("404 Not Found", "text/plain", "Not found")
        val ext = name.substringAfterLast('.', "").lowercase()
        val type = contentTypeForExt(ext)
        val disposition = "Content-Disposition: ${if (download) "attachment" else "inline"}; filename=\"${name.replace("\"", "_")}\"\r\n"
        val fileLength = target.length()

        if (!download && !rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=") && fileLength > 0L) {
            val spec = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val startStr = spec.substring(0, dash).trim()
                val endStr = spec.substring(dash + 1).trim()
                val start = if (startStr.isEmpty()) {
                    val suffix = endStr.toLongOrNull() ?: return Response("416 Range Not Satisfiable", "text/plain", "Invalid range")
                    maxOf(0L, fileLength - suffix)
                } else {
                    startStr.toLongOrNull() ?: return Response("416 Range Not Satisfiable", "text/plain", "Invalid range")
                }
                val end = if (startStr.isEmpty() || endStr.isEmpty()) {
                    fileLength - 1L
                } else {
                    minOf(fileLength - 1L, endStr.toLongOrNull() ?: (fileLength - 1L))
                }
                if (start !in 0 until fileLength || end < start) {
                    return Response(
                        "416 Range Not Satisfiable",
                        "text/plain",
                        "Range not satisfiable",
                        extra = "Content-Range: bytes */$fileLength\r\n"
                    )
                }
                val rangeLen = end - start + 1L
                return Response(
                    "206 Partial Content",
                    type,
                    file = target,
                    rangeStart = start,
                    rangeLength = rangeLen,
                    extra = "Accept-Ranges: bytes\r\nContent-Range: bytes $start-$end/$fileLength\r\n$disposition"
                )
            }
        }
        return Response("200 OK", type, file = target, extra = "Accept-Ranges: bytes\r\n$disposition")
    }

    private fun extractBoundary(contentType: String?): String? {
        if (contentType.isNullOrBlank() || !contentType.lowercase().contains("multipart/form-data")) return null
        val match = Regex("""boundary=(?:"([^"]+)"|([^;\s]+))""", RegexOption.IGNORE_CASE).find(contentType)
        return (match?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: match?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() })
    }

    private fun indexOfBytes(haystack: ByteArray, length: Int, needle: ByteArray, from: Int = 0): Int {
        if (needle.isEmpty() || length < needle.size) return -1
        val limit = length - needle.size
        var i = from
        while (i <= limit) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return i
            i++
        }
        return -1
    }

    private fun uniqueTarget(dir: File, name: String): File {
        var target = File(dir, "${System.currentTimeMillis()}__$name")
        var n = 1
        while (target.exists()) target = File(dir, "${System.currentTimeMillis()}__${n++}__$name")
        return target
    }

    private fun uploadMultipart(input: InputStream, contentLength: Long, boundary: String, defaultSource: String): Response {
        val boundaryBytes = ("--$boundary").toByteArray(Charsets.ISO_8859_1)
        val delimBytes = ("\r\n--$boundary").toByteArray(Charsets.ISO_8859_1)
        val bodyBytes = ByteArrayOutputStream()
        if (contentLength > 64L * 1024L * 1024L) {
            return json("{\"detail\":\"Multipart upload exceeds 64 MB limit; use raw /upload?filename=... for large files\"}", "413 Payload Too Large")
        }
        val buf = ByteArray(64 * 1024)
        var readTotal = 0L
        while (readTotal < contentLength) {
            val read = input.read(buf, 0, minOf(buf.size.toLong(), contentLength - readTotal).toInt())
            if (read <= 0) break
            bodyBytes.write(buf, 0, read)
            readTotal += read
        }
        if (readTotal != contentLength) return json("{\"detail\":\"Incomplete upload\"}", "400 Bad Request")
        val data = bodyBytes.toByteArray()

        var pos = indexOfBytes(data, data.size, boundaryBytes, 0)
        if (pos < 0) return json("{\"detail\":\"Invalid multipart boundary\"}", "400 Bad Request")
        var source = defaultSource
        var uploadedFile: ByteArray? = null
        var uploadedName: String? = null

        while (pos >= 0) {
            pos += boundaryBytes.size
            if (pos + 2 <= data.size && data[pos] == '-'.code.toByte() && data[pos + 1] == '-'.code.toByte()) break
            if (pos + 2 <= data.size && data[pos] == '\r'.code.toByte() && data[pos + 1] == '\n'.code.toByte()) pos += 2
            val headerEnd = indexOfBytes(data, data.size, "\r\n\r\n".toByteArray(Charsets.ISO_8859_1), pos)
            if (headerEnd < 0) break
            val partHeaders = String(data, pos, headerEnd - pos, Charsets.UTF_8)
            val contentStart = headerEnd + 4
            val nextBoundary = indexOfBytes(data, data.size, delimBytes, contentStart)
            if (nextBoundary < 0) break
            val partLen = nextBoundary - contentStart
            val disposition = partHeaders.lines().firstOrNull { it.lowercase().startsWith("content-disposition:") }.orEmpty()
            val nameMatch = Regex("""name="([^"]+)"""").find(disposition)?.groupValues?.getOrNull(1)
            val filenameMatch = Regex("""filename="([^"]*)"""").find(disposition)?.groupValues?.getOrNull(1)
            when {
                filenameMatch != null && filenameMatch.isNotBlank() -> {
                    uploadedName = safeName(filenameMatch)
                    uploadedFile = data.copyOfRange(contentStart, contentStart + partLen)
                }
                nameMatch == "source" -> {
                    val value = String(data, contentStart, partLen, Charsets.UTF_8).trim()
                    if (value == "app") source = "app" else if (value == "web" || value == "received") source = "received"
                }
            }
            pos = nextBoundary + 2
        }

        val fileBytes = uploadedFile ?: return json("{\"detail\":\"No file part found\"}", "400 Bad Request")
        if (fileBytes.isEmpty()) return json("{\"detail\":\"Empty file\"}", "400 Bad Request")
        val dir = if (source == "app") uploads else downloads
        val target = uniqueTarget(dir, uploadedName ?: "file")
        target.writeBytes(fileBytes)
        return json(fileJson(target, source).toString())
    }

    private fun upload(input: InputStream, headers: Map<String, String>, query: Map<String, String>): Response {
        val source = if (query["source"] == "app") "app" else "received"
        val length = headers["content-length"]?.toLongOrNull()
            ?: return json("{\"detail\":\"Content-Length required\"}", "411 Length Required")
        if (length <= 0L) return json("{\"detail\":\"Empty file\"}", "400 Bad Request")

        val boundary = extractBoundary(headers["content-type"])
        if (boundary != null) {
            return uploadMultipart(input, length, boundary, source)
        }

        val name = safeName(query["filename"])
        val dir = if (source == "app") uploads else downloads
        val target = uniqueTarget(dir, name)
        var total = 0L
        target.outputStream().use { out ->
            val buffer = ByteArray(1024 * 1024)
            while (total < length) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), length - total).toInt())
                if (read <= 0) break
                out.write(buffer, 0, read)
                total += read
            }
        }
        if (total != length) {
            try { target.delete() } catch (_: Exception) {}
            return json("{\"detail\":\"Incomplete upload\"}", "400 Bad Request")
        }
        return json(fileJson(target, source).toString())
    }

    fun storeAppFile(
        resolver: ContentResolver,
        uri: Uri,
        filename: String,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): JSONObject {
        val name = safeName(filename)
        val total = try {
            resolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0).takeIf { it >= 0L } ?: -1L else -1L
            } ?: -1L
        } catch (_: Exception) {
            -1L
        }
        val target = uniqueTarget(uploads, name)
        var written = 0L
        try {
            resolver.openInputStream(uri).use { input ->
                requireNotNull(input) { "Unable to open file" }
                target.outputStream().use { out ->
                    val buffer = ByteArray(1024 * 1024)
                    var nextProgress = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        written += read
                        if (written >= nextProgress || (total > 0L && written >= total)) {
                            onProgress(written, total)
                            nextProgress = written + 1024L * 1024L
                        }
                    }
                }
            }
            if (total > 0L && written != total) {
                throw java.io.EOFException("File changed or ended early during embedded upload ($written/$total bytes)")
            }
            return fileJson(target, "app")
        } catch (e: Exception) {
            try { target.delete() } catch (_: Exception) {}
            throw e
        }
    }

    private fun readMessagesArray(): JSONArray {
        synchronized(messagesLock) {
            return try {
                if (!messagesFile.isFile) JSONArray()
                else JSONArray(messagesFile.readText(Charsets.UTF_8).ifBlank { "[]" })
            } catch (_: Exception) {
                JSONArray()
            }
        }
    }

    private fun appendMessage(text: String, sender: String): JSONObject {
        val entry = JSONObject().apply {
            put("id", generateToken().take(16))
            put("text", text)
            put("sender", if (sender == "phone") "phone" else "web")
            put("created_at", System.currentTimeMillis())
        }
        synchronized(messagesLock) {
            val current = readMessagesArray()
            val updated = JSONArray()
            updated.put(entry)
            val limit = minOf(current.length(), 199)
            for (i in 0 until limit) updated.put(current.get(i))
            messagesFile.writeText(updated.toString(), Charsets.UTF_8)
        }
        return entry
    }

    private fun clearMessagesResponse(): Response {
        synchronized(messagesLock) {
            try { messagesFile.writeText("[]", Charsets.UTF_8) } catch (_: Exception) {}
        }
        return json("{\"ok\":true}")
    }

    private fun readBodyText(input: InputStream, headers: Map<String, String>): Pair<String?, Response?> {
        val length = headers["content-length"]?.toLongOrNull()
            ?: return null to json("{\"detail\":\"Content-Length required\"}", "411 Length Required")
        if (length <= 0L) return null to json("{\"detail\":\"Empty text\"}", "400 Bad Request")
        if (length > 1024L * 1024L) return null to json("{\"detail\":\"Message is limited to 1 MB\"}", "413 Payload Too Large")
        val bytes = ByteArray(length.toInt())
        var offset = 0
        while (offset < bytes.size) {
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read <= 0) break
            offset += read
        }
        if (offset != bytes.size) return null to json("{\"detail\":\"Incomplete text\"}", "400 Bad Request")
        return String(bytes, Charsets.UTF_8) to null
    }

    private fun postMessage(input: InputStream, headers: Map<String, String>, defaultSender: String): Response {
        val (raw, err) = readBodyText(input, headers)
        if (err != null) return err
        val bodyStr = raw.orEmpty()
        val contentType = headers["content-type"].orEmpty().lowercase()
        val text = if (contentType.contains("application/json")) {
            try { JSONObject(bodyStr).optString("text", "") } catch (_: Exception) { bodyStr }
        } else bodyStr
        val trimmed = text.trim()
        if (trimmed.isBlank()) return json("{\"detail\":\"Empty message\"}", "400 Bad Request")
        return json(appendMessage(trimmed, defaultSender).toString())
    }

    private fun receiveText(input: InputStream, headers: Map<String, String>, sender: String): Response {
        val (raw, err) = readBodyText(input, headers)
        if (err != null) return err
        val trimmed = raw.orEmpty().trim()
        if (trimmed.isBlank()) return json("{\"detail\":\"Empty text\"}", "400 Bad Request")
        return json(appendMessage(trimmed, sender).toString())
    }

    private fun webClientsResponse(): Response {
        val a = JSONArray()
        webClients().forEach { c ->
            a.put(JSONObject().apply {
                put("id", c.id)
                put("ip", c.ip)
                put("connected_at", c.connectedAt)
                put("last_seen", c.lastSeen)
            })
        }
        return json(JSONObject().apply { put("clients", a) }.toString())
    }

    private fun disconnectWebClientResponse(id: String?): Response {
        if (id.isNullOrBlank() || !disconnectWebClient(id)) {
            return json("{\"ok\":false,\"detail\":\"Web client not found\"}", "404 Not Found")
        }
        return json("{\"ok\":true}")
    }

    private fun qr(): Response {
        return try {
            val base = url() ?: return json("{\"detail\":\"Server address unavailable\"}", "503 Service Unavailable")
            val target = base + "/dashboard?pin=" + URLEncoder.encode(pin, "UTF-8")
            val matrix = MultiFormatWriter().encode(target, BarcodeFormat.QR_CODE, 512, 512)
            val bitmap = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888)
            for (x in 0 until 512) {
                for (y in 0 until 512) {
                    bitmap.setPixel(x, y, if (matrix[x, y]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                }
            }
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            json(JSONObject().apply {
                put("url", target)
                put("data", "data:image/png;base64," + Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
            }.toString())
        } catch (e: Throwable) {
            json(JSONObject().apply { put("detail", e.message ?: "QR generation failed") }.toString(), "500 Internal Server Error")
        }
    }

    private fun info(): Response {
        val all = (uploads.listFiles()?.filter { it.isFile } ?: emptyList()) +
            (downloads.listFiles()?.filter { it.isFile } ?: emptyList())
        return json(JSONObject().apply {
            put("server", "photosync-android")
            put("ip", localIpv4() ?: "")
            put("port", port)
            put("pin_required", true)
            put("running", isRunning())
            put("used_bytes", all.sumOf { it.length() })
            put("free_bytes", root.usableSpace)
            put("total_bytes", root.totalSpace)
        }.toString())
    }

    private fun page(): String {
        val address = htmlEscape(url() ?: "Waiting for a local network address")
        return """<!doctype html><html><head><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1"><meta http-equiv="Cache-Control" content="no-store"><title>PhotoSync Local</title>
<style>*{box-sizing:border-box}body{margin:0;font-family:system-ui,-apple-system,Segoe UI,sans-serif;background:#07101b;color:#f4f7ff}button,input,textarea{font:inherit}.app{min-height:100vh;display:flex}.side{width:230px;flex:none;background:#09121e;border-right:1px solid #1d2b40;padding:22px 14px;display:flex;flex-direction:column}.brand{padding:8px 14px 25px;font-size:28px;font-weight:800}.brand b{color:#6b8dff}.tag{font-size:11px;color:#8191aa}.nav{display:grid;gap:6px}.nav button{border:0;background:transparent;text-align:left;padding:13px 14px;border-radius:12px;color:#dce6f8;cursor:pointer}.nav button.active{background:linear-gradient(90deg,#263e9c,#24256c)}.sideStatus{margin-top:auto;border:1px solid #29405d;background:#0f1c2d;border-radius:14px;padding:13px}.dot{display:inline-block;width:12px;height:12px;border-radius:50%;background:#1ee39a;margin-right:8px}.main{flex:1;padding:16px;overflow:auto}.top{display:flex;gap:10px;align-items:center;margin-bottom:16px;flex-wrap:wrap}.server,.pinTop{border:1px solid #2a405d;background:#0d1928;border-radius:14px;padding:11px 14px}.server{min-width:240px}.server code{font-size:12px;color:#bdcce0}.pinTop{display:flex;gap:7px;margin-left:auto}.pinTop input{width:160px;background:#091421;border:1px solid #31445f;color:#fff;border-radius:9px;padding:10px}.banner{margin-bottom:12px;padding:10px 14px;border-radius:12px;border:1px solid #2b4567;background:#102033;font-size:13px;display:none}.banner.show{display:block}.banner.err{border-color:#7d2e3d;background:#2f141d;color:#ffc4cf}.btn{border:1px solid #3c5a7c;background:linear-gradient(135deg,#2c55ff,#6647ef);color:#fff;border-radius:10px;padding:10px 15px;font-weight:700;cursor:pointer}.btn.alt{background:#132137}.btn.danger{background:#361b28}.hero{padding:24px 28px;border-radius:20px;background:linear-gradient(105deg,#7148f7,#1c55c9 72%,#18398d);min-height:130px}.hero h1{margin:0 0 6px;font-size:26px}.hero p{margin:0;color:#e9efff}.actions{display:grid;grid-template-columns:repeat(3,1fr);gap:14px;margin:15px 0}.action{border:1px solid #30435d;background:#111d2d;border-radius:18px;padding:17px;display:flex;gap:12px;align-items:center;cursor:pointer;color:#f4f7ff;text-align:left}.action:nth-child(1){background:linear-gradient(135deg,#3e208e,#1d348d)}.action:nth-child(2){background:linear-gradient(135deg,#075b58,#0a3d4c)}.action:nth-child(3){background:#142031}.ico{width:50px;height:50px;border-radius:14px;background:#ffffff25;display:grid;place-items:center;font-size:25px;flex:none}.action h3{margin:0 0 4px}.action p{margin:0;color:#a4b1c5;font-size:12px}.cols{display:grid;grid-template-columns:1fr 1fr;gap:14px}.panel{border:1px solid #2a3d56;background:#0c1725;border-radius:18px;padding:14px}.head{display:flex;justify-content:space-between;align-items:center;margin-bottom:11px}.head h2{margin:0;font-size:17px}.count{background:#172840;border:1px solid #344a69;border-radius:15px;padding:5px 9px;font-size:11px;color:#b5c8e3}.empty{min-height:120px;border-radius:14px;background:#0f1b2b;border:1px solid #1c3048;display:grid;place-items:center;text-align:center;color:#8798b1;padding:18px}.files{display:grid;grid-template-columns:repeat(2,1fr);gap:10px}.file{background:#101c2b;border:1px solid #243750;border-radius:12px;overflow:hidden;cursor:pointer}.fileIcon{width:100%;aspect-ratio:1;display:grid;place-items:center;font-size:40px;color:#70b7ff}.file img,.file video{width:100%;aspect-ratio:1;object-fit:cover;display:block}.meta{padding:8px;font-size:11px;color:#b8c5d8;word-break:break-word}.meta a{color:#70b7ff}.text{margin-top:14px}.text textarea{width:100%;min-height:45px;max-height:210px;background:#091421;border:1px solid #2b405b;color:#fff;border-radius:11px;padding:11px;resize:none}.row{display:flex;gap:8px;flex-wrap:wrap;margin-top:9px;align-items:center}.queue{display:grid;gap:6px;margin-bottom:12px}.qrow{border:1px solid #2b405b;background:#0e1b2b;border-radius:10px;padding:8px 12px;font-size:12px}.gate{max-width:480px;margin:8vh auto;background:#0c1725;border:1px solid #2a3d56;border-radius:20px;padding:28px}.gate input{background:#091421;color:#fff;border:1px solid #31445f;border-radius:9px;padding:11px;width:150px;letter-spacing:4px}.modal{position:fixed;inset:0;background:#02060de8;display:flex;flex-direction:column;z-index:50}.modalTop{padding:12px;display:flex;justify-content:center;gap:8px;flex-wrap:wrap}.viewer{flex:1;display:flex;align-items:center;justify-content:center;overflow:auto;padding:14px}.viewer img{max-width:92vw;max-height:85vh}.viewer video{max-width:92vw;max-height:85vh}.viewer iframe{width:92vw;height:85vh;border:0;background:#fff}.hidden{display:none!important}@media(max-width:850px){.app{flex-direction:column}.side{width:100%;border-right:0;border-bottom:1px solid #1d2b40}.nav{grid-template-columns:repeat(3,1fr)}.nav button{text-align:center;padding:10px 8px;font-size:12px}.actions,.cols{grid-template-columns:1fr}.pinTop{margin-left:0;width:100%}.pinTop input{flex:1}.server{min-width:0;flex:1}}</style></head><body>
<div id=gate class=gate><div class=brand>photo<b>sync</b><div class=tag>Share. Sync. Simple.</div></div><h2>Local Server</h2><p>Connect your browser to this phone.</p><p class=tag>Address: <code>$address</code></p><div class=row><input id=pin type=password inputmode=numeric maxlength=6 placeholder="PIN"><button class=btn id=pair>Pair Device</button></div><p id=msg class=tag></p></div>
<div id=app class="app hidden"><aside class=side><div class=brand>photo<b>sync</b><div class=tag>Share. Sync. Simple.</div></div><nav class=nav><button type=button class=active data-target="dashboard">Dashboard</button><button type=button data-target="send">Send Files</button><button type=button data-target="receive">Receive Files</button><button type=button data-target="text">Text Sync</button><button type=button data-target="clients">Web Clients</button><button type=button data-target="settings">Settings</button></nav><div class=sideStatus><span class=dot></span><b>Server Running</b><div class=tag>Ready to receive files</div></div></aside>
<main class=main><div class=top><div class=server><b>Local Server</b><br><code>$address</code></div><button class="btn alt" id=copy>Copy</button><button class="btn alt" id=qr>Show QR</button><div class=pinTop><input id=pinTop type=password inputmode=numeric placeholder="Enter PIN…" maxlength=6><button class=btn id=pairTop>Pair</button></div></div>
<div id=appBanner class=banner></div>
<section class=hero><h1>Transfer Files Between Devices</h1><p>Send photos, videos, documents and more — fast and secure.</p></section>
<section class=actions><button type=button class=action id=sendFiles><div class=ico>▤</div><div><h3>Send Files</h3><p>Choose files to send to this phone</p></div></button><button type=button class=action id=receiveFiles><div class=ico>⇩</div><div><h3>Receive Files</h3><p>Get files from this phone</p></div></button><button type=button class=action id=sendTextAction><div class=ico>☁</div><div><h3>Send Text</h3><p>Send text messages instantly</p></div></button></section>
<div id=uploadQueue class=queue></div>
<section class=cols><div class=panel><div class=head><h2>Connected Phone</h2><span class=count>This Device</span></div><div class=empty><b>This Android phone is running the local server.</b><br><span class=tag>$address</span></div></div><div class=panel><div class=head><h2>Web Clients</h2><span class=count id=clientCount>0 clients</span></div><div id=clients class=empty>Loading connected browsers…</div></div></section>
<section class=cols style="margin-top:14px"><div class=panel><div class=head><h2>Sent Files</h2><span class=count>From Phone</span></div><div id=sent class=files></div></div><div class=panel><div class=head><h2>Received Files</h2><span class=count>From Web</span></div><div id=received class=files></div></div></section>
<section class="panel text" id=textPanel><div class=head><h2>Text / Clipboard Chat</h2><button class="btn danger" id=clearMsgs style="padding:6px 10px;font-size:11px">Clear Chat</button></div><textarea id=textInput rows=1 maxlength=1048576 placeholder="Type or paste a message (Ctrl+Enter to send)…"></textarea><div class=row><button class="btn alt" id=paste>Paste</button><button class=btn id=sendText>Send Message</button><button class="btn alt" id=receiveText>Refresh</button><button class="btn danger" id=clearText>Clear Input</button><span id=textMsg class=tag></span></div><div id=messagesList style="display:grid;gap:8px;margin-top:12px;max-height:300px;overflow:auto"></div></section>
<input id=pick type=file multiple hidden></main></div>
<div id=modal class="modal hidden"><div class=modalTop><button class=btn id=zo>−</button><button class=btn id=zr>100%</button><button class=btn id=zi>+</button><a class=btn id=dl download>Download</a><button class="btn danger" id=cl>Close</button></div><div id=view class=viewer></div></div>
<script>
const el=id=>document.getElementById(id);
function esc(s){return String(s??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
function showMsg(msg,isErr){
  el('msg').textContent=msg;
  const b=el('appBanner');
  if(!el('app').classList.contains('hidden')){
    b.textContent=msg;
    b.className='banner'+(msg?' show':'')+(isErr?' err':'');
  }
}
let pairPoll=null,lastSentSig='',lastReceivedSig='',lastClientsSig='';
async function pair(passed){
  let p=(passed||el('pin').value).trim();
  if(!/^\d{6}$/.test(p)){showMsg('Enter a 6-digit PIN',true);return false}
  el('pair').disabled=true;
  el('pairTop').disabled=true;
  try{
    let r=await fetch('/api/pair?pin='+encodeURIComponent(p),{method:'POST',cache:'no-store',credentials:'include'});
    let d=await r.json().catch(()=>({}));
    if(!r.ok && r.status!==202){showMsg(d.message||'Pairing failed',true);return false}
    if(d.pending){
      showMsg('Pairing request sent to phone. Tap Allow on the phone…',false);
      if(pairPoll)clearInterval(pairPoll);
      pairPoll=setInterval(async()=>{
        try{
          let sr=await fetch('/api/pair/status?id='+encodeURIComponent(d.request_id),{cache:'no-store',credentials:'include'});
          let sd=await sr.json().catch(()=>({}));
          if(sd.paired){
            clearInterval(pairPoll);pairPoll=null;
            showMsg('Paired ✓',false);
            el('pinTop').value='';
            el('gate').classList.add('hidden');el('app').classList.remove('hidden');load();
          }else if(sr.status===403){
            clearInterval(pairPoll);pairPoll=null;
            showMsg(sd.message||'Pairing rejected',true);
          }else if(sr.status===404){
            clearInterval(pairPoll);pairPoll=null;
            showMsg('Pairing request expired',true);
          }
        }catch(e){}
      },1000);
      return false;
    }
    el('gate').classList.add('hidden');el('app').classList.remove('hidden');load();return true;
  }finally{
    el('pair').disabled=false;
    el('pairTop').disabled=false;
  }
}
el('pair').onclick=()=>pair();
el('pairTop').onclick=()=>pair(el('pinTop').value);
el('pin').onkeydown=e=>{if(e.key==='Enter')pair()};
el('pinTop').onkeydown=e=>{if(e.key==='Enter')pair(el('pinTop').value)};
async function copyText(v){
  try{
    if(navigator.clipboard&&window.isSecureContext){await navigator.clipboard.writeText(v)}
    else{let t=document.createElement('textarea');t.value=v;t.style.position='fixed';t.style.opacity='0';document.body.appendChild(t);t.select();document.execCommand('copy');t.remove()}
    showMsg('Copied ✓',false);
  }catch(e){showMsg('Copy failed',true)}
}
el('copy').onclick=()=>copyText(location.origin);
el('qr').onclick=showQr;
async function jsonResponse(response,name){
  const body=await response.text();
  try{return JSON.parse(body)}
  catch(e){throw Error(name+' returned invalid JSON: '+body.slice(0,180))}
}
async function load(){
  try{
    let rs=await Promise.all([
      fetch('/files?source=app&x='+Date.now(),{cache:'no-store',credentials:'include'}),
      fetch('/files?source=received&x='+Date.now(),{cache:'no-store',credentials:'include'}),
      fetch('/api/web-clients?x='+Date.now(),{cache:'no-store',credentials:'include'})
    ]);
    if(rs.some(r=>r.status===401)){
      el('app').classList.add('hidden');el('gate').classList.remove('hidden');return
    }
    if(rs.some(r=>!r.ok)){throw Error('File list request failed ('+rs.map(r=>r.status).join('/')+')')}
    let a=await jsonResponse(rs[0],'Sent files'),
        b=await jsonResponse(rs[1],'Received files'),
        c=await jsonResponse(rs[2],'Web clients');
    const sSig=JSON.stringify(a),rSig=JSON.stringify(b);
    if(sSig!==lastSentSig){lastSentSig=sSig;render('sent',a)}
    if(rSig!==lastReceivedSig){lastReceivedSig=rSig;render('received',b)}
    const clients=Array.isArray(c)?c:(Array.isArray(c.clients)?c.clients:[]);
    const cSig=JSON.stringify(clients);
    el('clientCount').textContent=clients.length+' client'+(clients.length===1?'':'s');
    if(cSig!==lastClientsSig){
      lastClientsSig=cSig;
      const box=el('clients');
      if(!clients.length){box.textContent='No web clients connected.'}
      else{
        box.innerHTML='';
        clients.forEach(x=>{
          const row=document.createElement('div');
          row.style.cssText='padding:10px;text-align:left;border-bottom:1px solid #263750;display:flex;align-items:center;justify-content:space-between;gap:8px';
          const info=document.createElement('div');
          info.innerHTML='<b>'+esc(x.ip)+'</b><br><span class=tag>Connected '+new Date(x.connected_at).toLocaleTimeString()+'</span>';
          const btn=document.createElement('button');
          btn.className='btn danger';
          btn.style.cssText='padding:6px 10px';
          btn.textContent='Disconnect';
          btn.onclick=()=>disconnectClient(x.id);
          row.appendChild(info);row.appendChild(btn);box.appendChild(row);
        });
      }
    }
  }catch(e){
    el('clients').textContent='Unable to refresh files: '+(e.message||'unknown error');
  }
}
async function disconnectClient(id){
  await fetch('/api/web-clients/disconnect?id='+encodeURIComponent(id),{method:'POST',cache:'no-store',credentials:'include'});
  lastClientsSig='';
  load();
}
let zoom=1;
function formatBytes(n){if(!n)return '0 B';let u=['B','KB','MB','GB'];let i=Math.min(Math.floor(Math.log(n)/Math.log(1024)),3);return (n/Math.pow(1024,i)).toFixed(i?1:0)+' '+u[i]}
function render(id,a){
  let g=el(id);
  if(!a.length){g.innerHTML='<div class=empty style="grid-column:1/-1;min-height:120px">No files yet.</div>';return}
  g.innerHTML='';
  a.forEach(p=>{
    const card=document.createElement('div');card.className='file';
    if(p.type==='image'){const img=document.createElement('img');img.src=p.url;img.alt='';img.loading='lazy';card.appendChild(img)}
    else if(p.type==='video'){const vid=document.createElement('video');vid.src=p.url;vid.controls=true;vid.preload='metadata';card.appendChild(vid)}
    else{const ic=document.createElement('div');ic.className='fileIcon';ic.textContent=p.type==='pdf'?'PDF':'📄';card.appendChild(ic)}
    const meta=document.createElement('div');meta.className='meta';
    meta.innerHTML=esc(p.filename)+'<br><span>'+formatBytes(p.size)+'</span><br>';
    const link=document.createElement('a');link.href=p.download_url;link.download=p.filename;link.textContent='Download';
    link.onclick=e=>e.stopPropagation();
    meta.appendChild(link);card.appendChild(meta);
    card.onclick=()=>openViewer(p.url,p.type,p.filename);
    g.appendChild(card);
  });
}
function openViewer(url,type,name){
  zoom=1;el('dl').href=url;el('dl').download=name;el('dl').classList.remove('hidden');el('view').dataset.type=type;
  el('view').innerHTML='';
  let media;
  if(type==='image'){media=document.createElement('img');media.id='viewerMedia';media.src=url}
  else if(type==='video'){media=document.createElement('video');media.id='viewerMedia';media.src=url;media.controls=true;media.autoplay=true}
  else if(type==='pdf'){media=document.createElement('iframe');media.id='viewerMedia';media.src=url}
  else{media=document.createElement('div');media.style.textAlign='center';media.innerHTML='<div class=fileIcon>📄</div><h3>'+esc(name)+'</h3>'}
  el('view').appendChild(media);
  el('modal').classList.remove('hidden');applyZoom();
}
function applyZoom(){let v=document.getElementById('viewerMedia');if(v&&el('view').dataset.type==='image')v.style.transform='scale('+zoom+')';el('zr').textContent=Math.round(zoom*100)+'%'}
el('zo').onclick=()=>{zoom=Math.max(.25,zoom-.25);applyZoom()};
el('zi').onclick=()=>{zoom=Math.min(3,zoom+.25);applyZoom()};
el('zr').onclick=()=>{zoom=1;applyZoom()};
async function showQr(){
  try{
    let r=await fetch('/api/qr?x='+Date.now(),{cache:'no-store',credentials:'include'}),d=await r.json();
    if(!r.ok)throw Error(d.detail||'QR failed');
    el('dl').classList.add('hidden');
    el('view').innerHTML='<div style="text-align:center"><img style="width:min(78vw,512px);height:min(78vw,512px);background:#fff;padding:14px;border-radius:18px" src="'+d.data+'"><h3>Scan to pair another browser</h3><p class=tag>PIN is included in the QR</p><button class="btn" id="copyQrUrl">Copy Pairing URL</button></div>';
    el('copyQrUrl').onclick=()=>copyText(d.url);
    el('modal').classList.remove('hidden');
  }catch(e){showMsg(e.message||'QR generation failed',true)}
}
function navigate(target){
  document.querySelectorAll('.nav button').forEach(x=>x.classList.remove('active'));
  let item=[...document.querySelectorAll('.nav button')].find(x=>x.dataset.target===target);
  if(item)item.classList.add('active');
  if(target==='send')el('pick').click();
  else if(target==='receive'){load();el('sent').scrollIntoView({behavior:'smooth'})}
  else if(target==='text')el('textPanel').scrollIntoView({behavior:'smooth'});
  else if(target==='clients')el('clients').scrollIntoView({behavior:'smooth'});
  else if(target==='settings')showSettings();
  else window.scrollTo({top:0,behavior:'smooth'});
}
document.querySelectorAll('.nav button').forEach(b=>b.onclick=()=>navigate(b.dataset.target));
el('sendFiles').onclick=()=>el('pick').click();
el('receiveFiles').onclick=()=>{load();el('sent').scrollIntoView({behavior:'smooth'})};
el('sendTextAction').onclick=()=>navigate('text');
el('pick').onchange=()=>{
  const fs=[...el('pick').files];if(!fs.length)return;el('pick').value='';
  let pending=fs.length,ok=0,failed=0;
  fs.forEach(f=>{
    const row=document.createElement('div');row.className='qrow';
    row.textContent='Uploading '+f.name+'… 0%';
    el('uploadQueue').prepend(row);
    let x=new XMLHttpRequest();
    const t0=performance.now();
    x.open('POST','/upload?source=web&filename='+encodeURIComponent(f.name));
    x.withCredentials=true;
    x.upload.onprogress=e=>{if(e.lengthComputable){const sec=(performance.now()-t0)/1000;const spd=sec>0.2?' • '+formatBytes(e.loaded/sec)+'/s':'';row.textContent='Uploading '+f.name+'… '+Math.round(e.loaded*100/e.total)+'%'+spd}};
    x.onload=()=>{
      if(x.status>=200&&x.status<300){const sec=(performance.now()-t0)/1000;const spd=sec>0.1?' ('+formatBytes(f.size/sec)+'/s)':'';ok++;row.textContent='Sent '+f.name+' ✓'+spd;setTimeout(()=>row.remove(),2500)}
      else{failed++;row.textContent='Failed '+f.name+' (HTTP '+x.status+')'}
      pending--;if(pending===0){lastReceivedSig='';load()}
    };
    x.onerror=()=>{failed++;row.textContent='Network error uploading '+f.name;pending--;if(pending===0)load()};
    x.send(f);
  });
};
let lastMsgsSig='';
async function loadMsgs(){
  try{
    const r=await fetch('/api/messages?x='+Date.now(),{cache:'no-store',credentials:'include'});
    if(!r.ok)return;
    const list=await r.json();
    const sig=JSON.stringify(list);
    if(sig===lastMsgsSig)return;
    lastMsgsSig=sig;
    const box=el('messagesList');
    if(!list.length){box.innerHTML='<div class=empty style="min-height:70px">No messages yet.</div>';return}
    box.innerHTML='';
    list.forEach(m=>{
      const card=document.createElement('div');
      card.style.cssText='border:1px solid #243854;border-left:3px solid '+(m.sender==='phone'?'#1ee39a':'#5b8dff')+';background:#0f1c2d;border-radius:10px;padding:10px';
      const head=document.createElement('div');
      head.style.cssText='display:flex;justify-content:space-between;align-items:center;gap:8px;margin-bottom:5px;font-size:11px;color:#8fa5c5';
      head.innerHTML='<b>'+(m.sender==='phone'?'From Phone':'From Browser')+'</b><span>'+esc(m.created_at?new Date(m.created_at).toLocaleTimeString():'')+'</span>';
      const cb=document.createElement('button');
      cb.className='btn alt';cb.style.cssText='padding:3px 9px;font-size:11px';cb.textContent='Copy';
      cb.onclick=()=>copyText(m.text||'');
      head.appendChild(cb);
      const body=document.createElement('div');
      body.style.cssText='white-space:pre-wrap;word-break:break-word;font-size:13px';
      body.textContent=m.text||'';
      card.appendChild(head);card.appendChild(body);box.appendChild(card);
    });
  }catch(_){}
}
setInterval(()=>{if(!el('app').classList.contains('hidden'))loadMsgs()},3000);
function autoText(){let e=el('textInput');e.style.height='auto';e.style.height=Math.min(e.scrollHeight,210)+'px';e.style.overflowY=e.scrollHeight>210?'auto':'hidden'}
el('textInput').oninput=autoText;
el('textInput').onkeydown=e=>{if((e.ctrlKey||e.metaKey)&&e.key==='Enter'){e.preventDefault();el('sendText').click()}};
el('paste').onclick=async()=>{try{el('textInput').value=await navigator.clipboard.readText();autoText();el('textMsg').textContent='Pasted ✓'}catch(e){el('textMsg').textContent='Clipboard API unavailable on plain HTTP — press Ctrl+V'}};
el('clearText').onclick=()=>{el('textInput').value='';autoText();el('textMsg').textContent=''};
el('sendText').onclick=async()=>{
  let t=el('textInput').value.trim();if(!t)return;
  let r=await fetch('/api/messages',{method:'POST',headers:{'Content-Type':'application/json'},credentials:'include',body:JSON.stringify({text:t,sender:'web'})});
  el('textMsg').textContent=r.ok?'Sent ✓':'Send failed (HTTP '+r.status+')';
  if(r.ok){el('textInput').value='';autoText();lastMsgsSig='';loadMsgs()}
};
el('receiveText').onclick=()=>{lastMsgsSig='';loadMsgs()};
el('clearMsgs').onclick=async()=>{await fetch('/api/messages',{method:'DELETE',credentials:'include'});lastMsgsSig='';loadMsgs()};
function closeModal(){el('modal').classList.add('hidden');el('view').innerHTML='';el('dl').classList.remove('hidden')}
el('cl').onclick=closeModal;
document.addEventListener('keydown',e=>{if(e.key==='Escape')closeModal()});
async function showSettings(){
  let r=await fetch('/api/info?x='+Date.now(),{cache:'no-store',credentials:'include'}),d=await r.json();
  el('dl').classList.add('hidden');
  el('view').innerHTML='<div style="max-width:520px;width:90%;text-align:left;background:#0c1725;padding:24px;border-radius:18px"><h2>Server Settings</h2><p>Address: <code>'+esc(d.ip)+':'+d.port+'</code></p><p>Used: '+formatBytes(d.used_bytes)+'<br>Free: '+formatBytes(d.free_bytes)+'<br>Total: '+formatBytes(d.total_bytes)+'</p><div class=row><button class="btn alt" id="copyAddrBtn">Copy Address</button><button class="btn danger" id="logoutBtn">Logout</button><button class="btn" id="closeSettingsBtn">Close</button></div></div>';
  el('copyAddrBtn').onclick=()=>copyText(location.origin);
  el('logoutBtn').onclick=logout;
  el('closeSettingsBtn').onclick=closeModal;
  el('modal').classList.remove('hidden');
}
async function logout(){await fetch('/api/logout',{method:'POST',credentials:'include'});location.reload()}
const qp=new URLSearchParams(location.search);
if(qp.get('pin')){
  const qpPin=qp.get('pin');
  history.replaceState({},document.title,location.pathname);
  el('pin').value=qpPin;
  pair(qpPin);
}
setInterval(()=>{if(!el('app').classList.contains('hidden'))load()},4000);
fetch('/api/session',{cache:'no-store',credentials:'include'}).then(r=>r.json()).then(d=>{if(d.authorized){el('gate').classList.add('hidden');el('app').classList.remove('hidden');load()}}).catch(()=>{});
</script></body></html>"""
    }
}