package dev.tsdroid.data

import dev.tsdroid.viewmodel.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayChatTest {

    private fun message(sender: String, text: String, time: Long, isPrivate: Boolean = false) =
        ChatMessage(sender = sender, text = text, timestamp = time, isPrivate = isPrivate)

    @Test
    fun `nothing to show when both sources are empty`() {
        val preview = overlayChatPreview(emptyList(), emptyMap(), emptyMap())
        assertTrue(preview.isEmpty)
        assertEquals(OverlayChatPreview.EMPTY, preview)
    }

    @Test
    fun `only the newest channel messages are kept`() {
        val messages = (1..60).map { message("a", "m$it", it.toLong()) }

        val preview = overlayChatPreview(messages, emptyMap(), emptyMap())

        assertEquals(OVERLAY_CHAT_LIMIT, preview.channel.size)
        assertEquals("m11", preview.channel.first().text)
        assertEquals("m60", preview.channel.last().text)
    }

    @Test
    fun `private conversations are reduced to their newest message, newest first`() {
        val private = mapOf(
            "uid-a" to listOf(message("A", "old", 10), message("A", "newer", 30, isPrivate = true)),
            "uid-b" to listOf(message("B", "only", 20, isPrivate = true)),
            "uid-c" to emptyList(),
        )

        val preview = overlayChatPreview(emptyList(), private, emptyMap())

        assertEquals(listOf("uid-a", "uid-b"), preview.private.map { it.conversationKey })
        assertEquals("newer", preview.private[0].last.text)
        assertEquals("only", preview.private[1].last.text)
    }

    @Test
    fun `unread counts come along per conversation, zero when none`() {
        val private = mapOf(
            "uid-a" to listOf(message("A", "hi", 10, isPrivate = true)),
            "uid-b" to listOf(message("B", "hello", 20, isPrivate = true)),
        )

        val preview = overlayChatPreview(emptyList(), private, mapOf("uid-a" to 3))

        assertEquals(3, preview.private.first { it.conversationKey == "uid-a" }.unread)
        assertEquals(0, preview.private.first { it.conversationKey == "uid-b" }.unread)
    }
}
