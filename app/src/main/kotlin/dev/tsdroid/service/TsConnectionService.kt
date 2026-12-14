package dev.tsdroid.service

import android.graphics.PixelFormat
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import dev.tsdroid.data.AppLog as Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.border
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.NotificationCompat
import androidx.lifecycle.*
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.tsdroid.MainActivity
import dev.tsdroid.han.R
import dev.tsdroid.TsDroidApp
import dev.tsdroid.bridge.AudioBridge
import dev.tsdroid.bridge.AvatarCache
import dev.tsdroid.bridge.QualityMonitor
import dev.tsdroid.bridge.TsClient
import dev.tsdroid.data.SettingsStore
import dev.tslib.Identity
import dev.tslib.Channel
import dev.tslib.User
import dev.tsdroid.ui.component.ChannelTree
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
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
        private const val SPEAKER_DELAY_MS = 500L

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

    private lateinit var windowManager: WindowManager
    private var overlayView: ComposeView? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null

    private var overlayConnected by mutableStateOf(false)
    private var overlayChannelName by mutableStateOf<String?>(null)
    private var overlayActiveSpeakerId by mutableStateOf<Int?>(null)
    private var overlayActiveSpeakerIsWhisper by mutableStateOf(false)
    private var overlayActiveSpeakerName by mutableStateOf<String?>(null)
    private var overlayActiveSpeakerAvatar by mutableStateOf<ImageBitmap?>(null)

    // Debounce for "user is whispering" toasts (one per whisper burst)
    private var lastWhisperNotifyAt = 0L
    
    // Delay mechanism for overlay speaker state changes
    private var pendingSpeakerId: Int? = null
    private var speakerUpdateJob: kotlinx.coroutines.Job? = null
    
    // Delay mechanism for local user speaking state changes
    private var pendingLocalSpeaking: Boolean? = null
    private var localSpeakingJob: kotlinx.coroutines.Job? = null
    private var delayedLocalSpeaking by mutableStateOf(false)
    
    private lateinit var avatarCache: AvatarCache

    // Overlay state
    private var isOverlayExpanded by mutableStateOf(false)
    private var positionBeforeExpand: Pair<Int, Int>? = null
    private var lastSavedX = 100
    private var lastSavedY = 300
    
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
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        avatarCache = AvatarCache(applicationContext.cacheDir)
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

        // Load saved floating window position
        loadSavedPosition()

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

        // Active speaker comes from the talk-status StateFlows, not from the
        // event stream: those are latest-value state, so a dropped
        // `talk_status_stop` (the event buffer drops under load) can no longer
        // leave the overlay showing someone who already stopped talking.
        // `events` is still used above for pokes, which are one-shot by nature.
        serviceScope.launch {
            var previous: Set<Int> = emptySet()
            tsClient.talkingUserIds.collect { speaking ->
                val whisperNow = tsClient.whisperTalkingUserIds.value
                val started = speaking - previous
                // Whisper toast: one per burst, for whoever just started one
                for (id in started) {
                    if (id in whisperNow) maybeNotifyWhisperTalk(id)
                }

                // Display is debounced: during that window the pending speaker
                // is who will actually be on screen, so the reducer must judge
                // against it rather than the stale applied value.
                val effectiveShown = pendingSpeakerId ?: overlayActiveSpeakerId
                when (val action = overlaySpeakerAction(previous, speaking, effectiveShown)) {
                    is OverlaySpeakerAction.Show -> {
                        val speakerId = action.speakerId
                        val isWhisper = speakerId in whisperNow
                        speakerUpdateJob?.cancel()
                        pendingSpeakerId = speakerId
                        speakerUpdateJob = serviceScope.launch {
                            delay(SPEAKER_DELAY_MS)
                            if (pendingSpeakerId == speakerId) {
                                applyActiveSpeaker(speakerId, isWhisper)
                            }
                        }
                    }
                    OverlaySpeakerAction.Clear -> {
                        speakerUpdateJob?.cancel()
                        pendingSpeakerId = null
                        speakerUpdateJob = serviceScope.launch {
                            delay(SPEAKER_DELAY_MS)
                            if (pendingSpeakerId == null) clearActiveSpeaker()
                        }
                    }
                    OverlaySpeakerAction.None -> Unit
                }
                previous = speaking
            }
        }
        // The whisper flag can flip without the speaking set changing, so keep
        // the ring colour in sync with that flow too.
        serviceScope.launch {
            tsClient.whisperTalkingUserIds.collect { whisper ->
                val current = overlayActiveSpeakerId ?: return@collect
                overlayActiveSpeakerIsWhisper = current in whisper
            }
        }

        tsClient.state.onEach { state ->
            overlayConnected = state == dev.tslib.ConnectionState.CONNECTED
            if (state == dev.tslib.ConnectionState.CONNECTED) {
                qualityMonitor.start(serviceScope)
            } else {
                qualityMonitor.stop()
            }
            updateOverlayChannelName()
            updateNotification()
        }.launchIn(serviceScope)

        tsClient.users.onEach {
            updateOverlayChannelName()
            refreshActiveSpeakerName()
        }.launchIn(serviceScope)

        tsClient.channels.onEach {
            updateOverlayChannelName()
        }.launchIn(serviceScope)
        
        // Listen to local voice activity and apply delay mechanism
        audioBridge.isLocalVoiceActive.onEach { isSpeaking ->
            // Cancel any pending local speaking state change
            localSpeakingJob?.cancel()
            pendingLocalSpeaking = isSpeaking
            
            // Delay local speaking state update to avoid flickering
            localSpeakingJob = serviceScope.launch {
                delay(SPEAKER_DELAY_MS)
                // Only update if still the pending state
                if (pendingLocalSpeaking == isSpeaking) {
                    delayedLocalSpeaking = isSpeaking

                    if (isSpeaking) {
                        val myId = tsClient.clientId
                        val localUser = tsClient.users.value.find { it.id == myId }
                        val localUid = localUser?.uid
                        if (!localUid.isNullOrEmpty()) {
                            overlayActiveSpeakerAvatar = avatarCache.getAvatar(localUid, localUser?.avatarId)
                        }
                    }
                }
            }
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
        
        when (intent?.action) {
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
                if (!audioBridge.isCapturing.value) {
                    Log.w(TAG, "Mic watchdog: capture not running while connected; restarting")
                    restartCapture("watchdog restart")
                } else {
                    val idleFor = SystemClock.elapsedRealtime() - audioBridge.lastCaptureProgressAt
                    if (idleFor > MIC_STALL_THRESHOLD_MS) {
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
     * Connect with [identity].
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
            acquireVoiceLocks()
            audioBridge.startCapture(serviceScope)
            // Sync initial mute state with server
            if (audioBridge.isMuted.value) {
                tsClient.setInputMuted(true)
            }
            // Start event loop
            tsClient.startEventLoop()
            // Initialize whisper manager
            WhisperManager.init(tsClient)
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
            connect(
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

    private fun hasOverlayPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)
    }

    fun showFloatingWindow() {
        Log.d(TAG, "showFloatingWindow called")
        if (!hasOverlayPermission()) {
            Log.w(TAG, "Cannot show floating window because overlay permission is missing")
            return
        }
        if (overlayView != null) {
            Log.d(TAG, "showFloatingWindow skipped: already visible")
            return
        }

        val displayMetrics = resources.displayMetrics
        val widthPx = (280 * displayMetrics.density).toInt()
        val heightPx = (350 * displayMetrics.density).toInt()

        val params = WindowManager.LayoutParams().apply {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                WindowManager.LayoutParams.TYPE_PHONE
            }
            format = PixelFormat.TRANSLUCENT
            flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            gravity = Gravity.TOP or Gravity.START
            x = lastSavedX
            y = lastSavedY
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        val composeView = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@TsConnectionService)
            setViewTreeViewModelStoreOwner(this@TsConnectionService)
            setViewTreeSavedStateRegistryOwner(this@TsConnectionService)
            
            setContent {
                val configuration = androidx.compose.ui.platform.LocalConfiguration.current
                val density = androidx.compose.ui.platform.LocalDensity.current
                val screenWidthDp = configuration.screenWidthDp.dp
                val screenHeightDp = configuration.screenHeightDp.dp
                
                val channels by tsClient.channels.collectAsStateWithLifecycle()
                val users by tsClient.users.collectAsStateWithLifecycle()
                val isMicMuted by audioBridge.isMuted.collectAsStateWithLifecycle()
                val isOutputMuted by audioBridge.isOutputMuted.collectAsStateWithLifecycle()
                val isLocalVoiceActive by audioBridge.isLocalVoiceActive.collectAsStateWithLifecycle()
                
                // Listen to local voice activity and apply delay mechanism
                LaunchedEffect(isLocalVoiceActive) {
                    // Cancel any pending local speaking state change
                    localSpeakingJob?.cancel()
                    pendingLocalSpeaking = isLocalVoiceActive
                    
                    // Delay local speaking state update to avoid flickering
                    delay(SPEAKER_DELAY_MS)
                    // Only update if still the pending state
                    if (pendingLocalSpeaking == isLocalVoiceActive) {
                        delayedLocalSpeaking = isLocalVoiceActive
                    }
                }
                
                FloatingOverlayContent(
                    connected = overlayConnected,
                    channelName = overlayChannelName,
                    activeSpeakerName = overlayActiveSpeakerName,
                    activeSpeakerAvatar = overlayActiveSpeakerAvatar,
                    activeSpeakerIsWhisper = overlayActiveSpeakerIsWhisper,
                    isLocalVoiceActive = delayedLocalSpeaking,
                    isExpanded = isOverlayExpanded,
                    onToggleExpand = { 
                        overlayLayoutParams?.let { layout ->
                            if (!isOverlayExpanded) {
                                // Saving position before expanding
                                positionBeforeExpand = Pair(layout.x, layout.y)
                                Log.d(TAG, "Saved position before expand: ${positionBeforeExpand}")
                            } else {
                                // Restore position when collapsing
                                positionBeforeExpand?.let { (x, y) ->
                                    layout.x = x
                                    layout.y = y
                                    try {
                                        windowManager.updateViewLayout(this, layout)
                                    } catch (_: Exception) {}
                                    Log.d(TAG, "Restored position after collapse: ($x, $y)")
                                }
                                positionBeforeExpand = null
                            }
                        }
                        isOverlayExpanded = !isOverlayExpanded 
                    },
                    onDrag = { dx, dy ->
                        overlayLayoutParams?.let { layout ->
                            val metrics = resources.displayMetrics
                            val maxX = metrics.widthPixels - this.width
                            val maxY = metrics.heightPixels - this.height

                            layout.x = (layout.x + dx.toInt()).coerceIn(0, maxOf(0, maxX))
                            layout.y = (layout.y + dy.toInt()).coerceIn(0, maxOf(0, maxY))
                            
                            // Update cached position for persistence
                            lastSavedX = layout.x
                            lastSavedY = layout.y
                            
                            try {
                                windowManager.updateViewLayout(this, layout)
                            } catch (_: Exception) {}
                        }
                    },
                    onSizeChange = { w, h ->
                        overlayLayoutParams?.let { layout ->
                            val metrics = resources.displayMetrics
                            val maxX = metrics.widthPixels - w
                            val maxY = metrics.heightPixels - h

                            val newX = layout.x.coerceIn(0, maxOf(0, maxX))
                            val newY = layout.y.coerceIn(0, maxOf(0, maxY))

                            if (layout.x != newX || layout.y != newY) {
                                layout.x = newX
                                layout.y = newY
                                try {
                                    windowManager.updateViewLayout(this, layout)
                                } catch (_: Exception) {}
                            }
                        }
                    },
                    channels = channels,
                    users = users,
                    isMicMuted = isMicMuted,
                    isOutputMuted = isOutputMuted,
                    onToggleMic = { audioBridge.toggleMute() },
                    onToggleOutput = { audioBridge.toggleOutputMute() },
                    onChannelClick = { channelId -> tsClient.moveToChannel(channelId) },
                    // Décision ④ : the red exit icon really disconnects (service
                    // stop + session end), it no longer just hides the panel
                    onClose = { disconnect() }
                )
            }
        }

        overlayView = composeView
        overlayLayoutParams = params
        windowManager.addView(composeView, params)
    }

    private fun updateOverlayChannelName() {
        val myId = tsClient.clientId ?: return
        val currentChannelId = tsClient.users.value.find { it.id == myId }?.channelId
        overlayChannelName = currentChannelId?.let { channelId ->
            tsClient.channels.value.find { it.id == channelId }?.name
        }
    }

    private fun refreshActiveSpeakerName() {
        overlayActiveSpeakerName = overlayActiveSpeakerId?.let { findUserNickname(it) }
    }

    /** Publish who the overlay shows as speaking, with their cached avatar. */
    private fun applyActiveSpeaker(speakerId: Int, isWhisper: Boolean) {
        overlayActiveSpeakerId = speakerId
        overlayActiveSpeakerIsWhisper = isWhisper
        overlayActiveSpeakerName = findUserNickname(speakerId)
        // Cached avatar only — ServerViewModel loads avatars as the user list
        // refreshes; re-downloading on every talk burst spams the server with
        // transfers
        val speakerUser = tsClient.users.value.find { it.id == speakerId }
        val uid = speakerUser?.uid
        overlayActiveSpeakerAvatar =
            if (!uid.isNullOrEmpty()) avatarCache.getAvatar(uid, speakerUser?.avatarId) else null
    }

    private fun clearActiveSpeaker() {
        overlayActiveSpeakerId = null
        overlayActiveSpeakerIsWhisper = false
        overlayActiveSpeakerName = null
        overlayActiveSpeakerAvatar = null
    }

    private fun findUserNickname(userId: Int): String? {
        return tsClient.users.value.firstOrNull { it.id == userId }?.nickname
    }
    fun hideFloatingWindow() {
        Log.d(TAG, "hideFloatingWindow called")
        overlayView?.let { view ->
            try {
                // Save current position before removing the view
                overlayLayoutParams?.let { params ->
                    lastSavedX = params.x
                    lastSavedY = params.y
                    saveCachedPosition()
                }
                windowManager.removeViewImmediate(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        overlayLayoutParams = null
        isOverlayExpanded = false
    }
    
    private fun saveCachedPosition() {
        val prefs = getSharedPreferences("floating_window_prefs", Context.MODE_PRIVATE)
        prefs.edit().apply {
            putInt("position_x", lastSavedX)
            putInt("position_y", lastSavedY)
            apply()
        }
        Log.d(TAG, "Saved floating window position: ($lastSavedX, $lastSavedY)")
    }
    
    private fun loadSavedPosition() {
        val prefs = getSharedPreferences("floating_window_prefs", Context.MODE_PRIVATE)
        lastSavedX = prefs.getInt("position_x", 100)
        lastSavedY = prefs.getInt("position_y", 300)
        Log.d(TAG, "Loaded floating window position: ($lastSavedX, $lastSavedY)")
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
        serviceScope.cancel()
        releaseSessionIdentity()
        super.onDestroy()
    }

    @Composable
    private fun FloatingOverlayContent(
        connected: Boolean,
        channelName: String?,
        activeSpeakerName: String?,
        activeSpeakerAvatar: ImageBitmap?,
        activeSpeakerIsWhisper: Boolean,
        isLocalVoiceActive: Boolean,
        isExpanded: Boolean,
        onToggleExpand: () -> Unit,
        onDrag: (Float, Float) -> Unit,
        onSizeChange: (Int, Int) -> Unit,
        channels: List<Channel>,
        users: List<User>,
        isMicMuted: Boolean,
        isOutputMuted: Boolean,
        onToggleMic: () -> Unit,
        onToggleOutput: () -> Unit,
        onChannelClick: (Long) -> Unit,
        onClose: () -> Unit
    ) {
        val CardBackgroundTransparent = Color(0x991A1A1A) // ~60% alpha dark glass base
        val SurfaceMutedTransparent = Color(0x33FFFFFF) // Subdued element backgrounds

        // Find current channel users
        val myId = tsClient.clientId
        val currentChannelId = users.find { it.id == myId }?.channelId
        val activeUsers = users.filter { it.channelId == currentChannelId }

        Box(
            modifier = Modifier
                .wrapContentSize()
                .background(Color.Transparent) // Force the root container token to be 100% transparent
                .onSizeChanged { size -> onSizeChange(size.width, size.height) }
        ) {
            if (!isExpanded) {
                // --- COLLAPSED AVATAR BUBBLE ---
                // Try to get local user avatar even when not speaking
                val localUser = myId?.let { users.find { u -> u.id == it } }
                val localUid = localUser?.uid
                
                // Check if local user is speaking:
                // 1. Local audio activity (may fail after screen off on some devices)
                // 2. Server-reported talk status (reliable even after screen off)
                val isLocalUserSpeaking = myId != null && (isLocalVoiceActive || overlayActiveSpeakerId == myId)
                // Check if remote user is speaking based on activeSpeakerName
                val isRemoteUserSpeaking = overlayActiveSpeakerId != null && overlayActiveSpeakerId != myId
                // Combined speaking state
                val isSpeaking = isLocalUserSpeaking || isRemoteUserSpeaking
                
                // Determine which avatar to show in the bubble
                val displayAvatar = if (isLocalUserSpeaking) {
                    // When local user is speaking, show our own avatar
                    if (!localUid.isNullOrEmpty()) {
                        val cached = avatarCache.getAvatar(localUid, localUser?.avatarId)
                        if (cached != null) cached else activeSpeakerAvatar
                    } else {
                        activeSpeakerAvatar
                    }
                } else if (isRemoteUserSpeaking) {
                    // When remote user is speaking, show their avatar
                    activeSpeakerAvatar
                } else {
                    // When nobody is speaking, still show local user avatar
                    if (!localUid.isNullOrEmpty()) {
                        avatarCache.getAvatar(localUid, localUser?.avatarId)
                    } else null
                }
                
                // Amber ring marks a whisper speaker (distinct from channel-talk blue);
                // own speech never arrives as talk status, so gate it on whisper mode
                val isLocalUserWhispering = isLocalUserSpeaking && WhisperManager.isWhisperActive
                val borderColor = when {
                    isLocalUserWhispering -> Color(0xFFFFB300)
                    isRemoteUserSpeaking && activeSpeakerIsWhisper -> Color(0xFFFFB300)
                    isSpeaking -> Color(0xFF2196F3)
                    else -> Color(0x4DFFFFFF)
                }
                val borderWidth = if (isSpeaking) 2.dp else 1.dp
                
                Surface(
                    modifier = Modifier
                        .size(40.dp) // Make smaller
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragEnd = { saveCachedPosition() },
                                onDrag = { change, dragAmount ->
                                change.consume()
                                onDrag(dragAmount.x, dragAmount.y)
                                },
                            )
                        }
                        .clickable { onToggleExpand() },
                    shape = CircleShape,
                    color = CardBackgroundTransparent, // Semitransparent ring
                    border = BorderStroke(borderWidth, borderColor)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        // Render Avatar Circle + Mini Speaker Waveform Indicator
                        if (displayAvatar != null) {
                            // Have an avatar available: show it
                            androidx.compose.foundation.Image(
                                bitmap = displayAvatar,
                                contentDescription = stringResource(R.string.overlay_avatar),
                                modifier = Modifier.fillMaxSize().clip(CircleShape),
                                contentScale = ContentScale.Crop,
                                alpha = 1.0f
                            )
                        } else if (isSpeaking) {
                            // Speaking but no avatar: show person icon
                            Icon(
                                Icons.Default.Person,
                                contentDescription = stringResource(R.string.overlay_active_speaker),
                                tint = Color.White,
                                modifier = Modifier.align(Alignment.Center)
                            )
                        } else {
                            // No speaker: Show software logo
                            androidx.compose.foundation.Image(
                                painter = androidx.compose.ui.res.painterResource(id = R.drawable.ic_launcher_foreground),
                                contentDescription = stringResource(R.string.overlay_open_panel),
                                modifier = Modifier
                                    .align(Alignment.Center)
                                    .fillMaxSize(0.8f),
                                contentScale = ContentScale.Crop
                            )
                        }
                        // Expand affordance: subtle chevron so the bubble reads
                        // as tappable rather than a passive avatar
                        Icon(
                            Icons.Default.KeyboardArrowUp,
                            contentDescription = null,
                            tint = Color.White.copy(alpha = 0.85f),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .size(14.dp)
                                .background(Color(0x991A1A1A), CircleShape),
                        )
                    }
                }
            } else {
                // --- EXPANDED MINIMALIST PANEL ---
                Card(
                    modifier = Modifier
                        .width(200.dp)
                        .height(240.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = CardBackgroundTransparent), // Blends flawlessly over game/desktop backgrounds
                    border = BorderStroke(1.dp, Color(0x33FFFFFF)),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
                ) {
                    Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
                        // 1. Header Row (Title + Minimize Button)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .pointerInput(Unit) {
                                    detectDragGestures(
                                        onDragEnd = { saveCachedPosition() },
                                        onDrag = { change, dragAmount ->
                                        change.consume()
                                        onDrag(dragAmount.x, dragAmount.y)
                                        },
                                    )
                                }
                                .padding(bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .background(
                                        if (connected) Color(0xFF4CAF50) else Color(0xFFF44336),
                                        CircleShape
                                    )
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = channelName ?: stringResource(R.string.overlay_offline),
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                modifier = Modifier.weight(1f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            IconButton(onClick = onToggleExpand, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.overlay_minimize), tint = Color.White)
                            }
                        }

                        Divider(color = SurfaceMutedTransparent, thickness = 1.dp)

                        // 2. Simplified Channel User List (Scrollable, clean list items)
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .padding(vertical = 8.dp)
                        ) {
                            items(activeUsers, key = { it.id }) { user ->
                                val isSpeaking = if (user.id == myId) (isLocalVoiceActive || overlayActiveSpeakerId == myId) else user.id == overlayActiveSpeakerId
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 4.dp, horizontal = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // Use smaller avatar for the expanded list instead of green dot
                                    var avatarBitmap by remember { mutableStateOf<ImageBitmap?>(null) }

                                    LaunchedEffect(user.uid) {
                                        if (!user.uid.isNullOrEmpty()) {
                                            val cached = avatarCache.getAvatar(user.uid, user.avatarId)
                                            if (cached != null) {
                                                avatarBitmap = cached
                                            } else if (!avatarCache.hasNoAvatar(user.uid, user.avatarId)) {
                                                // The download spans several user-list
                                                // re-emissions (connect storm) — on resume,
                                                // skip the write if this slot was recreated:
                                                // writing a disposed remember state races
                                                // composition apply and crashes the Recomposer
                                                avatarCache.loadAvatar(user.uid, user.avatarId, tsClient)
                                                if (isActive) {
                                                    avatarBitmap = avatarCache.getAvatar(user.uid, user.avatarId)
                                                }
                                            }
                                        }
                                    }
                                    
                                    Box(
                                        modifier = Modifier
                                            .size(24.dp)
                                            .border(
                                                width = if (isSpeaking) 2.dp else 0.dp,
                                                color = if (isSpeaking) Color(0xFF2196F3) else Color.Transparent,
                                                shape = CircleShape
                                            ),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (avatarBitmap != null) {
                                            androidx.compose.foundation.Image(
                                                bitmap = avatarBitmap!!,
                                                contentDescription = null,
                                                modifier = Modifier.fillMaxSize().clip(CircleShape),
                                                contentScale = ContentScale.Crop
                                            )
                                        } else {
                                            Icon(
                                                Icons.Default.Person,
                                                contentDescription = null,
                                                tint = Color.White,
                                                modifier = Modifier.size(16.dp)
                                            )
                                        }
                                    }
                                    
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = user.nickname,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = if (isSpeaking) Color.White else Color(0xCCFFFFFF),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }

                        Divider(color = SurfaceMutedTransparent, thickness = 1.dp)

                        // 4. Quick Actions Toolbar (Mute, Deafen, Disconnect) with alpha surfaces
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Mic Mute Toggle
                            IconButton(
                                onClick = onToggleMic,
                                modifier = Modifier.background(
                                    if (isMicMuted) Color(0x66F44336) else SurfaceMutedTransparent,
                                    CircleShape
                                )
                            ) {
                                Icon(
                                    imageVector = if (isMicMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                    contentDescription = stringResource(if (isMicMuted) R.string.unmute_mic else R.string.mute_mic),
                                    tint = Color.White
                                )
                            }

                            // Output Mute Toggle
                            IconButton(
                                onClick = onToggleOutput,
                                modifier = Modifier.background(
                                    if (isOutputMuted) Color(0x66F44336) else SurfaceMutedTransparent,
                                    CircleShape
                                )
                            ) {
                                Icon(
                                    imageVector = if (isOutputMuted) Icons.Default.HeadsetOff else Icons.Default.Headset,
                                    contentDescription = stringResource(if (isOutputMuted) R.string.notif_unmute else R.string.notif_mute),
                                    tint = Color.White
                                )
                            }

                            // Disconnect
                            IconButton(
                                onClick = onClose,
                                modifier = Modifier.background(SurfaceMutedTransparent, CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.ExitToApp,
                                    contentDescription = stringResource(R.string.disconnect),
                                    tint = Color(0xFFFF5252)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * What the floating overlay should do with a speaking-set update.
 *
 * The overlay can only show one person, so "who is speaking" — a set, from the
 * talk-status StateFlows — must be reduced to a single active speaker. This is
 * a set diff rather than a stream of events on purpose: a dropped
 * `talk_status_stop` used to leave the overlay showing someone who had already
 * stopped, because the stop simply never arrived. With set diffs the state
 * converges — the next observed set just no longer contains them.
 */
internal sealed interface OverlaySpeakerAction {
    /** Nobody new started, and the shown speaker is still speaking. */
    data object None : OverlaySpeakerAction

    /** [speakerId] just started speaking and takes the overlay. */
    data class Show(val speakerId: Int) : OverlaySpeakerAction

    /** The shown speaker stopped and nobody replaced them. */
    data object Clear : OverlaySpeakerAction
}

/**
 * Decide the overlay action for one speaking-set update.
 *
 * - a newcomer takes the overlay (last one wins, as before);
 * - a newcomer also beats a simultaneous stop, so the overlay does not blink
 *   through empty when one person hands over to another;
 * - the shown speaker stopping hands over to whoever is still talking, rather
 *   than blanking while somebody is audibly speaking — only an empty set
 *   clears.
 *
 * @param shownSpeakerId who the overlay displays, or is about to display. This
 *        must include the *pending* speaker: display is debounced, so during
 *        that window the visible name is still the old one while the next
 *        update already decided otherwise.
 */
internal fun overlaySpeakerAction(
    previous: Set<Int>,
    current: Set<Int>,
    shownSpeakerId: Int?,
): OverlaySpeakerAction {
    val started = current - previous
    if (started.isNotEmpty()) return OverlaySpeakerAction.Show(started.last())

    val stopped = previous - current
    if (shownSpeakerId != null && shownSpeakerId in stopped) {
        // The person on screen went quiet. If somebody else is still talking,
        // show them instead of blanking — otherwise a short interjection that
        // ends would leave the overlay empty while the original speaker
        // carries on.
        return if (current.isEmpty()) {
            OverlaySpeakerAction.Clear
        } else {
            OverlaySpeakerAction.Show(current.last())
        }
    }
    return OverlaySpeakerAction.None
}
