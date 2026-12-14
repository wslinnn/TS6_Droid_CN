package dev.tsdroid.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransmitGateTest {

    private val muted = true
    private val unmuted = false

    @Test
    fun `muted stays silent, do-not-disturb aside`() {
        assertFalse(transmitPermitted(muted, doNotDisturb = false, whisperHeld = false))
        assertFalse(transmitPermitted(muted, doNotDisturb = true, whisperHeld = false))
    }

    @Test
    fun `unmuted transmits`() {
        assertTrue(transmitPermitted(unmuted, doNotDisturb = false, whisperHeld = false))
        assertTrue(transmitPermitted(unmuted, doNotDisturb = false, whisperHeld = true))
    }

    @Test
    fun `a whisper hold opens the microphone despite the mute flag`() {
        // In push-to-talk mode the mute flag is the resting state: without
        // this a whisper could never speak.
        assertTrue(transmitPermitted(muted, doNotDisturb = false, whisperHeld = true))
    }

    @Test
    fun `do-not-disturb wins over everything, whisper hold included`() {
        for (muted in listOf(true, false)) {
            for (whisperHeld in listOf(true, false)) {
                assertFalse(transmitPermitted(muted, doNotDisturb = true, whisperHeld = whisperHeld))
            }
        }
    }

    @Test
    fun `the whole table is the documented one`() {
        val expected = listOf(
            // muted, doNotDisturb, whisperHeld, transmit
            Triple(true, false, false) to false,
            Triple(true, false, true) to true,
            Triple(false, false, false) to true,
            Triple(false, false, true) to true,
            Triple(true, true, false) to false,
            Triple(true, true, true) to false,
            Triple(false, true, false) to false,
            Triple(false, true, true) to false,
        )
        assertEquals(8, expected.size)
        assertEquals(8, expected.map { it.first }.toSet().size)
        for ((inputs, transmit) in expected) {
            val (muted, doNotDisturb, whisperHeld) = inputs
            assertEquals(
                "muted=$muted dnd=$doNotDisturb whisper=$whisperHeld",
                transmit,
                transmitPermitted(muted, doNotDisturb, whisperHeld),
            )
        }
    }

    @Test
    fun `with the extra flags off the gate is exactly the old mute flag`() {
        // The capture loop used to test `!isMuted && micGain != 0`; with the
        // new sources at their defaults the decision must not have moved.
        for (muted in listOf(true, false)) {
            assertEquals(!muted, transmitPermitted(muted, doNotDisturb = false, whisperHeld = false))
        }
    }
}
