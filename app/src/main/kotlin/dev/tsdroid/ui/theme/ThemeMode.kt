package dev.tsdroid.ui.theme

/** How the app follows the system's light and dark appearance. */
enum class ThemeMode {
    /** Follow the system setting. */
    SYSTEM,

    /** Always light. */
    LIGHT,

    /** Always dark. */
    DARK;

    fun toRaw(): String = name.lowercase()

    companion object {
        fun from(raw: String?): ThemeMode =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: SYSTEM
    }
}
