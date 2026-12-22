package com.ramnotes.ram_notes.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncConnectionGateTest {

    @Test
    fun subnetMatcher_matchesWifiAndHotspotCidrsAndRejectsOthers() {
        val subnets = listOf(
            LocalIpv4Subnet("192.168.43.1", 24),
            LocalIpv4Subnet("10.12.0.5", 22)
        )

        assertTrue(SubnetMatcher.matchesAnySubnet("192.168.43.100", subnets))
        assertTrue(SubnetMatcher.matchesAnySubnet("10.12.3.254", subnets))

        assertFalse(SubnetMatcher.matchesAnySubnet("192.168.1.100", subnets))
        assertFalse(SubnetMatcher.matchesAnySubnet("10.12.4.1", subnets))
        assertFalse(SubnetMatcher.matchesAnySubnet("0.0.0.0", subnets))
        assertFalse(SubnetMatcher.matchesAnySubnet("not-an-ip", subnets))
        assertFalse(SubnetMatcher.matchesAnySubnet("192.168.43.100", emptyList()))
    }

    @Test
    fun subnetMatcher_handlesSlash32AndInvalidPrefixesSafely() {
        assertTrue(
            SubnetMatcher.matchesAnySubnet(
                "192.168.1.42",
                listOf(LocalIpv4Subnet("192.168.1.42", 32))
            )
        )
        assertFalse(
            SubnetMatcher.matchesAnySubnet(
                "192.168.1.43",
                listOf(LocalIpv4Subnet("192.168.1.42", 32))
            )
        )
        assertFalse(
            SubnetMatcher.matchesAnySubnet(
                "192.168.1.42",
                listOf(LocalIpv4Subnet("192.168.1.42", 0), LocalIpv4Subnet("192.168.1.42", 33))
            )
        )
        assertNull(SubnetMatcher.parseIpv4ToInt("256.0.0.1"))
    }

    @Test
    fun subnetMatcher_allowsOnlyWifiAndHotspotInterfaceNames() {
        assertTrue(SubnetMatcher.isAllowedLanInterfaceName("wlan0"))
        assertTrue(SubnetMatcher.isAllowedLanInterfaceName("ap0"))
        assertTrue(SubnetMatcher.isAllowedLanInterfaceName("swlan0"))
        assertTrue(SubnetMatcher.isAllowedLanInterfaceName("softap0"))

        assertFalse(SubnetMatcher.isAllowedLanInterfaceName("rmnet_data0"))
        assertFalse(SubnetMatcher.isAllowedLanInterfaceName("ccmni0"))
        assertFalse(SubnetMatcher.isAllowedLanInterfaceName("tun0"))
        assertFalse(SubnetMatcher.isAllowedLanInterfaceName("lo"))
    }

    @Test
    fun syncGate_probesHealthOnceThenSleepsUntilUnlockWhenUnreachable() {
        var probes = 0
        var serverAlive = false
        val gate = SyncConnectionGate { _, _ ->
            probes++
            serverAlive
        }

        // Mismatched subnet -> 0 health probes, stays NEEDS_HEALTH_CHECK
        assertFalse(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = false))
        assertEquals(0, probes)
        assertEquals(SyncGateState.NEEDS_HEALTH_CHECK, gate.currentState())

        // Matched subnet, server offline -> probes once then sleeps until unlock
        assertFalse(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertEquals(1, probes)
        assertEquals(SyncGateState.SLEEPING_UNTIL_UNLOCK, gate.currentState())

        // Subsequent clicks while locked/sleeping -> 0 probes
        assertFalse(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertFalse(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertEquals(1, probes)

        // Unlock resets gate -> probes once; still offline -> sleeps again
        assertTrue(gate.onDeviceUnlocked())
        assertFalse(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertEquals(2, probes)
        assertEquals(SyncGateState.SLEEPING_UNTIL_UNLOCK, gate.currentState())

        // Unlock again when server is now live -> becomes ALIVE and avoids re-probing on clicks
        serverAlive = true
        assertTrue(gate.onDeviceUnlocked())
        assertTrue(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertEquals(3, probes)
        assertEquals(SyncGateState.ALIVE, gate.currentState())

        assertTrue(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertTrue(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertEquals(3, probes)
    }

    @Test
    fun syncGate_wakesOnMatchingNetworkReconnectOrSyncFailureTransitions() {
        var probes = 0
        val gate = SyncConnectionGate { _, _ ->
            probes++
            true
        }

        assertTrue(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertEquals(SyncGateState.ALIVE, gate.currentState())

        // Sync fails mid-session -> sleeps until unlock or matching network reconnect
        gate.onSyncFailed()
        assertEquals(SyncGateState.SLEEPING_UNTIL_UNLOCK, gate.currentState())
        assertFalse(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertEquals(1, probes)

        // Reconnecting to matching Wi-Fi/hotspot wakes gate
        assertTrue(gate.onMatchingNetworkConnected())
        assertEquals(SyncGateState.NEEDS_HEALTH_CHECK, gate.currentState())
        assertTrue(gate.ensureReadyForAutoSync("192.168.43.100", 47474, subnetMatches = true))
        assertEquals(2, probes)
        assertEquals(SyncGateState.ALIVE, gate.currentState())
        assertFalse(gate.onMatchingNetworkConnected())

        // Leaving matching network clears ALIVE so next connect re-verifies /health
        gate.onMatchingNetworkLost()
        assertEquals(SyncGateState.NEEDS_HEALTH_CHECK, gate.currentState())
        assertTrue(gate.onMatchingNetworkConnected())
    }
}
