package dev.tsdroid

import android.os.Bundle
import android.os.Build
import android.content.Context
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import dev.tsdroid.data.LanguageCache
import dev.tsdroid.data.SettingsStore
import dev.tsdroid.viewmodel.ConnectionViewModel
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
import android.provider.Settings
import dev.tsdroid.service.TsConnectionService

class MainActivity : ComponentActivity() {
    private val connectionViewModel: ConnectionViewModel by viewModels()
    private val TAG = "MainActivity"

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

    override fun onStart() {
        super.onStart()
    }

    override fun onStop() {
        super.onStop()
        if (isChangingConfigurations) return
        // Read the setting from the ViewModel's cached state — no disk I/O
        // on the main thread while the activity is stopping
        if (!connectionViewModel.enableFloatingWindow.value) {
            Log.d(TAG, "onStop: floating window is disabled in settings")
            return
        }
        Log.d(TAG, "onStop: showing floating window")
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Log.w(TAG, "Overlay permission not granted; skipping floating window")
        } else {
            connectionViewModel.showFloatingWindow()
        }
    }
}
