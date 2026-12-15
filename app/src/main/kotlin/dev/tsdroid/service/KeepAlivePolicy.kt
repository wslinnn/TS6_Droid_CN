package dev.tsdroid.service

import android.app.ApplicationExitInfo

/**
 * The numbers behind "the app was killed and came back".
 *
 * Free of Android types on purpose: the decisions — how soon to try again,
 * and whether the previous process really died — are unit tested here, while
 * the platform plumbing lives in [KeepAliveScheduler] and [KeepAliveStats].
 */
object KeepAlivePolicy {

    /** What one wake-up of the watchdog does. */
    enum class Action {
        /** Nothing to restore, or the user switched the feature off. */
        CANCEL,

        /** This process is busy with the session itself: stand back, look again later. */
        REARM,

        /** Start the service to rebuild the session. */
        RESUME,

        /** The session has been tried enough times; it is over. */
        EXHAUSTED,
    }

    /**
     * The decision for one watchdog wake-up.
     *
     * A busy service owns its connection — a retry loop of its own, a
     * connect in flight — and must not have its snapshot expired, or a
     * second session built, under its feet.
     */
    fun decide(enabled: Boolean, hasSnapshot: Boolean, busy: Boolean, attempts: Int): Action = when {
        !enabled || !hasSnapshot -> Action.CANCEL
        busy -> Action.REARM
        attempts >= MAX_RESUME_ATTEMPTS -> Action.EXHAUSTED
        else -> Action.RESUME
    }

    /**
     * Whether the alarm due at [existing] should give way to one due at
     * [requested]. It should only when this brings the wake-up forward, or
     * when the alarm that was armed has already fired: a heartbeat must not
     * push back the short check that follows a swiped-away task.
     */
    fun shouldSchedule(now: Long, existing: Long, requested: Long): Boolean =
        existing <= now || requested < existing

    /**
     * Delay before the next attempt to bring the session back.
     *
     * Doubles from [MIN_RETRY_MS] and stops at [MAX_RETRY_MS]: a phone that
     * is simply offline must not be woken every minute for an hour.
     *
     * @param failedAttempts attempts already spent, as counted by [KeepAliveStats.resumeAttempts]
     */
    fun retryDelayMs(failedAttempts: Int): Long {
        // 1, 2, 4, 8, 16 … minutes, capped. The shift is computed from a
        // clamped value, so a corrupted counter cannot overflow
        val factor = 1L shl failedAttempts.coerceIn(0, 4)
        return (MIN_RETRY_MS * factor).coerceAtMost(MAX_RETRY_MS)
    }

    /**
     * Whether the process that wrote [lastHeartbeatMs] was killed instead of
     * shut down.
     *
     * Deliberately not a "the heartbeat is old" check. The watchdog usually
     * has the service back within a minute, so at the next process start the
     * last heartbeat is recent — and the process that wrote it is gone all
     * the same. What separates a kill from an ending is that a kill is the
     * one thing that leaves no trace after the last heartbeat: a disconnect
     * on purpose stamps a later time (and deletes the snapshot, so this is
     * not even asked), a kill writes nothing more.
     *
     * @param lastHeartbeatMs last heartbeat written by that process, 0 when it never got that far
     * @param cleanShutdownMs when the user last disconnected on purpose, 0 when they never did
     * @param nowMs wall clock, same origin as the other two
     */
    fun wasKilled(lastHeartbeatMs: Long, cleanShutdownMs: Long, nowMs: Long): Boolean {
        // No heartbeat means no session was running; nothing to be killed
        if (lastHeartbeatMs <= 0L) return false
        // A shutdown stamped after that heartbeat explains the silence
        if (cleanShutdownMs >= lastHeartbeatMs) return false
        // A heartbeat from the future means the clock was moved, not that the app was killed
        return lastHeartbeatMs <= nowMs + HEARTBEAT_INTERVAL_MS
    }

    /**
     * Whether the session on disk was alive recently enough to be worth
     * bringing back.
     *
     * [lastHeartbeatMs] is the last time the session was known to be up, not
     * when the snapshot was written: the snapshot is only rewritten when the
     * channel changes, so a long call in one channel has an old file and a
     * fresh heartbeat. A session that was last alive more than
     * [SNAPSHOT_MAX_AGE_MS] ago is one from another day, not a call that was
     * interrupted — restoring it would dial a server the user left long ago.
     */
    fun isFresh(lastHeartbeatMs: Long, nowMs: Long): Boolean =
        lastHeartbeatMs > 0L && nowMs - lastHeartbeatMs <= SNAPSHOT_MAX_AGE_MS

    /**
     * The name of an [ApplicationExitInfo] reason, for the log. Reasons this
     * version does not know are printed as their number.
     */
    fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
        ApplicationExitInfo.REASON_OTHER -> "other"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "package_state_change"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "package_updated"
        else -> reason.toString()
    }

    /** How often a session that is up writes a heartbeat to disk. */
    const val HEARTBEAT_INTERVAL_MS = 60_000L

    /**
     * Delay of the first watchdog alarm after the task card was swiped away.
     *
     * A system's "clear all" kills the process a moment after
     * `onTaskRemoved`, and an alarm that fires while the process is still
     * alive does nothing: the short delay costs nothing when nothing
     * happened, and is the whole recovery when something did.
     */
    const val TASK_REMOVED_DELAY_MS = 30_000L

    /** How old a session on disk may be, measured from its last heartbeat, and still be restored. */
    const val SNAPSHOT_MAX_AGE_MS = 60 * 60_000L

    const val MIN_RETRY_MS = 60_000L
    const val MAX_RETRY_MS = 5 * 60_000L

    /**
     * How many wake-ups may try to bring a session back before giving up.
     * With the cap above this is close to an hour of trying; past that the
     * server is not coming back on its own, and a wake-up every five
     * minutes is just battery drain.
     */
    const val MAX_RESUME_ATTEMPTS = 12

    /** Connect tries in one wake-up, before the session is left to the next alarm. */
    const val ATTEMPTS_PER_WAKE = 2

    /** Gap between the tries of one wake-up. */
    const val ATTEMPT_GAP_MS = 5_000L
}
