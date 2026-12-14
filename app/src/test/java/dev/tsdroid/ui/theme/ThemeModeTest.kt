package dev.tsdroid.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Test

class ThemeModeTest {

    @Test
    fun `every mode round-trips through its stored name`() {
        for (mode in ThemeMode.entries) {
            assertEquals(mode, ThemeMode.from(mode.toRaw()))
        }
    }

    @Test
    fun `unknown or missing values follow the system`() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.from(null))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.from(""))
        assertEquals(ThemeMode.SYSTEM, ThemeMode.from("auto"))
    }

    @Test
    fun `stored names are case-insensitive`() {
        assertEquals(ThemeMode.DARK, ThemeMode.from("DARK"))
        assertEquals(ThemeMode.LIGHT, ThemeMode.from("Light"))
    }
}
