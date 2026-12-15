package dev.tsdroid.ui.component

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The floating bar's materials. The dark palette has to stay readable over a
 * bright backdrop (an anime wallpaper sits right behind the bar on the home
 * tab), so its pane and veil are the thicker ones; the light palette is white
 * and stays more translucent.
 */
class FloatingGlassTest {

    private val container = Color(0xFF2B2930)

    @Test
    fun `the dark pane keeps most of a bright backdrop out`() {
        val pane = floatingGlassPaneColorFor(dark = true, surfaceContainerHigh = container)
        assertEquals(container, pane.copy(alpha = 1f))
        assertTrue("dark pane alpha ${pane.alpha}", pane.alpha >= 0.75f)
    }

    @Test
    fun `the dark veil is thick enough to stay readable over a bright wallpaper`() {
        val style = floatingGlassHazeStyleFor(dark = true, surfaceContainerHigh = container)
        assertEquals(container, style.backgroundColor)
        assertEquals(1, style.tints.size)
        val tint = style.tints.first().color
        assertTrue("dark tint alpha ${tint.alpha}", tint.alpha >= 0.65f)
        assertEquals(container, tint.copy(alpha = 1f))
    }

    @Test
    fun `the light palette is white and stays translucency-bounded`() {
        val pane = floatingGlassPaneColorFor(dark = false, surfaceContainerHigh = container)
        val style = floatingGlassHazeStyleFor(dark = false, surfaceContainerHigh = container)
        assertEquals(Color.White, pane.copy(alpha = 1f))
        assertEquals(Color.White, style.backgroundColor)
        assertTrue(style.tints.first().color.alpha in 0.40f..0.65f)
    }

    @Test
    fun `dark is always thicker than light`() {
        val darkPane = floatingGlassPaneColorFor(dark = true, surfaceContainerHigh = container)
        val lightPane = floatingGlassPaneColorFor(dark = false, surfaceContainerHigh = container)
        assertTrue(darkPane.alpha > lightPane.alpha)

        val darkStyle = floatingGlassHazeStyleFor(dark = true, surfaceContainerHigh = container)
        val lightStyle = floatingGlassHazeStyleFor(dark = false, surfaceContainerHigh = container)
        assertTrue(darkStyle.tints.first().color.alpha > lightStyle.tints.first().color.alpha)
    }
}
