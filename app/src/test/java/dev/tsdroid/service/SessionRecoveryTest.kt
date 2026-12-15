package dev.tsdroid.service

import dev.tslib.ConnectionState
import dev.tsdroid.service.DropAction.CLOSE
import dev.tsdroid.service.DropAction.NOT_A_DROP
import dev.tsdroid.service.DropAction.RETRY
import dev.tsdroid.service.ReconnectOutcome.ABANDONED
import dev.tsdroid.service.ReconnectOutcome.EXHAUSTED
import dev.tsdroid.service.ReconnectOutcome.RECONNECTED
import dev.tsdroid.service.RejoinStep.DONE
import dev.tsdroid.service.RejoinStep.MOVE
import dev.tsdroid.service.RejoinStep.WAIT
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRecoveryTest {

    private class Refused : Exception("refused")

    @Test
    fun `a dropped session is retried only while reconnecting is on`() {
        assertEquals(RETRY, dropAction(sessionWasUp = true, reconnectEnabled = true, stopping = false))
        assertEquals(CLOSE, dropAction(sessionWasUp = true, reconnectEnabled = false, stopping = false))
    }

    @Test
    fun `nothing is retried while the service is stopping`() {
        assertEquals(CLOSE, dropAction(sessionWasUp = true, reconnectEnabled = true, stopping = true))
    }

    @Test
    fun `a connect that never came up is not a drop`() {
        assertEquals(NOT_A_DROP, dropAction(sessionWasUp = false, reconnectEnabled = true, stopping = false))
        assertEquals(NOT_A_DROP, dropAction(sessionWasUp = false, reconnectEnabled = false, stopping = false))
    }

    @Test
    fun `a connection on its way back keeps the session live for the floating window`() {
        // Connected, connecting, and the native layer's own reconnect after a short drop
        for (state in listOf(ConnectionState.CONNECTED, ConnectionState.CONNECTING, ConnectionState.RECONNECTING)) {
            assertTrue(isSessionLive(state, reconnectActive = false, stopping = false))
        }
    }

    @Test
    fun `a drop that is being retried keeps the window up, one that is not does not`() {
        assertTrue(isSessionLive(ConnectionState.DISCONNECTED, reconnectActive = true, stopping = false))
        assertFalse(isSessionLive(ConnectionState.DISCONNECTED, reconnectActive = false, stopping = false))
    }

    @Test
    fun `a stopping service has no live session whatever the connection says`() {
        for (state in listOf(ConnectionState.CONNECTED, ConnectionState.RECONNECTING, ConnectionState.DISCONNECTED)) {
            assertFalse(isSessionLive(state, reconnectActive = true, stopping = true))
        }
    }

    @Test
    fun `the loop waits on the backoff schedule until an attempt succeeds`() = runBlocking {
        val pauses = ArrayList<Long>()
        val attempts = ArrayList<Throwable?>()
        var left = 2

        val outcome = reconnectUntilUp(
            canRetry = { true },
            reconnect = { if (left-- > 0) Refused() else null },
            pause = { pauses.add(it) },
            onAttempt = { _, failure -> attempts.add(failure) },
        )

        assertEquals(RECONNECTED, outcome)
        assertEquals(listOf(3_000L, 6_000L, 12_000L), pauses)
        assertEquals(3, attempts.size)
        assertTrue(attempts[0] is Refused)
        assertTrue(attempts[1] is Refused)
        assertNull(attempts[2])
    }

    @Test
    fun `the loop gives up only after the last attempt`() = runBlocking {
        var attempts = 0
        val pauses = ArrayList<Long>()

        val outcome = reconnectUntilUp(
            canRetry = { true },
            reconnect = { attempts++; Refused() },
            pause = { pauses.add(it) },
        )

        assertEquals(EXHAUSTED, outcome)
        assertEquals(ReconnectBackoff.MAX_ATTEMPTS, attempts)
        assertEquals(ReconnectBackoff.MAX_ATTEMPTS, pauses.size)
        assertEquals(ReconnectBackoff.MAX_DELAY_MS, pauses.last())
    }

    @Test
    fun `a drop that is no longer ours to fix is left alone`() = runBlocking {
        var attempts = 0

        val outcome = reconnectUntilUp(
            canRetry = { false },
            reconnect = { attempts++; Refused() },
            pause = { },
        )

        assertEquals(ABANDONED, outcome)
        assertEquals(0, attempts)
    }

    @Test
    fun `the loop steps aside when the connection comes back between attempts`() = runBlocking {
        var attempts = 0

        val outcome = reconnectUntilUp(
            // Up again after the first attempt failed — a network switch, say
            canRetry = { attempts == 0 },
            reconnect = { attempts++; Refused() },
            pause = { },
        )

        assertEquals(ABANDONED, outcome)
        assertEquals(1, attempts)
    }

    @Test
    fun `the return to the pre-drop channel waits for the new connection to sync`() {
        assertEquals(WAIT, rejoinStep(target = 7L, channelsReady = false, myChannelId = 7L))
        assertEquals(WAIT, rejoinStep(target = 7L, channelsReady = true, myChannelId = null))
    }

    @Test
    fun `it moves only when we landed somewhere else`() {
        assertEquals(MOVE, rejoinStep(target = 7L, channelsReady = true, myChannelId = 3L))
        assertEquals(DONE, rejoinStep(target = 7L, channelsReady = true, myChannelId = 7L))
    }

    @Test
    fun `without a channel to return to there is nothing to do`() {
        assertEquals(DONE, rejoinStep(target = null, channelsReady = false, myChannelId = null))
        assertEquals(DONE, rejoinStep(target = null, channelsReady = true, myChannelId = 3L))
    }

    /** A return to channel 7 that answers every look with [step], on a clock that only moves while it waits. */
    private class ReturnRun(var step: RejoinStep = WAIT) {
        var current = true
        var now = 0L
        val moves = ArrayList<Long>()
        val looks = ArrayList<RejoinStep>()

        suspend fun run(target: Long? = 7L): RejoinEnd = returnToChannel(
            target = target,
            current = { current },
            look = { looks.add(step); step },
            move = { moves.add(target!!) },
            timeoutMs = 8_000L,
            pollMs = 400L,
            now = { now },
            pause = { now += it },
        )
    }

    @Test
    fun `the return waits for the sync, moves once and ends once we are there`() = runBlocking {
        // Not synced for two looks; still elsewhere on the two after the move, then in the channel
        val looks = ArrayDeque(listOf(WAIT, WAIT, MOVE, MOVE, DONE))
        val moves = ArrayList<Long>()

        val end = returnToChannel(
            target = 7L,
            current = { true },
            look = { looks.removeFirst() },
            move = { moves.add(7L) },
            timeoutMs = 8_000L,
            pollMs = 400L,
            now = { 0L },
            pause = { },
        )

        assertEquals(RejoinEnd.ARRIVED, end)
        assertEquals(listOf(7L), moves)
    }

    @Test
    fun `a refused move stays one move, and the wait runs out after it`() = runBlocking {
        val run = ReturnRun(step = MOVE)

        assertEquals(RejoinEnd.MOVED, run.run())
        assertEquals(listOf(7L), run.moves)
    }

    @Test
    fun `a channel list that never syncs ends without a move`() = runBlocking {
        val run = ReturnRun(step = WAIT)

        assertEquals(RejoinEnd.NOT_MOVED, run.run())
        assertTrue(run.moves.isEmpty())
    }

    @Test
    fun `without a target the return has nothing to wait for`() = runBlocking {
        val run = ReturnRun(step = DONE)

        assertEquals(RejoinEnd.NOT_MOVED, run.run(target = null))
        assertTrue(run.looks.isEmpty())
    }

    @Test
    fun `a return that is no longer current moves nothing, and takes no look`() = runBlocking {
        // Its session was ended, or a newer return took over, before it got going
        val run = ReturnRun(step = MOVE).apply { current = false }

        assertEquals(RejoinEnd.SUPERSEDED, run.run())
        assertTrue(run.moves.isEmpty())
        assertTrue(run.looks.isEmpty())
    }

    @Test
    fun `a return called off while it waits moves nothing afterwards`() = runBlocking {
        // The session ends during the first wait; the next look would find the list ready
        val run = ReturnRun(step = WAIT)
        val end = returnToChannel(
            target = 7L,
            current = { run.current },
            look = { run.step },
            move = { run.moves.add(7L) },
            timeoutMs = 8_000L,
            pollMs = 400L,
            now = { run.now },
            pause = { run.now += it; run.current = false; run.step = MOVE },
        )

        assertEquals(RejoinEnd.SUPERSEDED, end)
        assertTrue(run.moves.isEmpty())
    }
}
