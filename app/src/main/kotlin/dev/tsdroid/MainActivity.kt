package dev.tsdroid

import android.os.Bundle
import android.os.Build
import android.content.Context
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import dev.tsdroid.data.LanguageCache
import dev.tsdroid.data.SettingsStore
import dev.tsdroid.ui.theme.LocalNightMode
import dev.tsdroid.ui.theme.TsDroidTheme
import dev.tsdroid.ui.screen.AppNavigation
import dev.tsdroid.ui.screen.SplashScreen
import dev.tsdroid.ui.component.AnimeWallpaperState
import dev.tsdroid.ui.component.CrashReportOverlay
import dev.tsdroid.ui.component.GlassOverlayHost
import dev.tsdroid.ui.component.LocalGlassOverlayHost
import dev.tsdroid.ui.component.rememberGlassOverlayHostState
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.hazeSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

class MainActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        // Runs before anything else (cold start, rotation, recreate()) and
        // must not pay a DataStore read every time: the tag is cached for the
        // process. The first read is bounded and falls back to the default if
        // DataStore is unavailable or corrupt — throwing from attachBaseContext
        // would kill the start-up.
        val languageTag = LanguageCache.get() ?: runCatching {
            runBlocking(Dispatchers.IO) { SettingsStore(newBase).language.first() }
        }.onFailure {
            Log.w("MainActivity", "Reading the language preference failed; using ${LanguageCache.DEFAULT}", it)
        }.getOrDefault(LanguageCache.DEFAULT).also { LanguageCache.put(it) }
        val locale = java.util.Locale.forLanguageTag(languageTag)
        java.util.Locale.setDefault(locale)
        val config = newBase.resources.configuration
        config.setLocale(locale)
        config.setLocales(android.os.LocaleList(locale))
        val updatedContext = newBase.createConfigurationContext(config)
        super.attachBaseContext(updatedContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Edge-to-edge: on API 30+ adjustResize is a no-op and the system may
        // fall back to panning the whole window when the focused view is
        // covered. Pin NOTHING so the IME is handled purely via insets (the
        // chat input row consumes them). API 29 keeps the manifest
        // adjustResize — window resize is the only IME mechanism below 30.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        }
        setContent {
            var showSplash by remember { mutableStateOf(true) }
            val seedColor = AnimeWallpaperState.dominantColor.value

            TsDroidTheme(seedColor = if (showSplash) null else seedColor) {
                // Applied whenever the resolved theme changes, the first frame included
                val dark = LocalNightMode.current
                DisposableEffect(dark) {
                    applySystemBarAppearance(dark)
                    onDispose { }
                }
                Box(modifier = Modifier.fillMaxSize()) {
                    val overlayHost = rememberGlassOverlayHostState()
                    val hazeState = remember { HazeState() }
                    CompositionLocalProvider(LocalGlassOverlayHost provides overlayHost) {
                        // The screen content is the blur source the dialogs and
                        // sheets draw their frosted panels over
                        Surface(
                            modifier = Modifier
                                .fillMaxSize()
                                .hazeSource(hazeState),
                        ) {
                            if (showSplash) {
                                SplashScreen(onReady = { showSplash = false })
                            } else {
                                AppNavigation()
                            }
                        }
                        // The window's overlay slot: dialogs and sheets declared
                        // anywhere in the tree draw here, above the content
                        GlassOverlayHost(overlayHost, hazeState)
                        CrashReportOverlay()
                    }
                }
            }
        }
    }

    /**
     * Lets the status and navigation bar icons follow the app's theme.
     *
     * The style [enableEdgeToEdge] installs in [onCreate] decides between
     * light and dark icons by the *system's* dark mode, so an app forced dark
     * on a light phone — or the other way round — ends up with icons almost
     * invisible against the content. This is the same edge-to-edge policy
     * again, with only the detection answering with the app instead; it is
     * re-applied on every theme change and, through the composition, after a
     * recreation.
     */
    private fun applySystemBarAppearance(dark: Boolean) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(SCRIM_LIGHT, SCRIM_DARK) { dark },
            navigationBarStyle = SystemBarStyle.auto(SCRIM_LIGHT, SCRIM_DARK) { dark },
        )
    }

    companion object {
        /** The scrims of the library's default system bar styles; they only matter below API 29. */
        private val SCRIM_LIGHT = 0xE6FFFFFF.toInt()
        private val SCRIM_DARK = 0x801B1B1B.toInt()
    }
}
