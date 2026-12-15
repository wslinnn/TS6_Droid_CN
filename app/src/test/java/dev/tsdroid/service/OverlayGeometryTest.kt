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

    // A 1080 wide screen, a 128 wide bubble docked 21px in from the edge, a 662 wide panel
    private val screenWidth = 1080
    private val bubbleWidth = 128
    private val panelWidth = 662
    private val margin = 21

    @Test
    fun `the bubble of a right-docked panel sits at the panel's right edge`() {
        // The panel opened leftwards out of the bubble: its right edge is the bubble's
        val panelX = screenWidth - margin - panelWidth

        val (x, y) = bubblePositionFromPanel(panelX, panelWidth, panelY = 700, bubbleWidth, screenWidth)

        assertEquals(screenWidth - margin - bubbleWidth, x)
        assertEquals(700, y)
    }

    @Test
    fun `the bubble of a left-docked panel sits at the panel's left edge`() {
        val (x, _) = bubblePositionFromPanel(panelX = margin, panelWidth, panelY = 700, bubbleWidth, screenWidth)

        assertEquals(margin, x)
    }

    @Test
    fun `rounds of opening the panel and hiding do not walk the bubble in from the edge`() {
        var bubbleX = screenWidth - margin - bubbleWidth
        repeat(20) {
            // Opening: the panel keeps the bubble's right edge. Hiding: back to the bubble
            val panelX = bubbleX + bubbleWidth - panelWidth
            bubbleX = bubblePositionFromPanel(panelX, panelWidth, panelY = 700, bubbleWidth, screenWidth).first
        }

        assertEquals(screenWidth - margin - bubbleWidth, bubbleX)
    }

    @Test
    fun `a panel partly off screen gives a bubble inside it`() {
        val (x, _) = bubblePositionFromPanel(panelX = 1000, panelWidth, panelY = 0, bubbleWidth, screenWidth)

        assertEquals(screenWidth - bubbleWidth, x)
    }
}
