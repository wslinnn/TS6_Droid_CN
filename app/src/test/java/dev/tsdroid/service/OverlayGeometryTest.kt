package dev.tsdroid.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The floating window's placement math: drag deltas that keep their
 * sub-pixel remainder, and the dock to the nearer edge on release.
 */
class OverlayGeometryTest {

    @Test
    fun `a drag delta moves by its whole pixels and carries the fraction`() {
        val (step, remainder) = dragStep(2.6f, 0f)
        assertEquals(2, step)
        assertEquals(0.6f, remainder, 0.0001f)
    }

    @Test
    fun `fractions accumulate until they are a pixel`() {
        var remainder = 0f
        var moved = 0
        repeat(5) {
            val (step, next) = dragStep(0.3f, remainder)
            moved += step
            remainder = next
        }
        // 5 × 0.3 = 1.5 → one pixel moved, 0.5 carried
        assertEquals(1, moved)
        assertEquals(0.5f, remainder, 0.0001f)
    }

    @Test
    fun `a slow careful drag still follows the finger`() {
        // Truncating each 0.4px delta on its own would move nothing at all
        var remainder = 0f
        var moved = 0
        repeat(25) {
            val (step, next) = dragStep(0.4f, remainder)
            moved += step
            remainder = next
        }
        assertEquals(10, moved)
        assertEquals(0f, remainder, 0.0001f)
    }

    @Test
    fun `negative deltas carry their fraction too`() {
        var remainder = 0f
        var moved = 0
        repeat(4) {
            val (step, next) = dragStep(-0.3f, remainder)
            moved += step
            remainder = next
        }
        assertEquals(-1, moved)
        assertEquals(-0.2f, remainder, 0.0001f)
    }

    @Test
    fun `release docks against the nearer side edge`() {
        // 1080 wide screen, 40 wide window: max x is 1040
        assertEquals(0 to 300, snapPosition(x = 100, y = 300, windowWidth = 40, windowHeight = 40, screenWidth = 1080, screenHeight = 2400))
        assertEquals(1040 to 300, snapPosition(x = 900, y = 300, windowWidth = 40, windowHeight = 40, screenWidth = 1080, screenHeight = 2400))
        // Dead centre goes left
        assertEquals(0 to 300, snapPosition(x = 520, y = 300, windowWidth = 40, windowHeight = 40, screenWidth = 1080, screenHeight = 2400))
    }

    @Test
    fun `the dock keeps the configured margin`() {
        assertEquals(8 to 300, snapPosition(x = 30, y = 300, windowWidth = 40, windowHeight = 40, screenWidth = 1080, screenHeight = 2400, margin = 8))
        assertEquals(1032 to 300, snapPosition(x = 900, y = 300, windowWidth = 40, windowHeight = 40, screenWidth = 1080, screenHeight = 2400, margin = 8))
    }

    @Test
    fun `the position is clamped into the screen even when the window is larger than it`() {
        val (x, y) = snapPosition(x = -50, y = 5000, windowWidth = 1200, windowHeight = 100, screenWidth = 1080, screenHeight = 800)
        assertTrue(x >= 0)
        assertEquals(0, x)
        assertEquals(700, y)
    }
}
