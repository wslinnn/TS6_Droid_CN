package dev.tsdroid.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.tsdroid.data.SettingsStore
import kotlin.math.roundToInt

private val AppTypography = Typography(
    displayLarge = TextStyle(fontSize = 57.sp, fontWeight = FontWeight.Normal, lineHeight = 64.sp, letterSpacing = (-0.25).sp),
    displayMedium = TextStyle(fontSize = 45.sp, fontWeight = FontWeight.Normal, lineHeight = 52.sp),
    displaySmall = TextStyle(fontSize = 36.sp, fontWeight = FontWeight.Normal, lineHeight = 44.sp),
    headlineLarge = TextStyle(fontSize = 32.sp, fontWeight = FontWeight.Normal, lineHeight = 40.sp),
    headlineMedium = TextStyle(fontSize = 28.sp, fontWeight = FontWeight.Normal, lineHeight = 36.sp),
    headlineSmall = TextStyle(fontSize = 24.sp, fontWeight = FontWeight.Normal, lineHeight = 32.sp),
    titleLarge = TextStyle(fontSize = 22.sp, fontWeight = FontWeight.Medium, lineHeight = 28.sp),
    titleMedium = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium, lineHeight = 24.sp, letterSpacing = 0.15.sp),
    titleSmall = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp, letterSpacing = 0.1.sp),
    bodyLarge = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Normal, lineHeight = 24.sp, letterSpacing = 0.5.sp),
    bodyMedium = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Normal, lineHeight = 20.sp, letterSpacing = 0.25.sp),
    bodySmall = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Normal, lineHeight = 16.sp, letterSpacing = 0.4.sp),
    labelLarge = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium, lineHeight = 20.sp, letterSpacing = 0.1.sp),
    labelMedium = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp, letterSpacing = 0.5.sp),
    labelSmall = TextStyle(fontSize = 11.sp, fontWeight = FontWeight.Medium, lineHeight = 16.sp, letterSpacing = 0.5.sp),
)

private fun Color.hsl(): Triple<Float, Float, Float> {
    val r = red
    val g = green
    val b = blue
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val l = (max + min) / 2f
    val h: Float
    val s: Float
    if (max == min) {
        h = 0f; s = 0f
    } else {
        val d = max - min
        s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
        h = when (max) {
            r -> (g - b) / d + (if (g < b) 6f else 0f)
            g -> (b - r) / d + 2f
            else -> (r - g) / d + 4f
        } / 6f
    }
    return Triple(h * 360f, s, l)
}

private fun hslToColor(h: Float, s: Float, l: Float): Color {
    val c = (1f - kotlin.math.abs(2f * l - 1f)) * s
    val x = c * (1f - kotlin.math.abs((h / 60f) % 2f - 1f))
    val m = l - c / 2f
    val (r, g, b) = when {
        h < 60 -> Triple(c, x, 0f)
        h < 120 -> Triple(x, c, 0f)
        h < 180 -> Triple(0f, c, x)
        h < 240 -> Triple(0f, x, c)
        h < 300 -> Triple(x, 0f, c)
        else -> Triple(c, 0f, x)
    }
    return Color(((r + m) * 255).roundToInt(), ((g + m) * 255).roundToInt(), ((b + m) * 255).roundToInt())
}

fun generateColorScheme(seed: Color, isDark: Boolean): androidx.compose.material3.ColorScheme {
    val (h, s, l) = seed.hsl()
    val primary = seed
    val onPrimary = if (l > 0.5f) Color.Black else Color.White
    val primaryContainer = hslToColor(h, (s * 0.7f).coerceAtMost(1f), if (isDark) 0.3f else 0.85f)
    val onPrimaryContainer = if (isDark) hslToColor(h, 0.6f, 0.9f) else hslToColor(h, 0.8f, 0.15f)

    val secH = (h + 30f) % 360f
    val secondary = hslToColor(secH, (s * 0.6f).coerceAtMost(1f), if (isDark) 0.7f else 0.45f)
    val onSecondary = if (isDark) Color.Black else Color.White
    val secondaryContainer = hslToColor(secH, (s * 0.5f).coerceAtMost(1f), if (isDark) 0.25f else 0.9f)
    val onSecondaryContainer = if (isDark) hslToColor(secH, 0.5f, 0.85f) else hslToColor(secH, 0.7f, 0.15f)

    val terH = (h + 60f) % 360f
    val tertiary = hslToColor(terH, (s * 0.5f).coerceAtMost(1f), if (isDark) 0.7f else 0.5f)
    val onTertiary = if (isDark) Color.Black else Color.White
    val tertiaryContainer = hslToColor(terH, (s * 0.4f).coerceAtMost(1f), if (isDark) 0.25f else 0.9f)
    val onTertiaryContainer = if (isDark) hslToColor(terH, 0.4f, 0.85f) else hslToColor(terH, 0.6f, 0.15f)

    val surface = if (isDark) Color(0xFF1C1B1F) else Color(0xFFFFFBFE)
    val onSurface = if (isDark) Color(0xFFE6E1E5) else Color(0xFF1C1B1F)
    val surfaceVariant = if (isDark) Color(0xFF49454F) else Color(0xFFE7E0EC)
    val onSurfaceVariant = if (isDark) Color(0xFFCAC4D0) else Color(0xFF49454F)

    return if (isDark) {
        darkColorScheme(
            primary = hslToColor(h, (s * 0.8f).coerceAtMost(1f), 0.8f),
            onPrimary = hslToColor(h, 0.6f, 0.2f),
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            secondary = secondary,
            onSecondary = onSecondary,
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = onSecondaryContainer,
            tertiary = tertiary,
            onTertiary = onTertiary,
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = onTertiaryContainer,
            error = Color(0xFFF2B8B5),
            onError = Color(0xFF601410),
            errorContainer = Color(0xFF8C1D18),
            onErrorContainer = Color(0xFFF9DEDC),
            background = surface,
            onBackground = onSurface,
            surface = surface,
            onSurface = onSurface,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = onSurfaceVariant,
            outline = Color(0xFF938F99),
            outlineVariant = Color(0xFF49454F),
            inverseSurface = Color(0xFFE6E1E5),
            inverseOnSurface = Color(0xFF313033),
            inversePrimary = hslToColor(h, (s * 0.8f).coerceAtMost(1f), 0.8f),
            surfaceDim = Color(0xFF141218),
            surfaceBright = Color(0xFF3B383E),
            surfaceContainerLowest = Color(0xFF0F0D13),
            surfaceContainerLow = Color(0xFF1D1B20),
            surfaceContainer = Color(0xFF211F26),
            surfaceContainerHigh = Color(0xFF2B2930),
            surfaceContainerHighest = Color(0xFF36343B),
        )
    } else {
        lightColorScheme(
            primary = hslToColor(h, (s * 0.8f).coerceAtMost(1f), 0.4f),
            onPrimary = Color.White,
            primaryContainer = primaryContainer,
            onPrimaryContainer = onPrimaryContainer,
            secondary = secondary,
            onSecondary = onSecondary,
            secondaryContainer = secondaryContainer,
            onSecondaryContainer = onSecondaryContainer,
            tertiary = tertiary,
            onTertiary = onTertiary,
            tertiaryContainer = tertiaryContainer,
            onTertiaryContainer = onTertiaryContainer,
            error = Color(0xFFB3261E),
            onError = Color(0xFFFFFFFF),
            errorContainer = Color(0xFFF9DEDC),
            onErrorContainer = Color(0xFF410E0B),
            background = surface,
            onBackground = onSurface,
            surface = surface,
            onSurface = onSurface,
            surfaceVariant = surfaceVariant,
            onSurfaceVariant = onSurfaceVariant,
            outline = Color(0xFF79747E),
            outlineVariant = Color(0xFFCAC4D0),
            inverseSurface = Color(0xFF313033),
            inverseOnSurface = Color(0xFFF4EFF4),
            inversePrimary = hslToColor(h, (s * 0.8f).coerceAtMost(1f), 0.8f),
            surfaceDim = Color(0xFFDED8E1),
            surfaceBright = Color(0xFFFFFBFE),
            surfaceContainerLowest = Color(0xFFFFFFFF),
            surfaceContainerLow = Color(0xFFF7F2FA),
            surfaceContainer = Color(0xFFF3EDF7),
            surfaceContainerHigh = Color(0xFFECE6F0),
            surfaceContainerHighest = Color(0xFFE6E0E9),
        )
    }
}

/** The seed the app has always used when neither the wallpaper nor a chosen accent gives one. */
private val DEFAULT_SEED = Color(0xFF6750A4)

/**
 * The accent colors the user can pick in place of the wallpaper's own, as
 * ARGB. Purple is the app's default seed; the others are the four the
 * reference palette offers (blue, teal, rose).
 */
val ACCENT_PRESETS: List<Int> = listOf(
    0xFF6750A4.toInt(),
    0xFF1765DE.toInt(),
    0xFF007466.toInt(),
    0xFFB9365C.toInt(),
)

/**
 * The accent a stored setting stands for, or null when the theme follows the
 * wallpaper's own color. A value that is not one of [ACCENT_PRESETS] is
 * treated the same as "follow the wallpaper", never as a crash.
 */
fun accentColorFor(stored: Int): Color? =
    if (stored == SettingsStore.ACCENT_FROM_WALLPAPER) {
        null
    } else {
        ACCENT_PRESETS.firstOrNull { it == stored }?.let { Color(it) }
    }

/** The corner radii of the five shape sizes, all in dp. */
data class ShapeRadii(
    val extraSmall: Int,
    val small: Int,
    val medium: Int,
    val large: Int,
    val extraLarge: Int,
)

/**
 * The shape sizes for the one medium radius the user picks. The other sizes
 * scale with it from Material's default set (4, 8, 12, 16, 28 dp), so the
 * default radius of 12 dp reproduces Material's shapes exactly.
 */
fun shapeRadiiFor(radiusDp: Int): ShapeRadii {
    val medium = radiusDp.coerceIn(SettingsStore.MIN_CORNER_RADIUS_DP, SettingsStore.MAX_CORNER_RADIUS_DP)
    fun scaled(base: Int): Int = (base * medium / 12.0).roundToInt()
    return ShapeRadii(
        extraSmall = scaled(4),
        small = scaled(8),
        medium = medium,
        large = scaled(16),
        extraLarge = scaled(28),
    )
}

private fun materialShapes(radiusDp: Int): Shapes {
    val radii = shapeRadiiFor(radiusDp)
    return Shapes(
        extraSmall = RoundedCornerShape(radii.extraSmall.dp),
        small = RoundedCornerShape(radii.small.dp),
        medium = RoundedCornerShape(radii.medium.dp),
        large = RoundedCornerShape(radii.large.dp),
        extraLarge = RoundedCornerShape(radii.extraLarge.dp),
    )
}

/** True when the user switched off decoration-only animation in the settings. */
val LocalReducedMotion = staticCompositionLocalOf { false }

/**
 * True when the app's resolved theme is dark.
 *
 * The theme mode setting decides this, and it can differ from the system's
 * dark flag (dark in the app, light on the phone). Components that pick
 * their own colours by dark/light must read this, not `isSystemInDarkTheme()`.
 */
val LocalNightMode = staticCompositionLocalOf { false }

@Composable
fun TsDroidTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    seedColor: Color? = null,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val settings = remember(context) { SettingsStore(context) }
    val mode by settings.themeMode.collectAsState(initial = ThemeMode.SYSTEM)
    val accent by settings.accentColor.collectAsState(initial = SettingsStore.ACCENT_FROM_WALLPAPER)
    val cornerRadiusDp by settings.cornerRadiusDp.collectAsState(initial = SettingsStore.DEFAULT_CORNER_RADIUS_DP)
    val reducedMotion by settings.reducedMotion.collectAsState(initial = false)

    val dark = when (mode) {
        ThemeMode.SYSTEM -> darkTheme
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    // A chosen accent wins over the wallpaper; with none the wallpaper's own
    // color seeds the scheme, and with neither the default purple does
    val seed = accentColorFor(accent) ?: seedColor ?: DEFAULT_SEED
    val colorScheme = remember(seed, dark) { generateColorScheme(seed, dark) }
    val shapes = remember(cornerRadiusDp) { materialShapes(cornerRadiusDp) }

    CompositionLocalProvider(
        LocalReducedMotion provides reducedMotion,
        LocalNightMode provides dark,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            shapes = shapes,
            content = content,
        )
    }
}
