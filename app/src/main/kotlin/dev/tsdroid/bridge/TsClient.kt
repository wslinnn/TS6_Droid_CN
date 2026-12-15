package dev.tsdroid.bridge

import dev.tsdroid.data.AppLog as Log
import dev.tslib.Channel
import dev.tslib.Client
import dev.tslib.ConnectionState
import dev.tslib.Event
import dev.tslib.Identity
import dev.tslib.ServerInfo
import dev.tslib.User
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.Executors

data class TsFileEntry(
    val name: String,
    val size: Long,
    val datetime: Long,
    val isFile: Boolean,
)

/** A server or channel group as the server lists it. */
data class TsGroup(
    val id: Long,
    val name: String,
    val iconId: Long,
)

class TsClient {

    companion object {
        private const val TAG = "TsClient"
        private const val INITIAL_CONNECT_SETTLE_MS = 300L
        private const val RECONNECT_AFTER_DISCONNECT_DELAY_MS = 1_500L
        private const val DISCONNECT_MIN_FLUSH_MS = 500L
        private const val DISCONNECT_MAX_FLUSH_MS = 2_000L
        private const val DISCONNECT_POLL_MS = 20L

        /** How often to re-request server variables (online counts, uptime). */
        private const val SERVER_VARIABLES_INTERVAL_MS = 5_000L

        /** State refresh cadence when no events arrive to trigger it. */
        private const val STATE_REFRESH_INTERVAL_MS = 500L

        /**
         * Idle fallback refresh cadence. Real changes are event-driven (the
         * native view carries a revision), so this only catches a state change
         * that reached Java without a view event — it does not need to run at
         * the event cadence.
         */
        private const val STATE_FALLBACK_REFRESH_MS = 2_000L

        /** TeamSpeak error id `client is flooding`: the server refused a burst and ignores us for a while. */
        private const val SERVER_FLOODING = 524

        /** Native refusals in a row of one waiting change, after which it is left to the next connection or change. */
        private const val MAX_SELF_UPDATE_RETRIES = 3
    }

    @Volatile
    private var nativeThread: Thread? = null

    private val nativeDispatcher = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TsClientNative").also { nativeThread = it }
    }.asCoroutineDispatcher()

    @Volatile
    private var client: Client? = null

    @Volatile
    private var cachedClientId: Int? = null

    @Volatile
    var serverAddress: String? = null
        private set

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 64)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    // Chat messages get a replay buffer: the UI subscribes some time after
    // startEventLoop() begins (navigation + first composition), and events
    // emitted with no subscriber are dropped by a SharedFlow. Without replay
    // those messages are lost forever. Audio/talk events stay replay-free —
    // the service subscribes in onCreate before any connection exists.
    private val _chatEvents = MutableSharedFlow<Event>(replay = 64, extraBufferCapacity = 16)
    val chatEvents: SharedFlow<Event> = _chatEvents.asSharedFlow()

    private val _state = MutableStateFlow(ConnectionState.DISCONNECTED)
    val state: StateFlow<Int> = _state.asStateFlow()

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()

    private val _users = MutableStateFlow<List<User>>(emptyList())
    val users: StateFlow<List<User>> = _users.asStateFlow()

    private val _serverInfo = MutableStateFlow<ServerInfo?>(null)
    val serverInfo: StateFlow<ServerInfo?> = _serverInfo.asStateFlow()

    /**
     * Who is speaking right now, per the server's talk-status events.
     *
     * A StateFlow, not an event: the speaking set is latest-value state, so it
     * must not depend on every single `talk_status_stop` surviving the event
     * buffer. Consumers that only need the current set collect this instead of
     * filtering [events].
     */
    private val _talkingUserIds = MutableStateFlow<Set<Int>>(emptySet())
    val talkingUserIds: StateFlow<Set<Int>> = _talkingUserIds.asStateFlow()

    /** Subset of [talkingUserIds] whose current burst is a whisper. */
    private val _whisperTalkingUserIds = MutableStateFlow<Set<Int>>(emptySet())
    val whisperTalkingUserIds: StateFlow<Set<Int>> = _whisperTalkingUserIds.asStateFlow()

    private val _commandErrors = MutableSharedFlow<CommandError>(replay = 1, extraBufferCapacity = 16)
    val commandErrors: SharedFlow<CommandError> = _commandErrors.asSharedFlow()

    /**
     * Server-side command failure. [code] is the TeamSpeak error id carried by
     * the native event (null when the native layer reported none); [message]
     * is the server's text.
     *
     * [returnCode] names the command the server answered, when that command
     * was sent with a return code: a change about ourselves, a file listing,
     * a permission query. It is null for a command sent without one — a chat
     * message, a channel move. For the first kind the native layer has no
     * sentence from the server, and [message] is the error's name instead.
     */
    data class CommandError(val code: Int?, val message: String, val returnCode: Int? = null)

    // Concurrent callers may await the same (channel, path) transfer — the
    // chat bubble and its preview, or two channels holding the same file
    // name. See TransferWaiters for why a single deferred per key is wrong.
    private val downloadWaiters = TransferWaiters<ByteArray>()
    private val uploadWaiters = TransferWaiters<Boolean>()
    private val fileListWaiters = TransferWaiters<List<TsFileEntry>>()

    private var eventLoopJob: Job? = null
    private val clientCoroutineScope = CoroutineScope(nativeDispatcher + SupervisorJob())
    private val connectMutex = Mutex()

    // Spacing for our own `clientupdate`s, and try-without-password-first for
    // channel moves. Both are only touched from the serialized native thread.
    private val updateGate = ClientUpdateGate()
    private val passwordGate = ChannelPasswordGate()
    private var updateFlushJob: Job? = null

    /** Native refusals in a row of one waiting change about ourselves; see [scheduleSelfUpdateRetry]. */
    private var selfUpdateRefusals = 0

    private val _channelPasswordRequired = MutableSharedFlow<Long>(extraBufferCapacity = 16)

    /** A channel move was refused for lack of a password: ask for it and move again. */
    val channelPasswordRequired: SharedFlow<Long> = _channelPasswordRequired.asSharedFlow()

    val isConnected: Boolean
        get() = _state.value == ConnectionState.CONNECTED

    val clientId: Int?
        get() = cachedClientId

    suspend fun connect(
        address: String,
        identity: Identity,
        nickname: String,
        password: String? = null,
        channel: String? = null,
    ) = withContext(nativeDispatcher) {
        connectMutex.withLock {
            try {
                stopEventLoop()
                val hadExistingClient = disconnectOnNativeThread()
                // Drop chat events replayed from the previous session: a UI
                // (re)subscriber after reconnect would otherwise re-process
                // old messages and count already-read ones as unread again
                _chatEvents.resetReplayCache()

                delay(if (hadExistingClient) RECONNECT_AFTER_DISCONNECT_DELAY_MS else INITIAL_CONNECT_SETTLE_MS)

                _state.value = ConnectionState.CONNECTING

                var lastFailure: Throwable? = null
                for (attempt in 0 until MAX_NICKNAME_COLLISION_ATTEMPTS) {
                    val candidateNickname = nicknameWithCollisionSuffix(nickname, attempt)
                    var pendingClient: Client? = null
                    var pendingClientConnected = false
                    var retrying = false
                    try {
                        try {
                            identity.setNickname(candidateNickname)
                        } catch (e: Throwable) {
                            if (e is CancellationException) throw e
                            Log.w(TAG, "Failed to update identity nickname before connect", e)
                        }
                        val c = Client(address, identity, candidateNickname, password, channel)
                        pendingClient = c
                        val waitConnectedStart = System.currentTimeMillis()
                        c.waitConnected()
                        Log.i(TAG, "waitConnected took ${System.currentTimeMillis() - waitConnectedStart}ms (attempt $attempt)")
                        pendingClientConnected = true
                        // Log immediately after waitConnected
                        val users = c.users
                        val channels = c.channels
                        Log.i(TAG, "After waitConnected: ${users?.size ?: "null"} users, ${channels?.size ?: "null"} channels")
                        if (users != null) {
                            for (u in users) {
                                if (u != null) Log.d(TAG, "  User: ${u.nickname} (id=${u.id}, ch=${u.channelId})")
                            }
                        }

                        if (hasNicknameCollision(users, c.clientId, candidateNickname)) {
                            Log.w(TAG, "Nickname '$candidateNickname' is already in use; retrying with suffix")
                            lastFailure = IllegalStateException("Nickname already in use: $candidateNickname")
                            closeClient(c, "nickname collision")
                            pendingClient = null
                            retrying = true
                            continue
                        }

                        client = c
                        pendingClient = null
                        serverAddress = address
                        // A new native client starts with no audio sink —
                        // attach the requested one right here (the only point
                        // where the client is guaranteed to exist)
                        pendingAudioSink?.let { sink ->
                            try {
                                c.setAudioSink(sink)
                                Log.i(TAG, "Audio sink attached to new native client")
                            } catch (e: Throwable) {
                                Log.w(TAG, "Audio sink attach failed", e)
                            }
                        }
                        _state.value = ConnectionState.CONNECTED
                        refreshState()
                        if (client == null) {
                            throw IllegalStateException("Connection closed during initial state sync")
                        }
                        return@withLock
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        lastFailure = e
                        retrying = e.isNicknameCollisionFailure()
                        Log.w(TAG, "Connection attempt failed with nickname '$candidateNickname'", e)
                        if (!retrying || attempt == MAX_NICKNAME_COLLISION_ATTEMPTS - 1) {
                            throw e
                        }
                    } finally {
                        pendingClient?.let {
                            if (pendingClientConnected) {
                                closeClient(it, "failed connection attempt")
                            } else {
                                destroyClient(it, "failed connection attempt before connected")
                            }
                        }
                        if (retrying && attempt < MAX_NICKNAME_COLLISION_ATTEMPTS - 1) {
                            delay(200)
                        }
                    }
                }

                throw Exception(lastFailure.userMessage() ?: "Server rejected the connection", lastFailure)
            } catch (e: Throwable) {
                closeAfterNativeFailure()
                if (e is CancellationException) throw e

                Log.e("TS6_CRASH_PREVENTION", "Connection failed; native client cleaned up", e)
                throw Exception("Connection failed: ${e.message ?: "Server busy or rejected"}", e)
            }
        }
    }

    private fun Throwable?.userMessage(): String? {
        var current = this
        var fallback: String? = null
        while (current != null) {
            current.message?.takeIf { it.isNotBlank() }?.let { fallback = it }
            current = current.cause
        }
        return fallback
    }

    private fun Throwable.isNicknameCollisionFailure(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            val message = current.message?.lowercase().orEmpty()
            if (
                "nickname" in message &&
                (
                    "already" in message ||
                    "in use" in message ||
                    "taken" in message ||
                    "duplicate" in message ||
                    "exists" in message
                )
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    @Volatile private var pollServerVariables = false

    /**
     * Capture activity. While the mic is open the event loop's native wait
     * must stay shorter than one 20 ms audio frame: `sendAudio` runs on the
     * same single native thread, so a 50 ms wait delivered audio in 2–3 frame
     * bursts and starved the receiver's jitter buffer.
     */
    @Volatile private var captureActive = false

    fun setCaptureActive(active: Boolean) {
        captureActive = active
    }

    /**
     * Enable the periodic server-variables poll. Only the open server info
     * sheet turns this on — desktop clients likewise query only while the
     * connection info dialog is visible.
     */
    fun setServerVariablesPolling(enabled: Boolean) {
        pollServerVariables = enabled
    }

    fun startEventLoop() {
        // 1. Cancel any active event loop cleanly first
        stopEventLoop()

        // 2. Launch a completely fresh lifecycle track
        eventLoopJob = clientCoroutineScope.launch {
            try {
                var lastEventAt = 0L
                var lastServerVarsAt = 0L
                var lastRefreshAt = 0L
                // Last time the fallback path asked the native view for its
                // revision (rate-limits a JNI read that would otherwise run
                // once per loop iteration)
                var lastRevisionCheckAt = 0L
                // Native view revision the current Java-side snapshot was
                // built from, and the newest one an event announced.
                var appliedRevision: Long? = null
                var pendingRevision: Long? = null
                // Whether this native library reports revisions at all (see
                // the fallback in the refresh decision below)
                var revisionsReported = false
                while (isActive && client != null) {
                    ensureActive()
                    try {
                        val c = client ?: break
                        // Blocking wait in native code: an arriving item wakes
                        // the call immediately, the timeout only bounds an
                        // otherwise idle wait. No polling sleep here.
                        //
                        // What this budget does NOT do is delay audio that has
                        // already arrived: received voice is pumped here too
                        // (the sink is invoked synchronously from the pump),
                        // but `wait_events` completes on the first item and
                        // then only coalesces a 3 ms burst window — so delivery
                        // is bounded by that, not by the timeout below.
                        // What it DOES decide: how often this thread wakes
                        // while idle, and how long a queued `sendAudio` can sit
                        // behind the wait (uplink jitter when transmitting).
                        val pollMs = when {
                            captureActive -> 5
                            System.currentTimeMillis() - lastEventAt < 2000 -> 15
                            else -> 50
                        }
                        val waitStart = System.currentTimeMillis()
                        val events = c.waitEvents(pollMs) ?: emptyArray()
                        val waited = System.currentTimeMillis() - waitStart
                        // Diagnostics: the single native thread must never be
                        // pinned for long — long blocks starve disconnect/send
                        if (waited > 250) {
                            Log.w(TAG, "waitEvents blocked ${waited}ms (timeout=$pollMs, ${events.size} events)")
                        }
                        if (events.isNotEmpty()) lastEventAt = System.currentTimeMillis()
                        for (event in events) {
                            if (event.type == "view_ready" || event.type == "view_changed") {
                                revisionsReported = true
                                (event.data["revision"] as? Number)?.let { pendingRevision = it.toLong() }
                            }
                            val emitted = if (event.type == "text_message") _chatEvents.tryEmit(event)
                            else _events.tryEmit(event)
                            if (!emitted) Log.w(TAG, "Event buffer overflow, dropped ${event.type}")
                            handleEvent(event)
                        }
                        // Rebuild the Java-side snapshot only when the native
                        // view actually changed: nativeGetUsers/Channels
                        // re-serialise every user and channel through JNI, and
                        // this loop runs on the same single thread as sendAudio
                        // — doing it on a timer costs the uplink periodic
                        // jitter for nothing.
                        val now = System.currentTimeMillis()
                        val viewChanged = pendingRevision != null && pendingRevision != appliedRevision
                        val due = now - lastRefreshAt >= STATE_REFRESH_INTERVAL_MS
                        // The fallback probe is a JNI read; gate it on its own
                        // interval so it costs one call per 2 s instead of one
                        // per loop iteration (20/s idle, 200/s while capturing).
                        val probeDue = now - lastRevisionCheckAt >= STATE_FALLBACK_REFRESH_MS
                        if (probeDue) lastRevisionCheckAt = now
                        val refresh = when {
                            // Library without view events: previous behaviour
                            !revisionsReported -> events.isNotEmpty() || due
                            viewChanged -> true
                            // Idle safety net: covers a state change whose view
                            // event never reached us. Cheap first — the getter
                            // is an integer read, the rebuild it guards is not.
                            // A library without the getter (null) falls back to
                            // rebuilding on the timer, as before.
                            probeDue -> readViewRevision(c)?.let { it != (appliedRevision ?: -1L) } ?: true
                            else -> false
                        }
                        if (refresh) {
                            lastRefreshAt = now
                            refreshState()
                            // Prefer the revision the event announced; the
                            // fallback path has none, so read it back — that is
                            // what lets the next fallback tick skip.
                            appliedRevision = pendingRevision
                                ?: readViewRevision(c)
                                ?: appliedRevision
                        }
                        // The server only pushes counter/uptime updates when
                        // asked — poll while the info sheet is open so its
                        // values don't freeze at connect-time numbers.
                        //
                        // Only the server info is re-read here. The native
                        // side already marks these property changes as view
                        // changes (so the roster refreshes through the normal
                        // path); doing a full refreshState() on top would mean
                        // two roster serialisations per tick. This call exists
                        // so the very first frame after opening the sheet is
                        // not empty, and as a fallback for an older .so that
                        // does not report the change.
                        if (pollServerVariables && now - lastServerVarsAt >= SERVER_VARIABLES_INTERVAL_MS) {
                            lastServerVarsAt = now
                            try {
                                c.updateServerVariables()
                                refreshServerInfo()
                            } catch (e: Throwable) {
                                Log.w(TAG, "updateServerVariables failed", e)
                            }
                        }
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        if (client == null) break
                        Log.e(TAG, "Event loop native failure; closing connection", e)
                        _state.value = ConnectionState.DISCONNECTED
                        closeAfterNativeFailure()
                        break
                    }
                    // No sleep: waitEvents already blocked in native code for
                    // up to pollMs — arrival wakes it instantly, silence costs
                    // one bounded native wait per tick instead of poll+delay.
                    // yield() is still mandatory: it is this loop's only
                    // suspension point, and without it the loop monopolizes
                    // the single nativeDispatcher thread — disconnect (queued
                    // behind it via runBlocking) would never run.
                    kotlinx.coroutines.yield()
                }
            } catch (e: CancellationException) {
                Log.d(TAG, "Event loop coroutine clean cancelled.")
            } catch (e: Throwable) {
                Log.e(TAG, "Gracefully trapped event loop runtime friction", e)
                _state.value = ConnectionState.DISCONNECTED
                closeAfterNativeFailure()
            }
        }
    }

    fun stopEventLoop() {
        eventLoopJob?.let {
            if (it.isActive) {
                it.cancel()
                Log.d(TAG, "Killing stagnant legacy event loop forcefully.")
            }
        }
        eventLoopJob = null
    }

    private fun handleEvent(event: Event) {
        when (event.type) {
            "disconnected" -> {
                _state.value = ConnectionState.DISCONNECTED
                // Nobody is talking on a dead session, and the ids are stale
                // anyway — the next connection starts from an empty roster.
                _talkingUserIds.value = emptySet()
                _whisperTalkingUserIds.value = emptySet()
                onSessionEnded()
            }
            // tslib 0.2.0 reconnect flow: a temporary drop emits
            // connection_lost and the native layer reconnects on its own;
            // only a permanent loss still emits "disconnected". There is no
            // "connected" to handle here: the native layer publishes that one
            // on its broadcast only, never through waitEvents, and the
            // connection state arrives with refreshState() instead
            "connection_lost" -> _state.value = ConnectionState.RECONNECTING
            "reconnected" -> {
                _state.value = ConnectionState.CONNECTED
                // The native layer has just re-sent our mute, away status and
                // nickname; a change that was still waiting is owed nonetheless
                selfUpdateRefusals = 0
                updateGate.syncedWithServer()
                scheduleSelfUpdateFlush()
            }
            // Our move is over once we arrive: a later password error is
            // not about it
            "channel_joined" -> passwordGate.moveFinished()
            // Talk status is folded into StateFlows rather than forwarded as
            // individual events: the speaking set is latest-value state, so a
            // dropped `talk_status_stop` would otherwise leave a user shown as
            // talking until they speak again. A StateFlow cannot lose the
            // latest value by definition.
            "talk_status_start" -> {
                val userId = (event.data["user_id"] as? Number)?.toInt() ?: return
                val isWhisper = event.data["is_whisper"] as? Boolean ?: false
                _talkingUserIds.value = _talkingUserIds.value + userId
                if (isWhisper) {
                    _whisperTalkingUserIds.value = _whisperTalkingUserIds.value + userId
                } else {
                    _whisperTalkingUserIds.value = _whisperTalkingUserIds.value - userId
                }
            }
            "talk_status_stop" -> {
                val userId = (event.data["user_id"] as? Number)?.toInt() ?: return
                _talkingUserIds.value = _talkingUserIds.value - userId
                _whisperTalkingUserIds.value = _whisperTalkingUserIds.value - userId
            }
            // Watchdog ping while the native reconnect keeps retrying —
            // informational only, the state stays RECONNECTING
            "connection_stalled" -> {
                val silentForMs = (event.data["silent_for_ms"] as? Number)?.toLong() ?: 0L
                Log.w(TAG, "Connection stalled: no server traffic for ${silentForMs}ms, still reconnecting")
            }
            "file_downloaded" -> {
                val path = event.data["path"] as? String ?: return
                val data = event.data["data"] as? ByteArray ?: return
                // tslib-jni ≥ 0.1.4 puts the channel in the event; the
                // fallback covers an older .so that only sent the path
                val channelId = (event.data["channel_id"] as? Number)?.toLong()
                val delivered = if (channelId != null) {
                    downloadWaiters.complete(channelId, path, data)
                } else {
                    downloadWaiters.completeAll(path, data)
                }
                Log.d(TAG, "File downloaded: ch=${channelId ?: "?"} path=$path (${data.size} bytes, delivered=$delivered)")
            }
            "file_uploaded" -> {
                val path = event.data["path"] as? String ?: return
                val channelId = (event.data["channel_id"] as? Number)?.toLong()
                val delivered = if (channelId != null) {
                    uploadWaiters.complete(channelId, path, true)
                } else {
                    uploadWaiters.completeAll(path, true)
                }
                Log.d(TAG, "File uploaded: ch=${channelId ?: "?"} path=$path delivered=$delivered")
            }
            "file_transfer_failed" -> {
                val path = event.data["path"] as? String ?: return
                val error = event.data["error"] as? String ?: "unknown"
                Log.w(TAG, "File transfer failed: $path — $error")
                // This event carries no channel id: a failure is terminal for
                // every channel waiting on the same path, and failing them
                // beats letting each one burn its full timeout
                val failure = Exception("File transfer failed: $error")
                downloadWaiters.failAll(path, failure)
                uploadWaiters.failAll(path, failure)
            }
            "file_list_received" -> {
                val channelId = (event.data["channel_id"] as? Number)?.toLong() ?: return
                val path = event.data["path"] as? String ?: return
                val filesJson = event.data["files"] as? String ?: return
                val entries = parseFileEntries(filesJson)
                Log.d(TAG, "File list received: channel=$channelId path=$path entries=${entries.size}")
                fileListWaiters.complete(channelId, path, entries)
            }
            "command_error" -> {
                val message = event.data["message"] as? String ?: return
                val code = (event.data["error_id"] as? Number)?.toInt()
                // Names the command the server answered, for one that was
                // sent with a return code; a chat message or a channel move
                // carries none
                val returnCode = (event.data["return_code"] as? Number)?.toInt()
                Log.w(TAG, "Command error $code (return code $returnCode): $message")
                if (code == SERVER_FLOODING) {
                    // The server refused a burst and ignores us for a while.
                    // Whatever of ours it turned away goes out again after that
                    updateGate.flooded(nowMs())
                    scheduleSelfUpdateFlush()
                }
                // A refusal that names a return code may be of a change about
                // ourselves. After a flood there is nothing left to settle: the
                // gate has already forgotten what was sent, and keeps the last
                // states to send them again
                if (returnCode != null) settleSelfUpdatesAfterRefusal()
                passwordGate.commandError(code ?: 0, nowMs())?.let { channelId ->
                    Log.i(TAG, "Channel $channelId wants its password")
                    _channelPasswordRequired.tryEmit(channelId)
                }
                _commandErrors.tryEmit(CommandError(code, message, returnCode))
            }
            "channel_permissions_updated" -> {
                val channelId = (event.data["channel_id"] as? Number)?.toLong() ?: return
                val hints = (event.data["permission_hints"] as? Number)?.toLong() ?: return
                Log.i(TAG, "Channel $channelId permissions updated: ${hints.toString(16)}")
                // Force refresh to propagate updated permission_hints
                refreshState()
            }
        }
    }

    /**
     * Native view revision, or null when the loaded library predates the
     * getter (an older `.so` with newer Kotlin). Null disables the shortcut —
     * the fallback then rebuilds on the timer, exactly as before.
     */
    private fun readViewRevision(c: Client): Long? = try {
        c.viewRevision
    } catch (_: UnsatisfiedLinkError) {
        null
    }

    /**
     * Re-read only the server info (online counts, uptime).
     *
     * `server_info()` reads live connection state, so it does not need the
     * roster to be re-serialised — which is what [refreshState] does for every
     * user and channel. Used by the info-sheet poll, where the roster is
     * irrelevant and a full rebuild every 5 s is pure overhead.
     */
    private fun refreshServerInfo() {
        val c = client ?: return
        try {
            _serverInfo.value = c.serverInfo
        } catch (e: Throwable) {
            Log.w(TAG, "refreshServerInfo failed", e)
        }
    }

    private fun refreshState() {
        val c = client ?: return
        try {
            _channels.value = c.channels?.filterNotNull() ?: emptyList()
            val rawUsers = c.users
            val filteredUsers = rawUsers?.filterNotNull() ?: emptyList()
            val previous = _users.value
            // The per-user dump is for troubleshooting joins/leaves; printing
            // it on every refresh (2Hz + once per event) drowned the audio
            // summary lines in the 2000-line log ring, so it only prints when
            // the roster itself changes — talk status ticks don't qualify
            if (rosterIdOf(filteredUsers) != rosterIdOf(previous)) {
                Log.d(TAG, "refreshState: roster changed (${filteredUsers.size} users)")
                for (u in filteredUsers) {
                    Log.d(TAG, "  user: ${u.nickname} id=${u.id} ch=${u.channelId}")
                }
            }
            _users.value = filteredUsers
            _serverInfo.value = c.serverInfo
            cachedClientId = c.clientId
            val st = c.state
            if (_state.value != st) _state.value = st
        } catch (e: Throwable) {
            Log.w(TAG, "refreshState failed", e)
            closeAfterNativeFailure()
        }
    }

    /** Roster identity (who is where) — deliberately excludes volatile state. */
    private fun rosterIdOf(users: List<User>): Long {
        var h = users.size.toLong()
        for (u in users) {
            h = h * 31 + u.id
            h = h * 31 + (u.nickname?.hashCode() ?: 0)
            h = h * 31 + u.channelId
        }
        return h
    }

    private fun closeAfterNativeFailure() {
        val c = client
        client = null
        resetState()
        if (c != null) {
            closeClient(c, "native failure")
        }
    }

    private fun disconnectOnNativeThread(): Boolean {
        stopEventLoop()
        val c = client
        client = null
        resetState()
        if (c != null) {
            closeClient(c, "disconnect")
            return true
        }
        return false
    }

    private fun resetState() {
        _state.value = ConnectionState.DISCONNECTED
        _channels.value = emptyList()
        _users.value = emptyList()
        _serverInfo.value = null
        cachedClientId = null
        // Nothing will answer these anymore: fail them now instead of letting
        // callers sit out their 10s/30s timeouts
        val gone = IllegalStateException("Disconnected")
        downloadWaiters.reset(gone)
        uploadWaiters.reset(gone)
        fileListWaiters.reset(gone)
        // A stale speaking set would keep rings lit for client ids that no
        // longer exist on the next session
        _talkingUserIds.value = emptySet()
        _whisperTalkingUserIds.value = emptySet()
        onSessionEnded()
    }

    private fun closeClient(c: Client, reason: String) {
        val t0 = System.currentTimeMillis()
        var disconnectSent = false
        try {
            c.disconnect()
            disconnectSent = true
            Log.d(TAG, "Native disconnect command sent ($reason) in ${System.currentTimeMillis() - t0}ms")
        } catch (e: Throwable) {
            Log.w(TAG, "disconnect during $reason failed after ${System.currentTimeMillis() - t0}ms", e)
        }

        if (disconnectSent) {
            flushDisconnect(c, reason)
        }

        val t1 = System.currentTimeMillis()
        destroyClient(c, reason)
        Log.d(TAG, "closeClient($reason) total ${System.currentTimeMillis() - t0}ms (destroy ${System.currentTimeMillis() - t1}ms)")
    }

    private fun flushDisconnect(c: Client, reason: String) {
        val startedAt = System.currentTimeMillis()
        val minFlushEnd = startedAt + DISCONNECT_MIN_FLUSH_MS
        val maxFlushEnd = startedAt + DISCONNECT_MAX_FLUSH_MS
        var observedDisconnected = false

        while (System.currentTimeMillis() < maxFlushEnd) {
            try {
                val events = c.processEvents() ?: emptyArray()
                if (events.any { it.type == "disconnected" }) {
                    observedDisconnected = true
                }
                if (!c.isConnected || c.state == ConnectionState.DISCONNECTED) {
                    observedDisconnected = true
                }
            } catch (e: Throwable) {
                Log.w(TAG, "disconnect flush during $reason failed", e)
                break
            }

            if (observedDisconnected && System.currentTimeMillis() >= minFlushEnd) {
                break
            }

            try {
                Thread.sleep(DISCONNECT_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }

        Log.d(TAG, "Disconnect flush complete ($reason, observedDisconnected=$observedDisconnected, took ${System.currentTimeMillis() - startedAt}ms)")
    }

    private fun destroyClient(c: Client, reason: String) {
        try {
            c.close()
        } catch (e: Throwable) {
            Log.w(TAG, "close during $reason failed", e)
        }
    }

    private fun launchNativeCommand(name: String, block: Client.() -> Unit) {
        clientCoroutineScope.launch {
            val c = client ?: return@launch
            try {
                c.block()
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.w(TAG, "$name failed", e)
            }
        }
    }

    /**
     * Runs [block] on the serialized native thread, behind whatever native
     * work is already queued. Used to release native resources a pending call
     * may still be reading — e.g. closing an [Identity] while a reconnect is
     * building its Client from it would be a use-after-free.
     */
    fun runOnNativeThread(block: () -> Unit) {
        clientCoroutineScope.launch { block() }
    }

    // Audio sink requested before a native client exists (or across
    // reconnects): re-attached to every freshly created native client
    private var pendingAudioSink: dev.tslib.AudioSink? = null

    fun setAudioSink(sink: dev.tslib.AudioSink?) {
        pendingAudioSink = sink
        launchNativeCommand("setAudioSink") {
            this.setAudioSink(sink)
        }
    }

    fun sendChannelMessage(msg: String) {
        launchNativeCommand("sendChannelMessage") {
            this.sendChannelMessage(msg)
        }
    }

    fun sendServerMessage(msg: String) {
        launchNativeCommand("sendServerMessage") {
            this.sendServerMessage(msg)
        }
    }

    fun sendPrivateMessage(userId: Int, msg: String) {
        launchNativeCommand("sendPrivateMessage") {
            this.sendPrivateMessage(userId, msg)
        }
    }

    fun sendPoke(userId: Int, msg: String) {
        launchNativeCommand("sendPoke") {
            this.sendPoke(userId, msg)
        }
    }

    /**
     * Route outgoing voice to an explicit whisper target set (TS3 密聊)。
     * Empty arrays restore normal channel talk. The capture pipeline keeps
     * calling [sendAudio] unchanged — routing happens on the native side.
     */
    fun setWhisperTargets(clients: IntArray, channels: LongArray) {
        launchNativeCommand("setWhisperTargets") {
            this.setWhisperTargets(clients, channels)
        }
    }

    /**
     * Whisper to whole server groups on top of [setWhisperTargets]. The server
     * resolves the members, so it keeps working as the membership changes.
     * An empty array removes the group targets.
     */
    fun setWhisperGroups(groups: LongArray) {
        launchNativeCommand("setWhisperGroups") {
            this.setWhisperGroups(groups)
        }
    }

    /** The server's server groups, sorted by id; empty until the server has answered the request sent on connect. */
    suspend fun getServerGroups(): List<TsGroup> = withContext(nativeDispatcher) {
        try {
            client?.serverGroups?.map { TsGroup(it.id, it.name, it.iconId) } ?: emptyList()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "getServerGroups failed", e)
            emptyList()
        }
    }

    /** The server's channel groups, sorted by id; requested and read like the server groups. */
    suspend fun getChannelGroups(): List<TsGroup> = withContext(nativeDispatcher) {
        try {
            client?.channelGroups?.map { TsGroup(it.id, it.name, it.iconId) } ?: emptyList()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "getChannelGroups failed", e)
            emptyList()
        }
    }

    /** Asks the server for its server group list again, for a panel that wants fresh names. */
    fun requestServerGroupList() {
        launchNativeCommand("requestServerGroupList") {
            this.requestServerGroupList()
        }
    }

    /** Asks the server for its channel group list again. */
    fun requestChannelGroupList() {
        launchNativeCommand("requestChannelGroupList") {
            this.requestChannelGroupList()
        }
    }

    fun moveToChannel(channelId: Long) {
        moveToChannel(channelId, null)
    }

    fun moveToChannel(channelId: Long, password: String?) {
        launchNativeCommand("moveToChannel") {
            // Sent as given — without a password unless the user already
            // typed one. The server's refusal is what makes the UI ask
            // (see [channelPasswordRequired]), so accounts allowed to ignore
            // channel passwords are never bothered
            passwordGate.moveAttempted(channelId, nowMs())
            this.moveToChannel(channelId, password)
        }
    }

    /**
     * Snapshot of connection quality from the native UDP layer
     * (rtt/rtt-dev in ms, loss fractions, per-second byte counts),
     * or null while not connected.
     */
    suspend fun getNetworkStats(): DoubleArray? = withContext(nativeDispatcher) {
        try {
            client?.getNetworkStats()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "getNetworkStats failed", e)
            null
        }
    }

    fun sendAudio(data: ByteArray, codec: Int) {
        launchNativeCommand("sendAudio") {
            this.sendAudio(data, codec)
        }
    }

    fun setInputMuted(muted: Boolean) {
        Log.i(TAG, "setInputMuted($muted) client=${if (client != null) "present" else "NULL"}")
        launchNativeCommand("setInputMuted") {
            submitSelfUpdate(SelfUpdate.INPUT_MUTED, muted.toString())
        }
    }

    /**
     * Our away status for this session, with an optional message. Away is a
     * status flag only; voice and text keep working. Going online clears the
     * flag and the message.
     */
    fun setAway(away: Boolean, message: String?) {
        launchNativeCommand("setAway") {
            submitSelfUpdate(SelfUpdate.AWAY, encodeAwayValue(away, message))
        }
    }

    /** A nickname for this session only: the identity file and the next connect keep their own. */
    fun setNickname(nickname: String) {
        launchNativeCommand("setNickname") {
            submitSelfUpdate(SelfUpdate.NICKNAME, nickname)
        }
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000

    /**
     * Queues a change about ourselves through [updateGate], which sends it
     * now, later, or not at all.
     */
    private fun submitSelfUpdate(kind: SelfUpdate, value: String) {
        when (updateGate.request(kind, value, nowMs())) {
            UpdateVerdict.SEND_NOW -> if (!sendSelfUpdate(kind, value)) scheduleSelfUpdateRetry()
            UpdateVerdict.DEFERRED -> scheduleSelfUpdateFlush()
            UpdateVerdict.UNCHANGED ->
                Log.d(TAG, "$kind update dropped: the server already has it")
        }
    }

    /**
     * Hands one change about ourselves to the native layer, and says whether
     * it went out.
     *
     * False when the native layer refused it, as it does while the native
     * layer is reconnecting; the gate has then taken the change back, so it
     * is still owed. Without that the gate counted a refused change as sent,
     * and the next `reconnected` dropped it as nothing new — the server kept
     * the old state until the user happened to change it again.
     */
    private fun sendSelfUpdate(kind: SelfUpdate, value: String): Boolean {
        val c = client
        if (c == null) {
            updateGate.sendFailed(kind)
            return false
        }
        return try {
            when (kind) {
                SelfUpdate.INPUT_MUTED -> c.setInputMuted(value.toBoolean())
                SelfUpdate.AWAY -> {
                    val (away, message) = decodeAwayValue(value)
                    c.setAway(away, message)
                }
                SelfUpdate.NICKNAME -> c.setNickname(value)
            }
            selfUpdateRefusals = 0
            true
        } catch (e: Throwable) {
            Log.w(TAG, "$kind update did not go out; it waits for the connection", e)
            updateGate.sendFailed(kind)
            selfUpdateRefusals++
            false
        }
    }

    /**
     * The server refused a command it was asked about with a return code,
     * which may have been a change about ourselves. By now the native layer
     * has taken a refused change back, so the member list shows what the
     * server holds: a change the gate still counts as sent that the list
     * does not show was not taken.
     *
     * Settled by value and not by return code — the native setters do not
     * say which code a change went out under, and what the native layer
     * sends again after a reconnect is not ours to know at all. The list is
     * read from the native layer rather than from the last refresh: that one
     * may still show the refused value.
     */
    private fun settleSelfUpdatesAfterRefusal() {
        val me = try {
            val c = client ?: return
            val id: Int? = c.clientId
            c.users?.firstOrNull { it != null && it.id == id }
        } catch (e: Throwable) {
            // Nothing to settle against; the gate keeps what it has
            Log.w(TAG, "Our own state could not be read after a refusal", e)
            return
        } ?: return
        updateGate.observed(SelfUpdate.INPUT_MUTED, me.isInputMuted.toString())
        updateGate.observed(SelfUpdate.AWAY, encodeAwayValue(me.isAway, me.awayMessage))
        updateGate.observed(SelfUpdate.NICKNAME, me.nickname ?: return)
        scheduleSelfUpdateFlush()
    }

    /**
     * A change that did not go out goes out again on its own only while the
     * connection is up: then the refusal was the native layer's own, and the
     * next slot may well take it. While the connection is down, the
     * `reconnected` event and the session replay are what bring it back — a
     * timer would only knock on a closed door until then. [MAX_SELF_UPDATE_RETRIES]
     * refusals in a row end it: something is wrong that waiting does not fix.
     */
    private fun scheduleSelfUpdateRetry() {
        if (_state.value == ConnectionState.CONNECTED && selfUpdateRefusals < MAX_SELF_UPDATE_RETRIES) {
            scheduleSelfUpdateFlush()
        }
    }

    /**
     * Hands [updateGate] its next waiting change once the slot is free. The
     * wait is a suspension, so the native thread keeps serving the event loop.
     */
    private fun scheduleSelfUpdateFlush() {
        updateFlushJob?.cancel()
        val dueAtMs = updateGate.nextDueAtMs() ?: return
        updateFlushJob = clientCoroutineScope.launch {
            delay((dueAtMs - nowMs()).coerceAtLeast(0L))
            val (kind, value) = updateGate.takeDue(nowMs()) ?: return@launch
            if (sendSelfUpdate(kind, value)) scheduleSelfUpdateFlush() else scheduleSelfUpdateRetry()
        }
    }

    /** The session is over: nothing is owed to it anymore and the next one starts clean. */
    private fun onSessionEnded() {
        updateFlushJob?.cancel()
        updateFlushJob = null
        selfUpdateRefusals = 0
        updateGate.forgetServerView()
        passwordGate.moveFinished()
    }

    suspend fun downloadFile(channelId: Long, path: String): ByteArray? {
        val waiter = downloadWaiters.register(channelId, path)
        val started = withContext(nativeDispatcher) {
            try {
                val c = client ?: return@withContext false
                c.downloadFile(channelId, path)
                true
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.w(TAG, "downloadFile failed for $path", e)
                false
            }
        }
        if (!started) {
            downloadWaiters.remove(channelId, path, waiter)
            return null
        }
        return downloadWaiters.await(channelId, path, waiter, timeoutMs = 10_000) {
            Log.w(TAG, "downloadFile await failed for $path", it)
        }
    }

    suspend fun listFiles(channelId: Long, path: String): List<TsFileEntry>? {
        val waiter = fileListWaiters.register(channelId, path)
        val started = withContext(nativeDispatcher) {
            try {
                val c = client ?: return@withContext false
                c.listFiles(channelId, path)
                true
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.w(TAG, "listFiles failed for $path", e)
                false
            }
        }
        if (!started) {
            fileListWaiters.remove(channelId, path, waiter)
            return null
        }
        return fileListWaiters.await(channelId, path, waiter, timeoutMs = 5_000) {
            Log.w(TAG, "listFiles await failed for $path", it)
        }
    }

    fun deleteFile(channelId: Long, name: String) {
        launchNativeCommand("deleteFile") {
            this.deleteFile(channelId, name)
        }
    }

    fun renameFile(channelId: Long, oldName: String, newName: String) {
        launchNativeCommand("renameFile") {
            this.renameFile(channelId, oldName, newName)
        }
    }

    fun createDirectory(channelId: Long, dirname: String) {
        launchNativeCommand("createDirectory") {
            this.createDirectory(channelId, dirname)
        }
    }

    fun queryChannelPermissions(channelId: Long) {
        launchNativeCommand("queryChannelPermissions") {
            this.queryChannelPermissions(channelId)
        }
    }

    private fun parseFileEntries(json: String): List<TsFileEntry> {
        return try {
            val arr = org.json.JSONArray(json)
            (0 until arr.length()).map { i ->
                val obj = arr.getJSONObject(i)
                TsFileEntry(
                    name = obj.getString("name"),
                    size = obj.getLong("size"),
                    datetime = obj.getLong("datetime"),
                    isFile = obj.getBoolean("is_file"),
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "parseFileEntries failed", e)
            emptyList()
        }
    }

    suspend fun uploadFile(channelId: Long, path: String, data: ByteArray, overwrite: Boolean = true): Boolean {
        val waiter = uploadWaiters.register(channelId, path)
        val started = withContext(nativeDispatcher) {
            try {
                val c = client ?: return@withContext false
                c.uploadFile(channelId, path, data, overwrite)
                true
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.w(TAG, "uploadFile failed for $path", e)
                false
            }
        }
        if (!started) {
            uploadWaiters.remove(channelId, path, waiter)
            return false
        }
        // 30s upload budget: a fast rejection is delivered as an event,
        // but a timeout is this caller's own business
        return uploadWaiters.await(channelId, path, waiter, timeoutMs = 30_000) {
            Log.w(TAG, "uploadFile await failed for $path", it)
        } ?: false
    }

    fun disconnect() {
        if (Thread.currentThread() == nativeThread) {
            disconnectOnNativeThread()
        } else {
            runBlocking(nativeDispatcher) {
                disconnectOnNativeThread()
            }
        }
    }
}
