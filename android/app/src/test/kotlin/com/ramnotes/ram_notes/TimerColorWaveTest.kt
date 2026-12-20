package com.ramnotes.ram_notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerColorWaveTest {

    @Test
    fun colorStopsMatchRemainingPercentageScale() {
        assertEquals(TimerColorWave.COLOR_RED, TimerColorWave.colorForRemainingFraction(0.00f))
        assertEquals(TimerColorWave.COLOR_ORANGE, TimerColorWave.colorForRemainingFraction(0.10f))
        assertEquals(TimerColorWave.COLOR_AMBER, TimerColorWave.colorForRemainingFraction(0.28f))
        assertEquals(TimerColorWave.COLOR_GREEN, TimerColorWave.colorForRemainingFraction(0.52f))
        assertEquals(TimerColorWave.COLOR_TEAL, TimerColorWave.colorForRemainingFraction(0.76f))
        assertEquals(TimerColorWave.COLOR_BLUE, TimerColorWave.colorForRemainingFraction(1.00f))
        assertEquals(TimerColorWave.COLOR_BLUE, TimerColorWave.colorForRemainingFraction(1.25f))
    }

    @Test
    fun zoneIdsAndLabelsTrackPercentageThresholds() {
        assertEquals("red", TimerColorWave.zoneIdForFraction(0.05f))
        assertEquals("0–10%", TimerColorWave.zoneLabelForFraction(0.09f))
        assertEquals("orange", TimerColorWave.zoneIdForFraction(0.10f))
        assertEquals("amber", TimerColorWave.zoneIdForFraction(0.30f))
        assertEquals("green", TimerColorWave.zoneIdForFraction(0.55f))
        assertEquals("teal", TimerColorWave.zoneIdForFraction(0.75f))
        assertEquals("blue", TimerColorWave.zoneIdForFraction(0.95f))
    }

    @Test
    fun waveCountIsExactlyOneCyclePerTwoMinutes() {
        assertEquals(5.0f, TimerColorWave.waveCountForMinutes(10f), 0.001f)
        assertEquals(7.5f, TimerColorWave.waveCountForMinutes(15f), 0.001f)
        assertEquals(12.5f, TimerColorWave.waveCountForMinutes(25f), 0.001f)
        assertEquals(30.0f, TimerColorWave.waveCountForMinutes(60f), 0.001f)

        // Verify 10m produces exactly 5 rising zero-crossings (1 up-down cycle per 2 minutes)
        val totalMinutes = 10f
        var risingCrossings = 0
        var prev = TimerColorWave.waveNormalizedY(0f, totalMinutes)
        val steps = 1000
        for (i in 1..steps) {
            val t = i.toFloat() / steps.toFloat()
            val cur = TimerColorWave.waveNormalizedY(t, totalMinutes)
            assertTrue("wave out of bounds at t=$t: $cur", cur in -1.01f..1.01f)
            if (prev < 0f && cur >= 0f) {
                risingCrossings++
            }
            prev = cur
        }
        // Starts at 0 rising upward, then rises through 0 at 2m, 4m, 6m, 8m (and hits 0 at 10m)
        assertTrue("expected 4–5 interior rising crossings for 10m, got $risingCrossings", risingCrossings in 4..5)
    }

    @Test
    fun withAlphaPreservesRgbChannels() {
        val result = TimerColorWave.withAlpha(TimerColorWave.COLOR_GREEN, 0.5f)
        assertEquals(0x80, (result ushr 24) and 0xFF)
        assertEquals(TimerColorWave.COLOR_GREEN and 0x00FFFFFF, result and 0x00FFFFFF)
    }
}
