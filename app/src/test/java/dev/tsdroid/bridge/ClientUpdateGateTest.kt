package dev.tsdroid.bridge

import dev.tsdroid.bridge.SelfUpdate.AWAY
import dev.tsdroid.bridge.SelfUpdate.INPUT_MUTED
import dev.tsdroid.bridge.SelfUpdate.NICKNAME
import dev.tsdroid.bridge.UpdateVerdict.DEFERRED
import dev.tsdroid.bridge.UpdateVerdict.SEND_NOW
import dev.tsdroid.bridge.UpdateVerdict.UNCHANGED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ClientUpdateGateTest {

    private val t0 = 100_000L

    // Minimum interval 1 500 ms, flood lockout 10 000 ms
    private val gate = ClientUpdateGate()

    @Test
    fun `the first change leaves at once`() {
        assertEquals(SEND_NOW, gate.request(INPUT_MUTED, "false", t0))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `a change right behind another waits for the minimum interval`() {
        gate.request(INPUT_MUTED, "false", t0)

        assertEquals(DEFERRED, gate.request(AWAY, "true", t0 + 100L))
        assertEquals(t0 + 1_500L, gate.nextDueAtMs())
        assertNull(gate.takeDue(t0 + 1_499L))
        assertEquals(AWAY to "true", gate.takeDue(t0 + 1_500L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `of several changes in one window only the latest is sent`() {
        gate.request(NICKNAME, "nine", t0)
        gate.request(NICKNAME, "ace", t0 + 100L)
        gate.request(NICKNAME, "eve", t0 + 200L)

        assertEquals(NICKNAME to "eve", gate.takeDue(t0 + 1_500L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `the state the server already has is not sent again`() {
        gate.request(NICKNAME, "nine", t0)

        assertEquals(UNCHANGED, gate.request(NICKNAME, "nine", t0 + 60_000L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `going back to the server's state withdraws the waiting change`() {
        gate.request(INPUT_MUTED, "false", t0)
        assertEquals(DEFERRED, gate.request(INPUT_MUTED, "true", t0 + 100L))

        assertEquals(UNCHANGED, gate.request(INPUT_MUTED, "false", t0 + 200L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `a flood holds everything until the lockout ends, then the last states go out again`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.request(AWAY, "true", t0 + 2_000L)
        gate.flooded(t0 + 2_100L)

        assertNull(gate.takeDue(t0 + 12_099L))
        assertEquals(t0 + 12_100L, gate.nextDueAtMs())
        assertEquals(INPUT_MUTED to "false", gate.takeDue(t0 + 12_100L))
        // Still spaced after the lockout
        assertNull(gate.takeDue(t0 + 13_000L))
        assertEquals(AWAY to "true", gate.takeDue(t0 + 13_600L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `a change asked during the lockout waits for it like the rest`() {
        gate.flooded(t0)

        assertEquals(DEFERRED, gate.request(NICKNAME, "nine", t0 + 1_000L))
        assertEquals(NICKNAME to "nine", gate.takeDue(t0 + 10_000L))
    }

    @Test
    fun `after forgetting the server view the same state is sent again`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.flooded(t0 + 100L)

        gate.forgetServerView()

        assertEquals(SEND_NOW, gate.request(INPUT_MUTED, "false", t0 + 200L))
    }

    @Test
    fun `after a native restore nothing is re-sent, except what never left`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.request(AWAY, "true", t0 + 2_000L)
        // Deferred: too close behind the away change
        gate.request(INPUT_MUTED, "true", t0 + 2_100L)

        gate.syncedWithServer()

        assertEquals(INPUT_MUTED to "true", gate.takeDue(t0 + 9_000L))
        assertNull(gate.nextDueAtMs())
        assertEquals(UNCHANGED, gate.request(AWAY, "true", t0 + 9_100L))
    }

    @Test
    fun `after a native restore a change that never left goes out at once`() {
        gate.request(INPUT_MUTED, "false", t0)
        // Held back by the interval; the connection dropped before it could leave
        gate.request(AWAY, "true", t0 + 100L)

        gate.syncedWithServer()

        // No interval and no lockout to wait for any more: due now, not "nothing waiting"
        assertEquals(0L, gate.nextDueAtMs())
        assertEquals(AWAY to "true", gate.takeDue(t0 + 200L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `the old session's waiting change is not owed to the next one`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.request(AWAY, "true", t0 + 100L)

        gate.forgetServerView()

        assertNull(gate.nextDueAtMs())
        assertNull(gate.takeDue(t0 + 60_000L))
        // The next session asks for its state afresh, and that goes out at once
        assertEquals(SEND_NOW, gate.request(AWAY, "true", t0 + 60_000L))
    }

    @Test
    fun `a flood lockout of the old session does not reach the next one`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.flooded(t0 + 100L)

        gate.forgetServerView()

        assertEquals(SEND_NOW, gate.request(INPUT_MUTED, "true", t0 + 200L))
    }

    @Test
    fun `nothing is due when nothing was ever asked`() {
        assertNull(gate.nextDueAtMs())
        assertNull(gate.takeDue(t0))
    }

    @Test
    fun `a send that did not go out is owed again`() {
        gate.request(INPUT_MUTED, "false", t0)
        assertEquals(DEFERRED, gate.request(INPUT_MUTED, "true", t0 + 100L))
        assertEquals(INPUT_MUTED to "true", gate.takeDue(t0 + 1_500L))

        gate.sendFailed(INPUT_MUTED)

        assertEquals(INPUT_MUTED to "true", gate.takeDue(t0 + 3_000L))
        assertNull(gate.nextDueAtMs())
        assertEquals(UNCHANGED, gate.request(INPUT_MUTED, "true", t0 + 3_100L))
    }

    @Test
    fun `a failed send puts the slot back on what the server accepted`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.request(INPUT_MUTED, "true", t0 + 2_000L)

        gate.sendFailed(INPUT_MUTED)

        // The server still has "false": going back to it is no new command,
        // and withdraws the change that did not leave
        assertEquals(UNCHANGED, gate.request(INPUT_MUTED, "false", t0 + 2_100L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `after a native restore a change that did not go out still leaves`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.request(INPUT_MUTED, "true", t0 + 2_000L)
        gate.sendFailed(INPUT_MUTED)

        // The native layer re-sent what it was last given, "false"
        gate.syncedWithServer()

        assertEquals(0L, gate.nextDueAtMs())
        assertEquals(INPUT_MUTED to "true", gate.takeDue(t0 + 2_100L))
        assertEquals(UNCHANGED, gate.request(INPUT_MUTED, "true", t0 + 2_200L))
    }

    @Test
    fun `a resend after a flood that fails leaves the server view unknown`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.flooded(t0 + 100L)
        assertEquals(INPUT_MUTED to "false", gate.takeDue(t0 + 10_100L))

        gate.sendFailed(INPUT_MUTED)

        // Unknown, not "false": the same state is a command again
        assertEquals(INPUT_MUTED to "false", gate.takeDue(t0 + 11_600L))
    }

    @Test
    fun `the failure of one field leaves the others alone`() {
        gate.request(INPUT_MUTED, "false", t0)
        gate.request(AWAY, "true", t0 + 2_000L)

        gate.sendFailed(INPUT_MUTED)

        // Only the mute is owed again; the away change went out and stays sent
        assertEquals(INPUT_MUTED to "false", gate.takeDue(t0 + 3_500L))
        assertEquals(UNCHANGED, gate.request(AWAY, "true", t0 + 3_600L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `a failure with nothing sent is nothing`() {
        gate.sendFailed(INPUT_MUTED)

        assertNull(gate.nextDueAtMs())
        assertEquals(SEND_NOW, gate.request(INPUT_MUTED, "true", t0))
    }

    @Test
    fun `a refused change is no longer taken for sent, so the same value can be asked for again`() {
        assertEquals(SEND_NOW, gate.request(NICKNAME, "taken", t0))
        assertEquals(UNCHANGED, gate.request(NICKNAME, "taken", t0 + 100L))

        // The server refused it; the member list shows the name it kept
        gate.observed(NICKNAME, "connected-as")

        assertEquals(SEND_NOW, gate.request(NICKNAME, "taken", t0 + 2_000L))
    }

    @Test
    fun `a refused change is not sent again on its own`() {
        gate.request(NICKNAME, "taken", t0)

        gate.observed(NICKNAME, "connected-as")

        assertNull(gate.nextDueAtMs())
        assertNull(gate.takeDue(t0 + 60_000L))
    }

    @Test
    fun `a newer change still waiting outlives the refusal of the older one`() {
        assertEquals(SEND_NOW, gate.request(NICKNAME, "taken", t0))
        assertEquals(DEFERRED, gate.request(NICKNAME, "spare", t0 + 100L))

        gate.observed(NICKNAME, "connected-as")

        assertEquals(NICKNAME to "spare", gate.takeDue(t0 + 1_500L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `a change the member list still shows stays sent`() {
        gate.request(NICKNAME, "renamed", t0)

        // Some other command that carried a return code was refused
        gate.observed(NICKNAME, "renamed")

        assertEquals(UNCHANGED, gate.request(NICKNAME, "renamed", t0 + 100L))
    }

    @Test
    fun `a refusal seen during a flood leaves the resending to the flood`() {
        gate.request(NICKNAME, "renamed", t0)
        gate.flooded(t0 + 100L)

        gate.observed(NICKNAME, "connected-as")

        assertEquals(NICKNAME to "renamed", gate.takeDue(t0 + 10_100L))
    }

    @Test
    fun `the refusal of one field leaves the others alone, and nothing sent is nothing to unsettle`() {
        assertEquals(SEND_NOW, gate.request(INPUT_MUTED, "true", t0))
        assertEquals(SEND_NOW, gate.request(NICKNAME, "renamed", t0 + 2_000L))

        gate.observed(NICKNAME, "connected-as")
        gate.observed(AWAY, "anything")

        assertEquals(UNCHANGED, gate.request(INPUT_MUTED, "true", t0 + 4_000L))
        assertEquals(SEND_NOW, gate.request(NICKNAME, "renamed", t0 + 4_100L))
        assertNull(gate.nextDueAtMs())
    }

    @Test
    fun `away value carries flag and message, and a blank message is no message`() {
        assertEquals(encodeAwayValue(true, null), encodeAwayValue(true, "   "))
        assertEquals(true to "lunch", decodeAwayValue(encodeAwayValue(true, " lunch ")))
        // Going online drops the message the caller may still be holding
        assertEquals(false to null, decodeAwayValue(encodeAwayValue(false, "leftover")))
        for (message in listOf("", "a;b=c", "离开", "two  spaces")) {
            assertEquals(true to message.ifEmpty { null }, decodeAwayValue(encodeAwayValue(true, message)))
        }
    }
}
