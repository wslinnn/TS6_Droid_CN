package dev.tsdroid.service

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import dev.tsdroid.data.AppLog as Log
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import androidx.core.app.NotificationCompat
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import dev.tsdroid.MainActivity
import dev.tsdroid.han.R
import dev.tsdroid.TsDroidApp
import dev.tsdroid.bridge.AudioBridge
import dev.tsdroid.bridge.AvatarCache
import dev.tsdroid.bridge.CaptureUnavailableReason
import dev.tsdroid.bridge.QualityMonitor
import dev.tsdroid.bridge.TsClient
import dev.tsdroid.bridge.WatchdogStep
import dev.tsdroid.bridge.watchdogStep
import dev.tsdroid.data.BookmarkStore
import dev.tsdroid.data.MessageStore
import dev.tsdroid.data.SettingsStore
import dev.tslib.Identity
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class TsConnectionService : LifecycleService(), ViewModelStoreOwner, SavedStateRegistryOwner {

    private val serviceViewModelStore = ViewModelStore()
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val viewModelStore: ViewModelStore get() = serviceViewModelStore
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    companion object {
        private const val TAG = "TsConnService"
        private const val NOTIFICATION_ID = 1
        private const val ACTION_DISCONNECT = "com.wslinnn.ts6mobile.DISCONNECT"
        private const val ACTION_TOGGLE_MUTE = "com.wslinnn.ts6mobile.TOGGLE_MUTE"

        /** Poke notifications get unique ids above the fixed connection one. */
        private const val POKE_NOTIFICATION_BASE_ID = 1000

        /** Reconnect at most once per burst of network-change callbacks. */
        private const val NETWORK_RECONNECT_DEBOUNCE_MS = 5_000L

        /** Mic watchdog period while a session is up. */
        private const val MIC_WATCHDOG_INTERVAL_MS = 30_000L

        /** No successful mic read for this long ⇒ force a capture restart. */
        private const val MIC_STALL_THRESHOLD_MS = 60_000L

        /** One "user is whispering" toast per burst of whisper talk. */
        private const val WHISPER_NOTIFY_DEBOUNCE_MS = 15_000L

        /** How long the return to the pre-drop channel waits for the channel list. */
        private const val REJOIN_CHANNEL_TIMEOUT_MS = 8_000L
        private const val REJOIN_CHANNEL_POLL_MS = 400L

        var instance: TsConnectionService? = null
            private set
    }

    inner class LocalBinder : Binder() {
        val tsClient: TsClient get() = this@TsConnectionService.tsClient
        val audioBridge: AudioBridge get() = this@TsConnectionService.audioBridge
        val service: TsConnectionService get() = this@TsConnectionService
    }

    private val binder = LocalBinder()
    /**
     * 这个作用域驱动着通话连接与盖在其它应用之上的悬浮窗。launch 里的未捕获异常会
     * 直达线程的崩溃处理器，把整个进程带走——悬浮窗画错一个气泡的代价不该是通话
     * 中断。连接路径各自处理自己的错误；仍漏到这里的是界面层的疏漏，只记日志。
     */
    private val serviceScope = CoroutineScope(
        SupervisorJob() +
            Dispatchers.Main +
            CoroutineExceptionHandler { _, error ->
                Log.e(TAG, "Unhandled failure in the service, keeping the session alive", error)
            },
    )

    val tsClient = TsClient()
    lateinit var audioBridge: AudioBridge
        private set

    /** The bubble over other apps. It follows the session from creation on, window or not. */
    private lateinit var floatingOverlay: FloatingOverlay<TsConnectionService>

    /** The chat of the current session. It is recorded with the session, so it goes on without a call screen. */
    lateinit var chat: ChatJournal
        private set

    /** Everything the server has to be told again whenever the connection is new. */
    private val session = SessionRegistry { component, error ->
        Log.w(TAG, "A part of the session failed to replay its state ($component)", error)
    }

    /**
     * True once this session is over for good: a manual disconnect, a drop
     * with reconnecting switched off, or retries exhausted. The UI leaves the
     * call screen on it rather than on every disconnect; a new connect
     * starts clean.
     */
    private val _sessionClosed = MutableStateFlow(false)
    val sessionClosed: StateFlow<Boolean> = _sessionClosed.asStateFlow()

    /** Whether a dropped session is retried, mirrored from the bookmarks store. */
    private lateinit var autoReconnect: StateFlow<Boolean>

    /** The retry loop of the current drop, or a finished one. */
    private var reconnectJob: Job? = null

    /**
     * True once this session has been connected. A connect that never comes
     * up is not a drop: its failure is the connection screen's to report.
     */
    private var sessionWasUp = false

    /**
     * The channel we were last seen in on this session — where a reconnect
     * returns to. Kept current while the session lives, because by the time a
     * drop is handled the roster may already be gone.
     */
    private var lastChannelId: Long? = null

    /**
     * The channel a reconnect or a restore is on its way back to. Until we
     * are there, the channel we briefly land in is not where "we are":
     * neither for the next reconnect nor for the snapshot.
     */
    private var rejoinTarget: Long? = null

    /** Which return owns [rejoinTarget] right now; an older one must not clear it on its way out. */
    private var rejoinGeneration = 0

    /** The wait of the current return to [rejoinTarget]; cancelled with the session it belongs to. */
    private var rejoinJob: Job? = null

    // Debounce for "user is whispering" toasts (one per whisper burst)
    private var lastWhisperNotifyAt = 0L

    private var isIntentionalDisconnect = false
    private var latestStartId = 0
    @Volatile private var isStopping = false
    @Volatile private var restartRequestedWhileStopping = false

    /** True while the service is disconnecting and about to stop itself. */
    val isShuttingDown: Boolean get() = isStopping

    /** Connection quality sampling + loss-driven Opus adaptation. */
    lateinit var qualityMonitor: QualityMonitor
        private set

    // A foreground service does not keep the CPU awake: without these locks
    // the process starves under Doze once the screen goes off, the server
    // times our session out, and audio dies until a manual reconnect
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    /** Parameters of the last connect() call, used by reconnect() */
    private var lastConnectAddress: String? = null
    private var lastConnectNickname: String? = null
    private var lastConnectPassword: String? = null
    private var lastConnectChannel: String? = null

    /**
     * Identity this session must present on every reconnect, or null to
     * reload the persisted one from disk.
     *
     * Set for clone-bypass sessions: the server rejected the persisted
     * identity as a clone, so reconnect() has to keep using the ad-hoc one it
     * actually accepted. Owned by the service — released when the session
     * ends, whenever a new non-retained connect starts, and on destroy.
     */
    private var sessionIdentity: Identity? = null

    // Network-switch handling: a WiFi↔cellular switch kills the UDP session
    // but the client only notices after a timeout — reconnect immediately
    @Volatile private var isReconnectingForNetworkSwitch = false
    private var lastNetworkSwitchReconnectAt = 0L
    private val connectivityManager by lazy {
        getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    }
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            serviceScope.launch { forceImmediateReconnect() }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isStopping = false
        restartRequestedWhileStopping = false
        instance = this
        Log.d(TAG, "Foreground Service Created")
        savedStateRegistryController.performRestore(null)
        // Read well before the first drop can happen: the store loads asynchronously
        autoReconnect = BookmarkStore(applicationContext).autoReconnect
            .stateIn(serviceScope, SharingStarted.Eagerly, false)
        audioBridge = AudioBridge(applicationContext, tsClient)
        audioBridge.initialize()
        // The echo canceller reads the level when a capture session creates
        // its engine, so a change while talking is applied by the bridge itself
        serviceScope.launch {
            SettingsStore(applicationContext).noiseSuppression.collect { audioBridge.setNoiseSuppression(it) }
        }
        qualityMonitor = QualityMonitor(tsClient) {
            serviceScope.launch { forceImmediateReconnect() }
        }
        try {
            connectivityManager.registerNetworkCallback(
                NetworkRequest.Builder().build(),
                networkCallback,
            )
        } catch (e: Exception) {
            Log.w(TAG, "Network callback registration failed; falling back to timeout reconnect", e)
        }

        chat = ChatJournal(
            scope = serviceScope,
            history = MessageStore(applicationContext),
            selfId = { tsClient.clientId },
            // A private conversation follows the person (their uid); the
            // client id is only a fallback for as long as they are unknown
            conversationKey = { clientId -> uidOf(clientId) ?: "clid:$clientId" },
            uidForClientId = ::uidOf,
            onLog = { priority, message ->
                when (priority) {
                    android.util.Log.INFO -> Log.i(TAG, message)
                    android.util.Log.WARN -> Log.w(TAG, message)
                    android.util.Log.ERROR -> Log.e(TAG, message)
                    else -> Log.d(TAG, message)
                }
            },
        )

        // The bubble over other apps follows the session from here on, whether
        // or not its window is ever shown. It shows only while the app is not
        // on screen: the activity callbacks on the app tell it when
        floatingOverlay = FloatingOverlay(
            host = this,
            scope = serviceScope,
            tsClient = tsClient,
            audioBridge = audioBridge,
            avatarCache = AvatarCache(applicationContext.cacheDir),
            chat = chat,
            overlayEnabled = SettingsStore(applicationContext).enableFloatingWindow,
            language = SettingsStore(applicationContext).language,
            // Live: connected, or on its way back — connecting, the native
            // layer's own reconnect, or a drop's retry loop
            isSessionLive = {
                isSessionLive(tsClient.state.value, reconnectJob?.isActive == true, isStopping)
            },
            onDisconnect = { disconnect() },
        )
        // The app's foreground state at the moment the service starts: an
        // activity callback may not come before the first state change
        floatingOverlay.setAppInForeground(TsDroidApp.isAppForeground)

        startMicWatchdog()

        // Listen for poke events; received audio bypasses the event flow
        // entirely (AudioBridge registers a native audio sink)
        tsClient.events.onEach { event ->
            if (event.type == "poked") {
                val pokerName = event.data["poker_name"] as? String ?: return@onEach
                val message = event.data["message"] as? String ?: ""
                showPokeNotification(pokerName, message)
            }
        }.launchIn(serviceScope)

        // The chat is recorded here rather than in a screen, so it goes on
        // while no call screen is alive. Chat events arrive on a replayed
        // flow; this subscriber exists before the first of them, so nothing
        // is ever replayed into the journal.
        serviceScope.launch {
            tsClient.chatEvents.collect { event ->
                if (event.type != "text_message") return@collect
                val data = event.data
                chat.onTextMessage(
                    target = data["target"] as? String,
                    sender = data["sender_name"] as? String,
                    senderId = (data["sender_id"] as? Number)?.toInt(),
                    text = data["message"] as? String,
                )
            }
        }
        // A refused command takes our last unconfirmed message back, whether
        // or not a screen is there to show it
        tsClient.commandErrors.onEach { chat.rollbackUnconfirmedOwn() }.launchIn(serviceScope)

        // What the server is told about a session, in the order it is told:
        // our mute first, then the whisper route. The mute goes out as it is,
        // muted or not: every new native client starts out telling the server
        // that we are muted, and nothing but this corrects that when we are not
        session.register(SessionComponent { tsClient.setInputMuted(audioBridge.isMuted.value) })
        session.register(SessionComponent { WhisperManager.init(tsClient) })

        // After a short drop the native layer reconnects on its own. That new
        // connection has none of the session's whisper route, so the state
        // replay runs for it exactly as it does after a reconnect of ours
        tsClient.events.onEach { event ->
            if (event.type == "reconnected") session.replay()
        }.launchIn(serviceScope)

        // Whisper toast: one per burst, for whoever just started one. The
        // overlay follows the same set for its own display.
        serviceScope.launch {
            var previous: Set<Int> = emptySet()
            tsClient.talkingUserIds.collect { speaking ->
                val whisperNow = tsClient.whisperTalkingUserIds.value
                for (id in speaking - previous) {
                    if (id in whisperNow) maybeNotifyWhisperTalk(id)
                }
                previous = speaking
            }
        }

        // Where we are, kept current while the session lives: by the time a
        // drop is handled the roster may already be gone. The roster is also
        // what names the people behind conversations stored under a client id
        tsClient.users.onEach {
            followRoster()
            chat.rekeyLegacyConversations()
        }.launchIn(serviceScope)

        tsClient.state.onEach { state ->
            if (state == dev.tslib.ConnectionState.CONNECTED) {
                qualityMonitor.start(serviceScope)
            } else {
                qualityMonitor.stop()
            }
            updateNotification()
            if (state == dev.tslib.ConnectionState.DISCONNECTED) onConnectionDropped()
        }.launchIn(serviceScope)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent == null) {
            Log.d(TAG, "Ignoring sticky restart without an explicit intent")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        latestStartId = startId
        startServiceForeground()

        if (isStopping) {
            if (intent.action != ACTION_DISCONNECT) {
                Log.d(TAG, "Start requested while service is stopping; will reopen after disconnect completes")
                restartRequestedWhileStopping = true
            }
            return START_NOT_STICKY
        }

        if (instance == null) {
            instance = this
        }

        when (intent.action) {
            ACTION_DISCONNECT -> {
                disconnect()
            }
            ACTION_TOGGLE_MUTE -> {
                audioBridge.toggleMute()
                updateNotification()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent): IBinder {
        super.onBind(intent)
        return binder
    }

    private fun startServiceForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, buildNotification(), foregroundServiceType())
        } else {
            startForeground(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun foregroundServiceType(): Int {
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        }
        return type
    }

    private fun updateNotification() {
        val manager = getSystemService(NotificationManager::class.java)
        manager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val disconnectIntent = PendingIntent.getService(
            this, 1,
            Intent(this, TsConnectionService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val muteIntent = PendingIntent.getService(
            this, 2,
            Intent(this, TsConnectionService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val serverName = tsClient.serverInfo.value?.name ?: getString(R.string.connecting)
        val muteLabel = getString(if (audioBridge.isMuted.value) R.string.notif_unmute else R.string.notif_mute)

        return NotificationCompat.Builder(this, TsDroidApp.CHANNEL_ID_CONNECTION)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(serverName)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .addAction(0, muteLabel, muteIntent)
            .addAction(0, getString(R.string.disconnect), disconnectIntent)
            .build()
    }

    /**
     * Heads-up poke notification on its own channel. The UI already shows
     * in-app feedback while the app is foreground; this covers the case
     * where the poke arrives while the app is in the background.
     */
    private fun showPokeNotification(pokerName: String, message: String) {
        if (TsDroidApp.isAppForeground) return
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, TsDroidApp.CHANNEL_ID_POKE)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setContentTitle(getString(R.string.poke_notification_title, pokerName))
            .setContentText(message.ifBlank { getString(R.string.poke_notification_no_message) })
            .setStyle(
                NotificationCompat.BigTextStyle()
                    .bigText(message.ifBlank { getString(R.string.poke_notification_no_message) })
            )
            .setContentIntent(contentIntent)
            .setAutoCancel(true)
            .build()
        val id = (POKE_NOTIFICATION_BASE_ID + System.currentTimeMillis() % 100_000).toInt()
        try {
            getSystemService(NotificationManager::class.java).notify(id, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Poke notification failed", e)
        }
    }

    /**
     * Toast when someone starts whispering to us. Debounced to one toast per
     * burst so an ongoing whisper conversation doesn't spam; the overlay ring
     * carries the continuous visual state.
     */
    private fun maybeNotifyWhisperTalk(speakerId: Int) {
        val now = System.currentTimeMillis()
        if (now - lastWhisperNotifyAt < WHISPER_NOTIFY_DEBOUNCE_MS) return
        lastWhisperNotifyAt = now
        val name = findUserNickname(speakerId) ?: return
        try {
            android.widget.Toast.makeText(
                applicationContext,
                getString(R.string.whisper_talk_toast, name),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        } catch (e: Exception) {
            Log.w(TAG, "Whisper toast failed", e)
        }
    }

    private fun findUserNickname(userId: Int): String? {
        return tsClient.users.value.firstOrNull { it.id == userId }?.nickname
    }

    /**
     * Tear down and reconnect right away. Two triggers share this path:
     * a network availability change (WiFi↔cellular switch) and the quality
     * monitor declaring the link dead (no inbound traffic while still
     * nominally connected, e.g. after a Doze starvation episode).
     */
    private suspend fun forceImmediateReconnect() {
        if (isStopping || isReconnectingForNetworkSwitch) return
        if (lastConnectAddress == null) return // never connected — nothing to restore
        val now = SystemClock.elapsedRealtime()
        if (now - lastNetworkSwitchReconnectAt < NETWORK_RECONNECT_DEBOUNCE_MS) return
        if (!tsClient.isConnected) return // auto-reconnect path owns the down case
        lastNetworkSwitchReconnectAt = now
        isReconnectingForNetworkSwitch = true
        try {
            Log.i(TAG, "Forcing immediate reconnect (network change or dead link)")
            val failure = reconnect()
            if (failure != null) {
                Log.w(TAG, "Forced reconnect failed (auto reconnect will retry)", failure)
            }
        } finally {
            isReconnectingForNetworkSwitch = false
        }
    }

    /**
     * Mic watchdog. Capture can die without any user-visible error: an
     * unexpected exception ends the capture coroutine, and a recorder
     * invalidated by the system can block forever inside a read. Every 30s
     * while a session is up, make sure capture is running and making
     * progress; restart it when not. The capture loop's own self-heal
     * handles the fast path — this catches what that path cannot see.
     */
    private fun startMicWatchdog() {
        serviceScope.launch {
            while (true) {
                delay(MIC_WATCHDOG_INTERVAL_MS)
                if (isStopping || !tsClient.isConnected) continue
                when (
                    watchdogStep(
                        capturing = audioBridge.isCapturing.value,
                        idleForMs = SystemClock.elapsedRealtime() - audioBridge.lastCaptureProgressAt,
                        silencedBySystem = audioBridge.captureStatus.value.reason == CaptureUnavailableReason.SILENCED_BY_SYSTEM,
                        stallThresholdMs = MIC_STALL_THRESHOLD_MS,
                    )
                ) {
                    WatchdogStep.NOTHING -> Unit
                    WatchdogStep.RESTART_NOT_RUNNING -> {
                        Log.w(TAG, "Mic watchdog: capture not running while connected; restarting")
                        restartCapture("watchdog restart")
                    }
                    WatchdogStep.RESTART_STALLED -> {
                        val idleFor = SystemClock.elapsedRealtime() - audioBridge.lastCaptureProgressAt
                        Log.w(TAG, "Mic watchdog: no capture progress for ${idleFor}ms; forcing capture restart")
                        restartCapture("watchdog stall")
                    }
                }
            }
        }
    }

    private fun restartCapture(reason: String) {
        serviceScope.launch {
            try {
                audioBridge.stopCapture()
                audioBridge.startCapture(serviceScope)
                Log.i(TAG, "Capture restarted ($reason)")
            } catch (e: Exception) {
                Log.e(TAG, "Capture restart failed ($reason)", e)
            }
        }
    }

    /** Hold CPU + high-priority wifi access for the duration of the session. */    private fun acquireVoiceLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ts6mobile:voice").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "ts6mobile:voice-wifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseVoiceLocks() {
        try {
            wakeLock?.release()
        } catch (_: Exception) {}
        wakeLock = null
        try {
            wifiLock?.release()
        } catch (_: Exception) {}
        wifiLock = null
    }

    fun hasActiveConnection(address: String? = null): Boolean {
        return !isStopping &&
            tsClient.isConnected &&
            (address == null || tsClient.serverAddress == address)
    }

    /**
     * Connect with [identity]. Starts a new session: whatever was left of the
     * previous one — a running retry loop, the closed flag — is dropped here.
     *
     * @param retainIdentity hand [identity] over to the service so reconnect()
     *   keeps presenting it for the rest of the session. Used by the
     *   clone-bypass retry, where the persisted identity is the one the server
     *   rejected. The service owns (and eventually closes) it from that point.
     */
    suspend fun connect(
        address: String,
        identity: Identity,
        nickname: String,
        password: String?,
        channel: String? = null,
        retainIdentity: Boolean = false,
    ): Throwable? {
        // The new session replaces whatever was left of the old one
        resetSession()
        return openConnection(address, identity, nickname, password, channel, retainIdentity)
    }

    /**
     * A session starts over: whatever was left of the previous one — a
     * running retry loop, the closed flag — is dropped here.
     */
    private fun resetSession() {
        reconnectJob?.cancel()
        reconnectJob = null
        _sessionClosed.value = false
        sessionWasUp = false
        lastChannelId = null
        cancelRejoin()
        // The chat starts over from what was stored; nothing of the old
        // session's own bookkeeping carries over
        chat.close()
    }

    /** Calls off the return to the pre-drop channel; no move of the session being ended may still land. */
    private fun cancelRejoin() {
        // The bump first: the cancelled wait runs its cleanup a moment later
        // and must not clear what a newer return has set by then
        rejoinGeneration++
        rejoinJob?.cancel()
        rejoinJob = null
        rejoinTarget = null
    }

    /** The connect itself, shared by a new session and by [reconnect]. */
    private suspend fun openConnection(
        address: String,
        identity: Identity,
        nickname: String,
        password: String?,
        channel: String?,
        retainIdentity: Boolean,
    ): Throwable? {
        if (retainIdentity) {
            adoptSessionIdentity(identity)
        } else {
            releaseSessionIdentity()
        }
        if (isStopping) {
            return IllegalStateException("Connection service is still stopping. Please try again.")
        }

        isIntentionalDisconnect = false
        lastConnectAddress = address
        lastConnectNickname = nickname
        lastConnectPassword = password
        lastConnectChannel = channel
        return try {
            tsClient.connect(address, identity, nickname, password, channel)
            // The session is up from here on: a later DISCONNECTED is a drop
            sessionWasUp = true
            // The chat starts recording before the event loop pumps anything
            chat.open(address)
            acquireVoiceLocks()
            audioBridge.startCapture(serviceScope)
            // Start event loop
            tsClient.startEventLoop()
            // The server knows nothing about this session yet: every part of
            // it brings its own state up to date, from one place
            session.replay()
            null
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            Log.e(TAG, "Connection error", e)
            cleanupFailedConnection()
            e
        }
    }

    fun disconnect() {
        disconnectAndStop()
    }

    /**
     * Starts microphone capture when it is not running. Capture belongs to
     * the session, not to a screen: it has to outlive the call screen.
     */
    fun ensureCaptureRunning() {
        if (!audioBridge.isCapturing.value) audioBridge.startCapture(serviceScope)
    }

    /**
     * Adds a part of the session whose state the server has to be told again
     * whenever the connection is new. The replay follows registration order.
     */
    fun registerSessionComponent(component: SessionComponent) {
        session.register(component)
    }

    fun unregisterSessionComponent(component: SessionComponent) {
        session.unregister(component)
    }

    /**
     * Reconnect using the parameters of the last connect() call. Presents the
     * session identity when one was retained (clone-bypass), otherwise
     * reloads the persisted identity from disk. Returns null on success.
     */
    suspend fun reconnect(): Throwable? {
        val address = lastConnectAddress ?: return null
        val nickname = lastConnectNickname ?: return null
        // A clone-bypass session must present the identity the server
        // accepted: reloading the disk identity here is exactly the one it
        // rejected as a clone, so every attempt would fail
        val retained = sessionIdentity
        val identity = retained ?: try {
            Identity.load(File(applicationContext.filesDir, "identity.ini").absolutePath)
        } catch (e: Throwable) {
            return e
        }
        return try {
            openConnection(
                address,
                identity,
                nickname,
                lastConnectPassword,
                lastConnectChannel,
                retainIdentity = retained != null,
            )
        } finally {
            // A retained identity outlives this call; a freshly loaded one
            // was only needed to build the native client
            if (retained == null) identity.close()
        }
    }

    /**
     * The connection reports that it is down. Only the first report of a
     * drop counts: the retry loop's own failed attempts report the same
     * state again.
     */
    private fun onConnectionDropped() {
        if (reconnectJob?.isActive == true) return
        when (dropAction(sessionWasUp, autoReconnect.value, isStopping)) {
            DropAction.NOT_A_DROP -> Unit
            DropAction.CLOSE -> {
                _sessionClosed.value = true
                // The session is over and the connection is down: ending it
                // is what gives up the microphone, the locks, the notification
                // and the window, exactly as a manual disconnect does
                disconnect()
            }
            DropAction.RETRY -> startReconnectLoop(lastChannelId)
        }
        // The window follows the connection state; whether the session goes
        // on is settled here, a moment after the drop reached the window
        if (::floatingOverlay.isInitialized) floatingOverlay.refreshVisibility()
    }

    /**
     * Reconnects after an unexpected drop with capped exponential backoff.
     * While retrying the session stays up — notification, voice locks and
     * floating window included — and so does the call screen; only a manual
     * disconnect or exhausted attempts close it. On success we return to the
     * channel we were in before the drop (best effort — a password-protected
     * channel surfaces the server's move error instead).
     */
    private fun startReconnectLoop(targetChannelId: Long?) {
        reconnectJob = serviceScope.launch {
            Log.i(TAG, "Connection lost; auto reconnect enabled")
            val outcome = reconnectUntilUp(
                // Somebody else may have brought the connection back in the
                // meantime (a network switch, a manual connect), or the
                // session may have been closed
                canRetry = {
                    !isStopping && tsClient.state.value == dev.tslib.ConnectionState.DISCONNECTED
                },
                reconnect = { reconnect() },
                onAttempt = { attempt, failure ->
                    if (failure == null) {
                        Log.i(TAG, "Auto reconnect attempt $attempt/${ReconnectBackoff.MAX_ATTEMPTS} succeeded")
                    } else {
                        Log.w(TAG, "Auto reconnect attempt $attempt/${ReconnectBackoff.MAX_ATTEMPTS} failed", failure)
                    }
                },
            )
            when (outcome) {
                ReconnectOutcome.RECONNECTED -> rejoinChannel(targetChannelId)
                ReconnectOutcome.EXHAUSTED -> {
                    Log.w(TAG, "Auto reconnect gave up; closing session")
                    _sessionClosed.value = true
                    disconnect()
                }
                // The connection is back, or the session is closing: nothing to do
                ReconnectOutcome.ABANDONED -> Unit
            }
        }
    }

    /**
     * Move back to the pre-drop channel once the new connection has synced
     * its channel list. Bounded wait: the return is a convenience, not a
     * precondition — on timeout we stay in the default channel.
     *
     * While this is under way, the channel we land in first is not taken for
     * where we are ([rejoinTarget]): a second drop before the move, or the
     * process dying, must still bring us back to [targetChannelId], not to a
     * channel we were only passing through.
     */
    private fun rejoinChannel(targetChannelId: Long?) {
        if (targetChannelId == null) return
        // A return still waiting from an earlier reconnect must not move the
        // session this one belongs to
        rejoinJob?.cancel()
        val generation = ++rejoinGeneration
        rejoinTarget = targetChannelId
        rejoinJob = serviceScope.launch {
            try {
                val end = returnToChannel(
                    target = targetChannelId,
                    current = { generation == rejoinGeneration && !isStopping },
                    look = {
                        rejoinStep(
                            targetChannelId,
                            tsClient.channels.value.isNotEmpty(),
                            tsClient.users.value.find { it.id == tsClient.clientId }?.channelId,
                        )
                    },
                    move = {
                        Log.i(TAG, "Rejoining pre-drop channel $targetChannelId")
                        tsClient.moveToChannel(targetChannelId, null)
                    },
                    timeoutMs = REJOIN_CHANNEL_TIMEOUT_MS,
                    pollMs = REJOIN_CHANNEL_POLL_MS,
                    now = System::currentTimeMillis,
                )
                // A return that was called off says nothing about the session now on screen
                if (generation == rejoinGeneration) {
                    when (end) {
                        RejoinEnd.MOVED -> Log.w(TAG, "Returning to channel $targetChannelId was refused or did not complete; staying where we are")
                        RejoinEnd.NOT_MOVED -> Log.w(TAG, "Channel list never synced within ${REJOIN_CHANNEL_TIMEOUT_MS}ms; staying in default channel")
                        else -> Unit
                    }
                }
            } finally {
                // Over, one way or the other: from here the roster says where
                // we are again. Unless a later drop started a newer return
                // while this one was on its way out: the target is its hands now
                if (generation == rejoinGeneration) {
                    rejoinTarget = null
                    rejoinJob = null
                    followRoster()
                }
            }
        }
    }

    /**
     * Where the roster says we are becomes the place a reconnect returns to.
     */
    private fun followRoster() {
        val myId = tsClient.clientId ?: return
        val where = tsClient.users.value.find { it.id == myId }?.channelId ?: return
        // Still on the way back from a drop: this is not where we are, only where we landed
        if (rejoinTarget != null && where != rejoinTarget) return
        if (where == lastChannelId) return
        lastChannelId = where
    }

    /** The uid of the client with [clientId] on this connection, or null while the roster does not list them. */
    private fun uidOf(clientId: Int): String? =
        tsClient.users.value.find { it.id == clientId }?.uid?.takeIf { it.isNotEmpty() }

    /**
     * The user is back on screen: the floating window is for the background only.
     */
    fun onAppForeground() {
        if (isStopping) return
        floatingOverlay.setAppInForeground(true)
    }

    /** The app left the screen: the floating window (if enabled and permitted) belongs to the background now. */
    fun onAppBackground() {
        if (isStopping) return
        floatingOverlay.setAppInForeground(false)
    }

    private fun adoptSessionIdentity(identity: Identity) {
        if (sessionIdentity === identity) return
        releaseSessionIdentity()
        sessionIdentity = identity
        Log.i(TAG, "Session identity retained for reconnect (clone-bypass)")
    }

    private fun releaseSessionIdentity() {
        val previous = sessionIdentity ?: return
        sessionIdentity = null
        // Close behind any queued native work: a reconnect may be building a
        // Client from this identity right now, and closing it concurrently
        // would free the key under that call
        tsClient.runOnNativeThread {
            try {
                previous.close()
            } catch (e: Throwable) {
                Log.w(TAG, "Closing session identity failed", e)
            }
        }
    }

    private fun disconnectAndStop() {
        if (isStopping) return
        val stopStartId = latestStartId
        prepareToStop()
        isIntentionalDisconnect = true
        serviceScope.launch(Dispatchers.IO) {
            try {
                tsClient.disconnect()
            } finally {
                withContext(Dispatchers.Main) {
                    finishStopOrRestart(stopStartId)
                }
            }
        }
    }

    private fun prepareToStop() {
        isStopping = true
        // The session's last words reach the disk before anything is torn down
        chat.close()
        // No retry may outlive the session it belonged to
        reconnectJob?.cancel()
        reconnectJob = null
        cancelRejoin()
        _sessionClosed.value = true
        if (instance == this) {
            instance = null
        }
        releaseVoiceLocks()
        hideFloatingWindow()
        audioBridge.stopCapture()
        WhisperManager.reset()
        // Session over: the bypass identity (if any) must not outlive it
        releaseSessionIdentity()
    }

    private fun cleanupFailedConnection() {
        // Keep the foreground notification, voice locks and floating window:
        // this path also runs between auto-reconnect attempts, and demoting
        // the service to background here would get it killed within seconds
        // on aggressive ROMs — silently ending the retry loop. Captured audio
        // stops (nothing transmits while disconnected) and resumes on the
        // next successful connect. The full teardown is prepareToStop()'s
        // job, on intentional disconnect or exhausted attempts.
        audioBridge.stopCapture()
        isStopping = false
        restartRequestedWhileStopping = false
        instance = this
        updateNotification()
    }

    private fun finishStopOrRestart(stopStartId: Int) {
        if (restartRequestedWhileStopping || latestStartId != stopStartId) {
            restartRequestedWhileStopping = false
            isStopping = false
            instance = this
            updateNotification()
            return
        }

        stopForeground(STOP_FOREGROUND_REMOVE)
        if (stopStartId != 0) {
            stopSelf(stopStartId)
        } else {
            stopSelf()
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(TAG, "Task removed; disconnecting foreground TS session")
        disconnectAndStop()
        super.onTaskRemoved(rootIntent)
    }

    fun hideFloatingWindow() {
        if (::floatingOverlay.isInitialized) floatingOverlay.hide()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::floatingOverlay.isInitialized) floatingOverlay.onScreenChanged()
    }

    override fun onDestroy() {
        instance = null
        serviceViewModelStore.clear()
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Network callback unregistration failed", e)
        }
        if (::qualityMonitor.isInitialized) qualityMonitor.stop()
        releaseVoiceLocks()
        hideFloatingWindow()
        audioBridge.stopCapture()
        WhisperManager.reset()
        try {
            tsClient.disconnect()
        } catch (e: Throwable) {
            Log.w(TAG, "Best-effort disconnect during service destroy failed", e)
        }
        audioBridge.release()
        // A write still queued here would race the next session's load of the
        // same file
        if (::chat.isInitialized) chat.saveNow()
        serviceScope.cancel()
        if (::chat.isInitialized) chat.flushBlocking()
        releaseSessionIdentity()
        super.onDestroy()
    }
}
