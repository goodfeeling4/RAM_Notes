package com.ramnotes.ram_notes.data

/**
 * IPv4 subnet descriptor (host IP + CIDR prefix length) for an active Wi-Fi or hotspot interface.
 */
data class LocalIpv4Subnet(
    val ip: String,
    val prefixLength: Int
)

/**
 * Pure IPv4 CIDR subnet matching helpers with zero Android framework or DNS dependencies.
 */
object SubnetMatcher {
    fun parseIpv4ToInt(ip: String): Int? {
        val parts = ip.trim().split('.')
        if (parts.size != 4) return null
        var result = 0
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return null
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            result = (result shl 8) or octet
        }
        return result
    }

    fun cidrContains(networkIp: Int, prefixLength: Int, targetIp: Int): Boolean {
        if (prefixLength !in 1..32) return false
        val mask = -1 shl (32 - prefixLength)
        return (networkIp and mask) == (targetIp and mask)
    }

    fun matchesAnySubnet(peerHost: String, subnets: List<LocalIpv4Subnet>): Boolean {
        val targetIp = parseIpv4ToInt(peerHost) ?: return false
        if (targetIp == 0) return false
        for (sub in subnets) {
            val netIp = parseIpv4ToInt(sub.ip) ?: continue
            if (netIp == 0) continue
            if (cidrContains(netIp, sub.prefixLength, targetIp)) {
                return true
            }
        }
        return false
    }

    fun isAllowedLanInterfaceName(name: String): Boolean {
        val lower = name.trim().lowercase()
        return lower.startsWith("ap") ||
            lower.startsWith("swlan") ||
            lower.startsWith("softap") ||
            lower.startsWith("wlan")
    }
}

enum class SyncGateState {
    NEEDS_HEALTH_CHECK,
    ALIVE,
    SLEEPING_UNTIL_UNLOCK
}

/**
 * Thread-safe state machine gating outbound sync requests behind a lightweight `/health` probe.
 * When the peer is unreachable, transitions to [SyncGateState.SLEEPING_UNTIL_UNLOCK] so clicks
 * and lifecycle events make zero network calls until the next phone unlock or network reconnect.
 */
class SyncConnectionGate(
    private val healthProbe: (host: String, port: Int) -> Boolean
) {
    private val lock = Any()
    private var state: SyncGateState = SyncGateState.NEEDS_HEALTH_CHECK
    private var epoch: Long = 0L

    fun currentState(): SyncGateState = synchronized(lock) { state }

    /**
     * Resets the gate on phone unlock so the next check probes `/health` once.
     * Returns `true` if the gate was sleeping prior to unlock.
     */
    fun onDeviceUnlocked(): Boolean = synchronized(lock) {
        val wasSleeping = state == SyncGateState.SLEEPING_UNTIL_UNLOCK
        state = SyncGateState.NEEDS_HEALTH_CHECK
        epoch++
        wasSleeping
    }

    fun onMatchingNetworkConnected(): Boolean = synchronized(lock) {
        when (state) {
            SyncGateState.SLEEPING_UNTIL_UNLOCK -> {
                state = SyncGateState.NEEDS_HEALTH_CHECK
                epoch++
                true
            }
            SyncGateState.NEEDS_HEALTH_CHECK -> true
            SyncGateState.ALIVE -> false
        }
    }

    fun onMatchingNetworkLost() {
        synchronized(lock) {
            if (state == SyncGateState.ALIVE) {
                state = SyncGateState.NEEDS_HEALTH_CHECK
                epoch++
            }
        }
    }

    fun onSyncSucceeded() {
        synchronized(lock) {
            state = SyncGateState.ALIVE
            epoch++
        }
    }

    fun onSyncFailed() {
        synchronized(lock) {
            state = SyncGateState.SLEEPING_UNTIL_UNLOCK
            epoch++
        }
    }

    fun onPeerRevoked() {
        synchronized(lock) {
            state = SyncGateState.NEEDS_HEALTH_CHECK
            epoch++
        }
    }

    /**
     * Returns `true` iff [subnetMatches] is true and the peer is confirmed alive via `/health`.
     */
    fun ensureReadyForAutoSync(host: String, port: Int, subnetMatches: Boolean): Boolean {
        val probeEpoch: Long
        synchronized(lock) {
            if (!subnetMatches) {
                if (state == SyncGateState.ALIVE) {
                    state = SyncGateState.NEEDS_HEALTH_CHECK
                    epoch++
                }
                return false
            }
            when (state) {
                SyncGateState.ALIVE -> return true
                SyncGateState.SLEEPING_UNTIL_UNLOCK -> return false
                SyncGateState.NEEDS_HEALTH_CHECK -> probeEpoch = epoch
            }
        }

        val healthy = try {
            healthProbe(host, port)
        } catch (_: Exception) {
            false
        }

        synchronized(lock) {
            if (epoch == probeEpoch) {
                state = if (healthy) SyncGateState.ALIVE else SyncGateState.SLEEPING_UNTIL_UNLOCK
                return healthy
            }
            return when (state) {
                SyncGateState.ALIVE -> true
                SyncGateState.SLEEPING_UNTIL_UNLOCK -> false
                SyncGateState.NEEDS_HEALTH_CHECK -> {
                    state = if (healthy) SyncGateState.ALIVE else SyncGateState.SLEEPING_UNTIL_UNLOCK
                    healthy
                }
            }
        }
    }
}
