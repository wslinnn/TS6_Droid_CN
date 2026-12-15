package dev.tsdroid.service

import dev.tslib.ConnectionState
import kotlinx.coroutines.delay

/** What the service does when the connection reports that it is down. */
internal enum class DropAction {
    /** A connect that never came up: its failure is the caller's to report. */
    NOT_A_DROP,

    /** Retry on the [ReconnectBackoff] schedule. */
    RETRY,

    /** The session is over: reconnecting is switched off, or the service is stopping. */
    CLOSE,
}

/**
 * Decision for one DISCONNECTED report, made only when no retry loop is
 * running — a running loop's own failed attempts report the same state.
 *
 * A session that never came up is not a drop: the connection screen reports
 * that failure itself. Otherwise the setting decides. With reconnecting
 * switched off a drop ends the session, exactly like a manual disconnect.
 */
internal fun dropAction(
    sessionWasUp: Boolean,
    reconnectEnabled: Boolean,
    stopping: Boolean,
): DropAction = when {
    !sessionWasUp -> DropAction.NOT_A_DROP
    stopping || !reconnectEnabled -> DropAction.CLOSE
    else -> DropAction.RETRY
}

/**
 * Whether the session is still going, as the floating window needs to know
 * it: the window stays up for a session that is connected or on its way back
 * — connecting, the native layer's own reconnect after a short drop, or the
 * retry loop of a longer one. It goes only when the session is really over:
 * the service stopping, or a drop nobody retries.
 *
 * @param reconnectActive whether the service's retry loop is running
 */
internal fun isSessionLive(state: Int, reconnectActive: Boolean, stopping: Boolean): Boolean =
    !stopping && (state != ConnectionState.DISCONNECTED || reconnectActive)

/** How the retry loop after a drop ended. */
internal enum class ReconnectOutcome {
    /** An attempt succeeded; the connection is back. */
    RECONNECTED,

    /**
     * Nothing left to retry: the connection came back by other means (a
     * network switch, a manual connect) or the session is being closed.
     */
    ABANDONED,

    /** Every attempt failed. */
    EXHAUSTED,
}

/**
 * Runs the retry loop after a drop: pause, make sure the drop is still ours
 * to fix, attempt — on the [ReconnectBackoff] schedule, until an attempt
 * succeeds or the attempts run out.
 *
 * [pause] is the delay before the 1-based attempt. It is a parameter so tests
 * do not sit out the real schedule.
 *
 * @param canRetry whether to make the next attempt at all; checked after the
 *        pause, because that is when the connection may already be back
 * @param reconnect one attempt; null when the connection is up again
 */
internal suspend fun reconnectUntilUp(
    canRetry: () -> Boolean,
    reconnect: suspend () -> Throwable?,
    pause: suspend (Long) -> Unit = { delay(it) },
    onAttempt: (attempt: Int, failure: Throwable?) -> Unit = { _, _ -> },
): ReconnectOutcome {
    for (attempt in 1..ReconnectBackoff.MAX_ATTEMPTS) {
        pause(ReconnectBackoff.delayBeforeAttempt(attempt))
        if (!canRetry()) return ReconnectOutcome.ABANDONED
        val failure = reconnect()
        onAttempt(attempt, failure)
        if (failure == null) return ReconnectOutcome.RECONNECTED
    }
    return ReconnectOutcome.EXHAUSTED
}

/** What the return to the pre-drop channel does on one look at the new connection. */
internal enum class RejoinStep {
    /** The new connection has not synced its channel list or our own row yet. */
    WAIT,

    /** We landed somewhere else than before the drop: move back. */
    MOVE,

    /** We are already there, or there is nowhere to return to. */
    DONE,
}

/**
 * One look at the new connection: move back to [target] once the channel
 * list and our own row exist, unless we are in [target] already.
 *
 * @param myChannelId the channel our own row is listed in, or null when the
 *        roster does not list us yet
 */
internal fun rejoinStep(
    target: Long?,
    channelsReady: Boolean,
    myChannelId: Long?,
): RejoinStep = when {
    target == null -> RejoinStep.DONE
    !channelsReady || myChannelId == null -> RejoinStep.WAIT
    myChannelId == target -> RejoinStep.DONE
    else -> RejoinStep.MOVE
}

/** How the return to the pre-drop channel ended. */
internal enum class RejoinEnd {
    /** We are in the channel. */
    ARRIVED,

    /** The move was sent; whether it took is not known by the time the wait ran out. */
    MOVED,

    /** The wait ran out before there was anything to move to. */
    NOT_MOVED,

    /** The return was called off: its session is over, or a newer one took over. */
    SUPERSEDED,
}

/**
 * Moves the new connection back to [target] once it has synced, looking at
 * it every [pollMs] for at most [timeoutMs]. The return is a convenience,
 * not a precondition: nothing here waits for it beyond that.
 *
 * The move is sent once — a refusal, a channel that needs its password, has
 * to stay one refusal and not repeat on every poll — and only while
 * [current] holds. It stops holding when the session the return belongs to
 * is over, or when a later drop started a newer return: the channel list
 * these looks read is the live one, so an old return left running would move
 * whatever session is on screen now into the channel of the one before it.
 *
 * @param look one look at the new connection
 * @param move sends the move to [target]
 */
internal suspend fun returnToChannel(
    target: Long?,
    current: () -> Boolean,
    look: () -> RejoinStep,
    move: () -> Unit,
    timeoutMs: Long,
    pollMs: Long,
    now: () -> Long,
    pause: suspend (Long) -> Unit = { delay(it) },
): RejoinEnd {
    if (target == null) return RejoinEnd.NOT_MOVED
    val deadline = now() + timeoutMs
    var moveIssued = false
    // Checked right before every look and move, with no suspension in between
    while (current()) {
        when (look()) {
            RejoinStep.MOVE -> if (!moveIssued) {
                moveIssued = true
                move()
            }
            RejoinStep.DONE -> return RejoinEnd.ARRIVED
            RejoinStep.WAIT -> Unit
        }
        if (now() >= deadline) return if (moveIssued) RejoinEnd.MOVED else RejoinEnd.NOT_MOVED
        pause(pollMs)
    }
    return RejoinEnd.SUPERSEDED
}
