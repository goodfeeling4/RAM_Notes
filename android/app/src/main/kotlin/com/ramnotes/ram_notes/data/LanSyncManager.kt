package com.ramnotes.ram_notes.data

import android.content.Context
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

object LanSyncManager {
    const val DEFAULT_SYNC_PORT = 47474

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null

    fun isServerRunning(): Boolean = running.get()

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

            var contentLength = 0
            while (true) {
                val header = readLineAscii(input) ?: break
                if (header.isEmpty()) break
                val colon = header.indexOf(':')
                if (colon > 0) {
                    val k = header.substring(0, colon).trim()
                    val v = header.substring(colon + 1).trim()
                    if (k.equals("Content-Length", ignoreCase = true)) {
                        contentLength = v.toIntOrNull() ?: 0
                    }
                }
            }

            when {
                method == "GET" && path == "/health" -> {
                    writeHttpJson(sock, "200 OK", """{"ok":true,"app":"ram-notes"}""")
                }
                method == "GET" && path == "/state" -> {
                    val json = repo.loadState().toJson().toString()
                    writeHttpJson(sock, "200 OK", json)
                }
                method == "POST" && path == "/sync" -> {
                    if (contentLength <= 0 || contentLength > 8 * 1024 * 1024) {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"invalid body size"}""")
                        return
                    }
                    val bodyBytes = readExact(input, contentLength) ?: run {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"incomplete body"}""")
                        return
                    }
                    val remote = try {
                        HotState.fromJson(JSONObject(String(bodyBytes, StandardCharsets.UTF_8)))
                    } catch (_: Exception) {
                        writeHttpJson(sock, "400 Bad Request", """{"error":"invalid json"}""")
                        return
                    }
                    val merged = repo.mergeRemoteState(remote)
                    onMerged()
                    writeHttpJson(sock, "200 OK", merged.toJson().toString())
                }
                else -> {
                    writeHttpJson(sock, "404 Not Found", """{"error":"not found"}""")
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
            val localJson = repo.loadState().toJson().toString().toByteArray(StandardCharsets.UTF_8)
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), 5000)
                sock.soTimeout = 5000
                val reqHeader = ("POST /sync HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${localJson.size}\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                val out = sock.getOutputStream()
                out.write(reqHeader)
                out.write(localJson)
                out.flush()

                val raw = sock.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
                val sep = raw.indexOf("\r\n\r\n")
                if (sep < 0) {
                    return Result.failure(IllegalStateException("Invalid HTTP response"))
                }
                val body = raw.substring(sep + 4)
                val remote = HotState.fromJson(JSONObject(body))
                val merged = repo.mergeRemoteState(remote)
                Result.success(merged)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun writeHttpJson(socket: Socket, status: String, body: String) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val header = ("HTTP/1.1 $status\r\n" +
            "Content-Type: application/json\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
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
