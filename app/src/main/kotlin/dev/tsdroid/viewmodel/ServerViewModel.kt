package dev.tsdroid.viewmodel

import android.app.Application
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import dev.tsdroid.data.AppLog as Log
import android.widget.Toast
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.graphics.ImageBitmap
import dev.tsdroid.bridge.AvatarCache
import dev.tsdroid.bridge.AudioBridge
import dev.tsdroid.bridge.FileCache
import dev.tsdroid.bridge.IconCache
import dev.tsdroid.bridge.MicMode
import dev.tsdroid.bridge.QualitySnapshot
import dev.tsdroid.bridge.TsClient
import dev.tsdroid.bridge.TsFileEntry
import dev.tsdroid.bridge.VadGate
import dev.tsdroid.han.R
import dev.tsdroid.data.BookmarkStore
import dev.tsdroid.data.MessageStore
import dev.tsdroid.data.ServerErrorText
import dev.tsdroid.data.SettingsStore
import dev.tsdroid.data.Ts3FileLink
import dev.tsdroid.data.UserAudioStore
import dev.tsdroid.service.ReconnectBackoff
import dev.tsdroid.service.TsConnectionService
import dev.tsdroid.service.WhisperManager
import dev.tslib.Channel
import dev.tslib.ConnectionState
import dev.tslib.Event
import dev.tslib.ServerInfo
import dev.tslib.User
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class FileAttachment(
    val fileName: String,
    val fileSize: Long,
    val fileId: String,
    val isImage: Boolean,
    val channelId: Long = 0L,
    /** Server-side directory the file lives in ("/" = channel root). */
    val path: String = "/",
)

data class ChatMessage(
    val sender: String,
    val text: String,
    val timestamp: Long = System.currentTimeMillis(),
    val isMe: Boolean = false,
    val isPrivate: Boolean = false,
    val senderId: Int = 0,
    val fileAttachment: FileAttachment? = null,
)

sealed class DownloadState {
    data object Idle : DownloadState()
    data object Downloading : DownloadState()
    data class Done(val image: ImageBitmap?, val fileUri: android.net.Uri? = null) : DownloadState()
    data class Error(val message: String) : DownloadState()
}

/**
 * Current channel's file permission hints plus whether the server actually
 * reported them. With known=false a zero [hints] means "unknown", not
 * "denied" — UI must hide write operations but may still offer downloads.
 */
data class ChannelPermissionState(
    val hints: Long = 0L,
    val known: Boolean = false,
) {
    companion object {
        val UNKNOWN = ChannelPermissionState()
    }
}

class ServerViewModel(application: Application) : AndroidViewModel(application) {
    companion object {
        private const val TAG = "ServerViewModel"
        private const val PENDING_ECHO_WINDOW_MS = 5000L

        /** How long the post-reconnect channel rejoin waits for the channel list. */
        private const val REJOIN_CHANNEL_TIMEOUT_MS = 8_000L
        private const val REJOIN_CHANNEL_POLL_MS = 400L

        /**
         * Upper bounds for the in-memory image caches. A decoded preview is
         * up to ~6MB (1280px ARGB_8888), avatars/icons are small: keeping the
         * hot set bounded stops a long session in an image-heavy channel from
         * growing until the system kills the process. Evicted previews are
         * re-decoded from the on-disk cache on demand.
         */
        private const val MAX_DOWNLOAD_CACHE = 12
        private const val MAX_AVATAR_CACHE = 400
        private const val MAX_CHANNEL_ICON_CACHE = 200
    }

    /**
     * Own messages are echoed locally before the server confirms them. The
     * server echo marks the pending entry confirmed (accepted), so a command
     * error rolls back only still-unconfirmed echoes — failures of unrelated
     * commands (channel moves etc.) can no longer delete an accepted message.
     *
     * [message] is the exact instance appended to the history, so the rollback
     * removes that bubble and not "the first bubble with the same text": two
     * identical messages in different channels/tabs used to confuse the match.
     */
    private class PendingEcho(
        val target: String,
        val convKey: String?,
        val text: String,
        val at: Long,
        val message: ChatMessage,
    ) {
        var confirmed = false
    }
    private val pendingOwnEchoes = ArrayDeque<PendingEcho>()

    private fun confirmPendingEcho(text: String) {
        val idx = pendingOwnEchoes.indexOfFirst { !it.confirmed && it.text == text }
        if (idx >= 0) pendingOwnEchoes[idx].confirmed = true
    }

    private fun rollbackLastPendingEcho() {
        val now = System.currentTimeMillis()
        while (pendingOwnEchoes.isNotEmpty() && now - pendingOwnEchoes.first().at > PENDING_ECHO_WINDOW_MS) {
            pendingOwnEchoes.removeFirst()
        }
        val idx = pendingOwnEchoes.indexOfFirst { !it.confirmed }
        if (idx < 0) return
        val pending = pendingOwnEchoes.removeAt(idx)
        var removed = false
        if (pending.target == "channel") {
            val list = _channelMessages.value.toMutableList()
            if (list.remove(pending.message)) {
                _channelMessages.value = list
                removed = true
            }
        } else {
            val convKey = pending.convKey ?: return
            val existing = _privateMessages.value[convKey] ?: return
            val list = existing.toMutableList()
            if (list.remove(pending.message)) {
                _privateMessages.value = _privateMessages.value.toMutableMap().apply { put(convKey, list) }
                removed = true
            }
        }
        // Persist the rollback: without this the bubble came back after a
        // restart (the message was already written by the deferred save)
        if (removed) scheduleSave()
    }

    private val messageStore = MessageStore(application)
    private val bookmarkStore = BookmarkStore(application)
    private val settingsStore = SettingsStore(application)
    private val userAudioStore = UserAudioStore(application)
    private val iconCache = IconCache(application.cacheDir)
    private val avatarCache = AvatarCache(application.cacheDir)
    private val fileCache = FileCache(application)
    private var serverAddress: String? = null
    private var saveJob: Job? = null
    // In-memory cache: avoids re-reading from disk + re-decoding for the same
    // image. LRU-bounded (each entry may hold a decoded preview) and accessed
    // from both Main and the download coroutine, hence the lock.
    private val downloadCache = object : LinkedHashMap<String, StateFlow<DownloadState>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, StateFlow<DownloadState>>): Boolean =
            size > MAX_DOWNLOAD_CACHE
    }
    private val downloadCacheLock = Any()

    private val _previewImageBitmap = MutableStateFlow<ImageBitmap?>(null)
    val previewImageBitmap: StateFlow<ImageBitmap?> = _previewImageBitmap.asStateFlow()
    private val _previewImageName = MutableStateFlow<String?>(null)
    val previewImageName: StateFlow<String?> = _previewImageName.asStateFlow()

    private var tsClient: TsClient? = null
    private var audioBridge: AudioBridge? = null
    private var connectionService: TsConnectionService? = null

    // "channelId:codec:quality" of the last applied static encoder profile
    private var appliedAudioProfileKey: String? = null

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()

    // Raw users from the server (isTalking is maintained natively since
    // tslib 0.2.0 — snapshots reflect the live talk state)
    private val _rawUsers = MutableStateFlow<List<User>>(emptyList())

    // Set of currently talking user IDs. Mirrored from TsClient's StateFlow
    // (not assembled from the event stream): the native side folds talk
    // events into latest-value state so a dropped event cannot leave a user
    // shown as talking forever. Locally pruned when a client id disappears.
    private val _talkingUserIds = MutableStateFlow<Set<Int>>(emptySet())
    val talkingUserIds: StateFlow<Set<Int>> = _talkingUserIds.asStateFlow()

    // Subset of talking users whose current talk burst is a whisper —
    // drives the amber ring in the channel tree
    private val _whisperTalkingUserIds = MutableStateFlow<Set<Int>>(emptySet())
    val whisperTalkingUserIds: StateFlow<Set<Int>> = _whisperTalkingUserIds.asStateFlow()
    
    // Track local mic state for local user talking highlight
    private val _isLocalTalking = MutableStateFlow(false)

    private val _mutedUserIds = MutableStateFlow<Set<Int>>(emptySet())
    val mutedUserIds: StateFlow<Set<Int>> = _mutedUserIds.asStateFlow()

    // Whisper (密聊) state — bridged from WhisperManager

    // Users with isTalking patched from talk status events
    private val _users = MutableStateFlow<List<User>>(emptyList())
    val users: StateFlow<List<User>> = _users.asStateFlow()

    /**
     * Who is shown as speaking: the native talk flag, the event-derived set
     * and the local VAD union — the same set the patched [users] list carries.
     *
     * Exposed separately so a UI can drive the speaking indicator from it and
     * keep its roster-derived memoisation stable across talk flips: the users
     * flow re-emits on every start/stop, and rebuilding indexes and the
     * channel tree each time is the main remaining cost in a large channel.
     */
    private val _speakingUserIds = MutableStateFlow<Set<Int>>(emptySet())
    val speakingUserIds: StateFlow<Set<Int>> = _speakingUserIds.asStateFlow()

    private val _serverInfo = MutableStateFlow<ServerInfo?>(null)
    val serverInfo: StateFlow<ServerInfo?> = _serverInfo.asStateFlow()

    /** Address of the current/last connection, for the server info sheet. */
    val connectedAddress: String?
        get() = tsClient?.serverAddress ?: serverAddress

    private val _channelIcons = MutableStateFlow<Map<Long, ImageBitmap>>(emptyMap())
    val channelIcons: StateFlow<Map<Long, ImageBitmap>> = _channelIcons.asStateFlow()

    private val _avatars = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val avatars: StateFlow<Map<String, ImageBitmap>> = _avatars.asStateFlow()

    private val _channelMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val channelMessages: StateFlow<List<ChatMessage>> = _channelMessages.asStateFlow()

    // Private conversations are keyed by the peer's UID (stable across
    // reconnects), not by session client ids — clid-keyed history fragments
    // into duplicate tabs every time someone reconnects. Peers without a
    // uid fall back to a synthetic "clid:<n>" key.
    private val _privateMessages = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())
    val privateMessages: StateFlow<Map<String, List<ChatMessage>>> = _privateMessages.asStateFlow()

    // Separate PTT mode from actual mute state
    val micMode: StateFlow<MicMode> = settingsStore.micMode
        .stateIn(viewModelScope, SharingStarted.Eagerly, MicMode.PTT)

    val vadThresholdDb: StateFlow<Float> = settingsStore.vadThresholdDb
        .stateIn(viewModelScope, SharingStarted.Eagerly, VadGate.DEFAULT_THRESHOLD_DB)

    /** true = push-to-talk (hold), false = tap to toggle. */
    val isPttMode: StateFlow<Boolean> = micMode
        .map { it == MicMode.PTT }
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    /** Per-user volume (dB) for the current session, keyed by client id. */
    private val _userVolumes = MutableStateFlow<Map<Int, Float>>(emptyMap())
    val userVolumes: StateFlow<Map<Int, Float>> = _userVolumes.asStateFlow()

    // Persisted per-user audio settings (keyed by permanent uid), mirrored
    // onto session client ids in syncUserAudio()
    private val volumeByUid = HashMap<String, Float>()
    private val loadedVolumeUids = mutableSetOf<String>()
    private var persistedMutedUids = emptySet<String>()
    private var userAudioAddress: String? = null

    private val _isOutputMuted = MutableStateFlow(false)
    val isOutputMuted: StateFlow<Boolean> = _isOutputMuted.asStateFlow()

    /** Mirrors AudioBridge.isMuted so the home mic button follows overlay toggles. */
    private val _isMicMuted = MutableStateFlow(true)
    val isMicMuted: StateFlow<Boolean> = _isMicMuted.asStateFlow()

    // Stable placeholder so collectors before bindToService() don't get a
    // brand-new flow instance on every access
    private val _voiceInactiveFlow = MutableStateFlow(false)
    val isLocalVoiceActive: StateFlow<Boolean> get() = audioBridge?.isLocalVoiceActive ?: _voiceInactiveFlow

    private val _connectionState = MutableStateFlow(ConnectionState.CONNECTED)
    val connectionState: StateFlow<Int> = _connectionState.asStateFlow()

    // Connection quality (median/p95 RTT, loss, bandwidth) relayed from the
    // service's QualityMonitor; null before the first sample arrives
    private val _qualitySnapshot = MutableStateFlow<QualitySnapshot?>(null)
    val qualitySnapshot: StateFlow<QualitySnapshot?> = _qualitySnapshot.asStateFlow()

    /** Emits after a poke arrives so the UI can show in-app feedback. */
    private val _pokeEvents = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)
    val pokeEvents: SharedFlow<Pair<String, String>> = _pokeEvents.asSharedFlow()

    // Set once the session is truly over (manual disconnect or auto-reconnect
    // exhausted); the UI navigates away on it instead of on every disconnect
    private val _sessionClosed = MutableStateFlow(false)
    val sessionClosed: StateFlow<Boolean> = _sessionClosed.asStateFlow()

    private var reconnectJob: Job? = null

    val autoReconnect: StateFlow<Boolean> = bookmarkStore.autoReconnect
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // Unread message counters
    private val _unreadChannel = MutableStateFlow(0)
    val unreadChannel: StateFlow<Int> = _unreadChannel.asStateFlow()
    private val _unreadPrivate = MutableStateFlow<Map<String, Int>>(emptyMap())
    val unreadPrivate: StateFlow<Map<String, Int>> = _unreadPrivate.asStateFlow()

    val audioGain: StateFlow<Float> = settingsStore.audioGain
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0f)

    val micGain: StateFlow<Float> = settingsStore.micGain
        .stateIn(viewModelScope, SharingStarted.Eagerly, 1.0f)

    val showLinkThumbnails: StateFlow<Boolean> = settingsStore.showLinkThumbnails
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val autoLoadImages: StateFlow<Boolean> = settingsStore.autoLoadImages
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val enableFloatingWindow: StateFlow<Boolean> = settingsStore.enableFloatingWindow
        .stateIn(viewModelScope, SharingStarted.Eagerly, true)

    val animeBackground: StateFlow<Boolean> = settingsStore.animeBackground
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // File manager state
    private val _fileManagerOpen = MutableStateFlow(false)
    val fileManagerOpen: StateFlow<Boolean> = _fileManagerOpen.asStateFlow()

    private val _fileList = MutableStateFlow<List<TsFileEntry>>(emptyList())
    val fileList: StateFlow<List<TsFileEntry>> = _fileList.asStateFlow()

    private val _currentFilePath = MutableStateFlow("/")
    val currentFilePath: StateFlow<String> = _currentFilePath.asStateFlow()

    private val _fileManagerLoading = MutableStateFlow(false)
    val fileManagerLoading: StateFlow<Boolean> = _fileManagerLoading.asStateFlow()

    /** Permission hints for the current channel (bitflags from Channel.PERM_*) */
    val currentChannelPermissions: StateFlow<ChannelPermissionState> =
        combine(_channels, _rawUsers) { channels, users ->
            val myId = tsClient?.clientId ?: return@combine ChannelPermissionState.UNKNOWN
            val channelId = users.find { it.id == myId }?.channelId
                ?: return@combine ChannelPermissionState.UNKNOWN
            channels.find { it.id == channelId }?.let {
                ChannelPermissionState(it.permissionHints, it.permissionHintsKnown)
            } ?: ChannelPermissionState.UNKNOWN
        }.stateIn(viewModelScope, SharingStarted.Eagerly, ChannelPermissionState.UNKNOWN)

    // Track which channels we've already queried permissions for
    private val queriedPermChannels = mutableSetOf<Long>()

    // Track chat visibility to avoid incrementing unread for visible tab
    var isChatOpen = false
    var activeChatTab = 0
    var activePmKey: String? = null

    private var bound = false

    init {
        // Combine raw users + talking set to produce patched user list
        viewModelScope.launch {
            combine(_rawUsers, _talkingUserIds, _isLocalTalking) { users, talking, localTalking ->
                // A talk_status_stop event can get dropped (event buffer
                // overflow); prune ids that are no longer in the user list so
                // nobody is stuck showing as talking forever
                val liveIds = users.map { it.id }.toSet()
                val pruned = talking.intersect(liveIds)
                if (pruned.size != talking.size) _talkingUserIds.value = pruned
                val prunedWhisper = _whisperTalkingUserIds.value.intersect(liveIds)
                if (prunedWhisper.size != _whisperTalkingUserIds.value.size) {
                    _whisperTalkingUserIds.value = prunedWhisper
                }

                val myId = tsClient?.clientId

                val patched = patchTalkingFlags(
                    users = users,
                    talkingUserIds = pruned,
                    selfId = myId,
                    isSelfTalking = localTalking,
                )
                // Derived from the patched list so there is exactly one
                // definition of "speaking" in the app; the StateFlow drops
                // identical sets, so a flip costs one set build, not a
                // roster rebuild downstream
                _speakingUserIds.value = patched.asSequence()
                    .filter { it.isTalking }
                    .map { it.id }
                    .toSet()
                patched
            }.collect { _users.value = it }
        }
        // When current channel changes, query permissions if the server has
        // not reported them yet (known=false — zero bits then mean unknown,
        // not denied)
        viewModelScope.launch {
            combine(_channels, _rawUsers) { channels, users ->
                val myId = tsClient?.clientId ?: return@combine null
                val channelId = users.find { it.id == myId }?.channelId ?: return@combine null
                val known = channels.find { it.id == channelId }?.permissionHintsKnown ?: false
                channelId to known
            }.collect { pair ->
                val (channelId, known) = pair ?: return@collect
                if (!known && channelId !in queriedPermChannels) {
                    queriedPermChannels.add(channelId)
                    Log.i(TAG, "No permission hints for channel $channelId, querying permoverview...")
                    try {
                        tsClient?.queryChannelPermissions(channelId)
                    } catch (e: Exception) {
                        Log.e(TAG, "queryChannelPermissions failed", e)
                    }
                }
            }
        }
    }

    fun bindToService() {
        if (bound) return
        // Claim the bind up front: during the service-instance wait window a
        // second call would otherwise pass the guard and spawn duplicate
        // collectors (duplicated chat messages, double-counted unread)
        bound = true

        viewModelScope.launch {
            var attempts = 0
            while (TsConnectionService.instance == null && attempts < 50) {
                kotlinx.coroutines.delay(100)
                attempts++
            }
            
            val service = TsConnectionService.instance
            if (service == null) {
                Log.e(TAG, "Failed to bind to TsConnectionService: instance is null")
                bound = false
                return@launch
            }

            tsClient = service.tsClient
            audioBridge = service.audioBridge
            audioBridge?.setMutedUserIds(_mutedUserIds.value)
            audioBridge?.setMicMode(micMode.value)
            audioBridge?.setVadThresholdDb(vadThresholdDb.value)
            viewModelScope.launch {
                // Distinct + transition-aware: the StateFlow's placeholder
                // value and DataStore re-emissions must not be mistaken for
                // real mode switches
                var lastMode: MicMode? = null
                settingsStore.micMode.collect { mode ->
                    if (mode == lastMode) return@collect
                    val previous = lastMode
                    lastMode = mode
                    audioBridge?.setMicMode(mode)
                    // PTT borrows the mute flag as its transmit gate (hold =
                    // temporary unmute, release = restore). Entering PTT with
                    // the flag left false — e.g. after unmuting in VAD/Open —
                    // leaves the mic hot with no mute affordance in the main
                    // UI, so restore PTT's steady state on a real switch.
                    if (mode == MicMode.PTT && previous != null && previous != MicMode.PTT) {
                        audioBridge?.setMuted(true)
                    }
                }
            }
            viewModelScope.launch {
                settingsStore.vadThresholdDb.collect { audioBridge?.setVadThresholdDb(it) }
            }
            connectionService = service
            queriedPermChannels.clear()

            // Speaking state is latest-value state on the native side; mirror
            // it here. Pruning against the roster still happens in the users
            // collector below, so a client id that vanishes without a stop
            // event is cleaned up there.
            viewModelScope.launch {
                service.tsClient.talkingUserIds.collect { _talkingUserIds.value = it }
            }
            viewModelScope.launch {
                service.tsClient.whisperTalkingUserIds.collect { _whisperTalkingUserIds.value = it }
            }

            viewModelScope.launch {
                service.tsClient.channels.collect { channels ->
                    Log.d(TAG, "Channels updated: ${channels.size}")
                    _channels.value = channels
                    loadChannelIcons(channels)
                    // Backup trigger: the users flow's first emission can race
                    // clientId assignment — re-checking here makes the profile
                    // application self-healing (deduped by the profile key)
                    applyChannelAudioProfile()
                }
            }
            viewModelScope.launch {
                // `User.equals` includes the talk flag, so this flow emits on
                // every talk start/stop — several times a second in a busy
                // channel. Only roster changes need the avatar, per-user audio
                // and legacy-merge passes below; the speaking indicator is
                // carried by the patched list downstream.
                var lastRoster: Long? = null
                service.tsClient.users.collect { users ->
                    _rawUsers.value = users
                    val roster = rosterSignature(users)
                    if (roster != lastRoster) {
                        lastRoster = roster
                        loadAvatars(users)
                        syncUserAudio(users)
                        mergeLegacyConversations(users)
                    }
                    applyChannelAudioProfile()
                }
            }
            viewModelScope.launch {
                // The roster gate above only rescans on roster changes, but a
                // failed avatar download is cached negatively for a TTL: without
                // this timer that expiry is never observed and the picture stays
                // blank until someone happens to join or leave.
                while (isActive) {
                    delay(AvatarCache.NEGATIVE_TTL_MS)
                    val users = _rawUsers.value
                    if (users.isNotEmpty()) loadAvatars(users)
                }
            }
            viewModelScope.launch {
                var bookmarkUpdated = false
                service.tsClient.serverInfo.collect { info ->
                    _serverInfo.value = info
                    if (info != null && !bookmarkUpdated) {
                        bookmarkUpdated = true
                        val addr = serverAddress ?: service.tsClient.serverAddress ?: ""
                        if (addr.isNotEmpty()) {
                            bookmarkStore.updateServerInfo(addr, info.name, info.iconId)
                            // Download server icon if needed
                            if (info.iconId != 0L) {
                                iconCache.loadIcon(info.iconId, service.tsClient)
                            }
                        }
                    }
                }
            }
            viewModelScope.launch {
                service.tsClient.state.collect { state ->
                    _connectionState.value = state
                    if (state == ConnectionState.DISCONNECTED) tryAutoReconnect(service)
                }
            }
            viewModelScope.launch {
                service.qualityMonitor.snapshot.collect { _qualitySnapshot.value = it }
            }
            viewModelScope.launch {
                service.tsClient.events.collect { handleEvent(it) }
            }
            // Chat messages arrive on a replayed flow: events emitted between
            // connection and this subscription are replayed instead of lost.
            viewModelScope.launch {
                service.tsClient.chatEvents.collect { handleEvent(it) }
            }
            viewModelScope.launch {
                service.tsClient.commandErrors.collect { error ->
                    val text = ServerErrorText.localized(
                        getApplication(),
                        error.code,
                        error.message,
                    ).ifEmpty { error.message }
                    withContext(Dispatchers.Main) {
                        Toast.makeText(getApplication(), text, Toast.LENGTH_SHORT).show()
                    }
                    rollbackLastPendingEcho()
                }
            }
            // Load persisted messages and the unread badges that go with them
            viewModelScope.launch {
                val addr = service.tsClient.serverAddress
                if (!addr.isNullOrEmpty()) {
                    serverAddress = addr
                    // Reading and parsing the history is disk I/O plus a JSON
                    // parse of up to 500 messages per conversation — keep it
                    // off Main, where it used to stall the screen entry
                    val stored = withContext(Dispatchers.IO) { messageStore.load(addr) }
                    if (stored.channelMessages.isNotEmpty()) _channelMessages.value = stored.channelMessages.map { migrateMessage(it) }
                    if (stored.privateMessages.isNotEmpty()) _privateMessages.value = stored.privateMessages.mapValues { (_, msgs) -> msgs.map { migrateMessage(it) } }
                    if (stored.unreadChannel > 0) _unreadChannel.value = stored.unreadChannel
                    if (stored.unreadPrivate.isNotEmpty()) _unreadPrivate.value = stored.unreadPrivate
                }
            }
            // Start audio capture if not already running
            if (!service.audioBridge.isCapturing.value) {
                service.audioBridge.startCapture(viewModelScope)
            }
            // Apply persisted audio gain
            service.audioBridge.gainFactor = audioGain.value
            // Observe audio gain changes and apply live
            viewModelScope.launch {
                audioGain.collect { gain ->
                    service.audioBridge.gainFactor = gain
                }
            }
            // Apply persisted mic gain
            service.audioBridge.micGainFactor = micGain.value
            viewModelScope.launch {
                micGain.collect { gain ->
                    service.audioBridge.micGainFactor = gain
                }
            }
            // Observe audio state for local talking status
            viewModelScope.launch {
                service.audioBridge.isLocalVoiceActive.collect { _isLocalTalking.value = it }
            }
            viewModelScope.launch {
                service.audioBridge.isOutputMuted.collect { _isOutputMuted.value = it }
            }
            viewModelScope.launch {
                service.audioBridge.isMuted.collect { _isMicMuted.value = it }
            }

            // Start event loop (guarded by AtomicBoolean — safe if already running)
            service.tsClient.startEventLoop()
        }
    }

    private fun loadChannelIcons(channels: List<Channel>) {
        val client = tsClient ?: return
        val iconIds = channels.mapNotNull { ch ->
            if (ch.iconId != 0L) ch.iconId else null
        }.distinct()

        for (iconId in iconIds) {
            if (iconCache.getIcon(iconId) != null) {
                // Already in memory, make sure it's in the flow
                continue
            }
            viewModelScope.launch {
                iconCache.loadIcon(iconId, client)
                val icon = iconCache.getIcon(iconId)
                if (icon != null) {
                    _channelIcons.value = boundedAppend(_channelIcons.value, iconId, icon, MAX_CHANNEL_ICON_CACHE)
                }
            }
        }
        // Also emit icons already cached in memory
        val cached = mutableMapOf<Long, ImageBitmap>()
        for (iconId in iconIds) {
            iconCache.getIcon(iconId)?.let { cached[iconId] = it }
        }
        if (cached.isNotEmpty() && cached != _channelIcons.value) {
            _channelIcons.value = boundMap(_channelIcons.value + cached, MAX_CHANNEL_ICON_CACHE)
        }
    }

    /**
     * Cheap identity of a roster: per user the client id, permanent uid,
     * channel and avatar id — everything the gated passes below react to.
     * A 64-bit mix is enough: a collision would only delay an avatar or
     * volume refresh until the next real roster change.
     */
    private fun rosterSignature(users: List<User>): Long = rosterSignatureOf(users)

    private fun loadAvatars(users: List<User>) {
        val client = tsClient ?: return
        for (user in users) {
            val uid = user.uid ?: continue
            if (uid.isEmpty()) continue
            if (user.isQuery) continue
            val avatarId = user.avatarId
            if (avatarId.isNullOrEmpty()) continue  // no avatar on server
            // Cache entries carry the avatar id: a changed avatar is a cache
            // miss instead of a permanent hit on the old bitmap
            if (avatarCache.getAvatar(uid, avatarId) != null) continue
            if (avatarCache.hasNoAvatar(uid, avatarId)) continue
            Log.d(TAG, "loadAvatars: launching download for ${user.nickname}")
            viewModelScope.launch {
                avatarCache.loadAvatar(uid, avatarId, client)
                val avatar = avatarCache.getAvatar(uid, avatarId)
                if (avatar != null) {
                    // Flags the uid as present in the flow; the avatar cache
                    // owns the bitmap, the flow only mirrors the visible set
                    _avatars.value = boundedAppend(_avatars.value, uid, avatar, MAX_AVATAR_CACHE)
                    Log.i(TAG, "loadAvatars: avatar loaded for ${user.nickname}")
                }
            }
        }
    }

    /**
     * Append one entry to an insertion-ordered map while keeping at most
     * [max] entries. `+` preserves iteration order and appends, so dropping
     * from the front evicts the least recently added value.
     */
    private fun <K, V> boundedAppend(map: Map<K, V>, key: K, value: V, max: Int): Map<K, V> =
        boundMap(map + (key to value), max)

    private fun <K, V> boundMap(map: Map<K, V>, max: Int): Map<K, V> {
        if (map.size <= max) return map
        val out = LinkedHashMap<K, V>(max * 2)
        for (entry in map.entries.drop(map.size - max)) out[entry.key] = entry.value
        return out
    }

    private fun handleEvent(event: Event) {
        try {
            when (event.type) {
                "poked" -> {
                    val pokerName = event.data["poker_name"] as? String ?: return
                    val message = event.data["message"] as? String ?: ""
                    Log.i(TAG, "Poked by $pokerName: $message")
                    _pokeEvents.tryEmit(pokerName to message)
                }
                "talk_status_start", "talk_status_stop" -> {
                    // Folded into TsClient's StateFlows and mirrored from
                    // there — see the collection in bindToService. Ignored
                    // here so the two paths cannot disagree.
                }
                "text_message" -> {
                    try {
                        // Safely extract message data with null checks
                        val target = event.data["target"] as? String
                        val sender = event.data["sender_name"] as? String
                        val senderId = (event.data["sender_id"] as? Number)?.toInt()
                        val text = event.data["message"] as? String

                        // Skip invalid messages early
                        if (target == null || sender == null || text == null) {
                            Log.w(TAG, "Invalid text_message: missing required fields")
                            return
                        }

                        // Server-side errors (flood/abuse protection etc.)
                        // surface as text_message without a real third-party
                        // sender. Only filter them there — otherwise regular
                        // user messages mentioning these words are dropped.
                        val myId = tsClient?.clientId
                        if ((senderId == null || senderId == myId) &&
                            (
                                text.contains("滥用保护") ||
                                text.contains("abuse protection") ||
                                text.contains("flood protection") ||
                                text.contains("spam protection") ||
                                text.contains("Cannot perform this action due to") ||
                                text.contains("无法采取此动作") ||
                                text.contains("Action currently not possible")
                            )
                        ) {
                            Log.i(TAG, "Skipping system abuse protection message: $text")
                            return
                        }

                        // Log safely with truncation to avoid huge strings
                        val safeText = if (text.length > 200) text.take(200) + "..." else text
                        Log.d(TAG, "Text message: target=$target sender=$sender text=$safeText")

                        // Skip our own messages — we already added them locally.
                        // The echo also proves the server accepted the send.
                        if (myId != null && senderId == myId) {
                            confirmPendingEcho(text)
                            return
                        }

                        // Safely parse file attachment with extra protection
                        val attachment = try {
                            if (text.length > 10000) {
                                Log.w(TAG, "Message too long, skipping file attachment parsing")
                                null
                            } else {
                                parseFileAttachment(text)
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error parsing file attachment", e)
                            null
                        }

                        // Use original text if attachment parsing fails, display safely
                        val displayText = if (attachment != null) {
                            attachment.fileName
                        } else {
                            // Sanitize text to avoid display issues
                            text.replace("\u0000", "").trim()
                        }

                        // Safely process based on message target
                        try {
                            when (target) {
                                "private" -> {
                                    val id = senderId ?: run {
                                        Log.w(TAG, "Private message without sender ID")
                                        return
                                    }
                                    val convKey = conversationKeyForClid(id)

                                    // Safely create and add message
                                    val msg = ChatMessage(
                                        sender = sender,
                                        text = displayText,
                                        isPrivate = true,
                                        senderId = id,
                                        fileAttachment = attachment
                                    )

                                    val current = _privateMessages.value.toMutableMap()
                                    val existingMessages = current[convKey] ?: emptyList()
                                    current[convKey] = existingMessages + msg
                                    _privateMessages.value = current

                                    scheduleSave()

                                    // Only increment if chat is closed or not on this conversation
                                    if (!isChatOpen || activeChatTab != 1 || activePmKey != convKey) {
                                        val unread = _unreadPrivate.value.toMutableMap()
                                        val currentUnread = unread[convKey] ?: 0
                                        unread[convKey] = currentUnread + 1
                                        _unreadPrivate.value = unread
                                    }
                                }
                                "channel" -> {
                                    // Safely create and add channel message
                                    val msg = ChatMessage(
                                        sender = sender,
                                        text = displayText,
                                        fileAttachment = attachment,
                                    )

                                    val currentChannelMessages = _channelMessages.value
                                    _channelMessages.value = currentChannelMessages + msg

                                    scheduleSave()

                                    // Only increment if chat is closed or not on channel tab
                                    if (!isChatOpen || activeChatTab != 0) {
                                        val currentUnread = _unreadChannel.value
                                        _unreadChannel.value = currentUnread + 1
                                    }
                                }
                                else -> {
                                    Log.w(TAG, "Unknown message target: $target")
                                }
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "Error adding message to UI", e)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "Error processing text_message event", e)
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in handleEvent", e)
        }
    }

    private fun parseFileAttachment(text: String): FileAttachment? {
        // TS5 MyTeamSpeak JSON format
        if (text.startsWith("{\"msg_type\":")) {
            return try {
                val json = org.json.JSONObject(text)
                if (json.optString("msg_type") != "ts.file.myts") return null
                val fileName = json.optString("file_name", "")
                val fileSize = json.optLong("file_size", 0)
                val fileId = json.optString("file_id", "")
                if (fileName.isEmpty() || fileId.isEmpty()) return null
                val ext = fileName.substringAfterLast('.', "").lowercase()
                val isImage = ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
                FileAttachment(fileName, fileSize, fileId, isImage)
            } catch (_: Exception) { null }
        }
        // TS3 file transfer URL format: ts3file://host?port=...&channel=...&path=...&filename=...&size=...
        val link = Ts3FileLink.parse(text) ?: return null
        val ext = link.fileName.substringAfterLast('.', "").lowercase()
        val isImage = ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
        return FileAttachment(
            fileName = link.fileName,
            fileSize = link.size,
            fileId = "",
            isImage = isImage,
            channelId = link.channelId,
            path = link.path,
        )
    }

    /** Re-parse old saved messages that contain ts3file:// but have no fileAttachment. */
    private fun migrateMessage(msg: ChatMessage): ChatMessage {
        if (msg.fileAttachment != null) return msg
        val attachment = parseFileAttachment(msg.text) ?: return msg
        return msg.copy(text = attachment.fileName, fileAttachment = attachment)
    }

    fun setChatState(open: Boolean, tab: Int, pmKey: String? = null) {
        isChatOpen = open
        activeChatTab = tab
        activePmKey = pmKey
        // Clear unread for the now-visible tab
        if (open) {
            if (tab == 0) clearUnreadChannel()
            else if (tab == 1 && pmKey != null) clearUnreadPrivateUser(pmKey)
        }
    }

    fun clearUnreadChannel() {
        if (_unreadChannel.value != 0) {
            _unreadChannel.value = 0
            scheduleSave()
        }
    }

    fun clearUnreadPrivateUser(convKey: String) {
        val unread = _unreadPrivate.value.toMutableMap()
        if (unread.remove(convKey) != null) {
            _unreadPrivate.value = unread
            scheduleSave()
        }
    }

    /**
     * True while chat commands can actually reach the server. During the
     * native reconnect window `launchNativeCommand` silently drops commands
     * (client == null), so appending the message locally would show a bubble
     * nobody received and nothing would roll it back.
     */
    private fun canSendChat(): Boolean =
        tsClient != null && _connectionState.value == ConnectionState.CONNECTED

    private fun notifyChatNotConnected() {
        viewModelScope.launch {
            withContext(Dispatchers.Main) {
                Toast.makeText(
                    getApplication(),
                    getApplication<Application>().getString(R.string.chat_not_connected),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    /** Returns false when the message was not sent (and not recorded). */
    fun sendChannelMessage(text: String): Boolean {
        if (text.isBlank()) return false
        if (!canSendChat()) {
            notifyChatNotConnected()
            return false
        }
        tsClient?.sendChannelMessage(text)
        val msg = ChatMessage(
            sender = getApplication<Application>().getString(R.string.me_sender), text = text, isMe = true,
        )
        _channelMessages.value = _channelMessages.value + msg
        pendingOwnEchoes.addLast(PendingEcho("channel", null, text, System.currentTimeMillis(), msg))
        scheduleSave()
        return true
    }

    fun sendPrivateMessage(userId: Int, text: String) {
        sendPrivateMessageToConversation(conversationKeyForClid(userId), text)
    }

    /**
     * Send into the conversation identified by [convKey]. The peer's current
     * client id is resolved at send time — a uid-keyed conversation follows
     * the person across their own reconnects.
     */
    /** Returns false when the message was not sent (and not recorded). */
    fun sendPrivateMessageToConversation(convKey: String, text: String): Boolean {
        if (text.isBlank()) return false
        val clid = resolveClid(convKey)
        if (clid == null) {
            viewModelScope.launch {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    Toast.makeText(getApplication(), getApplication<Application>().getString(R.string.pm_target_offline), Toast.LENGTH_SHORT).show()
                }
            }
            return false
        }
        if (!canSendChat()) {
            notifyChatNotConnected()
            return false
        }
        tsClient?.sendPrivateMessage(clid, text)
        val msg = ChatMessage(
            sender = getApplication<Application>().getString(R.string.me_sender), text = text, isMe = true, isPrivate = true, senderId = clid,
        )
        val current = _privateMessages.value.toMutableMap()
        current[convKey] = (current[convKey] ?: emptyList()) + msg
        _privateMessages.value = current
        pendingOwnEchoes.addLast(PendingEcho("private", convKey, text, System.currentTimeMillis(), msg))
        scheduleSave()
        return true
    }

    /**
     * Poke a user by their current client id, with an optional message.
     * The "sent" toast is optimistic — a server-side rejection (e.g.
     * insufficient poke power) surfaces via the shared command-error toast.
     */
    fun sendPoke(clid: Int, message: String) {
        tsClient?.sendPoke(clid, message) ?: return
        viewModelScope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                Toast.makeText(getApplication(), getApplication<Application>().getString(R.string.poke_sent), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** Conversation key for a client id: uid when known, else "clid:<n>". */
    fun conversationKeyForClid(clid: Int): String {
        return _rawUsers.value.find { it.id == clid }?.uid?.takeIf { it.isNotEmpty() } ?: "clid:$clid"
    }

    fun conversationKeyFor(user: User): String {
        return user.uid?.takeIf { it.isNotEmpty() } ?: "clid:${user.id}"
    }

    private fun resolveClid(convKey: String): Int? {
        return if (convKey.startsWith("clid:")) {
            convKey.removePrefix("clid:").toIntOrNull()
        } else {
            _rawUsers.value.find { it.uid == convKey }?.id
        }
    }

    // ── Whisper (密聊) ──────────────────────────────────────────

    fun toggleWhisper(clid: Int) {
        if (_rawUsers.value.none { it.id == clid }) return
        WhisperManager.toggleWhisper(conversationKeyForClid(clid))
    }

    /** Top-bar whisper toggle: the stored target is already a conversation key. */
    fun toggleWhisperKey(targetKey: String) {
        WhisperManager.toggleWhisper(targetKey)
    }

    /** Local user id, or null before the connection is established. */
    val myClientId: Int?
        get() = tsClient?.clientId

    /** Returns false when the whisper text could not be sent right now. */
    fun sendWhisperMessage(text: String): Boolean {
        if (text.isBlank()) return false
        if (!canSendChat()) {
            notifyChatNotConnected()
            return false
        }
        WhisperManager.sendWhisperMessage(text)
        return true
    }

    val whisperCandidateUsers: List<User>
        get() = _users.value.filter { it.id != tsClient?.clientId }

    fun moveToChannel(channelId: Long) {
        moveToChannel(channelId, null)
    }

    fun moveToChannel(channelId: Long, password: String?) {
        tsClient?.moveToChannel(channelId, password)
    }

    /** The server info sheet polls counters only while it is open. */
    fun setServerInfoPolling(enabled: Boolean) {
        tsClient?.setServerVariablesPolling(enabled)
    }

    fun setAudioGain(gain: Float) {
        audioBridge?.gainFactor = gain
        viewModelScope.launch { settingsStore.setAudioGain(gain) }
    }

    fun setShowLinkThumbnails(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setShowLinkThumbnails(enabled) }
    }

    fun setAutoLoadImages(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setAutoLoadImages(enabled) }
    }

    fun setEnableFloatingWindow(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setEnableFloatingWindow(enabled) }
    }

    fun setAnimeBackground(enabled: Boolean) {
        viewModelScope.launch { settingsStore.setAnimeBackground(enabled) }
    }

    /** Mute state to restore when a PTT press ends (overlay unmutes survive). */
    private var prePttMicMuted = true

    /** True while a PTT press has the mic open; see [setPushToTalk]. */
    private var pttHeld = false

    /**
     * Push-to-talk press/release. Both calls are idempotent so every teardown
     * path can safely re-assert "released": the gesture's own `finally`, the
     * screen's DisposableEffect, and a duplicate release all converge on the
     * same state, and a release without an outstanding press never overwrites
     * the real mute state (it would otherwise re-mute a user who never used
     * PTT).
     */
    fun setPushToTalk(pressed: Boolean) {
        val bridge = audioBridge ?: return
        if (pressed) {
            if (pttHeld) return
            // PTT only overrides the mute while held
            prePttMicMuted = bridge.isMuted.value
            pttHeld = true
            bridge.setMuted(false)
        } else {
            if (!pttHeld) return
            pttHeld = false
            bridge.setMuted(prePttMicMuted)
        }
    }

    /** Same switch as the floating window / notification: flips the real mute state. */
    fun toggleMicMute() {
        audioBridge?.toggleMute()
    }

    fun toggleOutputMute() {
        audioBridge?.toggleOutputMute()
    }

    fun toggleMuteUser(clientId: Int) {
        val user = _rawUsers.value.find { it.id == clientId }
        if (user == null || user.uid.isNullOrEmpty()) {
            // No permanent identity to persist against — session-only fallback
            val updated = if (clientId in _mutedUserIds.value) {
                _mutedUserIds.value - clientId
            } else {
                _mutedUserIds.value + clientId
            }
            _mutedUserIds.value = updated
            audioBridge?.setMutedUserIds(updated)
            return
        }
        val addr = tsClient?.serverAddress ?: return
        val nowMuted = user.uid !in persistedMutedUids
        persistedMutedUids = if (nowMuted) persistedMutedUids + user.uid else persistedMutedUids - user.uid
        viewModelScope.launch {
            userAudioStore.setMuted(addr, user.uid, if (nowMuted) true else null)
        }
        syncUserAudio(_rawUsers.value)
    }

    /**
     * Apply a per-user volume as a linear multiplier (1.0 = unity). Drag
     * updates pass commit=false (bridge only); the final value is committed
     * with commit=true to persist it for future sessions.
     */
    fun setUserVolumeFactor(clientId: Int, factor: Float, commit: Boolean) {
        audioBridge?.setUserGainFactor(clientId, factor)
        _userVolumes.value = if (factor == 1f) _userVolumes.value - clientId else _userVolumes.value + (clientId to factor)
        if (!commit) return
        val user = _rawUsers.value.find { it.id == clientId } ?: return
        val addr = tsClient?.serverAddress ?: return
        if (user.uid.isNullOrEmpty()) return
        if (factor == 1f) volumeByUid.remove(user.uid) else volumeByUid[user.uid] = factor
        viewModelScope.launch {
            userAudioStore.setVolumeFactor(addr, user.uid, if (factor == 1f) null else factor)
        }
    }

    /**
     * Apply the static per-channel encoder profile when our own channel (or
     * its codec/quality as reported by the server) changes. Pure table
     * lookup in [AudioProfiles] — no runtime adaptation. Called from both
     * the users and channels collectors; the profile key dedupes repeats.
     */
    private fun applyChannelAudioProfile() {
        val client = tsClient ?: return
        val myId = client.clientId ?: return
        val channelId = _rawUsers.value.find { it.id == myId }?.channelId ?: return
        val channel = client.channels.value.find { it.id == channelId } ?: return
        val key = "${channel.id}:${channel.codec}:${channel.codecQuality}"
        if (key == appliedAudioProfileKey) return
        appliedAudioProfileKey = key
        audioBridge?.applyChannelProfile(channel.codecQuality.toInt(), channel.codec.toInt())
    }

    /**
     * Mirror persisted per-user volume/mute (keyed by permanent uid) onto the
     * current session's client ids and the audio bridge. Called on every
     * users-list update; also prunes bridge state of departed clients.
     */
    private fun syncUserAudio(users: List<User>) {
        val bridge = audioBridge ?: return
        val addr = tsClient?.serverAddress ?: return
        val myId = tsClient?.clientId
        if (userAudioAddress != addr) {
            userAudioAddress = addr
            volumeByUid.clear()
            loadedVolumeUids.clear()
            persistedMutedUids = emptySet()
        }
        viewModelScope.launch {
            for (user in users) {
                if (user.id == myId || user.uid.isNullOrEmpty() || user.uid in loadedVolumeUids) continue
                loadedVolumeUids.add(user.uid)
                userAudioStore.volumeFactor(addr, user.uid)?.let { volumeByUid[user.uid] = it }
                if (userAudioStore.muted(addr, user.uid) == true) {
                    persistedMutedUids = persistedMutedUids + user.uid
                }
            }
            val uidToClientId = users.filter { !it.uid.isNullOrEmpty() }.associate { it.uid to it.id }
            val derived = volumeByUid.entries.mapNotNull { (uid, factor) ->
                uidToClientId[uid]?.let { it to factor }
            }.toMap()
            // In-flight (uncommitted) slider drags win over persisted values,
            // so a users-list refresh mid-drag cannot snap the slider back
            _userVolumes.value = derived + _userVolumes.value.filterKeys { clientId ->
                clientId in uidToClientId.values
            }
            val mutedClientIds = users.filter { it.uid in persistedMutedUids }.map { it.id }.toSet()
            _mutedUserIds.value = mutedClientIds
            bridge.setMutedUserIds(mutedClientIds)
            for ((uid, factor) in volumeByUid) {
                uidToClientId[uid]?.let { bridge.setUserGainFactor(it, factor) }
            }
            bridge.pruneUsers(users.map { it.id }.toSet())
        }
    }

    /**
     * History saved before UID-keying used "clid:<n>" conversation keys,
     * which fragment whenever the peer reconnects. When the peer is online
     * we now know the clid→uid mapping, so fold each legacy conversation
     * into the peer's uid conversation (messages and unread badge).
     */
    private fun mergeLegacyConversations(users: List<User>) {
        val legacyKeys = _privateMessages.value.keys.filter { it.startsWith("clid:") }
        for (key in legacyKeys) {
            val clid = key.removePrefix("clid:").toIntOrNull() ?: continue
            val uid = users.find { it.id == clid }?.uid?.takeIf { it.isNotEmpty() } ?: continue

            val current = _privateMessages.value.toMutableMap()
            val legacyMsgs = current.remove(key) ?: continue
            current[uid] = ((current[uid] ?: emptyList()) + legacyMsgs).sortedBy { it.timestamp }
            _privateMessages.value = current

            val unread = _unreadPrivate.value.toMutableMap()
            val legacyUnread = unread.remove(key) ?: 0
            if (legacyUnread > 0) unread[uid] = (unread[uid] ?: 0) + legacyUnread
            _unreadPrivate.value = unread

            Log.i(TAG, "Merged legacy conversation $key into $uid (${legacyMsgs.size} messages)")
            scheduleSave()
        }
    }

    private fun currentChannelId(): Long {
        val myId = tsClient?.clientId ?: return 0
        return _rawUsers.value.find { it.id == myId }?.channelId ?: 0
    }

    fun uploadAndSendFile(fileName: String, data: ByteArray, isPrivate: Boolean, targetKey: String?) {
        val client = tsClient ?: return
        val channelId = currentChannelId()
        if (channelId == 0L) return
        val targetClid = if (isPrivate) targetKey?.let { resolveClid(it) } else null
        if (isPrivate && targetClid == null) {
            viewModelScope.launch {
                withContext(Dispatchers.Main) {
                    Toast.makeText(getApplication(), getApplication<Application>().getString(R.string.pm_target_offline), Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        viewModelScope.launch {
            // Sharing into the channel root must not silently overwrite a
            // different file that happens to share the name: that is
            // irreversible for everyone else in the channel. Probe the
            // directory, pick a free name, and upload without overwrite as
            // the final guard (a failed probe keeps the plain name, and the
            // server then rejects the duplicate instead of clobbering it).
            val uploadedName = uniqueUploadName(client, channelId, "/", fileName)
            val path = "/$uploadedName"
            val success = client.uploadFile(channelId, path, data, overwrite = false)
            if (success) {
                val addr = serverAddress ?: "localhost"
                val host = addr.substringBefore(':')
                val port = addr.substringAfter(':', "9987")
                val fileDateTime = System.currentTimeMillis() / 1000
                val ts3Url = Ts3FileLink.build(host, port, channelId, "/", uploadedName, data.size.toLong(), fileDateTime)

                val ext = uploadedName.substringAfterLast('.', "").lowercase()
                val isImage = ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
                val attachment = FileAttachment(uploadedName, data.size.toLong(), fileId = "", isImage, channelId = channelId)
                val meSender = getApplication<Application>().getString(R.string.me_sender)

                if (isPrivate && targetClid != null && targetKey != null) {
                    tsClient?.sendPrivateMessage(targetClid, ts3Url)
                    val msg = ChatMessage(sender = meSender, text = uploadedName, isMe = true, isPrivate = true, senderId = targetClid, fileAttachment = attachment)
                    val current = _privateMessages.value.toMutableMap()
                    current[targetKey] = (current[targetKey] ?: emptyList()) + msg
                    _privateMessages.value = current
                } else {
                    tsClient?.sendChannelMessage(ts3Url)
                    val msg = ChatMessage(sender = meSender, text = uploadedName, isMe = true, fileAttachment = attachment)
                    _channelMessages.value = _channelMessages.value + msg
                }
                scheduleSave()
            } else {
                // overwrite=false means the server can legitimately reject the
                // upload (no browse permission to pick a free name, someone
                // created the same name in between, a policy denying
                // overwrite). Without this branch the user tapped send and
                // nothing happened at all — no bubble, no log, no toast.
                Log.w(TAG, "uploadAndSendFile: upload rejected (channel=$channelId path=$path)")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        getApplication(),
                        getApplication<Application>().getString(R.string.upload_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    /**
     * A file name that does not exist yet in [dir] of [channelId], adding a
     * " (2)", " (3)"… suffix before the extension. Returns [fileName]
     * unchanged when the directory cannot be listed (the caller then uploads
     * without overwrite, so a collision fails instead of destroying data).
     */
    private suspend fun uniqueUploadName(
        client: TsClient,
        channelId: Long,
        dir: String,
        fileName: String,
    ): String {
        val existing = client.listFiles(channelId, dir)?.map { it.name }?.toSet() ?: return fileName
        if (fileName !in existing) return fileName
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val ext = if (dot > 0) fileName.substring(dot) else ""
        for (i in 2..999) {
            val candidate = "$base ($i)$ext"
            if (candidate !in existing) return candidate
        }
        return "$base-${System.currentTimeMillis()}$ext"
    }

    fun downloadAttachment(attachment: FileAttachment): StateFlow<DownloadState> {
        val channelId = if (attachment.channelId != 0L) attachment.channelId else currentChannelId()
        // The cache key must identify the server completely: two servers on
        // the same host with different ports used to share attachments
        val serverKey = serverCacheKey()
        // The server path carries the directory: a file shared from /music
        // must be requested as /music/song.mp3 (asking for /song.mp3 fails),
        // and identical names in different directories must not share a
        // cache slot.
        val remotePath = Ts3FileLink.filePath(attachment.path, attachment.fileName)
        val cachePath = "ch$channelId/" + (remotePath ?: attachment.fileName.trimStart('/')).trimStart('/')
        val cacheKey = "$serverKey/$cachePath"

        // Return existing in-memory result if already loaded
        val cachedState = synchronized(downloadCacheLock) { downloadCache[cacheKey] }
        if (cachedState != null && cachedState.value is DownloadState.Done) return cachedState

        val state = MutableStateFlow<DownloadState>(DownloadState.Downloading)
        if (remotePath == null) {
            // Unusable path or file name in the message: refuse rather than
            // silently asking the channel root for a different file
            state.value = DownloadState.Error(getApplication<Application>().getString(R.string.download_failed))
            return state
        }
        val client = tsClient ?: run {
            state.value = DownloadState.Error(getApplication<Application>().getString(R.string.error_not_connected))
            return state
        }

        // The channelId comes from the sender's message text; refuse targets
        // that don't exist on this server so a crafted link can't make the
        // client pull files from an arbitrary channel. An empty (not yet
        // synced) channel list must not be treated as "anything goes".
        if (attachment.channelId != 0L && _channels.value.none { it.id == attachment.channelId }) {
            state.value = DownloadState.Error(getApplication<Application>().getString(R.string.download_failed))
            return state
        }

        synchronized(downloadCacheLock) { downloadCache[cacheKey] = state }

        viewModelScope.launch(Dispatchers.IO) {
            // Check disk cache first
            val cached = fileCache.get(serverKey, cachePath)
            val bytes = cached ?: client.downloadFile(channelId, remotePath)

            if (bytes != null) {
                // Save to disk cache if this was a fresh download
                if (cached == null) {
                    fileCache.put(serverKey, cachePath, bytes)
                }

                if (attachment.isImage) {
                    val bmp = decodeSampledBitmap(bytes, 1280)
                    val uri = fileCache.getUri(serverKey, cachePath)
                    state.value = DownloadState.Done(bmp?.asImageBitmap(), uri)
                } else {
                    val dlUri = saveToDownloads(attachment.fileName.substringAfterLast('/'), bytes)
                    state.value = DownloadState.Done(null, dlUri)
                }
            } else {
                synchronized(downloadCacheLock) { downloadCache.remove(cacheKey) }
                state.value = DownloadState.Error(getApplication<Application>().getString(R.string.download_failed))
            }
        }
        return state
    }

    /**
     * Filesystem-safe cache directory name for the current server. The full
     * address (host **and port**) is used: two servers on the same host used
     * to share one cache directory and could serve each other's files.
     */
    private fun serverCacheKey(): String =
        serverAddress?.replace(Regex("[^A-Za-z0-9._-]"), "_") ?: "unknown"

    private suspend fun saveToDownloads(fileName: String, data: ByteArray): android.net.Uri? {
        val context = getApplication<Application>()
        return try {
            val contentValues = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues
            ) ?: return null
            context.contentResolver.openOutputStream(uri)?.use { it.write(data) }
            contentValues.clear()
            contentValues.put(MediaStore.Downloads.IS_PENDING, 0)
            context.contentResolver.update(uri, contentValues, null, null)
            withContext(Dispatchers.Main) {
                Toast.makeText(context, context.getString(R.string.file_saved, fileName), Toast.LENGTH_SHORT).show()
            }
            uri
        } catch (e: Exception) {
            Log.w(TAG, "saveToDownloads failed for $fileName", e)
            null
        }
    }

    private fun decodeSampledBitmap(data: ByteArray, maxDimension: Int): android.graphics.Bitmap? {
        // First pass: decode only bounds
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, options)

        // Calculate sample size (power of 2)
        val width = options.outWidth
        val height = options.outHeight
        var sampleSize = 1
        if (width > maxDimension || height > maxDimension) {
            val halfWidth = width / 2
            val halfHeight = height / 2
            while (halfWidth / sampleSize >= maxDimension || halfHeight / sampleSize >= maxDimension) {
                sampleSize *= 2
            }
        }

        // Second pass: decode with sample size
        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(data, 0, data.size, decodeOptions)
    }

    fun toggleFileManager() {
        if (_fileManagerOpen.value) {
            closeFileManager()
        } else {
            _fileManagerOpen.value = true
            refreshFileList()
        }
    }

    fun closeFileManager() {
        fileRefreshJob?.cancel()
        _fileManagerLoading.value = false
        _fileManagerOpen.value = false
        _currentFilePath.value = "/"
        _fileList.value = emptyList()
    }

    /** 在途的目录请求。新请求会取消它，免得旧目录的响应后到，覆盖掉当前目录。 */
    private var fileRefreshJob: Job? = null

    fun refreshFileList() {
        // 文件操作后的延迟刷新也会走到这里，面板关着就不必请求
        if (!_fileManagerOpen.value) return
        fileRefreshJob?.cancel()
        val client = tsClient ?: run { Log.w(TAG, "refreshFileList: tsClient is null"); return }
        val channelId = currentChannelId()
        if (channelId == 0L) { Log.w(TAG, "refreshFileList: channelId is 0"); return }
        val path = _currentFilePath.value
        Log.d(TAG, "refreshFileList: channelId=$channelId path=$path")
        _fileManagerLoading.value = true
        fileRefreshJob = viewModelScope.launch {
            try {
                val files = client.listFiles(channelId, path)
                Log.d(TAG, "refreshFileList: got ${files?.size ?: "null"} files for $path")
                // 等待期间请求可能已被更新的刷新取代，面板可能已关闭，连接或所在频道可能已变：
                // 任何一项不成立，这份响应就是过期的，不写回
                if (!isActive || tsClient !== client || currentChannelId() != channelId ||
                    _currentFilePath.value != path || !_fileManagerOpen.value
                ) return@launch
                _fileList.value = files ?: emptyList()
            } finally {
                // 被取消的请求不碰加载状态，它已归接手的新请求管
                if (isActive) _fileManagerLoading.value = false
            }
        }
    }

    fun navigateToFolder(folderName: String) {
        val current = _currentFilePath.value
        _currentFilePath.value = if (current.endsWith("/")) "$current$folderName/" else "$current/$folderName/"
        refreshFileList()
    }

    fun navigateUp() {
        val current = _currentFilePath.value.trimEnd('/')
        if (current == "" || current == "/") return
        val parent = current.substringBeforeLast('/', "/")
        _currentFilePath.value = if (parent.endsWith("/")) parent else "$parent/"
        refreshFileList()
    }

    /** Native file ops are fire-and-forget: refresh shortly after, then once
     *  more in case the server was slow applying the change. */
    private fun refreshFileListAfterOperation() {
        refreshFileList()
        viewModelScope.launch { delay(2000); refreshFileList() }
    }

    fun deleteFileInChannel(name: String) {
        val client = tsClient ?: return
        val channelId = currentChannelId()
        val fullPath = _currentFilePath.value + name
        client.deleteFile(channelId, fullPath)
        refreshFileListAfterOperation()
    }

    fun renameFileInChannel(oldName: String, newName: String) {
        val client = tsClient ?: return
        val channelId = currentChannelId()
        val currentPath = _currentFilePath.value
        client.renameFile(channelId, currentPath + oldName, currentPath + newName)
        refreshFileListAfterOperation()
    }

    fun createDirectoryInChannel(dirName: String) {
        val client = tsClient ?: run { Log.w(TAG, "createDirectory: tsClient is null"); return }
        val channelId = currentChannelId()
        if (channelId == 0L) { Log.w(TAG, "createDirectory: channelId is 0"); return }
        val fullPath = _currentFilePath.value + dirName
        Log.d(TAG, "createDirectory: channelId=$channelId path=$fullPath")
        try {
            client.createDirectory(channelId, fullPath)
        } catch (e: Exception) {
            Log.e(TAG, "createDirectory failed", e)
        }
        refreshFileListAfterOperation()
    }

    fun shareFile(targetUserId: Int?, fileName: String, fileSize: Long) {
        val channelId = currentChannelId()
        if (channelId == 0L) return
        val addr = serverAddress ?: return
        val host = addr.substringBefore(':')
        val port = addr.substringAfter(':', "9987")
        val currentPath = _currentFilePath.value
        val fileDir = Ts3FileLink.normalizePath(currentPath) ?: "/"
        val ts3Url = Ts3FileLink.build(host, port, channelId, fileDir, fileName, fileSize)
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val isImage = ext in setOf("png", "jpg", "jpeg", "gif", "webp", "bmp")
        val attachment = FileAttachment(
            fileName, fileSize, fileId = "", isImage, channelId = channelId, path = fileDir,
        )
        val meSender = getApplication<Application>().getString(R.string.me_sender)

        if (targetUserId != null) {
            tsClient?.sendPrivateMessage(targetUserId, ts3Url)
            val msg = ChatMessage(
                sender = meSender, text = fileName, isMe = true,
                isPrivate = true, senderId = targetUserId, fileAttachment = attachment,
            )
            val convKey = conversationKeyForClid(targetUserId)
            val current = _privateMessages.value.toMutableMap()
            current[convKey] = (current[convKey] ?: emptyList()) + msg
            _privateMessages.value = current
        } else {
            tsClient?.sendChannelMessage(ts3Url)
            _channelMessages.value = _channelMessages.value + ChatMessage(
                sender = meSender, text = fileName, isMe = true, fileAttachment = attachment,
            )
        }
        scheduleSave()
    }

    fun downloadFileFromManager(fileName: String) {
        val client = tsClient ?: return
        val channelId = currentChannelId()
        val currentPath = _currentFilePath.value
        val fullName = currentPath.trimStart('/') + fileName
        val serverKey = serverCacheKey()
        val cachePath = "ch$channelId/$fullName"

        viewModelScope.launch(Dispatchers.IO) {
            val cached = fileCache.get(serverKey, cachePath)
            val bytes = cached ?: client.downloadFile(channelId, "/$fullName")
            if (bytes != null) {
                if (cached == null) {
                    fileCache.put(serverKey, cachePath, bytes)
                }
                val dlUri = saveToDownloads(fileName, bytes)
                if (dlUri != null) {
                    withContext(Dispatchers.Main) {
                        openFileUri(dlUri, fileName)
                    }
                }
            }
        }
    }

    fun previewImageFile(fileName: String) {
        val client = tsClient ?: return
        val channelId = currentChannelId()
        val currentPath = _currentFilePath.value
        val fullName = currentPath.trimStart('/') + fileName
        val serverKey = serverCacheKey()
        val cachePath = "ch$channelId/$fullName"

        viewModelScope.launch(Dispatchers.IO) {
            val cached = fileCache.get(serverKey, cachePath)
            val bytes = cached ?: client.downloadFile(channelId, "/$fullName")
            if (bytes != null) {
                if (cached == null) {
                    fileCache.put(serverKey, cachePath, bytes)
                }
                // Decode off the main thread, sampled to a sane size
                val bitmap = withContext(Dispatchers.Default) {
                    decodeSampledBitmap(bytes, 2048)?.asImageBitmap()
                }
                if (bitmap != null) {
                    _previewImageBitmap.value = bitmap
                    _previewImageName.value = fileName
                }
            }
        }
    }

    fun closePreview() {
        _previewImageBitmap.value = null
        _previewImageName.value = null
    }

    private fun openFileUri(uri: android.net.Uri, fileName: String) {
        val context = getApplication<Application>()
        try {
            val ext = fileName.substringAfterLast('.', "").lowercase()
            val mimeType = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext) ?: "*/*"
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mimeType)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (_: Exception) {}
    }

    fun uploadFileToChannel(fileName: String, data: ByteArray) {
        val client = tsClient ?: return
        val channelId = currentChannelId()
        if (channelId == 0L) return
        val path = _currentFilePath.value + fileName
        viewModelScope.launch {
            val success = client.uploadFile(channelId, path, data, overwrite = true)
            if (success) {
                refreshFileListAfterOperation()
            } else {
                Log.w(TAG, "uploadFileToChannel: upload rejected (channel=$channelId path=$path)")
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        getApplication(),
                        getApplication<Application>().getString(R.string.upload_failed),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    /**
     * Auto-reconnect after an unexpected disconnect with capped exponential
     * backoff. While retrying, the session stays alive for the UI; only a
     * manual disconnect or exhausted attempts close it. On success the
     * pre-drop channel is rejoined (best effort — a password-protected
     * channel surfaces the server's move error instead).
     */
    private fun tryAutoReconnect(service: TsConnectionService) {
        if (reconnectJob?.isActive == true) return
        if (service.isShuttingDown || !autoReconnect.value) {
            _sessionClosed.value = true
            return
        }
        // Connection-level state to replay on the new connection. Snapshot
        // the channel now: once we are disconnected the user list is gone.
        val myId = tsClient?.clientId
        val prevChannelId = myId?.let { id -> tsClient?.users?.value?.find { it.id == id }?.channelId }
        reconnectJob = viewModelScope.launch {
            Log.i(TAG, "Connection lost; auto reconnect enabled")
            var lastFailure: Throwable? = null
            for (attempt in 1..ReconnectBackoff.MAX_ATTEMPTS) {
                delay(ReconnectBackoff.delayBeforeAttempt(attempt))
                if (service.isShuttingDown || _connectionState.value != ConnectionState.DISCONNECTED) return@launch
                Log.i(TAG, "Auto reconnect attempt $attempt/${ReconnectBackoff.MAX_ATTEMPTS}")
                lastFailure = service.reconnect()
                if (lastFailure == null) {
                    rejoinChannelAfterReconnect(prevChannelId)
                    return@launch
                }
                Log.w(TAG, "Auto reconnect attempt $attempt failed", lastFailure)
            }
            Log.w(TAG, "Auto reconnect gave up; closing session")
            _sessionClosed.value = true
            service.disconnect()
        }
    }

    /**
     * Move back to the pre-drop channel once the new connection has synced
     * its channel list. Bounded wait: the rejoin is a convenience, not a
     * precondition — on timeout we stay in the default channel.
     */
    private fun rejoinChannelAfterReconnect(prevChannelId: Long?) {
        val target = prevChannelId ?: return
        viewModelScope.launch {
            val deadline = System.currentTimeMillis() + REJOIN_CHANNEL_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val client = tsClient ?: return@launch
                val channelsReady = client.channels.value.isNotEmpty()
                val me = client.clientId?.let { id -> client.users.value.find { it.id == id } }
                if (channelsReady && me != null) {
                    if (me.channelId != target) {
                        Log.i(TAG, "Rejoining pre-drop channel $target")
                        client.moveToChannel(target, null)
                    }
                    return@launch
                }
                delay(REJOIN_CHANNEL_POLL_MS)
            }
            Log.w(TAG, "Channel list never synced within ${REJOIN_CHANNEL_TIMEOUT_MS}ms; staying in default channel")
        }
    }

    fun disconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
        _sessionClosed.value = true
        saveNow()
        queriedPermChannels.clear()
        clearImageCaches()
        connectionService?.disconnect()
    }

    /**
     * Drop every decoded image held for the current server. Avatars and
     * channel icons are keyed by session ids that another server can reuse,
     * and a long session in an image-heavy channel would otherwise grow
     * until the system kills the process.
     */
    private fun clearImageCaches() {
        synchronized(downloadCacheLock) { downloadCache.clear() }
        _avatars.value = emptyMap()
        _channelIcons.value = emptyMap()
        avatarCache.clearAllMemoryCache()
        iconCache.clearMemoryCache()
        _previewImageBitmap.value = null
    }

    override fun onCleared() {
        saveNow()
        // The last write must land before a new instance loads the same file:
        // onCleared is the final chance, so wait for the queue to drain
        // (bounded — the payload is one small local file)
        messageStore.flushBlocking()
        clearImageCaches()
        bound = false
        tsClient = null
        audioBridge = null
        connectionService = null
        super.onCleared()
    }

    private fun scheduleSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(2000)
            saveNow()
        }
    }

    private fun saveNow() {
        saveJob?.cancel()
        val addr = serverAddress ?: return
        messageStore.save(
            addr,
            _channelMessages.value,
            _privateMessages.value,
            _unreadChannel.value,
            _unreadPrivate.value,
        )
    }
}

/** Create a copy of User with isTalking changed (User fields are final). */
private fun User.withTalking(talking: Boolean): User = User(
    id, uid, databaseId, channelId, nickname, clientType,
    talking, isInputMuted, isOutputMuted, hasInputHardware, hasOutputHardware,
    isAway, isRecording, isPrioritySpeaker, isChannelCommander, isTalker,
    talkPower, awayMessage, serverGroups, channelGroup,
    platform, version, country, description, avatarId, iconId,
    createdAt, lastConnectedAt,
)

/**
 * Roster identity used to gate the per-emission side work (avatars, per-user
 * audio, legacy conversation merge). Deliberately excludes the volatile
 * fields — `isTalking` above all: the users flow re-emits on every talk
 * start/stop, and none of the gated work depends on who is speaking.
 */
internal fun rosterSignatureOf(users: List<User>): Long {
    var h = users.size.toLong()
    for (user in users) {
        h = h * 31 + user.id
        h = h * 31 + (user.uid?.hashCode() ?: 0)
        h = h * 31 + user.channelId
        h = h * 31 + (user.avatarId?.hashCode() ?: 0)
    }
    return h
}

/**
 * Identity of everything the channel tree *renders* except speaking state —
 * the roster plus the flags painted next to a name (away, recording, muted,
 * hardware). Used to key UI memoisation: a talk flip must not rebuild the
 * tree, while an away/mute/rename change must.
 */
internal fun displaySignatureOf(users: List<User>): Long {
    var h = users.size.toLong()
    for (user in users) {
        h = h * 31 + user.id
        h = h * 31 + (user.uid?.hashCode() ?: 0)
        h = h * 31 + user.channelId
        h = h * 31 + (user.avatarId?.hashCode() ?: 0)
        h = h * 31 + (user.nickname?.hashCode() ?: 0)
        h = h * 31 + if (user.isAway) 1 else 0
        h = h * 31 + if (user.isRecording) 1 else 0
        h = h * 31 + if (user.isInputMuted) 1 else 0
        h = h * 31 + if (user.isOutputMuted) 1 else 0
        h = h * 31 + if (user.hasInputHardware) 1 else 0
    }
    return h
}

/**
 * Patch the roster's `isTalking` flags from the live speaking set.
 *
 * The flag inside a roster snapshot is the value at the moment the snapshot
 * was built, and snapshots are only rebuilt when the roster changes. A user
 * who happened to be speaking during such a rebuild would keep a stale `true`
 * — so talk state comes exclusively from [talkingUserIds] (the native
 * talk-status events), never from the snapshot.
 *
 * The snapshot flag is still compared against the desired value, which is what
 * lets a stale `true` be actively cleared rather than merely ignored: without
 * that, the old value would survive on any User instance the patcher passes
 * through unchanged.
 *
 * @param selfId the local client id, or null before the connection is ready
 * @param isSelfTalking local VAD state — the server never echoes our own talk
 *        status back, so the own row is driven locally
 */
internal fun patchTalkingFlags(
    users: List<User>,
    talkingUserIds: Set<Int>,
    selfId: Int?,
    isSelfTalking: Boolean,
): List<User> = users.map { user ->
    val isLocallyTalking = selfId != null && user.id == selfId && isSelfTalking
    val isRemoteTalking = user.id in talkingUserIds
    val shouldBeTalking = isLocallyTalking || isRemoteTalking

    when {
        shouldBeTalking && !user.isTalking -> user.withTalking(true)
        !shouldBeTalking && user.isTalking -> user.withTalking(false)
        else -> user
    }
}

/**
 * Users the file-manager share picker may target: everyone except us.
 *
 * Deliberately a separate function from the channel tree's roster. The tree
 * must show our own row; sharing to yourself is meaningless. These two lists
 * were once the same variable and the tree silently lost the local user.
 *
 * @param selfId our client id, or null before the connection is ready — in
 *        which case nobody can be excluded yet
 */
internal fun shareTargetUsersOf(users: List<User>, selfId: Int?): List<User> =
    if (selfId == null) users else users.filter { it.id != selfId }
