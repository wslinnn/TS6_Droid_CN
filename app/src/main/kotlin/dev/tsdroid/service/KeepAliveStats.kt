package dev.tsdroid.service

import android.content.Context
import android.content.SharedPreferences
import dev.tsdroid.data.AppLog

/** The numbers the stats keep between one process and the next. Behind an interface so the bookkeeping can be unit tested. */
internal interface KeepAliveMemory {
    fun getLong(key: String): Long
    fun getInt(key: String): Int
    fun putLong(key: String, value: Long)
    fun putInt(key: String, value: Int)
}

private class PreferenceMemory(private val prefs: SharedPreferences) : KeepAliveMemory {
    override fun getLong(key: String) = prefs.getLong(key, 0L)
    override fun getInt(key: String) = prefs.getInt(key, 0)
    override fun putLong(key: String, value: Long) = prefs.edit().putLong(key, value).apply()
    override fun putInt(key: String, value: Int) = prefs.edit().putInt(key, value).apply()
}

/**
 * What the keep-alive remembers across processes: how much trying is left
 * for the session on disk, and what became of the sessions that were
 * interrupted.
 *
 * The retry budget lives here rather than in the snapshot because the
 * snapshot is written by the session and this is written by whoever tries to
 * bring it back — usually a process that has no session at all.
 */
class KeepAliveStats internal constructor(
    private val memory: KeepAliveMemory,
    private val onLog: (message: String) -> Unit = {},
    private val onWarning: (message: String) -> Unit = {},
) {

    /**
     * Notes what became of the process that was here before, once per process.
     *
     * @param snapshotExists whether a session was supposed to be running when this process started
     * @return whether that process was killed with the session live
     */
    fun beginProcess(snapshotExists: Boolean, now: Long = System.currentTimeMillis()): Boolean {
        val lastHeartbeat = memory.getLong(KEY_LAST_HEARTBEAT)
        val countedHeartbeat = memory.getLong(KEY_COUNTED_HEARTBEAT)
        val killed = snapshotExists &&
            KeepAlivePolicy.wasKilled(lastHeartbeat, memory.getLong(KEY_CLEAN_SHUTDOWN), now)
        if (killed && lastHeartbeat != countedHeartbeat) {
            // One count per heartbeat. A process that fails to reconnect and
            // dies again leaves the same last heartbeat behind, and that is
            // the same kill, not a new one
            val kills = uncleanKills + 1
            memory.putInt(KEY_UNCLEAN_KILLS, kills)
            memory.putLong(KEY_COUNTED_HEARTBEAT, lastHeartbeat)
            onWarning("Previous process was killed with a session live (kills=$kills, lastHeartbeat=$lastHeartbeat)")
        }
        return killed
    }

    /** A session that is up just proved it; this is what a later silence is measured against. */
    fun recordHeartbeat(now: Long = System.currentTimeMillis()) {
        memory.putLong(KEY_LAST_HEARTBEAT, now)
    }

    /** When the session on disk was last known to be up, 0 when it never got that far. */
    val lastHeartbeatAt: Long get() = memory.getLong(KEY_LAST_HEARTBEAT)

    /** The user ended the session on purpose: the silence that follows is not a kill. */
    fun recordCleanShutdown(now: Long = System.currentTimeMillis()) {
        memory.putLong(KEY_CLEAN_SHUTDOWN, now)
        memory.putLong(KEY_LAST_HEARTBEAT, 0L)
        memory.putLong(KEY_COUNTED_HEARTBEAT, 0L)
        memory.putInt(KEY_RESUME_ATTEMPTS, 0)
    }

    /** The session the system interrupted has been rebuilt: the next one starts with a full budget. */
    fun recordResurrection(now: Long = System.currentTimeMillis()) {
        val recoveries = autoRecoveries + 1
        memory.putInt(KEY_AUTO_RECOVERIES, recoveries)
        memory.putInt(KEY_RESUME_ATTEMPTS, 0)
        onLog("Session restored by the keep-alive (recoveries=$recoveries)")
    }

    /** One wake-up is being spent on bringing the session back. */
    fun recordResumeAttempt() {
        val attempt = (resumeAttempts() + 1).coerceAtMost(KeepAlivePolicy.MAX_RESUME_ATTEMPTS)
        memory.putInt(KEY_RESUME_ATTEMPTS, attempt)
        onLog("Session recovery round $attempt")
    }

    /** Wake-ups spent on the session on disk since it last stood up. */
    fun resumeAttempts(): Int = memory.getInt(KEY_RESUME_ATTEMPTS).coerceIn(0, KeepAlivePolicy.MAX_RESUME_ATTEMPTS)

    /** The session is standing on its own again: the next interruption starts over. */
    fun resetResumeAttempts() {
        memory.putInt(KEY_RESUME_ATTEMPTS, 0)
    }

    /** Sessions so far that ended because the process was killed under them. */
    val uncleanKills: Int get() = memory.getInt(KEY_UNCLEAN_KILLS)

    /** Sessions so far that the keep-alive brought back after such an end. */
    val autoRecoveries: Int get() = memory.getInt(KEY_AUTO_RECOVERIES)

    companion object {
        private const val TAG = "KeepAliveStats"
        const val FILE_NAME = "keep_alive"

        fun open(context: Context) = KeepAliveStats(
            PreferenceMemory(context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)),
            onLog = { AppLog.i(TAG, it) },
            onWarning = { AppLog.w(TAG, it) },
        )

        private const val KEY_LAST_HEARTBEAT = "last_heartbeat_at"
        private const val KEY_COUNTED_HEARTBEAT = "counted_heartbeat_at"
        private const val KEY_CLEAN_SHUTDOWN = "clean_shutdown_at"
        private const val KEY_UNCLEAN_KILLS = "unclean_kills"
        private const val KEY_AUTO_RECOVERIES = "auto_recoveries"
        private const val KEY_RESUME_ATTEMPTS = "resume_attempts"
    }
}
