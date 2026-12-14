package dev.tsdroid.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.tsdroid.bridge.MicMode
import dev.tsdroid.bridge.NoiseSuppression
import dev.tsdroid.bridge.VadGate
import dev.tsdroid.ui.theme.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.settingsDataStore by preferencesDataStore(name = "settings")

private val KEY_AUDIO_GAIN = floatPreferencesKey("audio_gain")
private val KEY_MIC_GAIN = floatPreferencesKey("mic_gain")
private val KEY_SHOW_LINK_THUMBNAILS = booleanPreferencesKey("show_link_thumbnails")
private val KEY_AUTO_LOAD_IMAGES = booleanPreferencesKey("auto_load_images")
private val KEY_LANGUAGE = stringPreferencesKey("language")
private val KEY_ENABLE_FLOATING_WINDOW = booleanPreferencesKey("enable_floating_window")
private val KEY_ANIME_BACKGROUND = booleanPreferencesKey("anime_background")
// Legacy key: kept only to migrate pre-2.3 installs to KEY_MIC_MODE
private val KEY_PTT_MODE = booleanPreferencesKey("ptt_mode")
private val KEY_MIC_MODE = stringPreferencesKey("mic_mode")
private val KEY_VAD_THRESHOLD_DB = floatPreferencesKey("vad_threshold_db")
private val KEY_DEFAULT_NICKNAME = stringPreferencesKey("default_nickname")
private val KEY_KEEP_ALIVE = booleanPreferencesKey("keep_alive")
private val KEY_NOISE_SUPPRESSION = stringPreferencesKey("noise_suppression")
private val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
private val KEY_THEME_ACCENT = intPreferencesKey("theme_accent")
private val KEY_THEME_RADIUS = intPreferencesKey("theme_radius")
private val KEY_REDUCED_MOTION = booleanPreferencesKey("reduced_motion")

class SettingsStore(private val context: Context) {

    /** Seeds the connection nickname field (e.g. from an imported identity). */
    val defaultNickname: Flow<String> = context.settingsDataStore.data
        .map { it[KEY_DEFAULT_NICKNAME] ?: "" }

    suspend fun setDefaultNickname(nickname: String) {
        context.settingsDataStore.edit { it[KEY_DEFAULT_NICKNAME] = nickname }
    }

    val audioGain: Flow<Float> = context.settingsDataStore.data
        .map { it[KEY_AUDIO_GAIN] ?: 1.0f }

    /** Manual mic gain multiplier: 0 = mic off, 4 = +12 dB boost. */
    val micGain: Flow<Float> = context.settingsDataStore.data
        .map { it[KEY_MIC_GAIN] ?: 1.0f }

    val showLinkThumbnails: Flow<Boolean> = context.settingsDataStore.data
        .map { it[KEY_SHOW_LINK_THUMBNAILS] ?: false }

    // Default off: auto-fetching remote images from chat links leaks the
    // user's IP to arbitrary servers; users can opt in
    val autoLoadImages: Flow<Boolean> = context.settingsDataStore.data
        .map { it[KEY_AUTO_LOAD_IMAGES] ?: false }

    val language: Flow<String> = context.settingsDataStore.data
        .map { it[KEY_LANGUAGE] ?: "zh" }

    val enableFloatingWindow: Flow<Boolean> = context.settingsDataStore.data
        .map { it[KEY_ENABLE_FLOATING_WINDOW] ?: true }

    // Default off: full-screen wallpapers hurt text readability on every screen
    val animeBackground: Flow<Boolean> = context.settingsDataStore.data
        .map { it[KEY_ANIME_BACKGROUND] ?: false }

    suspend fun setAudioGain(gain: Float) {
        context.settingsDataStore.edit { it[KEY_AUDIO_GAIN] = gain }
    }

    suspend fun setMicGain(gain: Float) {
        context.settingsDataStore.edit { it[KEY_MIC_GAIN] = gain }
    }

    suspend fun setShowLinkThumbnails(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_SHOW_LINK_THUMBNAILS] = enabled }
    }

    suspend fun setAutoLoadImages(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_AUTO_LOAD_IMAGES] = enabled }
    }

    suspend fun setLanguage(language: String) {
        context.settingsDataStore.edit { it[KEY_LANGUAGE] = language }
        // The Activity is recreated right after this; attachBaseContext reads
        // the cache instead of DataStore, so it has to see the new tag
        LanguageCache.put(language)
    }

    suspend fun setEnableFloatingWindow(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_ENABLE_FLOATING_WINDOW] = enabled }
    }

    suspend fun setAnimeBackground(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_ANIME_BACKGROUND] = enabled }
    }

    /**
     * Microphone mode. Migrates the legacy boolean: true was push-to-talk;
     * false was an ungated open microphone (the old UI mislabeled it
     * "voice activation", but mapping it to VAD would silence users after
     * upgrade, so it maps to OPEN to keep behavior unchanged).
     */
    val micMode: Flow<MicMode> = context.settingsDataStore.data
        .map { prefs ->
            prefs[KEY_MIC_MODE]?.let { MicMode.from(it) }
                ?: if (prefs[KEY_PTT_MODE] ?: true) MicMode.PTT else MicMode.OPEN
        }

    suspend fun setMicMode(mode: MicMode) {
        context.settingsDataStore.edit { it[KEY_MIC_MODE] = mode.toRaw() }
    }

    /** VAD activation threshold in dBFS. */
    val vadThresholdDb: Flow<Float> = context.settingsDataStore.data
        .map { it[KEY_VAD_THRESHOLD_DB] ?: VadGate.DEFAULT_THRESHOLD_DB }

    suspend fun setVadThresholdDb(db: Float) {
        context.settingsDataStore.edit { it[KEY_VAD_THRESHOLD_DB] = db }
    }

    // Default on: this is a voice client, and a call that ends because the
    // system reclaimed the process is the worse surprise
    val keepAlive: Flow<Boolean> = context.settingsDataStore.data
        .map { it[KEY_KEEP_ALIVE] ?: true }

    suspend fun setKeepAlive(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_KEEP_ALIVE] = enabled }
    }

    /** Noise-suppression strength of the software echo canceller. */
    val noiseSuppression: Flow<NoiseSuppression> = context.settingsDataStore.data
        .map { NoiseSuppression.from(it[KEY_NOISE_SUPPRESSION]) }

    suspend fun setNoiseSuppression(level: NoiseSuppression) {
        context.settingsDataStore.edit { it[KEY_NOISE_SUPPRESSION] = level.toRaw() }
    }

    val themeMode: Flow<ThemeMode> = context.settingsDataStore.data
        .map { ThemeMode.from(it[KEY_THEME_MODE]) }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.settingsDataStore.edit { it[KEY_THEME_MODE] = mode.toRaw() }
    }

    /**
     * Accent color as ARGB. [ACCENT_FROM_WALLPAPER] means the theme takes its
     * color from the wallpaper instead, which is the default.
     */
    val accentColor: Flow<Int> = context.settingsDataStore.data
        .map { it[KEY_THEME_ACCENT] ?: ACCENT_FROM_WALLPAPER }

    suspend fun setAccentColor(argb: Int) {
        context.settingsDataStore.edit { it[KEY_THEME_ACCENT] = argb }
    }

    /**
     * Corner radius of the theme's medium shape, in dp; the other shapes scale
     * with it. Values outside the allowed range read as the nearest bound.
     */
    val cornerRadiusDp: Flow<Int> = context.settingsDataStore.data
        .map { (it[KEY_THEME_RADIUS] ?: DEFAULT_CORNER_RADIUS_DP).coerceIn(MIN_CORNER_RADIUS_DP, MAX_CORNER_RADIUS_DP) }

    suspend fun setCornerRadiusDp(dp: Int) {
        context.settingsDataStore.edit { it[KEY_THEME_RADIUS] = dp.coerceIn(MIN_CORNER_RADIUS_DP, MAX_CORNER_RADIUS_DP) }
    }

    /** Drops animations that are decoration only; navigation and state changes stay. */
    val reducedMotion: Flow<Boolean> = context.settingsDataStore.data
        .map { it[KEY_REDUCED_MOTION] ?: false }

    suspend fun setReducedMotion(enabled: Boolean) {
        context.settingsDataStore.edit { it[KEY_REDUCED_MOTION] = enabled }
    }

    companion object {
        /** Sentinel for "take the accent from the wallpaper"; not a usable color. */
        const val ACCENT_FROM_WALLPAPER = 0

        /** Material 3's default medium radius, so the default look is unchanged. */
        const val DEFAULT_CORNER_RADIUS_DP = 12
        const val MIN_CORNER_RADIUS_DP = 0
        const val MAX_CORNER_RADIUS_DP = 24
    }
}
