package dev.tsdroid.service

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import dev.tsdroid.data.AppLog as Log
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.tsdroid.bridge.AudioBridge
import dev.tsdroid.bridge.AvatarCache
import dev.tsdroid.bridge.TsClient
import dev.tsdroid.han.R
import dev.tslib.Channel
import dev.tslib.ConnectionState
import dev.tslib.User
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The window that sits over other apps while a session is up: a bubble for
 * whoever is talking, which opens into the channel's user list with mic,
 * output and disconnect.
 *
 * The overlay owns its window, its saved position and the speaker state
 * behind it. That state is tracked whether or not the window is on screen,
 * so showing it later displays the current situation without warming up.
 * The service shows and hides it; everything else about it lives here.
 *
 * [host] is the service the window belongs to. A ComposeView added straight
 * to the window manager has no activity above it, so the lifecycle, view
 * model and saved-state owners have to be handed to it explicitly.
 */
class FloatingOverlay<H>(
    private val host: H,
    private val scope: CoroutineScope,
    private val tsClient: TsClient,
    private val audioBridge: AudioBridge,
    private val avatarCache: AvatarCache,
    private val onDisconnect: () -> Unit,
) where H : LifecycleService, H : ViewModelStoreOwner, H : SavedStateRegistryOwner {

    private val windowManager =
        host.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var overlayView: ComposeView? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null

    private var connected by mutableStateOf(false)
    private var channelName by mutableStateOf<String?>(null)
    private var activeSpeakerId by mutableStateOf<Int?>(null)
    private var activeSpeakerIsWhisper by mutableStateOf(false)
    private var activeSpeakerName by mutableStateOf<String?>(null)
    private var activeSpeakerAvatar by mutableStateOf<ImageBitmap?>(null)

    // Delay mechanism for overlay speaker state changes
    private var pendingSpeakerId: Int? = null
    private var speakerUpdateJob: Job? = null

    // Delay mechanism for local user speaking state changes
    private var pendingLocalSpeaking: Boolean? = null
    private var localSpeakingJob: Job? = null
    private var delayedLocalSpeaking by mutableStateOf(false)

    // Window state
    private var isExpanded by mutableStateOf(false)
    private var positionBeforeExpand: Pair<Int, Int>? = null
    private var lastSavedX = 100
    private var lastSavedY = 300

    init {
        // Load saved floating window position
        loadSavedPosition()

        // Active speaker comes from the talk-status StateFlows, not from the
        // event stream: those are latest-value state, so a dropped
        // `talk_status_stop` (the event buffer drops under load) can no longer
        // leave the overlay showing someone who already stopped talking.
        scope.launch {
            var previous: Set<Int> = emptySet()
            tsClient.talkingUserIds.collect { speaking ->
                val whisperNow = tsClient.whisperTalkingUserIds.value

                // Display is debounced: during that window the pending speaker
                // is who will actually be on screen, so the reducer must judge
                // against it rather than the stale applied value.
                val effectiveShown = pendingSpeakerId ?: activeSpeakerId
                when (val action = overlaySpeakerAction(previous, speaking, effectiveShown)) {
                    is OverlaySpeakerAction.Show -> {
                        val speakerId = action.speakerId
                        val isWhisper = speakerId in whisperNow
                        speakerUpdateJob?.cancel()
                        pendingSpeakerId = speakerId
                        speakerUpdateJob = scope.launch {
                            delay(SPEAKER_DELAY_MS)
                            if (pendingSpeakerId == speakerId) {
                                applyActiveSpeaker(speakerId, isWhisper)
                            }
                        }
                    }
                    OverlaySpeakerAction.Clear -> {
                        speakerUpdateJob?.cancel()
                        pendingSpeakerId = null
                        speakerUpdateJob = scope.launch {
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
        scope.launch {
            tsClient.whisperTalkingUserIds.collect { whisper ->
                val current = activeSpeakerId ?: return@collect
                activeSpeakerIsWhisper = current in whisper
            }
        }

        tsClient.state.onEach { state ->
            connected = state == ConnectionState.CONNECTED
            updateChannelName()
        }.launchIn(scope)

        tsClient.users.onEach {
            updateChannelName()
            refreshActiveSpeakerName()
        }.launchIn(scope)

        tsClient.channels.onEach {
            updateChannelName()
        }.launchIn(scope)

        // Listen to local voice activity and apply delay mechanism
        audioBridge.isLocalVoiceActive.onEach { isSpeaking ->
            // Cancel any pending local speaking state change
            localSpeakingJob?.cancel()
            pendingLocalSpeaking = isSpeaking

            // Delay local speaking state update to avoid flickering
            localSpeakingJob = scope.launch {
                delay(SPEAKER_DELAY_MS)
                // Only update if still the pending state
                if (pendingLocalSpeaking == isSpeaking) {
                    delayedLocalSpeaking = isSpeaking

                    if (isSpeaking) {
                        val myId = tsClient.clientId
                        val localUser = tsClient.users.value.find { it.id == myId }
                        val localUid = localUser?.uid
                        if (!localUid.isNullOrEmpty()) {
                            activeSpeakerAvatar = avatarCache.getAvatar(localUid, localUser?.avatarId)
                        }
                    }
                }
            }
        }.launchIn(scope)
    }

    private fun hasPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(host)
    }

    fun show() {
        Log.d(TAG, "showFloatingWindow called")
        if (!hasPermission()) {
            Log.w(TAG, "Cannot show floating window because overlay permission is missing")
            return
        }
        if (overlayView != null) {
            Log.d(TAG, "showFloatingWindow skipped: already visible")
            return
        }

        val displayMetrics = host.resources.displayMetrics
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

        val composeView = ComposeView(host).apply {
            setViewTreeLifecycleOwner(host)
            setViewTreeViewModelStoreOwner(host)
            setViewTreeSavedStateRegistryOwner(host)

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
                    connected = connected,
                    channelName = channelName,
                    activeSpeakerName = activeSpeakerName,
                    activeSpeakerAvatar = activeSpeakerAvatar,
                    activeSpeakerIsWhisper = activeSpeakerIsWhisper,
                    isLocalVoiceActive = delayedLocalSpeaking,
                    isExpanded = isExpanded,
                    onToggleExpand = {
                        overlayLayoutParams?.let { layout ->
                            if (!isExpanded) {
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
                        isExpanded = !isExpanded
                    },
                    onDrag = { dx, dy ->
                        overlayLayoutParams?.let { layout ->
                            val metrics = host.resources.displayMetrics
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
                            val metrics = host.resources.displayMetrics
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
                    // The red exit icon really disconnects (service stop +
                    // session end); it does not just hide the panel
                    onClose = onDisconnect
                )
            }
        }

        overlayView = composeView
        overlayLayoutParams = params
        windowManager.addView(composeView, params)
    }

    fun hide() {
        Log.d(TAG, "hideFloatingWindow called")
        overlayView?.let { view ->
            try {
                // Save current position before removing the view
                overlayLayoutParams?.let { params ->
                    lastSavedX = params.x
                    lastSavedY = params.y
                    savePosition()
                }
                windowManager.removeViewImmediate(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        overlayLayoutParams = null
        isExpanded = false
    }

    private fun updateChannelName() {
        val myId = tsClient.clientId ?: return
        val currentChannelId = tsClient.users.value.find { it.id == myId }?.channelId
        channelName = currentChannelId?.let { channelId ->
            tsClient.channels.value.find { it.id == channelId }?.name
        }
    }

    private fun refreshActiveSpeakerName() {
        activeSpeakerName = activeSpeakerId?.let { findUserNickname(it) }
    }

    /** Publish who the overlay shows as speaking, with their cached avatar. */
    private fun applyActiveSpeaker(speakerId: Int, isWhisper: Boolean) {
        activeSpeakerId = speakerId
        activeSpeakerIsWhisper = isWhisper
        activeSpeakerName = findUserNickname(speakerId)
        // Cached avatar only — ServerViewModel loads avatars as the user list
        // refreshes; re-downloading on every talk burst spams the server with
        // transfers
        val speakerUser = tsClient.users.value.find { it.id == speakerId }
        val uid = speakerUser?.uid
        activeSpeakerAvatar =
            if (!uid.isNullOrEmpty()) avatarCache.getAvatar(uid, speakerUser?.avatarId) else null
    }

    private fun clearActiveSpeaker() {
        activeSpeakerId = null
        activeSpeakerIsWhisper = false
        activeSpeakerName = null
        activeSpeakerAvatar = null
    }

    private fun findUserNickname(userId: Int): String? {
        return tsClient.users.value.firstOrNull { it.id == userId }?.nickname
    }

    private fun savePosition() {
        val prefs = host.getSharedPreferences("floating_window_prefs", Context.MODE_PRIVATE)
        prefs.edit().apply {
            putInt("position_x", lastSavedX)
            putInt("position_y", lastSavedY)
            apply()
        }
        Log.d(TAG, "Saved floating window position: ($lastSavedX, $lastSavedY)")
    }

    private fun loadSavedPosition() {
        val prefs = host.getSharedPreferences("floating_window_prefs", Context.MODE_PRIVATE)
        lastSavedX = prefs.getInt("position_x", 100)
        lastSavedY = prefs.getInt("position_y", 300)
        Log.d(TAG, "Loaded floating window position: ($lastSavedX, $lastSavedY)")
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
                val isLocalUserSpeaking = myId != null && (isLocalVoiceActive || activeSpeakerId == myId)
                // Check if remote user is speaking based on activeSpeakerName
                val isRemoteUserSpeaking = activeSpeakerId != null && activeSpeakerId != myId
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
                                onDragEnd = { savePosition() },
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
                                        onDragEnd = { savePosition() },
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
                                val isSpeaking = if (user.id == myId) (isLocalVoiceActive || activeSpeakerId == myId) else user.id == activeSpeakerId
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

    companion object {
        private const val TAG = "FloatingOverlay"

        /** How long someone has to keep talking before the bubble shows them. */
        private const val SPEAKER_DELAY_MS = 500L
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
