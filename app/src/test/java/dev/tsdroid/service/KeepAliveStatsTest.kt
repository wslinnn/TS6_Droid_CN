package dev.tsdroid.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepAliveStatsTest {

    /** What one process leaves behind is what the next one reads. */
    private class Memory : KeepAliveMemory {
        val values = HashMap<String, Any>()

        override fun getLong(key: String) = values[key] as? Long ?: 0L
        override fun getInt(key: String) = values[key] as? Int ?: 0
        override fun putLong(key: String, value: Long) {
            values[key] = value
        }
        override fun putInt(key: String, value: Int) {
            values[key] = value
        }
    }

    private val memory = Memory()
    private val logs = ArrayList<String>()
    private val warnings = ArrayList<String>()

    /** A fresh instance each time, as a fresh process would build one. */
    private fun stats() = KeepAliveStats(
        memory,
        onLog = { logs.add(it) },
        onWarning = { warnings.add(it) },
    )

    @Test
    fun `a process that died with the session live is counted once per heartbeat`() {
        stats().recordHeartbeat(1_000L)

        assertTrue(stats().beginProcess(snapshotExists = true, now = 40_000L))

        // A process that failed to reconnect and died again left the same
        // heartbeat behind: the same kill, not a new one
        assertTrue(stats().beginProcess(snapshotExists = true, now = 90_000L))
        assertEquals(1, stats().uncleanKills)
        assertEquals(1, warnings.size)

        // Back on its feet, and killed again: a new heartbeat, a new kill
        stats().recordHeartbeat(200_000L)
        stats().beginProcess(snapshotExists = true, now = 240_000L)
        assertEquals(2, stats().uncleanKills)
    }

    @Test
    fun `a session ended on purpose is not a kill`() {
        stats().recordHeartbeat(1_000L)
        assertEquals(1_000L, stats().lastHeartbeatAt)
        stats().recordCleanShutdown(2_000L)

        assertFalse(stats().beginProcess(snapshotExists = true, now = 3_000L))
        assertEquals(0, stats().uncleanKills)
        // The silence after it has no heartbeat to measure
        assertEquals(0L, stats().lastHeartbeatAt)
    }

    @Test
    fun `nothing was running means nothing was killed`() {
        assertFalse(stats().beginProcess(snapshotExists = true, now = 3_000L))
        assertFalse(stats().beginProcess(snapshotExists = false, now = 3_000L))
    }

    @Test
    fun `the try budget outlives the process that spent it`() {
        stats().recordResumeAttempt()
        stats().recordResumeAttempt()
        assertEquals(2, stats().resumeAttempts())

        repeat(KeepAlivePolicy.MAX_RESUME_ATTEMPTS) { stats().recordResumeAttempt() }
        assertEquals(KeepAlivePolicy.MAX_RESUME_ATTEMPTS, stats().resumeAttempts())
    }

    @Test
    fun `a session back on its feet starts the next interruption with a full budget`() {
        repeat(3) { stats().recordResumeAttempt() }

        stats().recordResurrection()

        assertEquals(0, stats().resumeAttempts())
        assertEquals(1, stats().autoRecoveries)
    }

    @Test
    fun `ending a session on purpose gives the next one a full budget`() {
        repeat(3) { stats().recordResumeAttempt() }

        stats().recordCleanShutdown()

        assertEquals(0, stats().resumeAttempts())
    }

    @Test
    fun `a corrupted try counter reads within the budget`() {
        memory.putInt("resume_attempts", 999)
        assertEquals(KeepAlivePolicy.MAX_RESUME_ATTEMPTS, stats().resumeAttempts())
        memory.putInt("resume_attempts", -4)
        assertEquals(0, stats().resumeAttempts())
    }
}
