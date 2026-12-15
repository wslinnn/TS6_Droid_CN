package dev.tsdroid.data

import dev.tsdroid.viewmodel.ChatMessage

/** How many channel messages the floating window's chat preview keeps. */
const val OVERLAY_CHAT_LIMIT = 50

/** One private conversation as the floating window's chat preview shows it. */
data class PrivateChatPreview(
    /** The conversation key: the peer's UID, or a `clid:` fallback. */
    val conversationKey: String,
    val last: ChatMessage,
    val unread: Int,
)

/**
 * What the floating window's chat view shows: the latest channel messages
 * and one line per private conversation.
 */
data class OverlayChatPreview(
    /** The most recent channel messages, oldest first. */
    val channel: List<ChatMessage>,
    /** Private conversations, the one that spoke last first. */
    val private: List<PrivateChatPreview>,
) {
    val isEmpty: Boolean get() = channel.isEmpty() && private.isEmpty()

    companion object {
        val EMPTY = OverlayChatPreview(emptyList(), emptyList())
    }
}

/**
 * The preview for the chat of the current session: the last [limit] channel
 * messages, and every private conversation reduced to its newest message and
 * unread count, newest conversation first.
 */
internal fun overlayChatPreview(
    channelMessages: List<ChatMessage>,
    privateMessages: Map<String, List<ChatMessage>>,
    unreadPrivate: Map<String, Int>,
    limit: Int = OVERLAY_CHAT_LIMIT,
): OverlayChatPreview {
    val channel = if (channelMessages.size > limit) channelMessages.takeLast(limit) else channelMessages
    val private = privateMessages.entries
        .mapNotNull { (key, messages) ->
            messages.lastOrNull()?.let { last ->
                PrivateChatPreview(key, last, unreadPrivate[key] ?: 0)
            }
        }
        .sortedByDescending { it.last.timestamp }
    return OverlayChatPreview(channel, private)
}
