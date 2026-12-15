package dev.tsdroid.bridge

/** What the microphone is doing, as far as the rest of the app can see. */
enum class CaptureState {
    /** No session needs the microphone. */
    IDLE,

    /** Start was requested; the capture thread has not begun reading yet. */
    STARTING,

    /** Reading the microphone. */
    RUNNING,

    /** The recorder died mid-session and is being replaced. */
    RECOVERING,

    /** The microphone is wanted but cannot be read; see [CaptureStatus.reason]. */
    UNAVAILABLE,
}

/** Why capture is unavailable. */
enum class CaptureUnavailableReason {
    /** The app holds no record-audio permission. */
    PERMISSION_MISSING,

    /** The recorder could not be created, or rebuilding it kept failing. */
    DEVICE_FAILED,

    /**
     * The system itself silences the microphone — a privacy switch, or another
     * app that holds it. The app cannot change that; the user can.
     */
    SILENCED_BY_SYSTEM,
}

/**
 * Capture state plus, when unavailable, the reason: what a "microphone
 * unavailable" banner needs to pick its wording.
 */
data class CaptureStatus(
    val state: CaptureState,
    val reason: CaptureUnavailableReason? = null,
) {
    companion object {
        val IDLE = CaptureStatus(CaptureState.IDLE)
    }
}

/** What happens to a capture session. */
internal enum class CaptureEvent {
    /** [AudioBridge.startCapture] was called. */
    START_REQUESTED,

    /** The record-audio permission is missing. */
    PERMISSION_MISSING,

    /** The capture thread is up and reading. */
    STARTED,

    /** The capture loop is replacing its recorder. */
    REBUILD_REQUESTED,

    /** The replacement recorder is reading. */
    RECOVERED,

    /** No recorder could be created, at start or when rebuilding; the capture loop ends. */
    DEVICE_FAILED,

    /** [AudioBridge.stopCapture] was called, or the capture loop ended. */
    STOP_REQUESTED,

    /** The system started silencing our recording. */
    SILENCED_BY_SYSTEM,

    /** The system stopped silencing our recording. */
    SILENCE_LIFTED,
}

/**
 * The capture state machine. Pure: the bridge feeds it events and publishes
 * whatever comes back.
 *
 * A start request always wins — whatever went wrong before, a new start is a
 * new attempt, so the state goes back to [CaptureState.STARTING]. Progress of
 * a session that is already over (a late event from a replaced capture loop)
 * is dropped rather than resurrecting a stopped session. Progress of a
 * session the system is silencing leaves that reason alone: the recorder
 * reading or being replaced says nothing about the silence, which only the
 * system can lift, and only [CaptureEvent.SILENCE_LIFTED] does. The lift
 * itself is no rebuild — a brief silence is not worth one — so it goes back
 * to running; a rebuild that does follow announces itself.
 */
internal fun nextCaptureStatus(current: CaptureStatus, event: CaptureEvent): CaptureStatus {
    fun unavailable(reason: CaptureUnavailableReason) = CaptureStatus(CaptureState.UNAVAILABLE, reason)
    return when (event) {
        CaptureEvent.START_REQUESTED -> CaptureStatus(CaptureState.STARTING)
        CaptureEvent.PERMISSION_MISSING -> unavailable(CaptureUnavailableReason.PERMISSION_MISSING)
        CaptureEvent.DEVICE_FAILED -> unavailable(CaptureUnavailableReason.DEVICE_FAILED)
        CaptureEvent.STOP_REQUESTED -> CaptureStatus.IDLE
        CaptureEvent.SILENCED_BY_SYSTEM -> unavailable(CaptureUnavailableReason.SILENCED_BY_SYSTEM)
        CaptureEvent.SILENCE_LIFTED ->
            if (current.reason == CaptureUnavailableReason.SILENCED_BY_SYSTEM) {
                CaptureStatus(CaptureState.RUNNING)
            } else {
                current
            }
        CaptureEvent.STARTED, CaptureEvent.REBUILD_REQUESTED, CaptureEvent.RECOVERED ->
            when {
                current.state == CaptureState.IDLE ||
                    current.reason == CaptureUnavailableReason.SILENCED_BY_SYSTEM -> current
                CaptureEvent.REBUILD_REQUESTED == event -> CaptureStatus(CaptureState.RECOVERING)
                else -> CaptureStatus(CaptureState.RUNNING)
            }
    }
}

/** What one silence report from the system means for the running recorder. */
internal data class SilenceChange(
    /** The new state: true while the system is silencing our recording. */
    val silenced: Boolean,
    /** On release: the silence lasted long enough that the recorder should be replaced. */
    val rebuild: Boolean,
)

/**
 * The state change for one recording-configuration report, or null when
 * nothing changed.
 *
 * A silence that lasted at least [minSilenceForRebuildMs] asks for a fresh
 * recorder on release — some ROMs never revive a recorder that was silenced —
 * while a brief report right at start (which several ROMs emit) is not worth
 * a rebuild.
 */
internal fun silenceChange(
    wasSilenced: Boolean,
    isSilenced: Boolean,
    silencedForMs: Long,
    minSilenceForRebuildMs: Long,
): SilenceChange? = when {
    wasSilenced == isSilenced -> null
    isSilenced -> SilenceChange(silenced = true, rebuild = false)
    else -> SilenceChange(silenced = false, rebuild = silencedForMs >= minSilenceForRebuildMs)
}

/** What the microphone watchdog does on one of its rounds. */
internal enum class WatchdogStep {
    NOTHING,

    /** Capture is not running while the session needs it. */
    RESTART_NOT_RUNNING,

    /** Capture is running but has made no progress for longer than the stall threshold. */
    RESTART_STALLED,
}

/**
 * The watchdog's decision for one round while a session is up.
 *
 * A recorder the system is silencing makes no progress by design, and a
 * restart would only put a silenced recorder in its place — while wiping the
 * "silenced by the system" warning off the screen. That one is the user's to
 * lift; the watchdog leaves it alone.
 */
internal fun watchdogStep(
    capturing: Boolean,
    idleForMs: Long,
    silencedBySystem: Boolean,
    stallThresholdMs: Long,
): WatchdogStep = when {
    !capturing -> WatchdogStep.RESTART_NOT_RUNNING
    silencedBySystem -> WatchdogStep.NOTHING
    idleForMs > stallThresholdMs -> WatchdogStep.RESTART_STALLED
    else -> WatchdogStep.NOTHING
}
