package dev.tsdroid.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogcatOutcomeTest {

    @Test
    fun `a run that ended well is shown, with or without lines of ours`() {
        assertTrue(logcatReadSucceeded(exitCode = 0, ownLines = 12))
        // A process that has not logged yet, or whose lines aged out of the tail
        assertTrue(logcatReadSucceeded(exitCode = 0, ownLines = 0))
    }

    @Test
    fun `a run that ended badly counts only if it did bring our lines`() {
        // Some ROMs complain and exit non-zero while reading fine
        assertTrue(logcatReadSucceeded(exitCode = 1, ownLines = 3))
    }

    @Test
    fun `a run that ended badly and says nothing of us is a failure`() {
        // An empty page with no word of why is worse than a failure
        assertFalse(logcatReadSucceeded(exitCode = 1, ownLines = 0))
    }
}
