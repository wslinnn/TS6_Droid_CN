package dev.tsdroid.service

import android.util.Log
import dev.tsdroid.data.ChatHistory
import dev.tsdroid.data.MessageStore
import dev.tsdroid.data.Ts3FileLink
import dev.tsdroid.viewmodel.ChatMessage
import dev.tsdroid.viewmodel.FileAttachment
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The chat of one session: what was said in the channel and in each private
 * conversation, and what has not been read yet.
 *
 * It lives with the session rather than with the call screen, so it keeps
 * recording — and persisting — while no screen is alive to show it: after
 * the user left the call screen, through a reconnect handled without UI. A
 * screen only mirrors the flows and reports what the user is looking at,
 * which is what decides whether an arriving message counts as unread.
 *
 * Own messages are recorded when they are sent and confirmed by the server's
 * echo. A command error takes the last unconfirmed one out again, so failures
 * of unrelated commands (a channel move, say) cannot delete a message the
 * server already accepted.
 *
 * Not thread-safe by design: every method is called from the main thread.
 */
class ChatJournal(
    private val scope: CoroutineScope,
    private val history: ChatHistory,
    /** Our client id on the current connection, to recognise our own echo. */
    private val selfId: () -> Int?,
    /** The conversation a private message from this client id belongs to. */
    private val conversationKey: (clientId: Int) -> String,
    /**
     * The uid of the client with this id on the current connection, or null
     * while the roster does not list them: what moves a legacy,
     * client-id-keyed conversation over to the person
     * (see [rekeyLegacyConversations]).
     */
    private val uidForClientId: (clientId: Int) -> String? = { null },
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val saveDelayMs: Long = SAVE_DELAY_MS,
    /** Receives the journal's diagnostics; [Log] priorities. */
    private val onLog: (priority: Int, message: String) -> Unit = { _, _ -> },
) {

    /** One of our messages the server has not echoed yet. */
    private class PendingEcho(
        /** Null for the channel, otherwise the conversation key. */
        val convKey: String?,
        val text: String,
        val at: Long,
        /** The exact instance in the history, so the rollback removes that bubble and not a look-alike. */
        val message: ChatMessage,
    ) {
        var confirmed = false
    }

    /** What the call screen shows; decides what counts as unread. */
    private class View(val open: Boolean, val tab: Int, val pmKey: String?) {
        val showsChannel: Boolean get() = open && tab == 0

        fun showsConversation(key: String): Boolean = open && tab == 1 && pmKey == key
    }

    private val _channelMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val channelMessages: StateFlow<List<ChatMessage>> = _channelMessages.asStateFlow()

    private val _privateMessages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val privateMessages: StateFlow<Map<String, List<ChatMessage>>> = _privateMessages.asStateFlow()

    private val _unreadChannel = MutableStateFlow(0)
    val unreadChannel: StateFlow<Int> = _unreadChannel.asStateFlow()

    private val _unreadPrivate = MutableStateFlow<Map<String, Int>>(emptyMap())
    val unreadPrivate: StateFlow<Map<String, Int>> = _unreadPrivate.asStateFlow()

    /** The server this journal belongs to, or null before the first [open]. */
    var serverAddress: String? = null
        private set

    private val pendingOwnEchoes = ArrayDeque<PendingEcho>()
    private var view = View(open = false, tab = 0, pmKey = null)
    private var saveJob: Job? = null

    /**
     * Starts the journal for [address]. The stored history is read off the
     * main thread, behind whatever was still on its way to the file; whatever
     * arrives in the meantime is kept on top of it.
     *
     * Opening the same server again — a reconnect — keeps the journal as it
     * is: it is ahead of the file anyway. Another server starts over from
     * what was stored for it.
     */
    fun open(address: String) {
        if (serverAddress == address) return
        // A journal left without a goodbye still owes its last messages
        saveNow()
        serverAddress = address
        saveJob?.cancel()
        pendingOwnEchoes.clear()
        view = View(open = false, tab = 0, pmKey = null)
        _channelMessages.value = emptyList()
        _privateMessages.value = emptyMap()
        _unreadChannel.value = 0
        _unreadPrivate.value = emptyMap()
        scope.launch {
            val stored = withContext(io) { history.load(address) }
            // The session may have moved on to another server while we read
            if (serverAddress != address) return@launch
            applyStored(stored)
        }
    }

    /**
     * The session is over: everything is written out and the session's own
     * bookkeeping — messages still waiting for their echo, what the screen
     * was showing — is dropped. The next [open] starts from the file, so a
     * late command error of a new session cannot take a message of the old
     * one back.
     */
    fun close() {
        saveNow()
        serverAddress = null
        saveJob?.cancel()
        pendingOwnEchoes.clear()
        view = View(open = false, tab = 0, pmKey = null)
    }

    private fun applyStored(stored: MessageStore.StoredMessages) {
        // Saved messages that carry a file link but no attachment predate
        // the attachment parser: re-read them
        _channelMessages.value = stored.channelMessages.map(::migrateMessage) + _channelMessages.value
        val conversations = _privateMessages.value.toMutableMap()
        for ((key, messages) in stored.privateMessages) {
            conversations[key] = messages.map(::migrateMessage) + (conversations[key] ?: emptyList())
        }
        _privateMessages.value = conversations
        _unreadChannel.value = stored.unreadChannel + _unreadChannel.value
        val unread = _unreadPrivate.value.toMutableMap()
        for ((key, count) in stored.unreadPrivate) {
            unread[key] = (unread[key] ?: 0) + count
        }
        _unreadPrivate.value = unread
        // The roster may already know who the stored legacy conversations are with
        rekeyLegacyConversations()
    }

    /**
     * One incoming `text_message`. Ours are not recorded here — they were
     * when they were sent; the echo only confirms them. Server notices (flood
     * protection and the like) arrive as text without a real sender and are
     * dropped.
     */
    fun onTextMessage(target: String?, sender: String?, senderId: Int?, text: String?) {
        if (serverAddress == null) return
        if (target == null || sender == null || text == null) {
            onLog(Log.WARN, "Invalid text_message: missing required fields")
            return
        }
        val myId = selfId()
        // Only filtered where the server's own notices appear: a regular
        // message that merely mentions these words must go through
        if ((senderId == null || senderId == myId) && text.isServerNotice()) {
            onLog(Log.INFO, "Skipping system abuse protection message: $text")
            return
        }
        val shown = if (text.length > 200) text.take(200) + "..." else text
        onLog(Log.DEBUG, "Text message: target=$target sender=$sender text=$shown")

        if (myId != null && senderId == myId) {
            confirmOwnMessage(text)
            return
        }

        val attachment = parseAttachment(text)
        val displayText = attachment?.fileName ?: text.replace("\u0000", "").trim()
        when (target) {
            "channel" -> recordIncoming(
                ChatMessage(sender = sender, text = displayText, fileAttachment = attachment),
            )
            "private" -> {
                val id = senderId ?: run {
                    onLog(Log.WARN, "Private message without sender ID")
                    return
                }
                recordIncomingPrivate(
                    conversationKey(id),
                    ChatMessage(sender = sender, text = displayText, isPrivate = true, senderId = id, fileAttachment = attachment),
                )
            }
            else -> onLog(Log.WARN, "Unknown message target: $target")
        }
    }

    /** A message we sent: shown at once and taken back if the server rejects it. */
    fun recordOwn(text: String, message: ChatMessage, convKey: String? = null) {
        record(message, convKey)
        pendingOwnEchoes.addLast(PendingEcho(convKey, text, System.currentTimeMillis(), message))
    }

    /** Puts a message into the history as is — a file we shared, which the server does not echo back as text. */
    fun record(message: ChatMessage, convKey: String? = null) {
        if (convKey == null) {
            _channelMessages.value = _channelMessages.value + message
        } else {
            val conversations = _privateMessages.value.toMutableMap()
            conversations[convKey] = (conversations[convKey] ?: emptyList()) + message
            _privateMessages.value = conversations
        }
        scheduleSave()
    }

    private fun recordIncoming(message: ChatMessage) {
        record(message)
        // Unread unless the channel tab is the one being looked at
        if (!view.showsChannel) _unreadChannel.value = _unreadChannel.value + 1
    }

    private fun recordIncomingPrivate(convKey: String, message: ChatMessage) {
        record(message, convKey)
        // Unread unless this very conversation is the one being looked at
        if (!view.showsConversation(convKey)) {
            val unread = _unreadPrivate.value.toMutableMap()
            unread[convKey] = (unread[convKey] ?: 0) + 1
            _unreadPrivate.value = unread
        }
    }

    private fun confirmOwnMessage(text: String) {
        val idx = pendingOwnEchoes.indexOfFirst { !it.confirmed && it.text == text }
        if (idx >= 0) pendingOwnEchoes[idx].confirmed = true
    }

    /**
     * A command of ours was refused: the last own message the server has not
     * confirmed comes out of the history again. Unconfirmed echoes older
     * than a few seconds are left alone — by then the error is about
     * something else.
     */
    fun rollbackUnconfirmedOwn() {
        val now = System.currentTimeMillis()
        while (pendingOwnEchoes.isNotEmpty() && now - pendingOwnEchoes.first().at > PENDING_ECHO_WINDOW_MS) {
            pendingOwnEchoes.removeFirst()
        }
        val idx = pendingOwnEchoes.indexOfFirst { !it.confirmed }
        if (idx < 0) return
        val pending = pendingOwnEchoes.removeAt(idx)
        val removed = if (pending.convKey == null) {
            val messages = _channelMessages.value.toMutableList()
            if (messages.remove(pending.message)) {
                _channelMessages.value = messages
                true
            } else {
                false
            }
        } else {
            val existing = _privateMessages.value[pending.convKey] ?: return
            val messages = existing.toMutableList()
            if (messages.remove(pending.message)) {
                _privateMessages.value = _privateMessages.value.toMutableMap().apply { put(pending.convKey, messages) }
                true
            } else {
                false
            }
        }
        // Persist the rollback: without this the bubble came back after a
        // restart (the message was already written by the deferred save)
        if (removed) scheduleSave()
    }

    /**
     * Reports what the call screen shows. Whatever becomes visible counts as
     * read from now on, and its unread count is cleared.
     */
    fun setView(open: Boolean, tab: Int, pmKey: String? = null) {
        view = View(open, tab, pmKey)
        if (!open) return
        if (tab == 0) {
            markChannelRead()
        } else if (tab == 1 && pmKey != null) {
            markPrivateRead(pmKey)
        }
    }

    fun markChannelRead() {
        if (_unreadChannel.value != 0) {
            _unreadChannel.value = 0
            scheduleSave()
        }
    }

    fun markPrivateRead(convKey: String) {
        val unread = _unreadPrivate.value.toMutableMap()
        if (unread.remove(convKey) != null) {
            _unreadPrivate.value = unread
            scheduleSave()
        }
    }

    /**
     * Moves conversations keyed by a session client id over to the peer's
     * uid, for every client id the roster can name: a client id only means
     * the same person for the one connection it was given on.
     *
     * Runs when the stored history arrives and on every roster change, so a
     * quiet server — where nobody joins or leaves for hours — merges its old
     * conversations just the same.
     */
    fun rekeyLegacyConversations() {
        for (key in _privateMessages.value.keys.filter { it.startsWith("clid:") }) {
            val clid = key.removePrefix("clid:").toIntOrNull() ?: continue
            val uid = uidForClientId(clid) ?: continue

            val conversations = _privateMessages.value.toMutableMap()
            val legacyMessages = conversations.remove(key) ?: continue
            conversations[uid] = ((conversations[uid] ?: emptyList()) + legacyMessages).sortedBy { it.timestamp }
            _privateMessages.value = conversations

            val unread = _unreadPrivate.value.toMutableMap()
            val legacyUnread = unread.remove(key) ?: 0
            if (legacyUnread > 0) unread[uid] = (unread[uid] ?: 0) + legacyUnread
            _unreadPrivate.value = unread

            onLog(Log.INFO, "Merged legacy conversation $key into $uid (${legacyMessages.size} messages)")
            scheduleSave()
        }
    }

    /** Writes the journal out now, instead of at the end of the usual pause. */
    fun saveNow() {
        saveJob?.cancel()
        val address = serverAddress ?: return
        history.save(
            address,
            _channelMessages.value,
            _privateMessages.value,
            _unreadChannel.value,
            _unreadPrivate.value,
        )
    }

    /** Waits (bounded) for everything queued before this call to reach the disk. Teardown only. */
    fun flushBlocking() = history.flushBlocking()

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(saveDelayMs)
            saveNow()
        }
    }

    private fun String.isServerNotice(): Boolean =
        contains("滥用保护") ||
            contains("abuse protection") ||
            contains("flood protection") ||
            contains("spam protection") ||
            contains("Cannot perform this action due to") ||
            contains("无法采取此动作") ||
            contains("Action currently not possible")

    private fun parseAttachment(text: String): FileAttachment? {
        if (text.length > ATTACHMENT_TEXT_LIMIT) {
            onLog(Log.WARN, "Message too long, skipping file attachment parsing")
            return null
        }
        return try {
            parseFileAttachment(text)
        } catch (e: Exception) {
            onLog(Log.ERROR, "Error parsing file attachment: ${e.message}")
            null
        }
    }

    /** A file share is either TS5 MyTeamSpeak JSON or a ts3file:// link; anything else is plain text. */
    private fun parseFileAttachment(text: String): FileAttachment? {
        if (text.startsWith("{\"msg_type\":")) {
            val json = org.json.JSONObject(text)
            if (json.optString("msg_type") != "ts.file.myts") return null
            val fileName = json.optString("file_name", "")
            val fileId = json.optString("file_id", "")
            if (fileName.isEmpty() || fileId.isEmpty()) return null
            return FileAttachment(fileName, json.optLong("file_size", 0), fileId, fileName.isImageName())
        }
        // TS3 file transfer URL format:
        // ts3file://host?port=...&channel=...&path=...&filename=...&size=...
        val link = Ts3FileLink.parse(text) ?: return null
        return FileAttachment(
            fileName = link.fileName,
            fileSize = link.size,
            fileId = "",
            isImage = link.fileName.isImageName(),
            channelId = link.channelId,
            path = link.path,
        )
    }

    /** Saved messages that carry a ts3file:// link but no attachment predate the parser. */
    private fun migrateMessage(message: ChatMessage): ChatMessage {
        if (message.fileAttachment != null) return message
        val attachment = parseFileAttachment(message.text) ?: return message
        return message.copy(text = attachment.fileName, fileAttachment = attachment)
    }

    private fun String.isImageName(): Boolean =
        substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

    companion object {
        /** An own message the server has not echoed for this long counts as accepted. */
        private const val PENDING_ECHO_WINDOW_MS = 5_000L

        /** Messages are written in batches; a burst of them costs one write. */
        private const val SAVE_DELAY_MS = 2_000L
        private const val ATTACHMENT_TEXT_LIMIT = 10_000
        private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
    }
}

/**
 * Whether a refusal from the server may be the refusal of a chat message of
 * ours — the case [ChatJournal.rollbackUnconfirmedOwn] is for.
 *
 * Chat messages are sent without a return code, and so are channel moves.
 * The commands that carry one are a change about ourselves, a file listing
 * and a permission query, so a refusal that names a return code is never
 * about a chat message and must not take a bubble of ours away.
 */
internal fun refusalMayBeChat(returnCode: Int?): Boolean = returnCode == null
