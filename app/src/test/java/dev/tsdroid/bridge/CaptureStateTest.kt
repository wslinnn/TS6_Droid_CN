package dev.tsdroid.bridge

import dev.tsdroid.bridge.CaptureState.IDLE
import dev.tsdroid.bridge.CaptureState.RECOVERING
import dev.tsdroid.bridge.CaptureState.RUNNING
import dev.tsdroid.bridge.CaptureState.STARTING
import dev.tsdroid.bridge.CaptureState.UNAVAILABLE
import dev.tsdroid.bridge.CaptureEvent.DEVICE_FAILED
import dev.tsdroid.bridge.CaptureEvent.PERMISSION_MISSING
import dev.tsdroid.bridge.CaptureEvent.REBUILD_REQUESTED
import dev.tsdroid.bridge.CaptureEvent.RECOVERED
import dev.tsdroid.bridge.CaptureEvent.SILENCED_BY_SYSTEM
import dev.tsdroid.bridge.CaptureEvent.SILENCE_LIFTED
import dev.tsdroid.bridge.CaptureEvent.STARTED
import dev.tsdroid.bridge.CaptureEvent.START_REQUESTED
import dev.tsdroid.bridge.CaptureEvent.STOP_REQUESTED
import dev.tsdroid.bridge.CaptureUnavailableReason as Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureStateTest {

    private fun status(state: CaptureState, reason: Reason? = null) =
        CaptureStatus(state, reason)

    private val activeStates = listOf(STARTING, RUNNING, RECOVERING)

    @Test
    fun `a session goes idle, starting, running`() {
        val starting = nextCaptureStatus(CaptureStatus.IDLE, START_REQUESTED)
        assertEquals(status(STARTING), starting)
        assertEquals(status(RUNNING), nextCaptureStatus(starting, STARTED))
    }

    @Test
    fun `progress of a session that is already over is dropped`() {
        val idle = CaptureStatus.IDLE
        for (event in listOf(STARTED, REBUILD_REQUESTED, RECOVERED)) {
            assertEquals(idle, nextCaptureStatus(idle, event))
        }
    }

    @Test
    fun `stopping clears the state and the reason`() {
        for (state in activeStates + UNAVAILABLE) {
            assertEquals(CaptureStatus.IDLE, nextCaptureStatus(status(state, Reason.DEVICE_FAILED), STOP_REQUESTED))
        }
        assertNull(CaptureStatus.IDLE.reason)
    }

    @Test
    fun `a start request always begins a new attempt`() {
        for (state in CaptureState.entries) {
            assertEquals(status(STARTING), nextCaptureStatus(status(state, Reason.SILENCED_BY_SYSTEM), START_REQUESTED))
        }
    }

    @Test
    fun `missing permission makes any session unavailable`() {
        for (state in activeStates) {
            val next = nextCaptureStatus(status(state), PERMISSION_MISSING)
            assertEquals(status(UNAVAILABLE, Reason.PERMISSION_MISSING), next)
        }
    }

    @Test
    fun `a rebuild passes through recovering and comes back running`() {
        val recovering = nextCaptureStatus(status(RUNNING), REBUILD_REQUESTED)
        assertEquals(status(RECOVERING), recovering)
        assertEquals(status(RUNNING), nextCaptureStatus(recovering, RECOVERED))
    }

    @Test
    fun `no recorder to build ends the session as unavailable`() {
        for (state in listOf(STARTING, RECOVERING)) {
            val failed = nextCaptureStatus(status(state), DEVICE_FAILED)
            assertEquals(status(UNAVAILABLE, Reason.DEVICE_FAILED), failed)
        }
    }

    @Test
    fun `a system silence replaces the reason, lifting it goes back to running`() {
        val silenced = nextCaptureStatus(status(RUNNING), SILENCED_BY_SYSTEM)
        assertEquals(status(UNAVAILABLE, Reason.SILENCED_BY_SYSTEM), silenced)

        // A brief silence is not worth a rebuild: there is nothing to recover from
        assertEquals(status(RUNNING), nextCaptureStatus(silenced, SILENCE_LIFTED))
    }

    @Test
    fun `a rebuild after a long silence passes through recovering once it is announced`() {
        val silenced = nextCaptureStatus(status(RUNNING), SILENCED_BY_SYSTEM)

        val lifted = nextCaptureStatus(silenced, SILENCE_LIFTED)
        val recovering = nextCaptureStatus(lifted, REBUILD_REQUESTED)
        assertEquals(status(RECOVERING), recovering)
        assertEquals(status(RUNNING), nextCaptureStatus(recovering, RECOVERED))
    }

    @Test
    fun `progress of a session the system is silencing leaves the warning alone`() {
        // The watchdog or the loop's own self-heal restarts or replaces the
        // recorder while the microphone stays silenced: the recorder coming
        // up says nothing about the silence
        val silenced = status(UNAVAILABLE, Reason.SILENCED_BY_SYSTEM)
        for (event in listOf(STARTED, REBUILD_REQUESTED, RECOVERED)) {
            assertEquals(silenced, nextCaptureStatus(silenced, event))
        }
    }

    @Test
    fun `a silence that lands before the recorder is up still wins`() {
        // The system's report can arrive ahead of the capture thread's first frame
        val starting = nextCaptureStatus(CaptureStatus.IDLE, START_REQUESTED)
        val silenced = nextCaptureStatus(starting, SILENCED_BY_SYSTEM)

        assertEquals(status(UNAVAILABLE, Reason.SILENCED_BY_SYSTEM), nextCaptureStatus(silenced, STARTED))
    }

    @Test
    fun `other reasons are not kept across progress`() {
        // A failed recorder that somehow reports progress is a session that recovered
        assertEquals(status(RUNNING), nextCaptureStatus(status(UNAVAILABLE, Reason.DEVICE_FAILED), STARTED))
    }

    @Test
    fun `lifting a silence that never applied changes nothing`() {
        for (current in listOf(CaptureStatus.IDLE, status(UNAVAILABLE, Reason.DEVICE_FAILED), status(RUNNING))) {
            assertEquals(current, nextCaptureStatus(current, SILENCE_LIFTED))
        }
    }

    @Test
    fun `only an unavailable state carries a reason`() {
        for (current in listOf(CaptureStatus.IDLE, status(STARTING), status(RUNNING), status(RECOVERING))) {
            for (event in CaptureEvent.entries) {
                val next = nextCaptureStatus(current, event)
                assertEquals(next.toString(), next.state == UNAVAILABLE, next.reason != null)
            }
        }
    }

    @Test
    fun `the watchdog restarts capture that is not running, and one that stalled`() {
        assertEquals(WatchdogStep.RESTART_NOT_RUNNING, watchdogStep(capturing = false, idleForMs = 0L, silencedBySystem = false, stallThresholdMs = 60_000L))
        assertEquals(WatchdogStep.RESTART_STALLED, watchdogStep(capturing = true, idleForMs = 60_001L, silencedBySystem = false, stallThresholdMs = 60_000L))
        assertEquals(WatchdogStep.NOTHING, watchdogStep(capturing = true, idleForMs = 60_000L, silencedBySystem = false, stallThresholdMs = 60_000L))
    }

    @Test
    fun `the watchdog leaves a microphone the system is silencing alone`() {
        // However long it stays silent: a new recorder would be silenced just the same
        assertEquals(WatchdogStep.NOTHING, watchdogStep(capturing = true, idleForMs = 10 * 60_000L, silencedBySystem = true, stallThresholdMs = 60_000L))
    }
}
