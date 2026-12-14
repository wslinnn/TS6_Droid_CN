package dev.tsdroid.bridge

/**
 * Asks for a channel password only when the server insists on one.
 *
 * A move is sent without a password first. Most of the time that is all it
 * takes: the channel has none, or the account is allowed to ignore it. Only
 * when the server answers that move with "invalid channel password" does the
 * channel count as wanting one.
 *
 * The answer is matched to the move by time, not by request id — the native
 * layer reports command errors without a return code. So only the latest
 * move counts, and only inside [windowMs]; a later answer is treated as
 * unrelated.
 *
 * Not thread-safe by design: every method is called from the serialized
 * native thread.
 */
internal class ChannelPasswordGate(
    private val windowMs: Long = 5_000L,
) {
    private var attemptedChannelId = 0L
    private var attemptedAtMs: Long? = null

    /** A move into [channelId] has left, with or without a password. */
    fun moveAttempted(channelId: Long, atMs: Long) {
        attemptedChannelId = channelId
        attemptedAtMs = atMs
    }

    /**
     * A command error came back. Returns the channel to ask the password for,
     * or null when the error is not about our move.
     */
    fun commandError(errorId: Int, atMs: Long): Long? {
        if (errorId != CHANNEL_INVALID_PASSWORD) return null
        val sentAt = attemptedAtMs ?: return null
        attemptedAtMs = null
        return attemptedChannelId.takeIf { atMs - sentAt <= windowMs }
    }

    /** The move is over, whatever its outcome: a later error is not about it. */
    fun moveFinished() {
        attemptedAtMs = null
    }

    companion object {
        /** TeamSpeak error id: the channel exists, but the password was missing or wrong. */
        const val CHANNEL_INVALID_PASSWORD = 781
    }
}
