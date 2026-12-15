package dev.tsdroid.service

import dev.tsdroid.data.ChatHistory
import dev.tsdroid.data.MessageStore
import dev.tsdroid.data.Ts3FileLink
import dev.tsdroid.viewmodel.ChatMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class ChatJournalTest {

    private class FakeHistory(var stored: MessageStore.StoredMessages = MessageStore.StoredMessages()) : ChatHistory {
        // The deferred save runs on a worker thread
        val saves: MutableList<MessageStore.StoredMessages> = Collections.synchronizedList(ArrayList())
        val loaded = ArrayList<String>()
        /** Every store call in order, as "load <server>" / "save <server>". */
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        var flushed = 0

        override suspend fun load(serverAddress: String): MessageStore.StoredMessages {
            loaded.add(serverAddress)
            calls.add("load $serverAddress")
            return stored
        }

        override fun save(
            serverAddress: String,
            channelMessages: List<ChatMessage>,
            privateMessages: Map<String, List<ChatMessage>>,
            unreadChannel: Int,
            unreadPrivate: Map<String, Int>,
        ) {
            calls.add("save $serverAddress")
            saves.add(MessageStore.StoredMessages(channelMessages, privateMessages, unreadChannel, unreadPrivate))
        }

        override fun flushBlocking() {
            flushed++
        }
    }

    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val history = FakeHistory()

    /** Our client id; a private message from [clid] is keyed by what [key] says. */
    private var selfId: Int? = 7
    private var key: (Int) -> String = { "uid-$it" }

    /** Whose client id belongs to which uid, as the roster tells it. */
    private var uidOf: (Int) -> String? = { null }

    private fun journal(saveDelayMs: Long = 3_600_000L) = ChatJournal(
        scope = scope,
        history = history,
        selfId = { selfId },
        conversationKey = { key(it) },
        uidForClientId = { uidOf(it) },
        io = Dispatchers.Unconfined,
        // By default the deferred save must not fire while a test runs and
        // saveNow() is used instead
        saveDelayMs = saveDelayMs,
    )

    @After
    fun tearDown() {
        scope.cancel()
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("condition not met in time")
            Thread.sleep(10)
        }
    }

    @Test
    fun `a channel message is recorded and counts as unread while no chat is open`() {
        val journal = journal()
        journal.open("ts.example")

        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "hello")

        val messages = journal.channelMessages.value
        assertEquals(1, messages.size)
        assertEquals("hello", messages[0].text)
        assertEquals("Ann", messages[0].sender)
        assertFalse(messages[0].isMe)
        assertEquals(1, journal.unreadChannel.value)
        assertTrue(journal.unreadPrivate.value.isEmpty())
    }

    @Test
    fun `nothing is recorded before the journal is opened`() {
        val journal = journal()

        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "too early")

        assertTrue(journal.channelMessages.value.isEmpty())
        assertTrue(history.loaded.isEmpty())
    }

    @Test
    fun `a message without its fields is dropped`() {
        val journal = journal()
        journal.open("ts.example")

        journal.onTextMessage(target = "channel", sender = null, senderId = 2, text = "hello")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = null)
        journal.onTextMessage(target = "server", sender = "Ann", senderId = 2, text = "hello")

        assertTrue(journal.channelMessages.value.isEmpty())
        assertEquals(0, journal.unreadChannel.value)
    }

    @Test
    fun `the channel is read from the moment its tab is shown`() {
        val journal = journal()
        journal.open("ts.example")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "first")

        journal.setView(open = true, tab = 0)
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "second")

        assertEquals(2, journal.channelMessages.value.size)
        assertEquals(0, journal.unreadChannel.value)
    }

    @Test
    fun `closing the chat makes the channel count as unread again`() {
        val journal = journal()
        journal.open("ts.example")
        journal.setView(open = true, tab = 0)

        journal.setView(open = false, tab = 0)
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "while away")

        assertEquals(1, journal.unreadChannel.value)
    }

    @Test
    fun `a private message goes to its sender's conversation and is unread unless that one is open`() {
        val journal = journal()
        journal.open("ts.example")

        journal.onTextMessage(target = "private", sender = "Ann", senderId = 2, text = "hi")
        assertEquals(mapOf("uid-2" to 1), journal.unreadPrivate.value)
        val messages = journal.privateMessages.value["uid-2"]
        assertNotNull(messages)
        assertTrue(messages!!.single().isPrivate)
        assertEquals(2, messages.single().senderId)

        journal.setView(open = true, tab = 1, pmKey = "uid-2")
        assertEquals(emptyMap<String, Int>(), journal.unreadPrivate.value)

        journal.onTextMessage(target = "private", sender = "Ann", senderId = 2, text = "still here")
        journal.onTextMessage(target = "private", sender = "Bob", senderId = 3, text = "from bob")
        assertEquals(mapOf("uid-3" to 1), journal.unreadPrivate.value)
        assertEquals(2, journal.privateMessages.value["uid-2"]!!.size)
    }

    @Test
    fun `our own echo is not recorded a second time`() {
        val journal = journal()
        journal.open("ts.example")

        journal.onTextMessage(target = "channel", sender = "Me", senderId = 7, text = "mine")

        assertTrue(journal.channelMessages.value.isEmpty())
        assertEquals(0, journal.unreadChannel.value)
    }

    @Test
    fun `a private message without a sender id is dropped`() {
        val journal = journal()
        journal.open("ts.example")

        journal.onTextMessage(target = "private", sender = "?", senderId = null, text = "hi")

        assertTrue(journal.privateMessages.value.isEmpty())
    }

    @Test
    fun `server notices are dropped, ordinary messages that quote them are not`() {
        val journal = journal()
        journal.open("ts.example")

        journal.onTextMessage(target = "channel", sender = "server", senderId = null, text = "abuse protection: slow down")
        journal.onTextMessage(target = "channel", sender = "server", senderId = 7, text = "Cannot perform this action due to flood")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "abuse protection kicked me earlier")

        assertEquals(listOf("abuse protection kicked me earlier"), journal.channelMessages.value.map { it.text })
    }

    @Test
    fun `an own message is shown at once and stays once the server echoed it`() {
        val journal = journal()
        journal.open("ts.example")
        val message = ChatMessage(sender = "Me", text = "hello", isMe = true)

        journal.recordOwn("hello", message)
        assertEquals(listOf(message), journal.channelMessages.value)

        journal.onTextMessage(target = "channel", sender = "Me", senderId = 7, text = "hello")
        journal.rollbackUnconfirmedOwn()

        assertEquals(listOf(message), journal.channelMessages.value)
    }

    @Test
    fun `a rejected own message is taken back`() {
        val journal = journal()
        journal.open("ts.example")
        val channelMessage = ChatMessage(sender = "Me", text = "hello", isMe = true)
        val privateMessage = ChatMessage(sender = "Me", text = "psst", isMe = true, isPrivate = true)

        journal.recordOwn("hello", channelMessage)
        journal.rollbackUnconfirmedOwn()
        journal.recordOwn("psst", privateMessage, convKey = "uid-2")
        journal.rollbackUnconfirmedOwn()

        assertTrue(journal.channelMessages.value.isEmpty())
        assertTrue(journal.privateMessages.value["uid-2"].orEmpty().isEmpty())
    }

    @Test
    fun `the rollback takes back only what the server has not confirmed`() {
        val journal = journal()
        journal.open("ts.example")
        val first = ChatMessage(sender = "Me", text = "same", isMe = true)
        val second = ChatMessage(sender = "Me", text = "same", isMe = true)

        journal.recordOwn("same", first)
        journal.onTextMessage(target = "channel", sender = "Me", senderId = 7, text = "same")
        journal.recordOwn("same", second)
        journal.rollbackUnconfirmedOwn()

        assertEquals(listOf(first), journal.channelMessages.value)
    }

    @Test
    fun `a shared file is recorded as it is`() {
        val journal = journal()
        journal.open("ts.example")
        val message = ChatMessage(sender = "Me", text = "song.mp3", isMe = true)

        journal.record(message, convKey = "uid-2")

        assertEquals(listOf(message), journal.privateMessages.value["uid-2"])
        assertTrue(journal.channelMessages.value.isEmpty())
    }

    @Test
    fun `a file link is shown by its file name`() {
        val journal = journal()
        journal.open("ts.example")
        val link = Ts3FileLink.build(
            host = "ts.example.com", port = "9987", channelId = 42L, path = "/music",
            fileName = "song.mp3", size = 1234L, fileDateTime = 1700000000L,
        )

        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "look $link")

        val recorded = journal.channelMessages.value.single()
        assertEquals("song.mp3", recorded.text)
        assertEquals("song.mp3", recorded.fileAttachment?.fileName)
        assertEquals(42L, recorded.fileAttachment?.channelId)
        assertFalse(recorded.fileAttachment!!.isImage)
    }

    @Test
    fun `a message with control characters is shown trimmed`() {
        val journal = journal()
        journal.open("ts.example")

        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "  hi\u0000  ")

        assertEquals("hi", journal.channelMessages.value.single().text)
        assertNull(journal.channelMessages.value.single().fileAttachment)
    }

    @Test
    fun `the stored history and its unread counts are loaded on open`() {
        val stored = ChatMessage(sender = "Ann", text = "earlier")
        history.stored = MessageStore.StoredMessages(
            channelMessages = listOf(stored),
            privateMessages = mapOf("uid-2" to listOf(ChatMessage(sender = "Ann", text = "old pm", isPrivate = true))),
            unreadChannel = 3,
            unreadPrivate = mapOf("uid-2" to 2),
        )
        val journal = journal()

        journal.open("ts.example")

        assertEquals(listOf(stored), journal.channelMessages.value)
        assertEquals(listOf("old pm"), journal.privateMessages.value["uid-2"]!!.map { it.text })
        assertEquals(3, journal.unreadChannel.value)
        assertEquals(mapOf("uid-2" to 2), journal.unreadPrivate.value)
    }

    @Test
    fun `opening the same server again keeps the journal as it is`() {
        val journal = journal()
        journal.open("ts.example")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "hello")

        journal.open("ts.example")

        assertEquals(1, journal.channelMessages.value.size)
        assertEquals(listOf("ts.example"), history.loaded)
    }

    @Test
    fun `opening another server saves the old journal and starts over`() {
        val journal = journal()
        journal.open("one.example")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "hello")

        journal.open("two.example")

        assertEquals(1, history.saves.size)
        assertEquals(1, history.saves[0].channelMessages.size)
        assertTrue(journal.channelMessages.value.isEmpty())
        assertEquals(0, journal.unreadChannel.value)
        assertEquals("two.example", journal.serverAddress)
    }

    @Test
    fun `legacy conversations move to the uid once the roster knows the person`() {
        key = { "clid:$it" }
        val journal = journal()
        journal.open("ts.example")
        journal.onTextMessage(target = "private", sender = "Ann", senderId = 5, text = "old key")
        journal.onTextMessage(target = "private", sender = "Bob", senderId = 6, text = "unknown later")
        assertEquals(mapOf("clid:5" to 1, "clid:6" to 1), journal.unreadPrivate.value)

        // The roster now tells us who client 5 is; 6 is gone from it
        uidOf = { if (it == 5) "uid-ann" else null }
        journal.rekeyLegacyConversations()

        assertEquals(listOf("old key"), journal.privateMessages.value["uid-ann"]!!.map { it.text })
        assertNull(journal.privateMessages.value["clid:5"])
        assertEquals(mapOf("uid-ann" to 1, "clid:6" to 1), journal.unreadPrivate.value)
    }

    @Test
    fun `a stored legacy conversation is merged as soon as the roster is known, on a quiet server too`() {
        // Nobody has to join or leave for the first roster to be looked at
        key = { "clid:$it" }
        history.stored = MessageStore.StoredMessages(
            privateMessages = mapOf(
                "clid:5" to listOf(
                    ChatMessage(sender = "Ann", text = "first", isPrivate = true, senderId = 5),
                    ChatMessage(sender = "Ann", text = "second", isPrivate = true, senderId = 5),
                ),
            ),
            unreadPrivate = mapOf("clid:5" to 2),
        )
        val journal = journal()

        // The roster is not in yet when the history arrives
        journal.open("ts.example")
        assertEquals(mapOf("clid:5" to 2), journal.unreadPrivate.value)

        // The same person writes again under the new key, then the roster names them
        uidOf = { if (it == 5) "uid-ann" else null }
        journal.onTextMessage(target = "private", sender = "Ann", senderId = 5, text = "latest")
        journal.rekeyLegacyConversations()

        assertEquals(
            listOf("first", "second", "latest"),
            journal.privateMessages.value["uid-ann"]!!.map { it.text },
        )
        assertNull(journal.privateMessages.value["clid:5"])
        assertEquals(mapOf("uid-ann" to 3), journal.unreadPrivate.value)
    }

    @Test
    fun `a legacy conversation the roster already knows is merged as the history arrives`() {
        key = { "clid:$it" }
        history.stored = MessageStore.StoredMessages(
            privateMessages = mapOf("clid:5" to listOf(ChatMessage(sender = "Ann", text = "old key", isPrivate = true, senderId = 5))),
            unreadPrivate = mapOf("clid:5" to 1),
        )
        uidOf = { if (it == 5) "uid-ann" else null }
        val journal = journal()

        journal.open("ts.example")

        assertEquals(listOf("old key"), journal.privateMessages.value["uid-ann"]!!.map { it.text })
        assertNull(journal.privateMessages.value["clid:5"])
        assertEquals(mapOf("uid-ann" to 1), journal.unreadPrivate.value)
    }

    @Test
    fun `a message is written in batches unless asked for at once`() {
        val journal = journal()
        journal.open("ts.example")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "hello")
        assertTrue(history.saves.isEmpty())

        journal.saveNow()
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "again")
        journal.saveNow()

        assertEquals(2, history.saves.size)
        assertEquals(2, history.saves[1].channelMessages.size)
        assertEquals(2, history.saves[1].unreadChannel)
    }

    @Test
    fun `only a refusal that can be about a chat message takes a bubble back`() {
        // Chat messages go out without a return code; a refusal that names
        // one is about a file listing, a permission query or a change of ours
        assertTrue(refusalMayBeChat(returnCode = null))
        assertFalse(refusalMayBeChat(returnCode = 5))
    }

    @Test
    fun `closing writes everything out and the next session starts from the file`() {
        val journal = journal()
        journal.open("ts.example")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "hello")
        journal.recordOwn("unconfirmed", ChatMessage(sender = "Me", text = "unconfirmed", isMe = true))
        journal.setView(open = true, tab = 0)
        history.stored = MessageStore.StoredMessages(
            channelMessages = listOf(ChatMessage(sender = "Ann", text = "from the file")),
        )

        journal.close()

        assertEquals(1, history.saves.size)
        assertEquals(2, history.saves[0].channelMessages.size)
        assertNull(journal.serverAddress)
        // Nothing belongs to a session now
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "too late")
        journal.rollbackUnconfirmedOwn()
        assertEquals(1, history.saves.size)

        journal.open("ts.example")

        assertEquals(listOf("from the file"), journal.channelMessages.value.map { it.text })
        // The old session's unconfirmed message went with the old session
        journal.rollbackUnconfirmedOwn()
        assertEquals(1, journal.channelMessages.value.size)
    }

    @Test
    fun `reopening a server hands its last messages over before reading it back`() {
        // The store keeps the order of these calls: reading behind that last
        // save would bring back a history without its final messages
        val journal = journal()
        journal.open("ts.example")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "hello")

        journal.close()
        journal.open("ts.example")

        assertEquals(
            listOf("load ts.example", "save ts.example", "load ts.example"),
            history.calls,
        )
    }

    @Test
    fun `switching servers writes the one left before reading the next`() {
        val journal = journal()
        journal.open("one.example")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "hello")

        journal.open("two.example")

        assertEquals(
            listOf("load one.example", "save one.example", "load two.example"),
            history.calls,
        )
    }

    @Test
    fun `a burst of messages is written once, a little later`() {
        val journal = journal(saveDelayMs = 40L)
        journal.open("ts.example")

        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "one")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "two")

        await { history.saves.size == 1 }
        // Long enough for a second write to show up, if one were scheduled
        Thread.sleep(250)
        assertEquals(1, history.saves.size)
        assertEquals(listOf("one", "two"), history.saves[0].channelMessages.map { it.text })
    }

    @Test
    fun `clearing what was read is written out too`() {
        val journal = journal(saveDelayMs = 40L)
        journal.open("ts.example")
        journal.onTextMessage(target = "channel", sender = "Ann", senderId = 2, text = "hello")
        await { history.saves.size == 1 }
        assertEquals(1, history.saves[0].unreadChannel)

        journal.markChannelRead()

        await { history.saves.size == 2 }
        assertEquals(0, history.saves[1].unreadChannel)
    }
}
