package dev.tsdroid.service

import android.app.ApplicationExitInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two decisions decide whether the keep-alive helps or hurts, and both are
 * pure: [KeepAlivePolicy.wasKilled] must not report a deliberate disconnect
 * as "the system killed us", and [KeepAlivePolicy.retryDelayMs] must back
 * off, but never so far that a killed call is gone for longer than the user
 * is willing to wait, and never overflow on a corrupted counter.
 */
class KeepAlivePolicyTest {

    private val now = 1_700_000_000_000L

    @Test
    fun `a heartbeat does not push back the check that follows a swiped-away task`() {
        val due = now + KeepAlivePolicy.TASK_REMOVED_DELAY_MS
        assertFalse(KeepAlivePolicy.shouldSchedule(now + 1_000, due, now + 61_000))
        assertFalse(KeepAlivePolicy.shouldSchedule(now, due, due))
        assertTrue(KeepAlivePolicy.shouldSchedule(now, now + 60_000, due))
    }

    @Test
    fun `a missed alarm or a new process can always arm one`() {
        assertTrue(KeepAlivePolicy.shouldSchedule(now, 0, now + 60_000))
        assertTrue(KeepAlivePolicy.shouldSchedule(now, now - 1, now + 60_000))
    }

    @Test
    fun `switched off or nothing to restore cancels, even with tries left`() {
        assertEquals(KeepAlivePolicy.Action.CANCEL, KeepAlivePolicy.decide(enabled = false, hasSnapshot = true, busy = false, attempts = 0))
        assertEquals(KeepAlivePolicy.Action.CANCEL, KeepAlivePolicy.decide(enabled = true, hasSnapshot = false, busy = false, attempts = 1))
    }

    @Test
    fun `the watchdog does not race a service that is busy with the session`() {
        assertEquals(KeepAlivePolicy.Action.REARM, KeepAlivePolicy.decide(enabled = true, hasSnapshot = true, busy = true, attempts = 0))
        assertEquals(KeepAlivePolicy.Action.REARM, KeepAlivePolicy.decide(enabled = true, hasSnapshot = true, busy = true, attempts = 12))
    }

    @Test
    fun `the last try is allowed and the wake-up after it gives up`() {
        val limit = KeepAlivePolicy.MAX_RESUME_ATTEMPTS
        assertEquals(KeepAlivePolicy.Action.RESUME, KeepAlivePolicy.decide(enabled = true, hasSnapshot = true, busy = false, attempts = limit - 1))
        assertEquals(KeepAlivePolicy.Action.EXHAUSTED, KeepAlivePolicy.decide(enabled = true, hasSnapshot = true, busy = false, attempts = limit))
    }

    @Test
    fun `a heartbeat with no disconnect after it means the process was killed`() {
        assertTrue(KeepAlivePolicy.wasKilled(now - 10 * 60_000L, 0L, now))
    }

    @Test
    fun `the watchdog bringing the service back within a minute is still a kill`() {
        // The heartbeat is only 40 seconds old. The process that wrote it is
        // gone all the same, which is the whole reason the alarm restarted us
        assertTrue(KeepAlivePolicy.wasKilled(now - 40_000L, 0L, now))
    }

    @Test
    fun `no heartbeat at all means nothing was running`() {
        // A fresh install, or a process that never got as far as connecting
        assertFalse(KeepAlivePolicy.wasKilled(0L, 0L, now))
    }

    @Test
    fun `a disconnect on purpose after the last heartbeat explains the silence`() {
        val heartbeat = now - 10 * 60_000L
        assertFalse(KeepAlivePolicy.wasKilled(heartbeat, heartbeat + 1_000L, now))
    }

    @Test
    fun `a disconnect that predates the last heartbeat does not cover a later kill`() {
        val cleanShutdown = now - 60 * 60_000L
        val heartbeat = now - 10 * 60_000L
        // The session was started again after that disconnect, and then went silent
        assertTrue(KeepAlivePolicy.wasKilled(heartbeat, cleanShutdown, now))
    }

    @Test
    fun `a heartbeat from the future is a clock change, not a kill`() {
        assertFalse(KeepAlivePolicy.wasKilled(now + 5 * 60_000L, 0L, now))
    }

    @Test
    fun `retries back off from one minute and stay at five`() {
        assertEquals(KeepAlivePolicy.MIN_RETRY_MS, KeepAlivePolicy.retryDelayMs(0))
        assertEquals(KeepAlivePolicy.MIN_RETRY_MS * 2, KeepAlivePolicy.retryDelayMs(1))
        assertEquals(KeepAlivePolicy.MIN_RETRY_MS * 4, KeepAlivePolicy.retryDelayMs(2))
        assertEquals(KeepAlivePolicy.MAX_RETRY_MS, KeepAlivePolicy.retryDelayMs(3))
        assertEquals(KeepAlivePolicy.MAX_RETRY_MS, KeepAlivePolicy.retryDelayMs(11))
    }

    @Test
    fun `retries never overflow on a corrupted counter`() {
        assertEquals(KeepAlivePolicy.MAX_RETRY_MS, KeepAlivePolicy.retryDelayMs(Int.MAX_VALUE))
        assertEquals(KeepAlivePolicy.MIN_RETRY_MS, KeepAlivePolicy.retryDelayMs(-5))
    }

    @Test
    fun `the whole chain of retries lasts about an hour`() {
        // Long enough to cover a phone that was offline for a while, finite
        // enough not to wake the device forever
        val total = (0 until KeepAlivePolicy.MAX_RESUME_ATTEMPTS).sumOf { KeepAlivePolicy.retryDelayMs(it) }
        assertTrue("the chain must exceed half an hour, was ${total}ms", total > 30 * 60_000L)
        assertTrue("the chain must not run for many hours, was ${total}ms", total < 2 * 60 * 60_000L)
    }

    @Test
    fun `a session alive within the hour is worth restoring, an old one is not`() {
        assertTrue(KeepAlivePolicy.isFresh(now - 60_000L, now))
        assertTrue(KeepAlivePolicy.isFresh(now - KeepAlivePolicy.SNAPSHOT_MAX_AGE_MS, now))
        assertFalse(KeepAlivePolicy.isFresh(now - KeepAlivePolicy.SNAPSHOT_MAX_AGE_MS - 1, now))
        // No heartbeat at all: nothing is known to have been running
        assertFalse(KeepAlivePolicy.isFresh(0L, now))
    }

    @Test
    fun `a heartbeat from the future does not read as stale`() {
        assertTrue(KeepAlivePolicy.isFresh(now + 5 * 60_000L, now))
    }

    @Test
    fun `an exit reason is named when it is known and numbered otherwise`() {
        assertEquals("low_memory", KeepAlivePolicy.exitReasonName(ApplicationExitInfo.REASON_LOW_MEMORY))
        assertEquals("user_requested", KeepAlivePolicy.exitReasonName(ApplicationExitInfo.REASON_USER_REQUESTED))
        assertEquals("signaled", KeepAlivePolicy.exitReasonName(ApplicationExitInfo.REASON_SIGNALED))
        assertEquals("9999", KeepAlivePolicy.exitReasonName(9999))
    }
}
