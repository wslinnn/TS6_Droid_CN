package dev.tsdroid.ui.theme

import androidx.compose.ui.graphics.toArgb
import dev.tsdroid.data.SettingsStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The values behind the appearance settings: what a stored accent stands
 * for, and how the five shape sizes follow the one radius the user picks.
 */
class AppearanceTest {

    @Test
    fun `the stored sentinel means the theme follows the wallpaper`() {
        assertNull(accentColorFor(SettingsStore.ACCENT_FROM_WALLPAPER))
    }

    @Test
    fun `every accent preset reads back as its own color`() {
        for (argb in ACCENT_PRESETS) {
            val color = accentColorFor(argb)
            assertNotNull(color)
            assertEquals(argb, color!!.toArgb())
        }
    }

    @Test
    fun `an accent this version does not know falls back to the wallpaper`() {
        assertNull(accentColorFor(0x123456))
        assertNull(accentColorFor(-1))
    }

    @Test
    fun `the default radius reproduces Material's shapes`() {
        assertEquals(
            ShapeRadii(extraSmall = 4, small = 8, medium = 12, large = 16, extraLarge = 28),
            shapeRadiiFor(SettingsStore.DEFAULT_CORNER_RADIUS_DP),
        )
    }

    @Test
    fun `every radius in range scales the shapes with it and keeps their order`() {
        for (radius in SettingsStore.MIN_CORNER_RADIUS_DP..SettingsStore.MAX_CORNER_RADIUS_DP) {
            val radii = shapeRadiiFor(radius)
            assertEquals(radius, radii.medium)
            assertTrue(radii.extraSmall <= radii.small)
            assertTrue(radii.small <= radii.medium)
            assertTrue(radii.medium <= radii.large)
            assertTrue(radii.large <= radii.extraLarge)
        }
        assertEquals(
            ShapeRadii(0, 0, 0, 0, 0),
            shapeRadiiFor(SettingsStore.MIN_CORNER_RADIUS_DP),
        )
    }

    @Test
    fun `a radius outside the allowed range is clamped like the stored value`() {
        assertEquals(shapeRadiiFor(SettingsStore.MAX_CORNER_RADIUS_DP), shapeRadiiFor(999))
        assertEquals(shapeRadiiFor(SettingsStore.MIN_CORNER_RADIUS_DP), shapeRadiiFor(-5))
    }
}
