package com.ramnotes.ram_notes.data

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.abs

object LanSyncManager {
    const val DEFAULT_SYNC_PORT = 47474

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val seenNonces = ConcurrentHashMap<String, Long>()

    fun isServerRunning(): Boolean = running.get()

    private fun checkAndRecordNonce(nonce: String, nowMs: Long): Boolean {
        if (nonce.isBlank()) return false
        val it = seenNonces.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value > DeviceIdentity.MAX_CLOCK_SKEW_MS * 2) {
                it.remove()
            }
        }
        return seenNonces.putIfAbsent(nonce, nowMs) == null
    }

    fun detectLocalIpAddress(): String {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            val candidates = mutableListOf<Pair<Int, String>>()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                val priority = when {
                    name.startsWith("ap") || name.startsWith("wlan") || name.startsWith("swlan") -> 0
                    else -> 1
                }
                for (addr in iface.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        candidates.add(priority to ip)
                    }
                }
            }
            candidates.sortedBy { it.first }.firstOrNull()?.second ?: "192.168.43.1"
        } catch (_: Exception) {
            "192.168.43.1"
        }
    }

    fun startServer(
        repo: RamNotesRepository,
        port: Int = DEFAULT_SYNC_PORT,
        onMerged: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (running.get()) return
        thread(isDaemon = true, name = "RamNotesSyncServer") {
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                running.set(true)
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    thread(isDaemon = true) {
                        handleClient(client, repo, onMerged)
                    }
                }
            } catch (e: Exception) {
                onError(e.message ?: "Failed to start sync server")
            } finally {
                running.set(false)
                try {
                    serverSocket?.close()
                } catch (_: Exception) {
                }
                serverSocket = null
            }
        }
    }

    fun stopServer() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    private fun verifyIncomingHeaders(
        headers: Map<String, String>,
        body: ByteArray,
        repo: RamNotesRepository
    ): String? {
        val devId = headers["x-device-id"] ?: return "missing device id"
        val tsMs = headers["x-sync-ts"]?.toLongOrNull() ?: return "invalid timestamp"
        val nonce = headers["x-sync-nonce"] ?: return "missing nonce"
        val sig = headers["x-sync-sig"] ?: return "missing signature"

        val nowMs = System.currentTimeMillis()
        if (abs(nowMs - tsMs) > DeviceIdentity.MAX_CLOCK_SKEW_MS) {
            return "timestamp out of window"
        }
        if (!checkAndRecordNonce(nonce, nowMs)) {
            return "replayed nonce"
        }
        val pubB64 = repo.getTrustedPeerPubKey(devId) ?: return "untrusted device"
        if (!DeviceIdentity.verifySignature(pubB64, tsMs, nonce, body, sig)) {
            return "invalid signature"
        }
        return null
    }

    private fun handleClient(
        socket: Socket,
        repo: RamNotesRepository,
        onMerged: () -> Unit
    ) {
        socket.use { sock ->
            sock.soTimeout = 5000
            val input = BufferedInputStream(sock.getInputStream())
            val requestLine = readLineAscii(input) ?: return
            val parts = requestLine.trim().split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            val headers = mutableMapOf<String, String>()
            var contentLength = 0
            while (true) {
                val header = readLineAscii(input) ?: break
                if (header.isEmpty()) break
                val colon = header.indexOf(':')
                if (colon > 0) {
                    val k = header.substring(0, colon).trim().lowercase()
                    val v = header.substring(colon + 1).trim()
                    if (k == "content-length") {
                        contentLength = v.toIntOrNull() ?: 0
                    }
                    headers[k] = v
                }
            }

            when {
                method == "GET" && path == "/health" -> {
                    writeHttpJson(sock, "200 OK", """{"ok":true,"app":"ram-notes"}""", sign = false)
                }
                method == "GET" && path == "/state" -> {
                    val err = verifyIncomingHeaders(headers, ByteArray(0), repo)
                    if (err != null) {
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"$err"}""", sign = false)
                        return
                    }
                    val json = repo.loadState().toJson().toString()
                    writeHttpJson(sock, "200 OK", json, sign = true)
                }
                method == "POST" && path == "/sync" -> {
                    if (contentLength <= 0 || contentLength > 8 * 1024 * 1024) {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"invalid body size"}""", sign = false)
                        return
                    }
                    val bodyBytes = readExact(input, contentLength) ?: run {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"incomplete body"}""", sign = false)
                        return
                    }
                    val err = verifyIncomingHeaders(headers, bodyBytes, repo)
                    if (err != null) {
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"$err"}""", sign = false)
                        return
                    }
                    val remote = try {
                        HotState.fromJson(JSONObject(String(bodyBytes, StandardCharsets.UTF_8)))
                    } catch (_: Exception) {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"invalid json"}""", sign = false)
                        return
                    }
                    val merged = repo.mergeRemoteState(remote)
                    onMerged()
                    writeHttpJson(sock, "200 OK", merged.toJson().toString(), sign = true)
                }
                else -> {
                    writeHttpJson(sock, "404 Not Found", """{"error":"not found"}""", sign = false)
                }
            }
        }
    }

    fun triggerAutoPush(context: Context, repo: RamNotesRepository) {
        val prefs = context.getSharedPreferences("ram_notes_sync", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("auto_sync_enabled", true)) return
        val peer = prefs.getString("last_peer", null)?.trim().orEmpty()
        if (peer.isEmpty()) return
        thread(isDaemon = true, name = "RamNotesAutoPush") {
            syncWithPeer(peer, repo)
        }
    }

    fun pairWithQrUri(uriStr: String, repo: RamNotesRepository): Result<String> {
        return try {
            val uri = Uri.parse(uriStr.trim())
            val host = uri.host ?: return Result.failure(IllegalArgumentException("Invalid QR host"))
            val port = if (uri.port > 0) uri.port else DEFAULT_SYNC_PORT
            val peerId = uri.getQueryParameter("id")?.trim().orEmpty()
            val pkB64Url = uri.getQueryParameter("pk")?.trim().orEmpty()
            val token = uri.getQueryParameter("tok")?.trim().orEmpty()
            if (peerId.isEmpty() || pkB64Url.isEmpty() || token.isEmpty()) {
                return Result.failure(IllegalArgumentException("Incomplete pairing QR"))
            }
            val peerPubStd = DeviceIdentity.decodeB64UrlToStdB64(pkB64Url)
                ?: return Result.failure(IllegalArgumentException("Invalid QR public key"))

            val reqJson = JSONObject()
                .put("deviceId", DeviceIdentity.getDeviceId())
                .put("label", Build.MODEL ?: "Android")
                .put("publicKey", DeviceIdentity.getPublicKeyB64())
                .put("token", token)
                .toString()
                .toByteArray(StandardCharsets.UTF_8)

            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 4000)
                sock.soTimeout = 5000
                val reqHeader = ("POST /pair HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${reqJson.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                val out = sock.getOutputStream()
                out.write(reqHeader)
                out.write(reqJson)
                out.flush()

                val raw = sock.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                val sep = raw.indexOf("\r\n\r\n")
                if (sep < 0) return Result.failure(IllegalStateException("Invalid pair response"))
                val rawHeaders = raw.substring(0, sep)
                val statusLine = rawHeaders.lines().firstOrNull().orEmpty()
                val body = raw.substring(sep + 4)
                if (!statusLine.contains(" 200 ")) {
                    return Result.failure(IllegalStateException("Pair rejected: $statusLine $body"))
                }
                val respHeaders = parseHeaders(rawHeaders)
                val respTs = respHeaders["x-sync-ts"]?.toLongOrNull()
                    ?: return Result.failure(SecurityException("Missing pair response timestamp"))
                val respNonce = respHeaders["x-sync-nonce"].orEmpty()
                val respSig = respHeaders["x-sync-sig"].orEmpty()
                if (!DeviceIdentity.verifySignature(
                        peerPubStd,
                        respTs,
                        respNonce,
                        body.toByteArray(StandardCharsets.UTF_8),
                        respSig
                    )
                ) {
                    return Result.failure(SecurityException("Invalid laptop signature"))
                }
            }

            repo.upsertTrustedPeer(
                RamNotesDbHelper.TrustedPeer(
                    deviceId = peerId,
                    label = "Laptop",
                    publicKeyB64 = peerPubStd,
                    pairedAtMs = System.currentTimeMillis()
                )
            )
            Result.success("$host:$port")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun syncWithPeer(peerInput: String, repo: RamNotesRepository): Result<HotState> {
        return try {
            val trimmed = peerInput.trim()
                .removePrefix("http://")
                .removePrefix("https://")
                .trimEnd('/')
            val (host, port) = if (trimmed.contains(':')) {
                val idx = trimmed.lastIndexOf(':')
                trimmed.substring(0, idx) to (trimmed.substring(idx + 1).toIntOrNull() ?: DEFAULT_SYNC_PORT)
            } else {
                trimmed to DEFAULT_SYNC_PORT
            }
            val bodyBytes = repo.loadState().toJson().toString().toByteArray(StandardCharsets.UTF_8)
            val tsMs = System.currentTimeMillis()
            val nonce = DeviceIdentity.randomHex16()
            val sig = DeviceIdentity.signPayload(tsMs, nonce, bodyBytes)
            val myId = DeviceIdentity.getDeviceId()

            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 5000)
                sock.soTimeout = 5000
                val reqHeader = ("POST /sync HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${bodyBytes.size}\r\n" +
                    "X-Device-Id: $myId\r\n" +
                    "X-Sync-Ts: $tsMs\r\n" +
                    "X-Sync-Nonce: $nonce\r\n" +
                    "X-Sync-Sig: $sig\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                val out = sock.getOutputStream()
                out.write(reqHeader)
                out.write(bodyBytes)
                out.flush()

                val raw = sock.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                val sep = raw.indexOf("\r\n\r\n")
                if (sep < 0) {
                    return Result.failure(IllegalStateException("Invalid HTTP response"))
                }
                val rawHeaders = raw.substring(0, sep)
                val statusLine = rawHeaders.lines().firstOrNull().orEmpty()
                val body = raw.substring(sep + 4)
                if (!statusLine.contains(" 200 ")) {
                    return Result.failure(SecurityException("Sync rejected ($statusLine)"))
                }

                val respHeaders = parseHeaders(rawHeaders)
                val peerId = respHeaders["x-device-id"].orEmpty()
                val respTs = respHeaders["x-sync-ts"]?.toLongOrNull()
                    ?: return Result.failure(SecurityException("Missing peer timestamp"))
                if (abs(System.currentTimeMillis() - respTs) > DeviceIdentity.MAX_CLOCK_SKEW_MS) {
                    return Result.failure(SecurityException("Peer timestamp out of window"))
                }
                val respNonce = respHeaders["x-sync-nonce"].orEmpty()
                val respSig = respHeaders["x-sync-sig"].orEmpty()
                val peerPub = repo.getTrustedPeerPubKey(peerId)
                    ?: return Result.failure(SecurityException("Untrusted peer (scan QR to pair)"))
                if (!DeviceIdentity.verifySignature(
                        peerPub,
                        respTs,
                        respNonce,
                        body.toByteArray(StandardCharsets.UTF_8),
                        respSig
                    )
                ) {
                    return Result.failure(SecurityException("Invalid peer signature"))
                }

                val remote = HotState.fromJson(JSONObject(body))
                val merged = repo.mergeRemoteState(remote)
                Result.success(merged)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun parseHeaders(rawHeaders: String): Map<String, String> {
        val map = mutableMapOf<String, String>()
        for (line in rawHeaders.lines().drop(1)) {
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }
        return map
    }

    private fun writeHttpJson(socket: Socket, status: String, body: String, sign: Boolean) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val extra = if (sign) {
            val ts = System.currentTimeMillis()
            val nonce = DeviceIdentity.randomHex16()
            val sig = DeviceIdentity.signPayload(ts, nonce, bodyBytes)
            "X-Device-Id: ${DeviceIdentity.getDeviceId()}\r\n" +
                "X-Sync-Ts: $ts\r\n" +
                "X-Sync-Nonce: $nonce\r\n" +
                "X-Sync-Sig: $sig\r\n"
        } else {
            ""
        }
        val header = ("HTTP/1.1 $status\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            extra +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(header)
        out.write(bodyBytes)
        out.flush()
    }

    private fun readLineAscii(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(StandardCharsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.US_ASCII)
            }
            buf.write(b)
            prev = b
        }
    }

    private fun readExact(input: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buf, offset, count - offset)
            if (read <= 0) return null
            offset += read
        }
        return buf
    }
}
