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
    fun `a system silence replaces the reason, lifting it goes through recovering`() {
        val silenced = nextCaptureStatus(status(RUNNING), SILENCED_BY_SYSTEM)
        assertEquals(status(UNAVAILABLE, Reason.SILENCED_BY_SYSTEM), silenced)

        val recovering = nextCaptureStatus(silenced, SILENCE_LIFTED)
        assertEquals(status(RECOVERING), recovering)
        assertEquals(status(RUNNING), nextCaptureStatus(recovering, RECOVERED))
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
}
