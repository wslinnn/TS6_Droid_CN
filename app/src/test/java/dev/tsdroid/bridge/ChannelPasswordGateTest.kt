package dev.tsdroid.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChannelPasswordGateTest {

    private val t0 = 100_000L

    // Moves are matched to their answer inside 5 000 ms
    private val gate = ChannelPasswordGate()

    @Test
    fun `without a move no error is about a password`() {
        assertNull(gate.commandError(ChannelPasswordGate.CHANNEL_INVALID_PASSWORD, t0))
    }

    @Test
    fun `the invalid-password answer names the channel just tried`() {
        gate.moveAttempted(42L, t0)

        assertEquals(42L, gate.commandError(ChannelPasswordGate.CHANNEL_INVALID_PASSWORD, t0 + 300L))
    }

    @Test
    fun `the answer is matched once`() {
        gate.moveAttempted(42L, t0)

        assertEquals(42L, gate.commandError(781, t0 + 1L))
        assertNull(gate.commandError(781, t0 + 2L))
    }

    @Test
    fun `an answer after the window is unrelated`() {
        gate.moveAttempted(42L, t0)

        assertNull(gate.commandError(781, t0 + 5_001L))
    }

    @Test
    fun `other errors leave the attempt alone`() {
        gate.moveAttempted(42L, t0)

        // For example "insufficient client permissions" from an unrelated command
        assertNull(gate.commandError(10, t0 + 100L))
        assertEquals(42L, gate.commandError(781, t0 + 200L))
    }

    @Test
    fun `only the latest move counts`() {
        gate.moveAttempted(42L, t0)
        gate.moveAttempted(43L, t0 + 100L)

        assertEquals(43L, gate.commandError(781, t0 + 200L))
    }

    @Test
    fun `a finished move is not matched anymore`() {
        gate.moveAttempted(42L, t0)

        gate.moveFinished()

        assertNull(gate.commandError(781, t0 + 100L))
    }
}
