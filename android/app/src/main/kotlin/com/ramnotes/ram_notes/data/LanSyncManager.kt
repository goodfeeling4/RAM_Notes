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
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

object LanSyncManager {
    const val DEFAULT_SYNC_PORT = 47474
    private const val MAX_SYNC_BODY_BYTES = 8 * 1024 * 1024
    private const val MAX_HEADER_LINE_BYTES = 8 * 1024
    private const val MAX_HEADER_COUNT = 64
    private const val MAX_ACTIVE_CONNS = 16

    private val running = AtomicBoolean(false)
    private val activeConnections = AtomicInteger(0)
    private var serverSocket: ServerSocket? = null
    private val seenNonces = ConcurrentHashMap<String, Long>()
    private val autoPushLock = Any()
    private val autoPushExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RamNotesAutoPush").apply { isDaemon = true }
    }
    private var pendingAutoPush: ScheduledFuture<*>? = null
    private const val AUTO_PUSH_DEBOUNCE_MS = 750L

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
                    if (activeConnections.get() >= MAX_ACTIVE_CONNS) {
                        try {
                            writeHttpJson(client, "503 Service Unavailable", """{"error":"busy"}""", sign = false)
                        } catch (_: Exception) {
                        } finally {
                            try { client.close() } catch (_: Exception) {}
                        }
                        continue
                    }
                    activeConnections.incrementAndGet()
                    thread(isDaemon = true) {
                        try {
                            handleClient(client, repo, onMerged)
                        } finally {
                            activeConnections.decrementAndGet()
                        }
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
    ): Pair<String?, Pair<String, String>?> {
        val devId = headers["x-device-id"] ?: return "missing device id" to null
        val tsMs = headers["x-sync-ts"]?.toLongOrNull() ?: return "invalid timestamp" to null
        val nonce = headers["x-sync-nonce"] ?: return "missing nonce" to null
        val sig = headers["x-sync-sig"] ?: return "missing signature" to null

        val nowMs = System.currentTimeMillis()
        if (abs(nowMs - tsMs) > DeviceIdentity.MAX_CLOCK_SKEW_MS) {
            return "timestamp out of window" to null
        }
        if (!checkAndRecordNonce(nonce, nowMs) ||
            !repo.checkAndRecordNonce(nonce, nowMs, DeviceIdentity.MAX_CLOCK_SKEW_MS * 2)
        ) {
            return "replayed nonce" to null
        }
        val (pubB64, wrappedKey) = repo.getTrustedPeerKeys(devId) ?: return "untrusted device" to null
        val sharedKey = runCatching { SyncCipher.unwrapKeyFromStorage(wrappedKey) }.getOrNull()
            ?: return "shared key unwrap failed (re-pair)" to null
        if (!DeviceIdentity.verifySignature(pubB64, tsMs, nonce, body, sig)) {
            return "invalid signature" to null
        }
        return null to (devId to sharedKey)
    }

    private fun handleClient(
        socket: Socket,
        repo: RamNotesRepository,
        onMerged: () -> Unit
    ) {
        socket.use { sock ->
            sock.soTimeout = 5000
            val deadlineMs = System.currentTimeMillis() + 10_000L
            val input = BufferedInputStream(sock.getInputStream())
            val requestLine = readLineAscii(input, deadlineMs) ?: return
            val parts = requestLine.trim().split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            val headers = mutableMapOf<String, String>()
            var contentLength = 0
            while (true) {
                val header = readLineAscii(input, deadlineMs) ?: run {
                    writeHttpJson(sock, "400 Bad Request", """{"error":"header too large or timed out"}""", sign = false)
                    return
                }
                if (header.isEmpty()) break
                if (headers.size >= MAX_HEADER_COUNT) {
                    writeHttpJson(sock, "400 Bad Request", """{"error":"too many headers"}""", sign = false)
                    return
                }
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
                    val (err, peerPair) = verifyIncomingHeaders(headers, ByteArray(0), repo)
                    if (err != null || peerPair == null) {
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"$err"}""", sign = false)
                        return
                    }
                    val sharedKey = peerPair.second
                    if (sharedKey.isEmpty()) {
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"shared key required"}""", sign = false)
                        return
                    }
                    val jsonBytes = repo.loadState().toJson().toString().toByteArray(StandardCharsets.UTF_8)
                    writeHttpEncrypted(sock, "200 OK", jsonBytes, encKey = sharedKey)
                }
                method == "POST" && path == "/sync" -> {
                    if (contentLength <= 0 || contentLength > MAX_SYNC_BODY_BYTES) {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"invalid body size"}""", sign = false)
                        return
                    }
                    val bodyBytes = readExact(input, contentLength, deadlineMs) ?: run {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"incomplete body"}""", sign = false)
                        return
                    }
                    val (err, peerPair) = verifyIncomingHeaders(headers, bodyBytes, repo)
                    if (err != null || peerPair == null) {
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"$err"}""", sign = false)
                        return
                    }
                    val sharedKey = peerPair.second
                    if (sharedKey.isEmpty()) {
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"shared key required"}""", sign = false)
                        return
                    }
                    val reqNonce = headers["x-sync-nonce"].orEmpty()
                    val iv = headers["x-sync-iv"].orEmpty()
                    if (headers["x-sync-enc"] != "aes-256-gcm" || iv.isEmpty()) {
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"encryption required"}""", sign = false)
                        return
                    }
                    val plaintextBytes = try {
                        val msgKey = SyncCipher.hkdfDeriveB64(
                            sharedKey,
                            reqNonce.toByteArray(StandardCharsets.UTF_8),
                            "ramnotes-sync-v1".toByteArray(StandardCharsets.UTF_8)
                        )
                        SyncCipher.decryptAesGcm(msgKey, iv, bodyBytes)
                    } catch (_: Exception) {
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"decryption failed"}""", sign = false)
                        return
                    }

                    val remote = try {
                        HotState.fromJson(JSONObject(String(plaintextBytes, StandardCharsets.UTF_8)))
                    } catch (_: Exception) {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"invalid json"}""", sign = false)
                        return
                    }
                    val merged = repo.mergeRemoteState(remote)
                    repo.setMeta("last_sync_peer_id", peerPair.first)
                    onMerged()
                    val respPlain = merged.toJson().toString().toByteArray(StandardCharsets.UTF_8)
                    writeHttpEncrypted(
                        sock,
                        "200 OK",
                        respPlain,
                        encKey = sharedKey
                    )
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
        synchronized(autoPushLock) {
            pendingAutoPush?.cancel(false)
            pendingAutoPush = autoPushExecutor.schedule(
                { syncWithPeer(peer, repo) },
                AUTO_PUSH_DEBOUNCE_MS,
                TimeUnit.MILLISECONDS
            )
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

            val ephKp = SyncCipher.generateEphemeralEcdhPair()
            val ephPubB64 = android.util.Base64.encodeToString(ephKp.public.encoded, android.util.Base64.NO_WRAP)
            val ecdhRaw = SyncCipher.ecdhSecret(ephKp.private, peerPubStd)
            val pairKeyB64 = android.util.Base64.encodeToString(
                SyncCipher.hkdfSha256(
                    ecdhRaw,
                    token.toByteArray(StandardCharsets.UTF_8),
                    "ramnotes-pair-v1".toByteArray(StandardCharsets.UTF_8)
                ),
                android.util.Base64.NO_WRAP
            )
            val sharedKeyB64 = android.util.Base64.encodeToString(
                SyncCipher.hkdfSha256(
                    ecdhRaw,
                    token.toByteArray(StandardCharsets.UTF_8),
                    "ramnotes-shared-v1".toByteArray(StandardCharsets.UTF_8)
                ),
                android.util.Base64.NO_WRAP
            )

            val reqJson = JSONObject()
                .put("deviceId", DeviceIdentity.getDeviceId())
                .put("label", Build.MODEL ?: "Android")
                .put("publicKey", DeviceIdentity.getPublicKeyB64())
                .put("ecdhPublicKey", ephPubB64)
                .put("token", token)
                .toString()
                .toByteArray(StandardCharsets.UTF_8)

            val (pairIv, pairCt) = SyncCipher.encryptAesGcm(pairKeyB64, reqJson)

            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 4000)
                sock.soTimeout = 5000
                val reqHeader = ("POST /pair HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Content-Type: application/octet-stream\r\n" +
                    "Content-Length: ${pairCt.size}\r\n" +
                    "X-Sync-Enc: aes-256-gcm\r\n" +
                    "X-Sync-Iv: $pairIv\r\n" +
                    "X-Sync-Eph-Pk: $ephPubB64\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                val out = sock.getOutputStream()
                out.write(reqHeader)
                out.write(pairCt)
                out.flush()

                val rawBytes = readBoundedBytes(
                    sock.getInputStream(),
                    MAX_SYNC_BODY_BYTES + 64 * 1024,
                    System.currentTimeMillis() + 10_000L
                ) ?: return Result.failure(IllegalStateException("Pair response exceeded size or timeout"))
                val sep = findHeaderEnd(rawBytes)
                if (sep < 0) return Result.failure(IllegalStateException("Invalid pair response"))
                val rawHeaders = String(rawBytes, 0, sep, StandardCharsets.US_ASCII)
                val statusLine = rawHeaders.lines().firstOrNull().orEmpty()
                val bodyBytes = rawBytes.copyOfRange(sep + 4, rawBytes.size)
                if (!statusLine.contains(" 200 ")) {
                    return Result.failure(
                        IllegalStateException("Pair rejected: $statusLine ${String(bodyBytes, StandardCharsets.UTF_8)}")
                    )
                }
                val respHeaders = parseHeaders(rawHeaders)
                val respTs = respHeaders["x-sync-ts"]?.toLongOrNull()
                    ?: return Result.failure(SecurityException("Missing pair response timestamp"))
                if (abs(System.currentTimeMillis() - respTs) > DeviceIdentity.MAX_CLOCK_SKEW_MS) {
                    return Result.failure(SecurityException("Pair response timestamp out of window"))
                }
                val respNonce = respHeaders["x-sync-nonce"].orEmpty()
                val respNow = System.currentTimeMillis()
                if (!checkAndRecordNonce(respNonce, respNow) ||
                    !repo.checkAndRecordNonce(respNonce, respNow, DeviceIdentity.MAX_CLOCK_SKEW_MS * 2)
                ) {
                    return Result.failure(SecurityException("Replayed pair response nonce"))
                }
                val respSig = respHeaders["x-sync-sig"].orEmpty()
                if (!DeviceIdentity.verifySignature(peerPubStd, respTs, respNonce, bodyBytes, respSig)) {
                    return Result.failure(SecurityException("Invalid laptop signature"))
                }
            }

            repo.upsertTrustedPeer(
                RamNotesDbHelper.TrustedPeer(
                    deviceId = peerId,
                    label = "Laptop",
                    publicKeyB64 = peerPubStd,
                    sharedKeyB64 = SyncCipher.wrapKeyForStorage(sharedKeyB64),
                    pairedAtMs = System.currentTimeMillis()
                )
            )
            repo.setMeta("last_sync_peer_id", peerId)
            repo.setMeta("peer_id_for:$host:$port", peerId)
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

            val plaintext = repo.loadState().toJson().toString().toByteArray(StandardCharsets.UTF_8)
            val peerAddrKey = "$host:$port"
            val boundPeerId = repo.getMeta("peer_id_for:$peerAddrKey")?.takeIf { it.isNotEmpty() }
            val trustedPeers = repo.listTrustedPeers()
            val expectedPeerId = boundPeerId
                ?: repo.getMeta("last_sync_peer_id")?.takeIf { it.isNotEmpty() }
                ?: trustedPeers.singleOrNull()?.deviceId
            val wrappedTargetKey = expectedPeerId
                ?.let { repo.getTrustedPeerKeys(it)?.second }
                ?.takeIf { it.isNotEmpty() }
                ?: trustedPeers.singleOrNull()?.sharedKeyB64?.takeIf { it.isNotEmpty() }
            val targetKey = wrappedTargetKey?.let { SyncCipher.unwrapKeyFromStorage(it) }?.takeIf { it.isNotEmpty() }
                ?: return Result.failure(SecurityException("No unambiguous paired peer key for $peerAddrKey (scan QR to pair)"))

            val nonce = DeviceIdentity.randomHex16()
            val msgKey = SyncCipher.hkdfDeriveB64(
                targetKey,
                nonce.toByteArray(StandardCharsets.UTF_8),
                "ramnotes-sync-v1".toByteArray(StandardCharsets.UTF_8)
            )
            val (ivB64, wireBody) = SyncCipher.encryptAesGcm(msgKey, plaintext)
            val contentType = "application/octet-stream"
            val encHeaders = "X-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: $ivB64\r\n"

            val tsMs = System.currentTimeMillis()
            val sig = DeviceIdentity.signPayload(tsMs, nonce, wireBody)
            val myId = DeviceIdentity.getDeviceId()

            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 5000)
                sock.soTimeout = 5000
                val reqHeader = ("POST /sync HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Content-Type: $contentType\r\n" +
                    "Content-Length: ${wireBody.size}\r\n" +
                    encHeaders +
                    "X-Device-Id: $myId\r\n" +
                    "X-Sync-Ts: $tsMs\r\n" +
                    "X-Sync-Nonce: $nonce\r\n" +
                    "X-Sync-Sig: $sig\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                val out = sock.getOutputStream()
                out.write(reqHeader)
                out.write(wireBody)
                out.flush()

                val rawBytes = readBoundedBytes(
                    sock.getInputStream(),
                    MAX_SYNC_BODY_BYTES + 64 * 1024,
                    System.currentTimeMillis() + 10_000L
                ) ?: return Result.failure(IllegalStateException("Peer response exceeded size or timeout"))
                val sep = findHeaderEnd(rawBytes)
                if (sep < 0) {
                    return Result.failure(IllegalStateException("Invalid HTTP response"))
                }
                val rawHeaders = String(rawBytes, 0, sep, StandardCharsets.US_ASCII)
                val statusLine = rawHeaders.lines().firstOrNull().orEmpty()
                val bodyBytes = rawBytes.copyOfRange(sep + 4, rawBytes.size)
                if (!statusLine.contains(" 200 ")) {
                    return Result.failure(SecurityException("Sync rejected ($statusLine)"))
                }

                val respHeaders = parseHeaders(rawHeaders)
                val peerId = respHeaders["x-device-id"].orEmpty()
                if (boundPeerId != null && peerId != boundPeerId) {
                    return Result.failure(SecurityException("Peer device mismatch (scan QR to pair)"))
                }
                if (expectedPeerId != null && peerId.isNotEmpty() && peerId != expectedPeerId &&
                    repo.getTrustedPeerKeys(peerId) == null
                ) {
                    return Result.failure(SecurityException("Peer device mismatch (scan QR to pair)"))
                }
                val respTs = respHeaders["x-sync-ts"]?.toLongOrNull()
                    ?: return Result.failure(SecurityException("Missing peer timestamp"))
                val respNow = System.currentTimeMillis()
                if (abs(respNow - respTs) > DeviceIdentity.MAX_CLOCK_SKEW_MS) {
                    return Result.failure(SecurityException("Peer timestamp out of window"))
                }
                val respNonce = respHeaders["x-sync-nonce"].orEmpty()
                if (!checkAndRecordNonce(respNonce, respNow) ||
                    !repo.checkAndRecordNonce(respNonce, respNow, DeviceIdentity.MAX_CLOCK_SKEW_MS * 2)
                ) {
                    return Result.failure(SecurityException("Replayed peer response nonce"))
                }
                val respSig = respHeaders["x-sync-sig"].orEmpty()
                val (peerPub, wrappedKey) = repo.getTrustedPeerKeys(peerId)
                    ?: return Result.failure(SecurityException("Untrusted peer (scan QR to pair)"))
                val sharedKey = SyncCipher.unwrapKeyFromStorage(wrappedKey)
                if (sharedKey.isEmpty()) {
                    return Result.failure(SecurityException("Trusted peer lacks shared encryption key (re-pair)"))
                }
                if (!DeviceIdentity.verifySignature(peerPub, respTs, respNonce, bodyBytes, respSig)) {
                    return Result.failure(SecurityException("Invalid peer signature"))
                }

                val iv = respHeaders["x-sync-iv"].orEmpty()
                if (respHeaders["x-sync-enc"] != "aes-256-gcm" || iv.isEmpty()) {
                    return Result.failure(SecurityException("Peer response was not encrypted"))
                }
                val respMsgKey = SyncCipher.hkdfDeriveB64(
                    sharedKey,
                    respNonce.toByteArray(StandardCharsets.UTF_8),
                    "ramnotes-sync-v1".toByteArray(StandardCharsets.UTF_8)
                )
                val respPlain = SyncCipher.decryptAesGcm(respMsgKey, iv, bodyBytes)

                val remote = HotState.fromJson(JSONObject(String(respPlain, StandardCharsets.UTF_8)))
                val merged = repo.mergeRemoteState(remote)
                repo.setMeta("last_sync_peer_id", peerId)
                repo.setMeta("peer_id_for:$peerAddrKey", peerId)
                Result.success(merged)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0..bytes.size - 4) {
            if (bytes[i] == '\r'.code.toByte() &&
                bytes[i + 1] == '\n'.code.toByte() &&
                bytes[i + 2] == '\r'.code.toByte() &&
                bytes[i + 3] == '\n'.code.toByte()
            ) {
                return i
            }
        }
        return -1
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

    private fun writeHttpEncrypted(
        socket: Socket,
        status: String,
        plaintext: ByteArray,
        encKey: String?
    ) {
        val nonce = DeviceIdentity.randomHex16()
        val (contentType, encHeaders, wireBody) = if (!encKey.isNullOrEmpty()) {
            val msgKey = SyncCipher.hkdfDeriveB64(
                encKey,
                nonce.toByteArray(StandardCharsets.UTF_8),
                "ramnotes-sync-v1".toByteArray(StandardCharsets.UTF_8)
            )
            val (ivB64, ct) = SyncCipher.encryptAesGcm(msgKey, plaintext)
            Triple("application/octet-stream", "X-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: $ivB64\r\n", ct)
        } else {
            Triple("application/json", "", plaintext)
        }

        val ts = System.currentTimeMillis()
        val sig = DeviceIdentity.signPayload(ts, nonce, wireBody)
        val header = ("HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${wireBody.size}\r\n" +
            encHeaders +
            "X-Device-Id: ${DeviceIdentity.getDeviceId()}\r\n" +
            "X-Sync-Ts: $ts\r\n" +
            "X-Sync-Nonce: $nonce\r\n" +
            "X-Sync-Sig: $sig\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(header)
        out.write(wireBody)
        out.flush()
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

    private fun readLineAscii(input: InputStream, deadlineMs: Long): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            if (System.currentTimeMillis() > deadlineMs) {
                return null
            }
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(StandardCharsets.US_ASCII.name())
            }
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.US_ASCII)
            }
            if (buf.size() >= MAX_HEADER_LINE_BYTES) {
                return null
            }
            buf.write(b)
            prev = b
        }
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Int, deadlineMs: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            if (System.currentTimeMillis() > deadlineMs) {
                return null
            }
            val n = input.read(chunk)
            if (n <= 0) break
            if (out.size() + n > maxBytes) {
                return null
            }
            out.write(chunk, 0, n)
        }
        return out.toByteArray()
    }

    private fun readExact(input: InputStream, count: Int, deadlineMs: Long): ByteArray? {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            if (System.currentTimeMillis() > deadlineMs) {
                return null
            }
            val read = input.read(buf, offset, count - offset)
            if (read <= 0) return null
            offset += read
        }
        return buf
    }
}
