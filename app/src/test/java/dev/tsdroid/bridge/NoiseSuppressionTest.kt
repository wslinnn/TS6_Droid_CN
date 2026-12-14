package dev.tsdroid.bridge

import org.junit.Assert.assertEquals
import org.junit.Test

class NoiseSuppressionTest {

    @Test
    fun `every level round-trips through its stored name`() {
        for (level in NoiseSuppression.entries) {
            assertEquals(level, NoiseSuppression.from(level.toRaw()))
        }
    }

    @Test
    fun `unknown or missing values read as the level the engine has always run at`() {
        assertEquals(NoiseSuppression.HIGH, NoiseSuppression.from(null))
        assertEquals(NoiseSuppression.HIGH, NoiseSuppression.from(""))
        assertEquals(NoiseSuppression.HIGH, NoiseSuppression.from("ultra"))
        assertEquals(NoiseSuppression.HIGH, NoiseSuppression.DEFAULT)
    }

    @Test
    fun `stored names are case-insensitive`() {
        assertEquals(NoiseSuppression.VERY_HIGH, NoiseSuppression.from("VERY_HIGH"))
        assertEquals(NoiseSuppression.LOW, NoiseSuppression.from("Low"))
    }

    @Test
    fun `levels map onto the native engine in ascending strength`() {
        assertEquals(listOf(0, 1, 2, 3), NoiseSuppression.entries.map { it.nsLevel })
        assertEquals(dev.tslib.EchoCanceller.NS_HIGH, NoiseSuppression.DEFAULT.nsLevel)
    }
}
