package dev.tsdroid.data

import android.content.Context
import android.util.Log
import dev.tsdroid.viewmodel.ChatMessage
import dev.tsdroid.viewmodel.FileAttachment
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the chat of a session needs from the place that keeps it between sessions. */
interface ChatHistory {
    /**
     * What was stored for [serverAddress]. It suspends: it waits for whatever
     * was handed over to be stored before it, so it never reads behind a save.
     */
    suspend fun load(serverAddress: String): MessageStore.StoredMessages

    fun save(
        serverAddress: String,
        channelMessages: List<ChatMessage>,
        privateMessages: Map<String, List<ChatMessage>>,
        unreadChannel: Int,
        unreadPrivate: Map<String, Int>,
    )

    fun flushBlocking()
}

/**
 * A file per name under [dir], each replaced whole, read in the order the
 * writes happened.
 *
 * [io] must run its tasks one at a time, in order; everything goes through
 * it. A write puts the new content next to the file and moves it into place
 * in one step, so whoever reads — the next session, a process that outlives
 * this one — finds the old file or the new one, never half of either. A read
 * queues up like a write and so lands behind every write handed over before
 * it. Failures are reported through [onLog] and never thrown.
 */
internal class OrderedFileStore(
    private val dir: File,
    private val io: CoroutineDispatcher,
    private val onLog: (message: String, error: Throwable?) -> Unit,
) {
    companion object {
        /** Upper bound for the teardown flush; the files themselves are small. */
        private const val FLUSH_TIMEOUT_MS = 1_000L
    }

    private val scope = CoroutineScope(SupervisorJob() + io)

    /** Queues [serialize] and the write of its result. Returns at once. */
    fun write(name: String, serialize: () -> String) {
        scope.launch {
            try {
                writeNow(name, serialize())
            } catch (e: Exception) {
                onLog("Failed to store $name", e)
            }
        }
    }

    /** What is stored under [name], or null when nothing is; behind every write queued before it. */
    suspend fun read(name: String): String? = withContext(io) {
        val file = File(dir, name)
        if (!file.exists()) return@withContext null
        file.readText()
    }

    /**
     * Waits (bounded by [FLUSH_TIMEOUT_MS]) until everything queued before
     * this call has hit the disk.
     *
     * Only for teardown: after the owner of these files is gone, a
     * still-queued write would race the next one's read of the same file.
     * Everything else stays fire-and-forget.
     */
    fun flushBlocking() {
        runBlocking {
            val done = withTimeoutOrNull(FLUSH_TIMEOUT_MS) {
                // Queued like everything else, so it runs after every write submitted before it
                withContext(io) { true }
            }
            if (done != true) {
                onLog("Storing did not finish within ${FLUSH_TIMEOUT_MS}ms; what was still queued is lost", null)
            }
        }
    }

    private fun writeNow(name: String, text: String) {
        dir.mkdirs()
        val pending = File(dir, "$name.tmp")
        try {
            pending.writeText(text)
            Files.move(
                pending.toPath(),
                File(dir, name).toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: Exception) {
            pending.delete()
            throw e
        }
    }
}

class MessageStore private constructor(
    private val store: OrderedFileStore,
    private val onLog: (message: String, error: Throwable?) -> Unit,
) : ChatHistory {

    constructor(context: Context) : this(
        store = OrderedFileStore(
            File(context.filesDir, "messages"),
            // Saving is a full JSON rebuild of up to 500 channel messages plus
            // every private conversation — far too heavy for Main, where every
            // send, read marker, disconnect and onCleared used to do it. One
            // lane serializes the writes, so the last save always wins and a
            // load never overtakes one.
            @OptIn(ExperimentalCoroutinesApi::class)
            Dispatchers.IO.limitedParallelism(1),
            onLog = { message, error -> Log.e(TAG, message, error) },
        ),
        onLog = { message, error -> Log.e(TAG, message, error) },
    )

    companion object {
        private const val TAG = "MessageStore"
        private const val MAX_MESSAGES = 500
    }

    /** Persisted chat history plus the unread counters that go with it.
     *  Private conversations are keyed by peer uid (or synthetic "clid:<n>"). */
    data class StoredMessages(
        val channelMessages: List<ChatMessage> = emptyList(),
        val privateMessages: Map<String, List<ChatMessage>> = emptyMap(),
        val unreadChannel: Int = 0,
        val unreadPrivate: Map<String, Int> = emptyMap(),
    )

    override suspend fun load(serverAddress: String): StoredMessages {
        val json = try {
            store.read(fileName(serverAddress))
        } catch (e: Exception) {
            onLog("Failed to load messages for $serverAddress", e)
            return StoredMessages()
        }
        if (json == null) return StoredMessages()
        return parseServerMessages(json)
    }

    /**
     * Queues a save. The caller's lists are immutable snapshots, so they can
     * be serialized off-thread; this returns immediately.
     *
     * Durability is at-most-once: a save is lost if the process dies before
     * the queued task runs. [flushBlocking] exists for the teardown path that
     * cannot tolerate that.
     */
    override fun save(
        serverAddress: String,
        channelMessages: List<ChatMessage>,
        privateMessages: Map<String, List<ChatMessage>>,
        unreadChannel: Int,
        unreadPrivate: Map<String, Int>,
    ) {
        store.write(fileName(serverAddress)) {
            serializeServerMessages(channelMessages, privateMessages, unreadChannel, unreadPrivate)
        }
    }

    override fun flushBlocking() = store.flushBlocking()

    private fun fileName(serverAddress: String): String = sanitizeFilename(serverAddress) + ".json"

    private fun sanitizeFilename(address: String): String {
        return address.replace(Regex("[^a-zA-Z0-9._-]"), "_")
    }

    // --- Serialization ---

    private fun serializeServerMessages(
        channel: List<ChatMessage>,
        private_: Map<String, List<ChatMessage>>,
        unreadChannel: Int,
        unreadPrivate: Map<String, Int>,
    ): String {
        val root = org.json.JSONObject()
        val channelArr = org.json.JSONArray()
        channel.takeLast(MAX_MESSAGES).forEach { channelArr.put(toJson(it)) }
        root.put("channel", channelArr)
        val privateObj = org.json.JSONObject()
        for ((convKey, msgs) in private_) {
            val arr = org.json.JSONArray()
            msgs.takeLast(MAX_MESSAGES).forEach { arr.put(toJson(it)) }
            privateObj.put(convKey, arr)
        }
        root.put("private", privateObj)
        // Unread counts are persisted alongside the messages so a reconnect
        // restores the badges exactly as they were left
        root.put("unreadChannel", unreadChannel)
        val unreadObj = org.json.JSONObject()
        for ((convKey, count) in unreadPrivate) {
            unreadObj.put(convKey, count)
        }
        root.put("unreadPrivate", unreadObj)
        return root.toString()
    }

    private fun toJson(msg: ChatMessage): org.json.JSONObject {
        return org.json.JSONObject().apply {
            put("s", msg.sender)
            put("t", msg.text)
            put("ts", msg.timestamp)
            put("me", msg.isMe)
            put("sid", msg.senderId)
            msg.fileAttachment?.let { fa ->
                put(
                    "fa",
                    org.json.JSONObject().apply {
                        put("fn", fa.fileName)
                        put("fs", fa.fileSize)
                        put("fi", fa.fileId)
                        put("im", fa.isImage)
                        put("ch", fa.channelId)
                        put("p", fa.path)
                    }
                )
            }
        }
    }

    // --- Parsing ---

    private fun parseServerMessages(json: String): StoredMessages {
        if (json.isBlank()) return StoredMessages()
        return try {
            val root = org.json.JSONObject(json)
            val channelMessages = mutableListOf<ChatMessage>()
            root.optJSONArray("channel")?.let { arr ->
                for (i in 0 until arr.length()) {
                    fromJson(arr.getJSONObject(i), isPrivate = false)?.let { channelMessages.add(it) }
                }
            }
            val privateMessages = mutableMapOf<String, List<ChatMessage>>()
            root.optJSONObject("private")?.let { obj ->
                for (key in obj.keys()) {
                    val arr = obj.optJSONArray(key) ?: continue
                    val msgs = mutableListOf<ChatMessage>()
                    for (i in 0 until arr.length()) {
                        fromJson(arr.getJSONObject(i), isPrivate = true)?.let { msgs.add(it) }
                    }
                    privateMessages[migrateConvKey(key)] = msgs
                }
            }
            val unreadPrivate = mutableMapOf<String, Int>()
            root.optJSONObject("unreadPrivate")?.let { obj ->
                for (key in obj.keys()) {
                    val count = obj.optInt(key, 0)
                    if (count > 0) unreadPrivate[migrateConvKey(key)] = count
                }
            }
            StoredMessages(
                channelMessages = channelMessages,
                privateMessages = privateMessages,
                unreadChannel = root.optInt("unreadChannel", 0),
                unreadPrivate = unreadPrivate,
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse message history", e)
            StoredMessages()
        }
    }

    /** Old format keyed private chats by session client id (a bare number);
     *  new format keys by peer uid or a synthetic "clid:<n>". */
    private fun migrateConvKey(key: String): String {
        return key.toIntOrNull()?.let { "clid:$it" } ?: key
    }

    private fun fromJson(o: org.json.JSONObject, isPrivate: Boolean): ChatMessage? {
        return try {
            ChatMessage(
                sender = o.getString("s"),
                text = o.getString("t"),
                timestamp = o.optLong("ts", System.currentTimeMillis()),
                isMe = o.optBoolean("me", false),
                isPrivate = isPrivate,
                senderId = o.optInt("sid", 0),
                fileAttachment = o.optJSONObject("fa")?.let { fa ->
                    FileAttachment(
                        fileName = fa.getString("fn"),
                        fileSize = fa.optLong("fs", 0),
                        fileId = fa.optString("fi"),
                        isImage = fa.optBoolean("im", false),
                        channelId = fa.optLong("ch", 0),
                        // Older records predate the path field; those files
                        // were always shared from the channel root
                        path = fa.optString("p", "/").ifEmpty { "/" },
                    )
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse message: ${e.message}")
            null
        }
    }
}
