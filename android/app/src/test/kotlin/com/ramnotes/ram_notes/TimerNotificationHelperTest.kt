package com.ramnotes.ram_notes

import com.ramnotes.ram_notes.data.RunwayTimerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TimerNotificationHelperTest {

    @Test
    fun idleTimerWithoutSyncServiceHidesNotification() {
        val timer = RunwayTimerState.initial(25)
        val spec = TimerNotificationHelper.computeNotificationUiSpec(
            timer = timer,
            nowMs = 1_000L,
            isDark = true,
            syncEndpoint = null
        )
        assertFalse(spec.shouldShow)
        assertNull(spec.syncBadgeText)
    }

    @Test
    fun idleTimerWithSyncServiceShowsUnifiedReadyNotification() {
        val timer = RunwayTimerState.initial(25)
        val spec = TimerNotificationHelper.computeNotificationUiSpec(
            timer = timer,
            nowMs = 1_000L,
            isDark = true,
            syncEndpoint = "192.168.43.1:47474"
        )
        assertTrue(spec.shouldShow)
        assertFalse(spec.isDone)
        assertFalse(spec.showChronometer)
        assertEquals("25:00", spec.staticTimeText)
        assertEquals("● Ready", spec.stateText)
        assertEquals("Play", spec.playPauseLabel)
        assertFalse(spec.showPauseStyle)
        assertEquals(0f, spec.waveFraction, 0.0001f)
        assertEquals(TimerColorWave.COLOR_BLUE, spec.accentColor)
        assertTrue(spec.isOngoing)
        assertEquals("· Listening on 192.168.43.1:47474", spec.syncBadgeText)
    }

    @Test
    fun runningTimerWithAndWithoutSyncServiceUpdatesBadgeAndRenderKey() {
        val nowMs = 10_000L
        val timer = RunwayTimerState.initial(20).start(nowMs)

        val timerOnly = TimerNotificationHelper.computeNotificationUiSpec(
            timer = timer,
            nowMs = nowMs + 60_000L,
            isDark = false,
            syncEndpoint = null
        )
        assertTrue(timerOnly.shouldShow)
        assertTrue(timerOnly.showChronometer)
        assertEquals("● Running", timerOnly.stateText)
        assertEquals("Pause", timerOnly.playPauseLabel)
        assertTrue(timerOnly.showPauseStyle)
        assertTrue(timerOnly.isOngoing)
        assertNull(timerOnly.syncBadgeText)
        assertTrue(timerOnly.waveFraction > 0.9f)

        val unified = TimerNotificationHelper.computeNotificationUiSpec(
            timer = timer,
            nowMs = nowMs + 60_000L,
            isDark = false,
            syncEndpoint = "10.0.0.5:47474"
        )
        assertTrue(unified.shouldShow)
        assertTrue(unified.showChronometer)
        assertEquals("· Listening on 10.0.0.5:47474", unified.syncBadgeText)
        assertNotEquals(timerOnly.renderKey, unified.renderKey)

        val changedIp = TimerNotificationHelper.computeNotificationUiSpec(
            timer = timer,
            nowMs = nowMs + 60_000L,
            isDark = false,
            syncEndpoint = "192.168.43.1:47474"
        )
        assertNotEquals(unified.renderKey, changedIp.renderKey)
    }

    @Test
    fun pausedAndDoneStatesRespectOngoingWhenSyncServiceActive() {
        val startMs = 1_000L
        val paused = RunwayTimerState.initial(10).start(startMs).pause(startMs + 60_000L)

        val pausedNoSync = TimerNotificationHelper.computeNotificationUiSpec(
            timer = paused,
            nowMs = startMs + 60_000L,
            isDark = true,
            syncEndpoint = null
        )
        assertFalse(pausedNoSync.isOngoing)
        assertEquals("● Stopped", pausedNoSync.stateText)
        assertEquals("Play", pausedNoSync.playPauseLabel)
        assertEquals("09:00", pausedNoSync.staticTimeText)

        val pausedWithSync = TimerNotificationHelper.computeNotificationUiSpec(
            timer = paused,
            nowMs = startMs + 60_000L,
            isDark = true,
            syncEndpoint = "192.168.43.1:47474"
        )
        assertTrue(pausedWithSync.isOngoing)
        assertEquals("● Stopped", pausedWithSync.stateText)
        assertEquals("· Listening on 192.168.43.1:47474", pausedWithSync.syncBadgeText)

        val doneTimer = RunwayTimerState.initial(1).start(startMs)
        val doneWithSync = TimerNotificationHelper.computeNotificationUiSpec(
            timer = doneTimer,
            nowMs = startMs + 65_000L,
            isDark = true,
            syncEndpoint = "192.168.43.1:47474"
        )
        assertTrue(doneWithSync.isDone)
        assertFalse(doneWithSync.showChronometer)
        assertEquals("00:00", doneWithSync.staticTimeText)
        assertEquals("● Done", doneWithSync.stateText)
        assertEquals("Restart", doneWithSync.playPauseLabel)
        assertEquals(0f, doneWithSync.waveFraction, 0.0001f)
        assertTrue(doneWithSync.isOngoing)
    }

    @Test
    fun computeNextTickDelayMsClampsIntervalAndHandlesStoppedOrExpiredTimers() {
        val startMs = 1_000L

        val idle = RunwayTimerState.initial(25)
        assertNull(TimerNotificationHelper.computeNextTickDelayMs(idle, startMs))

        val shortRunning = RunwayTimerState.initial(1).start(startMs)
        assertEquals(5_000L, TimerNotificationHelper.computeNextTickDelayMs(shortRunning, startMs))
        assertEquals(2_000L, TimerNotificationHelper.computeNextTickDelayMs(shortRunning, startMs + 58_000L))
        assertNull(TimerNotificationHelper.computeNextTickDelayMs(shortRunning, startMs + 60_000L))

        val mediumRunning = RunwayTimerState.initial(25).start(startMs)
        assertEquals(6_250L, TimerNotificationHelper.computeNextTickDelayMs(mediumRunning, startMs))

        val longRunning = RunwayTimerState.initial(120).start(startMs)
        assertEquals(15_000L, TimerNotificationHelper.computeNextTickDelayMs(longRunning, startMs))

        val paused = mediumRunning.pause(startMs + 10_000L)
        assertNull(TimerNotificationHelper.computeNextTickDelayMs(paused, startMs + 10_000L))
    }
}
