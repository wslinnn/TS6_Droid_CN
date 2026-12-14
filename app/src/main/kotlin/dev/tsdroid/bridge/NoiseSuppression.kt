package dev.tsdroid.bridge

/**
 * Noise-suppression strength of the software echo canceller. Higher levels
 * strip more background noise but can dull weak consonants and breath sounds.
 */
enum class NoiseSuppression(val nsLevel: Int) {
    LOW(dev.tslib.EchoCanceller.NS_LOW),
    MODERATE(dev.tslib.EchoCanceller.NS_MODERATE),
    HIGH(dev.tslib.EchoCanceller.NS_HIGH),
    VERY_HIGH(dev.tslib.EchoCanceller.NS_VERY_HIGH);

    fun toRaw(): String = name.lowercase()

    companion object {
        /** What the echo canceller has always run at before the level became a setting. */
        val DEFAULT = HIGH

        fun from(raw: String?): NoiseSuppression =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: DEFAULT
    }
}
