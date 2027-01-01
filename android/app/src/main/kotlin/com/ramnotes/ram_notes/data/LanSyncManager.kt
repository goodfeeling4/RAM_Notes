package com.ramnotes.ram_notes.data

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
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
import kotlin.concurrent.thread
import kotlin.math.abs

object LanSyncManager {
    const val DEFAULT_SYNC_PORT = 47474
    private const val TAG = "RamNotesSyncGate"
    private const val API_LOG_TAG = "apilogs"
    const val SYNC_PREFS_NAME = "ram_notes_sync"
    const val KEY_AUTO_SYNC_ENABLED = "auto_sync_enabled"
    const val KEY_LAST_PEER = "last_peer"
    private const val MAX_SYNC_BODY_BYTES = 8 * 1024 * 1024
    private const val MAX_HEADER_LINE_BYTES = 8 * 1024
    private const val MAX_HEADER_COUNT = 64
    private const val MAX_ACTIVE_CONNS = 16
    private const val MAX_CONNS_PER_IP = 4
    private const val MAX_NONCE_LEN = 128
    private const val MAX_NONCE_CACHE_ENTRIES = 4096
    private const val HEALTH_CONNECT_TIMEOUT_MS = 1500
    private const val HEALTH_READ_TIMEOUT_MS = 1500
    private const val HEALTH_RETRY_DELAY_MS = 1200L
    private const val UNLOCK_CHECK_DELAY_MS = 1200L

    private val running = AtomicBoolean(false)
    private val gateInitialized = AtomicBoolean(false)
    private val matchingWifiActive = AtomicBoolean(false)
    @Volatile
    private var appContextRef: Context? = null
    private val connLock = Any()
    private var activeTotalConns = 0
    private val activeConnsByIp = HashMap<String, Int>()
    private var serverSocket: ServerSocket? = null
    private val seenNonces = ConcurrentHashMap<String, Long>()
    private val wifiCallbackSubnets = ConcurrentHashMap<Network, List<LocalIpv4Subnet>>()
    private val autoPushLock = Any()
    private val autoPushExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "RamNotesAutoPush").apply { isDaemon = true }
    }
    private var pendingAutoPush: ScheduledFuture<*>? = null
    private const val AUTO_PUSH_DEBOUNCE_MS = 750L

    private val connectionGate = SyncConnectionGate { host, port ->
        probeHealthWithRetry(host, port)
    }

    fun isServerRunning(): Boolean = running.get()

    fun getGateState(): SyncGateState = connectionGate.currentState()

    private fun formatApiUrl(hostPort: String, path: String): String {
        val cleanHostPort = hostPort.trim().ifEmpty { "unknown" }
        val cleanPath = if (path.startsWith('/')) path else "/$path"
        return "http://$cleanHostPort$cleanPath"
    }

    private fun logApiRequesting(
        method: String,
        path: String,
        target: String,
        phase: String,
        detail: String? = null
    ) {
        val suffix = detail?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        val url = formatApiUrl(target, path)
        Log.i(API_LOG_TAG, "apilogs requesting $method $url $phase$suffix")
    }

    private fun logApiListening(
        event: String,
        detail: String? = null
    ) {
        val suffix = detail?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
        Log.i(API_LOG_TAG, "apilogs listening $event$suffix")
    }

    private fun logApiReceiving(
        method: String,
        path: String,
        localTarget: String,
        remote: String,
        status: String,
        detail: String? = null
    ) {
        val suffix = detail?.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
        val url = formatApiUrl(localTarget, path)
        Log.i(API_LOG_TAG, "apilogs listening receiving $method $url from=$remote status=$status$suffix")
    }

    fun initConnectionGate(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        if (!gateInitialized.compareAndSet(false, true)) return
        val initialPeer = appCtx.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LAST_PEER, null)?.trim().orEmpty()
        val initialHost = parsePeerHostPort(initialPeer)?.first
        if (initialHost != null && isPeerInActiveWifiOrHotspotSubnet(appCtx, initialHost)) {
            matchingWifiActive.set(true)
        }
        Log.i(TAG, "Connection gate initialized (state=${connectionGate.currentState()}, matchingWifi=${matchingWifiActive.get()})")

        val unlockFilter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        val unlockReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                if (action == Intent.ACTION_USER_PRESENT) {
                    handleDeviceUnlocked(appCtx)
                } else if (action == Intent.ACTION_SCREEN_ON) {
                    val km = appCtx.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    if (km != null && !km.isKeyguardLocked) {
                        handleDeviceUnlocked(appCtx)
                    }
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appCtx.registerReceiver(unlockReceiver, unlockFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            appCtx.registerReceiver(unlockReceiver, unlockFilter)
        }

        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            try {
                cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
                        wifiCallbackSubnets[network] = extractIpv4Subnets(lp)
                        handleWifiNetworkChanged(appCtx, available = true)
                    }

                    override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                        wifiCallbackSubnets[network] = extractIpv4Subnets(linkProperties)
                        handleWifiNetworkChanged(appCtx, available = true)
                    }

                    override fun onLost(network: Network) {
                        wifiCallbackSubnets.remove(network)
                        handleWifiNetworkChanged(appCtx, available = false)
                    }
                })
            } catch (_: Exception) {
            }
        }
    }

    private fun extractIpv4Subnets(lp: LinkProperties?): List<LocalIpv4Subnet> {
        if (lp == null) return emptyList()
        val out = mutableListOf<LocalIpv4Subnet>()
        for (la in lp.linkAddresses) {
            val addr = la.address
            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                val ip = addr.hostAddress ?: continue
                if (la.prefixLength in 1..32) {
                    out.add(LocalIpv4Subnet(ip, la.prefixLength))
                }
            }
        }
        return out
    }

    fun collectActiveWifiAndHotspotSubnets(context: Context): List<LocalIpv4Subnet> {
        val subnets = LinkedHashSet<LocalIpv4Subnet>()

        // 1. Active Wi-Fi networks (router or laptop hotspot) via ConnectivityManager
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm != null) {
            for (list in wifiCallbackSubnets.values) {
                subnets.addAll(list)
            }
            val activeNet = cm.activeNetwork
            val caps = activeNet?.let { runCatching { cm.getNetworkCapabilities(it) }.getOrNull() }
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                val lp = runCatching { cm.getLinkProperties(activeNet) }.getOrNull()
                subnets.addAll(extractIpv4Subnets(lp))
            }
        }

        // 2. Local Wi-Fi / Portable Hotspot (SoftAP) interfaces (ap*, swlan*, softap*, wlan*)
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                if (!SubnetMatcher.isAllowedLanInterfaceName(iface.name)) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val addr = ifaceAddr.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val prefix = ifaceAddr.networkPrefixLength.toInt()
                        if (prefix in 1..32) {
                            subnets.add(LocalIpv4Subnet(ip, prefix))
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        return subnets.toList()
    }

    fun isPeerInActiveWifiOrHotspotSubnet(context: Context, peerHost: String): Boolean {
        val subnets = collectActiveWifiAndHotspotSubnets(context)
        return SubnetMatcher.matchesAnySubnet(peerHost, subnets)
    }

    fun parsePeerHostPort(peerInput: String): Pair<String, Int>? {
        val trimmed = peerInput.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .trimEnd('/')
        if (trimmed.isEmpty()) return null
        val (host, port) = if (trimmed.contains(':')) {
            val idx = trimmed.lastIndexOf(':')
            trimmed.substring(0, idx).trim() to (trimmed.substring(idx + 1).toIntOrNull() ?: DEFAULT_SYNC_PORT)
        } else {
            trimmed to DEFAULT_SYNC_PORT
        }
        if (host.isEmpty() || port !in 1..65535) return null
        return host to port
    }

    fun checkHealthOnce(host: String, port: Int): Boolean {
        val target = "$host:$port"
        logApiRequesting("GET", "/health", target, "START")
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), HEALTH_CONNECT_TIMEOUT_MS)
                sock.soTimeout = HEALTH_READ_TIMEOUT_MS
                val req = ("GET /health HTTP/1.1\r\n" +
                    "Host: $host:$port\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                val out = sock.getOutputStream()
                out.write(req)
                out.flush()

                val rawBytes = readBoundedBytes(
                    sock.getInputStream(),
                    16 * 1024,
                    System.currentTimeMillis() + HEALTH_READ_TIMEOUT_MS + 500L
                ) ?: run {
                    logApiRequesting("GET", "/health", target, "FAIL", "empty or timeout")
                    return false
                }
                val sep = findHeaderEnd(rawBytes)
                if (sep < 0) {
                    logApiRequesting("GET", "/health", target, "FAIL", "invalid headers")
                    return false
                }
                val rawHeaders = String(rawBytes, 0, sep, StandardCharsets.US_ASCII)
                val statusLine = rawHeaders.lines().firstOrNull().orEmpty()
                if (!statusLine.contains(" 200 ")) {
                    logApiRequesting("GET", "/health", target, "FAIL", "status=$statusLine")
                    return false
                }
                val bodyStr = String(rawBytes, sep + 4, rawBytes.size - (sep + 4), StandardCharsets.UTF_8)
                val json = JSONObject(bodyStr)
                val ok = json.optBoolean("ok", false) && json.optString("app") == "ram-notes"
                logApiRequesting("GET", "/health", target, if (ok) "DONE" else "FAIL", "status=$statusLine ok=$ok")
                ok
            }
        } catch (e: Exception) {
            logApiRequesting("GET", "/health", target, "FAIL", e.message ?: e.javaClass.simpleName)
            false
        }
    }

    private fun probeHealthWithRetry(host: String, port: Int): Boolean {
        val url = formatApiUrl("$host:$port", "/health")
        val first = checkHealthOnce(host, port)
        Log.i(TAG, "GET $url (attempt 1) -> ok=$first")
        if (first) return true
        try {
            Thread.sleep(HEALTH_RETRY_DELAY_MS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        val second = checkHealthOnce(host, port)
        Log.i(TAG, "GET $url (attempt 2) -> ok=$second")
        return second
    }

    private fun handleDeviceUnlocked(appCtx: Context) {
        val wasSleeping = connectionGate.onDeviceUnlocked()
        Log.i(TAG, "Phone unlocked -> gate reset to NEEDS_HEALTH_CHECK (wasSleeping=$wasSleeping)")
        val prefs = appCtx.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_AUTO_SYNC_ENABLED, true)) return
        val peer = prefs.getString(KEY_LAST_PEER, null)?.trim().orEmpty()
        if (peer.isEmpty()) return
        scheduleAutoSync(appCtx, RamNotesRepository.getInstance(appCtx), UNLOCK_CHECK_DELAY_MS)
    }

    private fun handleWifiNetworkChanged(appCtx: Context, available: Boolean) {
        val prefs = appCtx.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        val peer = prefs.getString(KEY_LAST_PEER, null)?.trim().orEmpty()
        val host = parsePeerHostPort(peer)?.first
        if (available) {
            if (host != null && isPeerInActiveWifiOrHotspotSubnet(appCtx, host)) {
                val edgeTransition = matchingWifiActive.compareAndSet(false, true)
                if (edgeTransition && connectionGate.onMatchingNetworkConnected()) {
                    Log.i(TAG, "Matching Wi-Fi connected -> scheduling immediate health/sync check")
                    if (prefs.getBoolean(KEY_AUTO_SYNC_ENABLED, true)) {
                        scheduleAutoSync(appCtx, RamNotesRepository.getInstance(appCtx), 0L)
                    }
                }
            }
        } else {
            if (host == null || !isPeerInActiveWifiOrHotspotSubnet(appCtx, host)) {
                matchingWifiActive.set(false)
                connectionGate.onMatchingNetworkLost()
                Log.i(TAG, "Matching Wi-Fi lost -> gate=${connectionGate.currentState()}")
            }
        }
    }

    fun onPeerRevoked(context: Context, deviceId: String, repo: RamNotesRepository): Boolean {
        val prefs = context.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        val lastPeer = prefs.getString(KEY_LAST_PEER, null)?.trim().orEmpty()
        var clearedLastPeer = false
        if (lastPeer.isNotEmpty()) {
            val hostPort = parsePeerHostPort(lastPeer)
            val boundId = hostPort?.let { (h, p) -> repo.getMeta("peer_id_for:$h:$p") }
            val noPeersLeft = repo.listTrustedPeers().isEmpty()
            if (noPeersLeft || boundId == null || boundId == deviceId) {
                prefs.edit().remove(KEY_LAST_PEER).apply()
                clearedLastPeer = true
            }
        }
        matchingWifiActive.set(false)
        SyncCipher.clearUnwrappedCache()
        connectionGate.onPeerRevoked()
        return clearedLastPeer
    }

    fun onAllPeersRevoked(context: Context) {
        context.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_LAST_PEER)
            .apply()
        matchingWifiActive.set(false)
        SyncCipher.clearUnwrappedCache()
        connectionGate.onPeerRevoked()
    }

    private fun checkAndRecordNonce(nonce: String, nowMs: Long): Boolean {
        if (nonce.isBlank() || nonce.length > 160) return false
        val it = seenNonces.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value > DeviceIdentity.MAX_CLOCK_SKEW_MS * 2) {
                it.remove()
            }
        }
        if (seenNonces.size >= MAX_NONCE_CACHE_ENTRIES) return false
        return seenNonces.putIfAbsent(nonce, nowMs) == null
    }

    private fun tryAcquireConnSlot(ip: String): Boolean = synchronized(connLock) {
        if (activeTotalConns >= MAX_ACTIVE_CONNS) return@synchronized false
        val perIp = activeConnsByIp[ip] ?: 0
        if (perIp >= MAX_CONNS_PER_IP) return@synchronized false
        activeTotalConns++
        activeConnsByIp[ip] = perIp + 1
        true
    }

    private fun releaseConnSlot(ip: String) = synchronized(connLock) {
        activeTotalConns = (activeTotalConns - 1).coerceAtLeast(0)
        val perIp = activeConnsByIp[ip] ?: return@synchronized
        if (perIp <= 1) {
            activeConnsByIp.remove(ip)
        } else {
            activeConnsByIp[ip] = perIp - 1
        }
    }

    private fun normalizeRemoteIp(addr: java.net.InetAddress?): String {
        val raw = addr?.hostAddress?.trim().orEmpty()
        if (raw.isEmpty()) return "unknown"
        return if (raw.startsWith("::ffff:", ignoreCase = true)) raw.substring(7) else raw
    }

    private fun isInboundIpAllowed(context: Context?, ip: String): Boolean {
        if (ip == "127.0.0.1" || ip == "::1") return true
        val ctx = context ?: return true
        return isPeerInActiveWifiOrHotspotSubnet(ctx, ip)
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
        context: Context? = null,
        onMerged: () -> Unit,
        onError: (String) -> Unit
    ) {
        if (running.get()) return
        val serverCtx = context?.applicationContext ?: appContextRef
        thread(isDaemon = true, name = "RamNotesSyncServer") {
            try {
                val ss = ServerSocket(port)
                serverSocket = ss
                running.set(true)
                logApiListening("START", "port=$port")
                while (running.get()) {
                    val client = try {
                        ss.accept()
                    } catch (_: Exception) {
                        break
                    }
                    val remote = normalizeRemoteIp(client.inetAddress)
                    if (!tryAcquireConnSlot(remote)) {
                        logApiReceiving("ANY", "*", remote, "503 Service Unavailable", "busy")
                        try {
                            writeHttpJson(client, "503 Service Unavailable", """{"error":"busy"}""", sign = false)
                        } catch (_: Exception) {
                        } finally {
                            try { client.close() } catch (_: Exception) {}
                        }
                        continue
                    }
                    thread(isDaemon = true) {
                        try {
                            handleClient(client, repo, serverCtx, onMerged)
                        } finally {
                            releaseConnSlot(remote)
                        }
                    }
                }
            } catch (e: Exception) {
                logApiListening("ERROR", "port=$port err=${e.message}")
                onError(e.message ?: "Failed to start sync server")
            } finally {
                running.set(false)
                logApiListening("STOP", "port=$port")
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

    private data class PrecheckedSyncHeaders(
        val devId: String,
        val tsMs: Long,
        val nonce: String,
        val sig: String,
        val iv: String,
        val pubB64: String,
        val sharedKey: String
    )

    private fun precheckSyncHeaders(
        headers: Map<String, String>,
        repo: RamNotesRepository
    ): Pair<String?, PrecheckedSyncHeaders?> {
        val devId = headers["x-device-id"]?.takeIf { it.isNotBlank() } ?: return "missing device id" to null
        val tsMs = headers["x-sync-ts"]?.toLongOrNull() ?: return "invalid timestamp" to null
        val nonce = headers["x-sync-nonce"]?.takeIf { it.isNotBlank() && it.length <= MAX_NONCE_LEN }
            ?: return "invalid nonce" to null
        val sig = headers["x-sync-sig"]?.takeIf { it.isNotBlank() } ?: return "missing signature" to null
        val enc = headers["x-sync-enc"].orEmpty()
        val iv = headers["x-sync-iv"]?.takeIf { it.isNotBlank() } ?: ""
        if (enc != "aes-256-gcm" || iv.isEmpty()) {
            return "encryption required" to null
        }

        val nowMs = System.currentTimeMillis()
        if (abs(nowMs - tsMs) > DeviceIdentity.MAX_CLOCK_SKEW_MS) {
            return "timestamp out of window" to null
        }
        val (pubB64, wrappedKey) = repo.getTrustedPeerKeys(devId) ?: return "untrusted device" to null
        val sharedKey = runCatching { SyncCipher.unwrapKeyFromStorage(wrappedKey) }.getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return "shared key required (re-pair)" to null
        return null to PrecheckedSyncHeaders(devId, tsMs, nonce, sig, iv, pubB64, sharedKey)
    }

    private fun verifySyncSigAndRecordNonce(
        pre: PrecheckedSyncHeaders,
        body: ByteArray,
        repo: RamNotesRepository
    ): String? {
        if (!DeviceIdentity.verifySignature(
                pre.pubB64,
                "REQ",
                "POST",
                "/sync",
                pre.devId,
                pre.tsMs,
                pre.nonce,
                "aes-256-gcm",
                pre.iv,
                body,
                pre.sig
            )
        ) {
            return "invalid signature"
        }
        val nowMs = System.currentTimeMillis()
        val scopedNonce = "${pre.devId}:${pre.nonce}"
        if (!checkAndRecordNonce(scopedNonce, nowMs) ||
            !repo.checkAndRecordNonce(scopedNonce, nowMs, DeviceIdentity.MAX_CLOCK_SKEW_MS * 2)
        ) {
            return "replayed nonce"
        }
        return null
    }

    private fun handleClient(
        socket: Socket,
        repo: RamNotesRepository,
        appCtx: Context?,
        onMerged: () -> Unit
    ) {
        socket.use { sock ->
            sock.soTimeout = 5000
            val remote = normalizeRemoteIp(sock.inetAddress)
            val localHost = sock.localAddress?.hostAddress?.takeIf { it.isNotBlank() } ?: detectLocalIpAddress()
            val localPort = sock.localPort.takeIf { it > 0 } ?: DEFAULT_SYNC_PORT
            val localTarget = "$localHost:$localPort"
            if (!isInboundIpAllowed(appCtx, remote)) {
                logApiReceiving("ANY", "*", localTarget, remote, "403 Forbidden", "outside active Wi-Fi/Hotspot subnet")
                writeHttpJson(sock, "403 Forbidden", """{"error":"forbidden outside active Wi-Fi/Hotspot subnet"}""", sign = false)
                return
            }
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
                    logApiReceiving(method, path, localTarget, remote, "400 Bad Request", "header too large or timed out")
                    writeHttpJson(sock, "400 Bad Request", """{"error":"header too large or timed out"}""", sign = false)
                    return
                }
                if (header.isEmpty()) break
                if (headers.size >= MAX_HEADER_COUNT) {
                    logApiReceiving(method, path, localTarget, remote, "400 Bad Request", "too many headers")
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
                    logApiReceiving("GET", "/health", localTarget, remote, "200 OK")
                    writeHttpJson(sock, "200 OK", """{"ok":true,"app":"ram-notes"}""", sign = false)
                }
                method == "POST" && path == "/sync" -> {
                    if (contentLength <= 0 || contentLength > MAX_SYNC_BODY_BYTES) {
                        logApiReceiving("POST", "/sync", localTarget, remote, "400 Bad Request", "invalid body size")
                        writeHttpJson(sock, "400 Bad Request", """{"error":"invalid body size"}""", sign = false)
                        return
                    }
                    val (preErr, pre) = precheckSyncHeaders(headers, repo)
                    if (preErr != null || pre == null) {
                        logApiReceiving("POST", "/sync", localTarget, remote, "401 Unauthorized", preErr)
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"$preErr"}""", sign = false)
                        return
                    }
                    val bodyBytes = readExact(input, contentLength, deadlineMs) ?: run {
                        logApiReceiving("POST", "/sync", localTarget, remote, "400 Bad Request", "incomplete body")
                        writeHttpJson(sock, "400 Bad Request", """{"error":"incomplete body"}""", sign = false)
                        return
                    }
                    val authErr = verifySyncSigAndRecordNonce(pre, bodyBytes, repo)
                    if (authErr != null) {
                        logApiReceiving("POST", "/sync", localTarget, remote, "401 Unauthorized", authErr)
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"$authErr"}""", sign = false)
                        return
                    }
                    val plaintextBytes = try {
                        val msgKey = SyncCipher.hkdfDeriveB64(
                            pre.sharedKey,
                            pre.nonce.toByteArray(StandardCharsets.UTF_8),
                            "ramnotes-sync-v1".toByteArray(StandardCharsets.UTF_8)
                        )
                        val reqAad = SyncCipher.buildAesAad("REQ", "POST", "/sync", pre.devId, pre.tsMs, pre.nonce)
                        SyncCipher.decryptAesGcm(msgKey, pre.iv, bodyBytes, reqAad)
                    } catch (_: Exception) {
                        logApiReceiving("POST", "/sync", localTarget, remote, "401 Unauthorized", "decryption failed")
                        writeHttpJson(sock, "401 Unauthorized", """{"error":"decryption failed"}""", sign = false)
                        return
                    }

                    val remoteState = try {
                        HotState.fromJson(JSONObject(String(plaintextBytes, StandardCharsets.UTF_8)))
                    } catch (_: Exception) {
                        logApiReceiving("POST", "/sync", localTarget, remote, "400 Bad Request", "invalid json")
                        writeHttpJson(sock, "400 Bad Request", """{"error":"invalid json"}""", sign = false)
                        return
                    }
                    val merged = repo.mergeRemoteState(remoteState)
                    repo.setMeta("last_sync_peer_id", pre.devId)
                    connectionGate.onSyncSucceeded()
                    onMerged()
                    val respPlain = merged.toJson().toString().toByteArray(StandardCharsets.UTF_8)
                    logApiReceiving(
                        "POST",
                        "/sync",
                        localTarget,
                        remote,
                        "200 OK",
                        "peer=${pre.devId} reqBytes=$contentLength respBytes=${respPlain.size}"
                    )
                    writeHttpEncrypted(
                        sock,
                        "200 OK",
                        "POST",
                        "/sync",
                        respPlain,
                        encKey = pre.sharedKey
                    )
                }
                else -> {
                    logApiReceiving(method, path, localTarget, remote, "404 Not Found")
                    writeHttpJson(sock, "404 Not Found", """{"error":"not found"}""", sign = false)
                }
            }
        }
    }

    fun triggerAutoPush(context: Context, repo: RamNotesRepository) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_AUTO_SYNC_ENABLED, true)) return
        val peer = prefs.getString(KEY_LAST_PEER, null)?.trim().orEmpty()
        if (peer.isEmpty()) return
        scheduleAutoSync(appCtx, repo, AUTO_PUSH_DEBOUNCE_MS)
    }

    fun triggerStartupSyncIfNeeded(context: Context, repo: RamNotesRepository) {
        val state = connectionGate.currentState()
        if (state != SyncGateState.NEEDS_HEALTH_CHECK) {
            Log.i(TAG, "Startup sync skipped (gate=$state)")
            return
        }
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_AUTO_SYNC_ENABLED, true)) return
        val peer = prefs.getString(KEY_LAST_PEER, null)?.trim().orEmpty()
        if (peer.isEmpty()) return
        scheduleAutoSync(appCtx, repo, 0L)
    }

    private fun scheduleAutoSync(appCtx: Context, repo: RamNotesRepository, delayMs: Long) {
        synchronized(autoPushLock) {
            pendingAutoPush?.cancel(false)
            pendingAutoPush = autoPushExecutor.schedule(
                { runAutoSyncIfEligible(appCtx, repo) },
                delayMs,
                TimeUnit.MILLISECONDS
            )
        }
    }

    private fun runAutoSyncIfEligible(appCtx: Context, repo: RamNotesRepository) {
        val prefs = appCtx.getSharedPreferences(SYNC_PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_AUTO_SYNC_ENABLED, true)) return
        val peer = prefs.getString(KEY_LAST_PEER, null)?.trim().orEmpty()
        if (peer.isEmpty()) return
        val (host, port) = parsePeerHostPort(peer) ?: return
        if (repo.listTrustedPeers().isEmpty()) {
            Log.i(TAG, "Auto-sync skipped: no trusted paired peers")
            return
        }
        val subnetMatches = isPeerInActiveWifiOrHotspotSubnet(appCtx, host)
        if (!subnetMatches) {
            Log.i(TAG, "Auto-sync blocked: no active Wi-Fi/Hotspot subnet matches $host")
            return
        }
        if (!connectionGate.ensureReadyForAutoSync(host, port, subnetMatches)) {
            Log.i(TAG, "Auto-sync blocked by gate (state=${connectionGate.currentState()})")
            return
        }
        syncWithPeer(peer, repo, context = appCtx)
    }

    fun pairWithQrUri(
        uriStr: String,
        repo: RamNotesRepository,
        context: Context? = null
    ): Result<String> {
        return try {
            val uri = Uri.parse(uriStr.trim())
            val host = uri.host ?: return Result.failure(IllegalArgumentException("Invalid QR host"))
            val port = if (uri.port > 0) uri.port else DEFAULT_SYNC_PORT
            if (context != null && !isPeerInActiveWifiOrHotspotSubnet(context.applicationContext, host)) {
                return Result.failure(
                    IOException("Connect to Wi-Fi or Hotspot matching $host subnet before pairing")
                )
            }
            val peerId = uri.getQueryParameter("id")?.trim().orEmpty()
            val pkB64Url = uri.getQueryParameter("pk")?.trim().orEmpty()
            val epkB64Url = uri.getQueryParameter("epk")?.trim().orEmpty()
            val token = uri.getQueryParameter("tok")?.trim().orEmpty()
            if (peerId.isEmpty() || pkB64Url.isEmpty() || token.isEmpty()) {
                return Result.failure(IllegalArgumentException("Incomplete pairing QR"))
            }
            val peerPubStd = DeviceIdentity.decodeB64UrlToStdB64(pkB64Url)
                ?: return Result.failure(IllegalArgumentException("Invalid QR public key"))
            val peerPubBytes = android.util.Base64.decode(peerPubStd, android.util.Base64.DEFAULT)
            if (!DeviceIdentity.isValidEcPublicKey(peerPubBytes) ||
                DeviceIdentity.computeDeviceId(peerPubBytes) != peerId
            ) {
                return Result.failure(SecurityException("QR peer ID does not match public key"))
            }
            val existingPeer = repo.getTrustedPeerKeys(peerId)
            if (existingPeer != null && existingPeer.first.trim() != peerPubStd) {
                return Result.failure(SecurityException("Peer device ID collides with an existing trusted key"))
            }
            val ecdhTargetPubStd = if (epkB64Url.isNotEmpty()) {
                DeviceIdentity.decodeB64UrlToStdB64(epkB64Url)
                    ?: return Result.failure(IllegalArgumentException("Invalid QR ephemeral key"))
            } else {
                peerPubStd
            }

            val ephKp = SyncCipher.generateEphemeralEcdhPair()
            val ephPubB64 = android.util.Base64.encodeToString(ephKp.public.encoded, android.util.Base64.NO_WRAP)
            val ecdhRaw = SyncCipher.ecdhSecret(ephKp.private, ecdhTargetPubStd)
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

            val myId = DeviceIdentity.getDeviceId()
            val reqJson = JSONObject()
                .put("deviceId", myId)
                .put("label", Build.MODEL ?: "Android")
                .put("publicKey", DeviceIdentity.getPublicKeyB64())
                .put("ecdhPublicKey", ephPubB64)
                .put("token", token)
                .toString()
                .toByteArray(StandardCharsets.UTF_8)

            val tsMs = System.currentTimeMillis()
            val nonce = DeviceIdentity.randomHex16()
            val pairAad = SyncCipher.buildAesAad("REQ", "POST", "/pair", myId, tsMs, nonce)
            val (pairIv, pairCt) = SyncCipher.encryptAesGcm(pairKeyB64, reqJson, pairAad)
            val reqSig = DeviceIdentity.signPayload(
                "REQ",
                "POST",
                "/pair",
                tsMs,
                nonce,
                "aes-256-gcm",
                pairIv,
                pairCt
            )

            val pairTarget = "$host:$port"
            logApiRequesting("POST", "/pair", pairTarget, "START", "bytes=${pairCt.size}")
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
                    "X-Device-Id: $myId\r\n" +
                    "X-Sync-Ts: $tsMs\r\n" +
                    "X-Sync-Nonce: $nonce\r\n" +
                    "X-Sync-Sig: $reqSig\r\n" +
                    "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
                val out = sock.getOutputStream()
                out.write(reqHeader)
                out.write(pairCt)
                out.flush()

                val rawBytes = readBoundedBytes(
                    sock.getInputStream(),
                    MAX_SYNC_BODY_BYTES + 64 * 1024,
                    System.currentTimeMillis() + 10_000L
                ) ?: run {
                    logApiRequesting("POST", "/pair", pairTarget, "FAIL", "response exceeded size or timeout")
                    return Result.failure(IllegalStateException("Pair response exceeded size or timeout"))
                }
                val sep = findHeaderEnd(rawBytes)
                if (sep < 0) {
                    logApiRequesting("POST", "/pair", pairTarget, "FAIL", "invalid pair response")
                    return Result.failure(IllegalStateException("Invalid pair response"))
                }
                val rawHeaders = String(rawBytes, 0, sep, StandardCharsets.US_ASCII)
                val statusLine = rawHeaders.lines().firstOrNull().orEmpty()
                val bodyBytes = rawBytes.copyOfRange(sep + 4, rawBytes.size)
                if (!statusLine.contains(" 200 ")) {
                    logApiRequesting("POST", "/pair", pairTarget, "FAIL", "status=$statusLine")
                    return Result.failure(
                        IllegalStateException("Pair rejected: $statusLine ${String(bodyBytes, StandardCharsets.UTF_8)}")
                    )
                }
                val respHeaders = parseHeaders(rawHeaders)
                val respPeerId = respHeaders["x-device-id"].orEmpty()
                if (respPeerId != peerId) {
                    logApiRequesting("POST", "/pair", pairTarget, "FAIL", "peer id mismatch")
                    return Result.failure(SecurityException("Pair response device ID mismatch"))
                }
                val respTs = respHeaders["x-sync-ts"]?.toLongOrNull()
                    ?: run {
                        logApiRequesting("POST", "/pair", pairTarget, "FAIL", "missing pair timestamp")
                        return Result.failure(SecurityException("Missing pair response timestamp"))
                    }
                if (abs(System.currentTimeMillis() - respTs) > DeviceIdentity.MAX_CLOCK_SKEW_MS) {
                    logApiRequesting("POST", "/pair", pairTarget, "FAIL", "timestamp out of window")
                    return Result.failure(SecurityException("Pair response timestamp out of window"))
                }
                val respNonce = respHeaders["x-sync-nonce"].orEmpty()
                if (respNonce.isBlank() || respNonce.length > MAX_NONCE_LEN) {
                    logApiRequesting("POST", "/pair", pairTarget, "FAIL", "invalid nonce")
                    return Result.failure(SecurityException("Invalid pair response nonce"))
                }
                val respSig = respHeaders["x-sync-sig"].orEmpty()
                if (!DeviceIdentity.verifySignature(
                        peerPubStd,
                        "RESP",
                        "POST",
                        "/pair",
                        peerId,
                        respTs,
                        respNonce,
                        "",
                        "",
                        bodyBytes,
                        respSig
                    )
                ) {
                    logApiRequesting("POST", "/pair", pairTarget, "FAIL", "invalid laptop signature")
                    return Result.failure(SecurityException("Invalid laptop signature"))
                }
                val respNow = System.currentTimeMillis()
                val scopedRespNonce = "$peerId:$respNonce"
                if (!checkAndRecordNonce(scopedRespNonce, respNow) ||
                    !repo.checkAndRecordNonce(scopedRespNonce, respNow, DeviceIdentity.MAX_CLOCK_SKEW_MS * 2)
                ) {
                    logApiRequesting("POST", "/pair", pairTarget, "FAIL", "replayed nonce")
                    return Result.failure(SecurityException("Replayed pair response nonce"))
                }
                logApiRequesting("POST", "/pair", pairTarget, "DONE", "status=$statusLine peer=$peerId")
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
            connectionGate.onSyncSucceeded()
            Log.i(TAG, "POST ${formatApiUrl("$host:$port", "/pair")} -> ok=true gate=${connectionGate.currentState()}")
            Result.success("$host:$port")
        } catch (e: Exception) {
            val parsedUri = runCatching { Uri.parse(uriStr.trim()) }.getOrNull()
            val errHost = parsedUri?.host.orEmpty()
            val errPort = parsedUri?.port?.takeIf { it > 0 } ?: DEFAULT_SYNC_PORT
            val errTarget = if (errHost.isNotBlank()) "$errHost:$errPort" else ""
            logApiRequesting("POST", "/pair", errTarget, "FAIL", e.message ?: e.javaClass.simpleName)
            Result.failure(e)
        }
    }

    fun syncWithPeer(
        peerInput: String,
        repo: RamNotesRepository,
        context: Context? = null
    ): Result<HotState> {
        val (host, port) = parsePeerHostPort(peerInput)
            ?: return Result.failure(IllegalArgumentException("Invalid peer address"))
        if (context != null && !isPeerInActiveWifiOrHotspotSubnet(context.applicationContext, host)) {
            return Result.failure(
                IOException("Connect to Wi-Fi or Hotspot matching $host subnet first")
            )
        }
        val res = executeSyncWithPeer(host, port, repo)
        if (res.isSuccess) {
            connectionGate.onSyncSucceeded()
        } else {
            connectionGate.onSyncFailed()
        }
        Log.i(
            TAG,
            "Sync POST ${formatApiUrl("$host:$port", "/sync")} -> ok=${res.isSuccess} gate=${connectionGate.currentState()}"
        )
        return res
    }

    private fun executeSyncWithPeer(
        host: String,
        port: Int,
        repo: RamNotesRepository
    ): Result<HotState> {
        return try {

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
            val tsMs = System.currentTimeMillis()
            val myId = DeviceIdentity.getDeviceId()
            val msgKey = SyncCipher.hkdfDeriveB64(
                targetKey,
                nonce.toByteArray(StandardCharsets.UTF_8),
                "ramnotes-sync-v1".toByteArray(StandardCharsets.UTF_8)
            )
            val reqAad = SyncCipher.buildAesAad("REQ", "POST", "/sync", myId, tsMs, nonce)
            val (ivB64, wireBody) = SyncCipher.encryptAesGcm(msgKey, plaintext, reqAad)
            val contentType = "application/octet-stream"
            val encHeaders = "X-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: $ivB64\r\n"

            val sig = DeviceIdentity.signPayload(
                "REQ",
                "POST",
                "/sync",
                tsMs,
                nonce,
                "aes-256-gcm",
                ivB64,
                wireBody
            )

            logApiRequesting("POST", "/sync", peerAddrKey, "START", "bytes=${wireBody.size}")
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
                ) ?: run {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "response exceeded size or timeout")
                    return Result.failure(IllegalStateException("Peer response exceeded size or timeout"))
                }
                val sep = findHeaderEnd(rawBytes)
                if (sep < 0) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "invalid HTTP response")
                    return Result.failure(IllegalStateException("Invalid HTTP response"))
                }
                val rawHeaders = String(rawBytes, 0, sep, StandardCharsets.US_ASCII)
                val statusLine = rawHeaders.lines().firstOrNull().orEmpty()
                val bodyBytes = rawBytes.copyOfRange(sep + 4, rawBytes.size)
                if (!statusLine.contains(" 200 ")) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "status=$statusLine")
                    return Result.failure(SecurityException("Sync rejected ($statusLine)"))
                }

                val respHeaders = parseHeaders(rawHeaders)
                val peerId = respHeaders["x-device-id"].orEmpty()
                if (boundPeerId != null && peerId != boundPeerId) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "peer device mismatch")
                    return Result.failure(SecurityException("Peer device mismatch (scan QR to pair)"))
                }
                if (expectedPeerId != null && peerId.isNotEmpty() && peerId != expectedPeerId &&
                    repo.getTrustedPeerKeys(peerId) == null
                ) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "peer device mismatch")
                    return Result.failure(SecurityException("Peer device mismatch (scan QR to pair)"))
                }
                val respTs = respHeaders["x-sync-ts"]?.toLongOrNull()
                    ?: run {
                        logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "missing peer timestamp")
                        return Result.failure(SecurityException("Missing peer timestamp"))
                    }
                val respNow = System.currentTimeMillis()
                if (abs(respNow - respTs) > DeviceIdentity.MAX_CLOCK_SKEW_MS) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "peer timestamp out of window")
                    return Result.failure(SecurityException("Peer timestamp out of window"))
                }
                val respNonce = respHeaders["x-sync-nonce"].orEmpty()
                if (respNonce.isBlank() || respNonce.length > MAX_NONCE_LEN) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "invalid nonce")
                    return Result.failure(SecurityException("Invalid peer response nonce"))
                }
                val respSig = respHeaders["x-sync-sig"].orEmpty()
                val iv = respHeaders["x-sync-iv"].orEmpty()
                val respEnc = respHeaders["x-sync-enc"].orEmpty()
                if (respEnc != "aes-256-gcm" || iv.isEmpty()) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "unencrypted response")
                    return Result.failure(SecurityException("Peer response was not encrypted"))
                }
                val (peerPub, wrappedKey) = repo.getTrustedPeerKeys(peerId)
                    ?: run {
                        logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "untrusted peer")
                        return Result.failure(SecurityException("Untrusted peer (scan QR to pair)"))
                    }
                val sharedKey = SyncCipher.unwrapKeyFromStorage(wrappedKey)
                if (sharedKey.isEmpty()) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "missing shared encryption key")
                    return Result.failure(SecurityException("Trusted peer lacks shared encryption key (re-pair)"))
                }
                if (!DeviceIdentity.verifySignature(
                        peerPub,
                        "RESP",
                        "POST",
                        "/sync",
                        peerId,
                        respTs,
                        respNonce,
                        respEnc,
                        iv,
                        bodyBytes,
                        respSig
                    )
                ) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "invalid peer signature")
                    return Result.failure(SecurityException("Invalid peer signature"))
                }
                val scopedRespNonce = "$peerId:$respNonce"
                if (!checkAndRecordNonce(scopedRespNonce, respNow) ||
                    !repo.checkAndRecordNonce(scopedRespNonce, respNow, DeviceIdentity.MAX_CLOCK_SKEW_MS * 2)
                ) {
                    logApiRequesting("POST", "/sync", peerAddrKey, "FAIL", "replayed nonce")
                    return Result.failure(SecurityException("Replayed peer response nonce"))
                }

                val respMsgKey = SyncCipher.hkdfDeriveB64(
                    sharedKey,
                    respNonce.toByteArray(StandardCharsets.UTF_8),
                    "ramnotes-sync-v1".toByteArray(StandardCharsets.UTF_8)
                )
                val respAad = SyncCipher.buildAesAad("RESP", "POST", "/sync", peerId, respTs, respNonce)
                val respPlain = SyncCipher.decryptAesGcm(respMsgKey, iv, bodyBytes, respAad)

                val remote = HotState.fromJson(JSONObject(String(respPlain, StandardCharsets.UTF_8)))
                val merged = repo.mergeRemoteState(remote)
                repo.setMeta("last_sync_peer_id", peerId)
                repo.setMeta("peer_id_for:$peerAddrKey", peerId)
                logApiRequesting(
                    "POST",
                    "/sync",
                    peerAddrKey,
                    "DONE",
                    "status=$statusLine peer=$peerId respBytes=${respPlain.size}"
                )
                Result.success(merged)
            }
        } catch (e: Exception) {
            logApiRequesting("POST", "/sync", "$host:$port", "FAIL", e.message ?: e.javaClass.simpleName)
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
        method: String,
        path: String,
        plaintext: ByteArray,
        encKey: String?
    ) {
        val nonce = DeviceIdentity.randomHex16()
        val ts = System.currentTimeMillis()
        val myId = DeviceIdentity.getDeviceId()
        val (contentType, encName, ivVal, encHeaders, wireBody) = if (!encKey.isNullOrEmpty()) {
            val msgKey = SyncCipher.hkdfDeriveB64(
                encKey,
                nonce.toByteArray(StandardCharsets.UTF_8),
                "ramnotes-sync-v1".toByteArray(StandardCharsets.UTF_8)
            )
            val aad = SyncCipher.buildAesAad("RESP", method, path, myId, ts, nonce)
            val (ivB64, ct) = SyncCipher.encryptAesGcm(msgKey, plaintext, aad)
            listOf(
                "application/octet-stream",
                "aes-256-gcm",
                ivB64,
                "X-Sync-Enc: aes-256-gcm\r\nX-Sync-Iv: $ivB64\r\n",
                ct
            )
        } else {
            listOf("application/json", "", "", "", plaintext)
        }

        val sig = DeviceIdentity.signPayload(
            "RESP",
            method,
            path,
            ts,
            nonce,
            encName as String,
            ivVal as String,
            wireBody as ByteArray
        )
        val header = ("HTTP/1.1 $status\r\n" +
            "Content-Type: ${contentType as String}\r\n" +
            "Content-Length: ${wireBody.size}\r\n" +
            (encHeaders as String) +
            "X-Device-Id: $myId\r\n" +
            "X-Sync-Ts: $ts\r\n" +
            "X-Sync-Nonce: $nonce\r\n" +
            "X-Sync-Sig: $sig\r\n" +
            "Connection: close\r\n\r\n").toByteArray(StandardCharsets.UTF_8)
        val out = socket.getOutputStream()
        out.write(header)
        out.write(wireBody)
        out.flush()
    }

    private fun writeHttpJson(
        socket: Socket,
        status: String,
        body: String,
        sign: Boolean,
        method: String = "",
        path: String = ""
    ) {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val extra = if (sign) {
            val ts = System.currentTimeMillis()
            val nonce = DeviceIdentity.randomHex16()
            val sig = DeviceIdentity.signPayload("RESP", method, path, ts, nonce, "", "", bodyBytes)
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
        // Read incrementally in 8 KB chunks so unauthenticated Content-Length cannot pre-allocate 8 MB.
        val out = ByteArrayOutputStream(minOf(count, 16 * 1024))
        val chunk = ByteArray(8192)
        while (out.size() < count) {
            if (System.currentTimeMillis() > deadlineMs) {
                return null
            }
            val toRead = minOf(count - out.size(), chunk.size)
            val read = input.read(chunk, 0, toRead)
            if (read <= 0) return null
            out.write(chunk, 0, read)
        }
        return out.toByteArray()
    }
}
