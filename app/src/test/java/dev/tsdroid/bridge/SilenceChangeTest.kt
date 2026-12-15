package dev.tsdroid.bridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The decision behind the system silence callback: when the recorder is silenced, released, or replaced. */
class SilenceChangeTest {

    private val threshold = 1_000L

    @Test
    fun `a repeated report with the same state is no change`() {
        assertNull(silenceChange(wasSilenced = false, isSilenced = false, silencedForMs = 0L, minSilenceForRebuildMs = threshold))
        assertNull(silenceChange(wasSilenced = true, isSilenced = true, silencedForMs = 5_000L, minSilenceForRebuildMs = threshold))
    }

    @Test
    fun `a silence report starts the silence and asks for no rebuild`() {
        assertEquals(
            SilenceChange(silenced = true, rebuild = false),
            silenceChange(wasSilenced = false, isSilenced = true, silencedForMs = 0L, minSilenceForRebuildMs = threshold),
        )
    }

    @Test
    fun `a brief silence is released without replacing the recorder`() {
        assertEquals(
            SilenceChange(silenced = false, rebuild = false),
            silenceChange(wasSilenced = true, isSilenced = false, silencedForMs = threshold - 1, minSilenceForRebuildMs = threshold),
        )
    }

    @Test
    fun `a silence lasting the threshold replaces the recorder on release`() {
        assertEquals(
            SilenceChange(silenced = false, rebuild = true),
            silenceChange(wasSilenced = true, isSilenced = false, silencedForMs = threshold, minSilenceForRebuildMs = threshold),
        )
        assertEquals(
            SilenceChange(silenced = false, rebuild = true),
            silenceChange(wasSilenced = true, isSilenced = false, silencedForMs = 60_000L, minSilenceForRebuildMs = threshold),
        )
    }
}
