package dev.tsdroid.bridge

/** The `clientupdate` fields the app changes about itself. */
internal enum class SelfUpdate { INPUT_MUTED, AWAY, NICKNAME }

/** What the caller does with a requested change. */
internal enum class UpdateVerdict {
    /** Send it now; the slot is taken. */
    SEND_NOW,

    /** Keep it: [ClientUpdateGate.takeDue] hands it back when the slot is free. */
    DEFERRED,

    /** Nothing to send, the server already has this state. */
    UNCHANGED,
}

/**
 * Spacing and de-duplication for the `clientupdate` family: mute, away
 * status, nickname.
 *
 * The server counts commands per time window and answers a burst with
 * "flooding" — and then refuses *everything* for a while, chat and channel
 * moves included. So changes about ourselves leave at most one per
 * [minIntervalMs], and when several arrive inside that window only the
 * latest state of a field is worth sending. A state the server already has
 * is not sent at all.
 *
 * After a flood error nothing leaves for [floodRetryDelayMs]; once that is
 * over the last states are sent again, because the server's view of us is
 * unknown by then.
 *
 * Not thread-safe by design: every method is called from the serialized
 * native thread.
 */
internal class ClientUpdateGate(
    private val minIntervalMs: Long = 1_500L,
    private val floodRetryDelayMs: Long = 10_000L,
) {
    private class Slot {
        /** What the server has accepted, or null when that is unknown. */
        var sent: String? = null

        /** What [sent] was before the last send: what the server has again if that send is taken back. */
        var sentBefore: String? = null

        /** The latest state waiting for a free slot. */
        var pending: String? = null

        /** The latest state the user asked for: what goes out again after a flood. */
        var desired: String? = null
    }

    private val slots = SelfUpdate.entries.associateWith { Slot() }
    private var lastSentAtMs: Long? = null
    private var floodedUntilMs: Long? = null

    fun request(kind: SelfUpdate, value: String, nowMs: Long): UpdateVerdict {
        val slot = slots.getValue(kind)
        slot.desired = value
        if (value == slot.sent) {
            // Nothing new to tell the server. A change that was waiting is
            // withdrawn as well: the user is back where the server already is.
            slot.pending = null
            return UpdateVerdict.UNCHANGED
        }
        // Replaces an older waiting state: only the latest is worth a command
        slot.pending = value
        return if (send(kind, value, nowMs)) UpdateVerdict.SEND_NOW else UpdateVerdict.DEFERRED
    }

    /** The server answered "flooding". Whatever it refused is sent again once the lockout is over. */
    fun flooded(nowMs: Long) {
        floodedUntilMs = nowMs + floodRetryDelayMs
        for (slot in slots.values) slot.sent = null
    }

    /**
     * The session is over: the server's view of us is unknown and nothing is
     * owed to it any more. The next session brings its own state up to date;
     * the next change goes out even when it repeats the last one.
     */
    fun forgetServerView() {
        lastSentAtMs = null
        floodedUntilMs = null
        for (slot in slots.values) {
            slot.sent = null
            slot.pending = null
            slot.desired = null
        }
    }

    /**
     * The native layer has just restored our state on a reconnect, so the
     * server has whatever was last asked for — except for a change that was
     * still waiting, which never left and is still owed.
     */
    fun syncedWithServer() {
        lastSentAtMs = null
        floodedUntilMs = null
        for (slot in slots.values) {
            if (slot.pending == null) slot.sent = slot.desired
        }
    }

    /**
     * The next moment something can leave, or null when nothing is waiting.
     *
     * Zero when something is waiting and nothing holds it — no interval to sit
     * out, no flood lockout: it can leave right away. That is the state after
     * [syncedWithServer], and it must not read as "nothing to do", or a
     * change that was held back before a short drop never goes out.
     */
    fun nextDueAtMs(): Long? {
        val waiting = slots.values.any { it.pending != null || (it.sent == null && it.desired != null) }
        if (!waiting) return null
        return listOfNotNull(lastSentAtMs?.plus(minIntervalMs), floodedUntilMs).maxOrNull() ?: 0L
    }

    /** One waiting change whose slot is free now, in field order; null when there is none. */
    fun takeDue(nowMs: Long): Pair<SelfUpdate, String>? {
        if (!slotFree(nowMs)) return null
        for (kind in SelfUpdate.entries) {
            val slot = slots.getValue(kind)
            // After a flood nothing is "sent" anymore, so the last state asked
            // for is what goes out again
            val value = slot.pending ?: slot.desired?.takeIf { slot.sent == null } ?: continue
            if (!send(kind, value, nowMs)) return null
            return kind to value
        }
        return null
    }

    private fun slotFree(nowMs: Long): Boolean {
        if (floodedUntilMs?.let { nowMs < it } == true) return false
        val last = lastSentAtMs ?: return true
        return nowMs - last >= minIntervalMs
    }

    private fun send(kind: SelfUpdate, value: String, nowMs: Long): Boolean {
        if (!slotFree(nowMs)) return false
        val slot = slots.getValue(kind)
        slot.pending = null
        slot.sentBefore = slot.sent
        slot.sent = value
        lastSentAtMs = nowMs
        return true
    }

    /**
     * The change handed out last for [kind] never went out — the connection
     * was not there to carry it. It is owed again, and the slot goes back to
     * saying what the server did accept: a later reconnect must not take
     * the failed value for sent and drop it as "nothing new".
     */
    fun sendFailed(kind: SelfUpdate) {
        val slot = slots.getValue(kind)
        val value = slot.sent ?: return
        slot.pending = value
        slot.sent = slot.sentBefore
    }

    /**
     * The member list shows [shown] for [kind] now that the server has
     * answered. A change handed out that the list does not show was not
     * taken — the native layer has taken it back — so it is no longer what
     * the server has. Left as "sent", the same value would count as nothing
     * new for the rest of the session and never go out again.
     *
     * Nothing goes out again on its own: a value the server has just refused
     * is likely to be refused once more. A newer change still waiting is kept.
     */
    fun observed(kind: SelfUpdate, shown: String) {
        val slot = slots.getValue(kind)
        val sent = slot.sent ?: return
        if (shown == sent) return
        slot.sent = null
        if (slot.pending == null) slot.desired = null
    }
}

/**
 * The away status as one comparable value for [ClientUpdateGate]: the flag
 * and the message travel together. A blank message is no message, and going
 * online drops the message whatever the caller still holds — so "online" is
 * always the same value and never costs a second command.
 */
internal fun encodeAwayValue(away: Boolean, message: String?): String {
    val trimmed = if (away) message?.trim().orEmpty() else ""
    return "${if (away) 1 else 0}$VALUE_SEPARATOR$trimmed"
}

/** The inverse of [encodeAwayValue]; the message is null when there is none. */
internal fun decodeAwayValue(value: String): Pair<Boolean, String?> {
    val separator = value.indexOf(VALUE_SEPARATOR)
    val flag = value.substring(0, separator)
    val message = value.substring(separator + 1)
    return (flag == "1") to message.ifEmpty { null }
}

private const val VALUE_SEPARATOR = '\u0000'
