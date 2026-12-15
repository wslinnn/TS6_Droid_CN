package dev.tsdroid.service

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.LocaleList
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import dev.tsdroid.MainActivity
import dev.tsdroid.data.AppLog as Log
import dev.tsdroid.bridge.AudioBridge
import dev.tsdroid.bridge.AvatarCache
import dev.tsdroid.bridge.CaptureStatus
import dev.tsdroid.bridge.CaptureUnavailableReason
import dev.tsdroid.bridge.TsClient
import dev.tsdroid.data.OverlayChatPreview
import dev.tsdroid.data.PrivateChatPreview
import dev.tsdroid.data.overlayChatPreview
import dev.tsdroid.han.R
import dev.tsdroid.ui.component.ChannelTreeRow
import dev.tsdroid.ui.component.channelRows
import dev.tsdroid.ui.component.expandedAncestors
import dev.tsdroid.ui.theme.TsDroidTheme
import dev.tsdroid.viewmodel.ChatMessage
import dev.tslib.Channel
import dev.tslib.ConnectionState
import dev.tslib.User
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.HeadsetOff
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Person
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The three lists the floating panel can show.
 */
private enum class OverlayView { MEMBERS, CHANNELS, CHAT }

/**
 * The window that sits over other apps while a session is up: a bubble for
 * whoever is talking, which opens into a panel with the channel's user list,
 * the channel tree and a chat preview, plus mic, output and disconnect.
 *
 * The window shows only while the app itself is not on screen: the service
 * tells it when the activity comes and goes ([setAppInForeground]), and it
 * decides from that, the setting, the permission and the session whether it
 * belongs on screen right now. Everything else about it — the speaker state
 * behind the bubble, the panel, the window itself — lives here.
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
    private val chat: ChatJournal,
    overlayEnabled: Flow<Boolean>,
    language: Flow<String>,
    private val isSessionLive: () -> Boolean,
    private val onDisconnect: () -> Unit,
) where H : LifecycleService, H : ViewModelStoreOwner, H : SavedStateRegistryOwner {

    private val windowManager =
        host.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private var overlayView: ComposeView? = null
    private var params: WindowManager.LayoutParams? = null

    // ── Who the bubble shows ──
    private var connected by mutableStateOf(false)
    private var channelName by mutableStateOf<String?>(null)
    private var activeSpeakerId by mutableStateOf<Int?>(null)
    private var activeSpeakerIsWhisper by mutableStateOf(false)
    private var activeSpeakerName by mutableStateOf<String?>(null)
    private var activeSpeakerAvatar by mutableStateOf<ImageBitmap?>(null)

    // Display debounce for the speaker state
    private var pendingSpeakerId: Int? = null
    private var speakerUpdateJob: Job? = null
    private var pendingLocalSpeaking: Boolean? = null
    private var localSpeakingJob: Job? = null
    private var delayedLocalSpeaking by mutableStateOf(false)

    // ── Badges and the chat preview ──
    private var unreadChannel by mutableStateOf(0)
    private var unreadPrivate by mutableStateOf(0)
    private var chatPreview by mutableStateOf(OverlayChatPreview.EMPTY)

    // ── Panel ──
    private var isExpanded by mutableStateOf(false)
    private var panelView by mutableStateOf(OverlayView.MEMBERS)
    private var collapsedChannels by mutableStateOf<Set<Long>>(emptySet())
    private var passwordChannelId by mutableStateOf<Long?>(null)
    /** The channel whose password-less move this window asked for; a refusal of it is what opens the password field. */
    private var pendingPasswordChannel: Long? = null
    private var talkHeld by mutableStateOf(false)
    private var captureStatus by mutableStateOf(CaptureStatus.IDLE)

    // ── Visibility ──
    private var appInForeground = true
    private var enabledNow = true

    // ── Window placement ──
    private var dragRemainderX = 0f
    private var dragRemainderY = 0f
    private var lastSavedX = 100
    private var lastSavedY = 300
    private var landscape = false
    private var anchorX = 0
    private var anchorWidth = 0
    private var anchorDockedRight = false
    private var anchorPending = false
    private var keyboardVisible = false
    private var languageTag = "zh"

    init {
        landscape = host.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        loadSavedPosition()

        // The window is its own surface: it follows the language picked in the
        // app, not the system's (the service's own resources follow the system)
        language.onEach { tag ->
            if (tag == languageTag) return@onEach
            languageTag = tag
            if (overlayView != null) {
                hide()
                show()
            }
        }.launchIn(scope)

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
            // Judged one turn later: the service answers the same state
            // change, and a drop makes it start the retry loop. Taking the
            // drop for the end of the session a moment before that loop
            // exists would send the window out and back on every drop.
            handler.post { updateVisibility() }
        }.launchIn(scope)

        tsClient.users.onEach {
            updateChannelName()
            refreshActiveSpeakerName()
            val here = myChannelId()
            // Arrived in the channel that asked for a password: the field has done its job
            if (passwordChannelId != null && here == passwordChannelId) {
                closeKeyboardAndInput()
            }
            // Arrived where a move without a password was headed: no refusal is coming
            if (pendingPasswordChannel == here) pendingPasswordChannel = null
        }.launchIn(scope)

        tsClient.channels.onEach {
            updateChannelName()
        }.launchIn(scope)

        // The server refused a password-less move: ask for the password inline.
        // Only for a move this window made from its channel list, though. The
        // main screen and the service's way back after a reconnect are
        // refused just the same, and a prompt left by one of those would sit
        // in a hidden window until it next shows — and then take the focus
        // and the keyboard away from whatever app was in front
        tsClient.channelPasswordRequired.onEach { channelId ->
            val own = passwordPromptIsOwn(
                pendingChannelId = pendingPasswordChannel,
                refusedChannelId = channelId,
                windowShown = overlayView != null,
                channelsShown = isExpanded && panelView == OverlayView.CHANNELS,
            )
            if (!own) return@onEach
            pendingPasswordChannel = null
            collapsedChannels = expandedAncestors(tsClient.channels.value, collapsedChannels, channelId)
            passwordChannelId = channelId
        }.launchIn(scope)

        // Listen to local voice activity and apply delay mechanism
        audioBridge.isLocalVoiceActive.onEach { isSpeaking ->
            localSpeakingJob?.cancel()
            pendingLocalSpeaking = isSpeaking

            localSpeakingJob = scope.launch {
                delay(SPEAKER_DELAY_MS)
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

        // Chat preview and unread badges come from the session's journal, so
        // what arrived while the app was away is already in there
        combine(chat.channelMessages, chat.privateMessages, chat.unreadPrivate) { channel, private, unread ->
            chatPreview = overlayChatPreview(channel, private, unread)
            unreadPrivate = unread.values.sum()
        }.launchIn(scope)
        chat.unreadChannel.onEach { unreadChannel = it }.launchIn(scope)

        audioBridge.captureStatus.onEach { captureStatus = it }.launchIn(scope)

        overlayEnabled.onEach { enabled ->
            enabledNow = enabled
            updateVisibility()
        }.launchIn(scope)
    }

    // ── Visibility ────────────────────────────────────────────────────────────

    /** The app came to the front ([foreground] true) or left it. */
    fun setAppInForeground(foreground: Boolean) {
        if (appInForeground == foreground) return
        appInForeground = foreground
        updateVisibility()
    }

    /** Shows or hides the window as the current situation wants it. */
    private fun updateVisibility() {
        val wanted = !appInForeground && enabledNow && hasPermission() && isSessionLive()
        if (wanted) show() else hide()
    }

    /**
     * Something the visibility depends on changed without the window hearing
     * of it: the service has just started or ended a retry loop.
     */
    fun refreshVisibility() {
        updateVisibility()
    }

    /**
     * The screen changed orientation: each orientation keeps a spot of its
     * own, so the window takes the one it has there — or is docked afresh
     * when it has none yet. Kept inside the new screen either way.
     */
    fun onScreenChanged() {
        landscape = host.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        loadSavedPosition()
        val view = overlayView ?: return
        params?.let { layout ->
            layout.x = lastSavedX
            layout.y = lastSavedY
            postLayout(layout)
        }
        view.post {
            snapToEdge()
            savePosition()
        }
    }

    private fun hasPermission(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(host)
    }

    /**
     * A context with the app's chosen language applied.
     *
     * The service's own resources follow the system locale, while the app runs
     * in the language picked in settings (the Activity applies it in
     * attachBaseContext) — without this the floating window would be the one
     * surface left in the wrong language.
     */
    private fun localizedContext(): Context {
        val locale = Locale.forLanguageTag(languageTag)
        val configuration = Configuration(host.resources.configuration)
        configuration.setLocale(locale)
        configuration.setLocales(LocaleList(locale))
        return host.createConfigurationContext(configuration)
    }

    private fun show() {
        if (overlayView != null) return
        if (!hasPermission()) {
            Log.w(TAG, "Cannot show the floating window: overlay permission is missing")
            return
        }

        val layoutParams = WindowManager.LayoutParams().apply {
            width = WindowManager.LayoutParams.WRAP_CONTENT
            height = WindowManager.LayoutParams.WRAP_CONTENT
            type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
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

        val composeView = ComposeView(localizedContext()).apply {
            setViewTreeLifecycleOwner(host)
            setViewTreeViewModelStoreOwner(host)
            setViewTreeSavedStateRegistryOwner(host)

            setContent {
                TsDroidTheme {
                    OverlayContent()
                }
            }
        }

        overlayView = composeView
        params = layoutParams
        try {
            windowManager.addView(composeView, layoutParams)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to add the floating window", e)
            overlayView = null
            params = null
        }
    }

    /** Takes the window away. A hold that was open closes with it. */
    fun hide() {
        endTalkHold()
        setKeyboardVisible(false)
        overlayView?.let { view ->
            try {
                // A window that disappears while its password field had the
                // focus would otherwise leave the keyboard on screen
                val imm = host.getSystemService(InputMethodManager::class.java)
                imm?.hideSoftInputFromWindow(view.windowToken, 0)
                params?.let { layout ->
                    // The panel is wider than the bubble it opened from: what
                    // is remembered for next time is the bubble's corner, not
                    // the panel's
                    val (x, y) = if (isExpanded && view.width > 0) {
                        val metrics = host.resources.displayMetrics
                        bubblePositionFromPanel(
                            panelX = layout.x,
                            panelWidth = view.width,
                            panelY = layout.y,
                            bubbleWidth = (BUBBLE_TOUCH_SIZE.value * metrics.density).roundToInt(),
                            screenWidth = metrics.widthPixels,
                        )
                    } else {
                        layout.x to layout.y
                    }
                    lastSavedX = x
                    lastSavedY = y
                }
                savePosition()
                windowManager.removeViewImmediate(view)
            } catch (_: Exception) {
            }
        }
        overlayView = null
        params = null
        // The next time it appears it should be the bubble again, not a panel the user left open
        isExpanded = false
        passwordChannelId = null
        pendingPasswordChannel = null
        if (panelView == OverlayView.CHAT) panelView = OverlayView.MEMBERS
    }

    // ── Window placement ──────────────────────────────────────────────────────

    /** Moves the window by a drag delta, carrying the sub-pixel part to the next event. */
    private fun moveBy(dx: Float, dy: Float) {
        val layout = params ?: return
        val view = overlayView ?: return
        val metrics = host.resources.displayMetrics
        val maxX = (metrics.widthPixels - view.width).coerceAtLeast(0)
        val maxY = (metrics.heightPixels - view.height).coerceAtLeast(0)
        val (stepX, remainderX) = dragStep(dx, dragRemainderX)
        val (stepY, remainderY) = dragStep(dy, dragRemainderY)
        dragRemainderX = remainderX
        dragRemainderY = remainderY
        layout.x = (layout.x + stepX).coerceIn(0, maxX)
        layout.y = (layout.y + stepY).coerceIn(0, maxY)
        lastSavedX = layout.x
        lastSavedY = layout.y
        postLayout(layout)
    }

    /** The finger let go: dock the window against the nearer side edge. */
    private fun endDrag() {
        snapToEdge()
        savePosition()
    }

    private fun snapToEdge() {
        val layout = params ?: return
        val view = overlayView ?: return
        val metrics = host.resources.displayMetrics
        val margin = (EDGE_MARGIN_DP * metrics.density).toInt()
        val (x, y) = snapPosition(
            x = layout.x,
            y = layout.y,
            windowWidth = view.width,
            windowHeight = view.height,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            margin = margin,
        )
        layout.x = x
        layout.y = y
        lastSavedX = x
        lastSavedY = y
        postLayout(layout)
    }

    /**
     * Expanding and collapsing changes the window's size, which lands after
     * the next layout. The anchor captured when toggling keeps the docked
     * edge in place while the window grows or shrinks, applied on every size
     * change until the new size has settled.
     */
    private fun toggleExpanded() {
        val layout = params
        val view = overlayView
        if (layout != null && view != null) {
            anchorX = layout.x
            anchorWidth = view.width
            anchorDockedRight = layout.x + view.width / 2 >= host.resources.displayMetrics.widthPixels / 2
            anchorPending = true
            view.postDelayed({ anchorPending = false }, ANCHOR_WINDOW_MS)
        }
        isExpanded = !isExpanded
        if (!isExpanded) {
            passwordChannelId = null
            pendingPasswordChannel = null
            if (panelView == OverlayView.CHAT) panelView = OverlayView.MEMBERS
        }
    }

    private fun applyToggleAnchor() {
        val layout = params ?: return
        val view = overlayView ?: return
        val metrics = host.resources.displayMetrics
        layout.x = if (anchorDockedRight) anchorX + anchorWidth - view.width else anchorX
        layout.x = layout.x.coerceIn(0, (metrics.widthPixels - view.width).coerceAtLeast(0))
        layout.y = layout.y.coerceIn(0, (metrics.heightPixels - view.height).coerceAtLeast(0))
        lastSavedX = layout.x
        lastSavedY = layout.y
        postLayout(layout)
    }

    /**
     * Records the new window size. A layout callback must not move the
     * window: `updateViewLayout` from here is the crash the drag triggers,
     * because a drag and a size change land in the same frame. The move is
     * posted instead.
     */
    private fun onSizeChanged(width: Int, height: Int) {
        if (anchorPending) {
            overlayView?.post { applyToggleAnchor() }
        }
        val layout = params ?: return
        val metrics = host.resources.displayMetrics
        val x = layout.x.coerceIn(0, (metrics.widthPixels - width).coerceAtLeast(0))
        val y = layout.y.coerceIn(0, (metrics.heightPixels - height).coerceAtLeast(0))
        if (x != layout.x || y != layout.y) {
            layout.x = x
            layout.y = y
            lastSavedX = x
            lastSavedY = y
            postLayout(layout)
        }
    }

    /** Every window move goes through here, off the layout callback. */
    private fun postLayout(layout: WindowManager.LayoutParams) {
        val view = overlayView ?: return
        handler.post {
            if (overlayView !== view) return@post
            try {
                windowManager.updateViewLayout(view, layout)
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Lets a text field inside the window receive the keyboard.
     *
     * The window runs with `FLAG_NOT_FOCUSABLE` so it never steals focus from
     * the app underneath — and a non-focusable window cannot get an IME.
     * While the password field is open the flag is cleared and the field
     * focused; once it closes the flag goes back.
     */
    private fun setKeyboardVisible(visible: Boolean) {
        if (keyboardVisible == visible) return
        val view = overlayView ?: return
        keyboardVisible = visible
        val layout = params ?: return
        val notFocusable = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        val altFocusableIm = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        if (visible) {
            layout.flags = (layout.flags and notFocusable.inv()) and altFocusableIm.inv()
            layout.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        } else {
            layout.flags = layout.flags or notFocusable
            layout.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        }
        postLayout(layout)
        if (visible) {
            view.requestFocus()
            // The flag change has to reach the window manager before the IME can attach
            view.postDelayed({
                if (keyboardVisible) {
                    val imm = host.getSystemService(InputMethodManager::class.java)
                    imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                }
            }, KEYBOARD_DELAY_MS)
        } else {
            view.clearFocus()
            val imm = host.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    // ── Actions ───────────────────────────────────────────────────────────────

    /** A hold on the bubble starts talking; only a microphone that starts out closed can be opened. */
    private fun beginTalkHold() {
        if (talkHeld || !audioBridge.isMuted.value) return
        talkHeld = true
        audioBridge.setPushToTalkHeld(true)
    }

    private fun endTalkHold() {
        if (!talkHeld) return
        talkHeld = false
        audioBridge.setPushToTalkHeld(false)
    }

    /** A channel row was tapped: try without a password; a refusal opens the inline field. */
    private fun onChannelClick(channel: Channel) {
        closeKeyboardAndInput()
        // From here on a refusal of this move is this window's to answer
        // (see the `channelPasswordRequired` collector)
        pendingPasswordChannel = channel.id
        tsClient.moveToChannel(channel.id)
    }

    private fun submitChannelPassword(channelId: Long, password: String) {
        if (password.isEmpty()) return
        // A wrong password is refused the same way: the field stays for another try
        pendingPasswordChannel = channelId
        tsClient.moveToChannel(channelId, password)
    }

    private fun closeKeyboardAndInput() {
        passwordChannelId = null
        setKeyboardVisible(false)
    }

    private fun toggleCollapsed(channelId: Long) {
        collapsedChannels = if (channelId in collapsedChannels) {
            collapsedChannels - channelId
        } else {
            collapsedChannels + channelId
        }
    }

    /** The header's home button: the app comes forward, and the window hides on its own. */
    private fun openApp() {
        try {
            host.startActivity(
                Intent(host, MainActivity::class.java).addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP,
                ),
            )
        } catch (e: Exception) {
            Log.w(TAG, "Could not bring the app to the front", e)
        }
    }

    // ── Session helpers ───────────────────────────────────────────────────────

    private fun myChannelId(): Long? {
        val myId = tsClient.clientId ?: return null
        return tsClient.users.value.find { it.id == myId }?.channelId
    }

    private fun updateChannelName() {
        val currentChannelId = myChannelId() ?: return
        channelName = tsClient.channels.value.find { it.id == currentChannelId }?.name
    }

    private fun refreshActiveSpeakerName() {
        activeSpeakerName = activeSpeakerId?.let { findUserNickname(it) }
    }

    /** Publish who the overlay shows as speaking, with their cached avatar. */
    private fun applyActiveSpeaker(speakerId: Int, isWhisper: Boolean) {
        activeSpeakerId = speakerId
        activeSpeakerIsWhisper = isWhisper
        activeSpeakerName = findUserNickname(speakerId)
        // Cached avatar only — re-downloading on every talk burst would spam
        // the server with transfers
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
        val prefs = host.getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE)
        prefs.edit().apply {
            putInt(if (landscape) "position_x_land" else "position_x", lastSavedX)
            putInt(if (landscape) "position_y_land" else "position_y", lastSavedY)
            apply()
        }
    }

    private fun loadSavedPosition() {
        val prefs = host.getSharedPreferences(POSITION_PREFS, Context.MODE_PRIVATE)
        val xKey = if (landscape) "position_x_land" else "position_x"
        val yKey = if (landscape) "position_y_land" else "position_y"
        lastSavedX = prefs.getInt(xKey, 100)
        lastSavedY = prefs.getInt(yKey, 300)
    }

    // ── Compose content ───────────────────────────────────────────────────────

    @Composable
    private fun OverlayContent() {
        val myId = tsClient.clientId
        val users by tsClient.users.collectAsStateWithLifecycle()
        val channels by tsClient.channels.collectAsStateWithLifecycle()
        val isMicMuted by audioBridge.isMuted.collectAsStateWithLifecycle()
        val isOutputMuted by audioBridge.isOutputMuted.collectAsStateWithLifecycle()

        Box(
            modifier = Modifier
                .wrapContentSize()
                .background(Color.Transparent)
                .onSizeChanged { size -> onSizeChanged(size.width, size.height) },
        ) {
            if (isExpanded) {
                OverlayPanel(
                    myId = myId,
                    users = users,
                    channels = channels,
                    isMicMuted = isMicMuted,
                    isOutputMuted = isOutputMuted,
                )
            } else {
                OverlayBubble(myId = myId, users = users, isMicMuted = isMicMuted)
            }
        }
    }

    @Composable
    private fun OverlayBubble(myId: Int?, users: List<User>, isMicMuted: Boolean) {
        // The box is a size larger than the circle so the badges can sit on
        // the rim without being clipped by it
        Box(modifier = Modifier.size(BUBBLE_TOUCH_SIZE), contentAlignment = Alignment.Center) {
            val localUser = myId?.let { id -> users.find { it.id == id } }
            val localUid = localUser?.uid
            val isLocalUserSpeaking = myId != null && (delayedLocalSpeaking || activeSpeakerId == myId)
            val isRemoteUserSpeaking = activeSpeakerId != null && activeSpeakerId != myId
            val isSpeaking = isLocalUserSpeaking || isRemoteUserSpeaking

            val displayAvatar = when {
                isLocalUserSpeaking -> {
                    if (!localUid.isNullOrEmpty()) {
                        avatarCache.getAvatar(localUid, localUser?.avatarId) ?: activeSpeakerAvatar
                    } else {
                        activeSpeakerAvatar
                    }
                }
                isRemoteUserSpeaking -> activeSpeakerAvatar
                else -> if (!localUid.isNullOrEmpty()) avatarCache.getAvatar(localUid, localUser?.avatarId) else null
            }

            // Amber ring marks a whisper speaker; own speech never arrives as
            // talk status, so gate it on the whisper mode
            val isLocalUserWhispering = isLocalUserSpeaking && WhisperManager.isWhisperActive
            val borderColor = when {
                talkHeld -> Color(0xFFFFB300)
                isLocalUserWhispering -> Color(0xFFFFB300)
                isRemoteUserSpeaking && activeSpeakerIsWhisper -> Color(0xFFFFB300)
                isSpeaking -> Color(0xFF2196F3)
                else -> Color(0x4DFFFFFF)
            }
            val borderWidth = if (isSpeaking || talkHeld) 2.dp else 1.dp

            BubbleSurface(
                borderWidth = borderWidth,
                borderColor = borderColor,
                onTap = { toggleExpanded() },
                onDrag = { dx, dy -> moveBy(dx, dy) },
                onDragEnd = { endDrag() },
                onHoldStart = { beginTalkHold() },
                onHoldEnd = { endTalkHold() },
            ) {
                if (displayAvatar != null) {
                    androidx.compose.foundation.Image(
                        bitmap = displayAvatar,
                        contentDescription = stringResource(R.string.overlay_avatar),
                        modifier = Modifier.fillMaxSize().clip(CircleShape),
                        contentScale = ContentScale.Crop,
                    )
                } else if (isSpeaking) {
                    Icon(
                        Icons.Default.Person,
                        contentDescription = stringResource(R.string.overlay_active_speaker),
                        tint = Color.White,
                        modifier = Modifier.align(Alignment.Center),
                    )
                } else {
                    androidx.compose.foundation.Image(
                        painter = androidx.compose.ui.res.painterResource(id = R.drawable.ic_launcher_foreground),
                        contentDescription = stringResource(R.string.overlay_open_panel),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .fillMaxSize(0.8f),
                        contentScale = ContentScale.Crop,
                    )
                }
                // Expand affordance: a subtle chevron so the bubble reads as tappable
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

            // Unread: channel messages plus every private conversation
            val unread = unreadChannel + unreadPrivate
            if (unread > 0) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(18.dp),
                    shape = CircleShape,
                    color = Color(0xFFD32F2F),
                    border = BorderStroke(1.5.dp, Color(0xE61A1A1A)),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = if (unread > 99) "99+" else unread.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 9.sp,
                            color = Color.White,
                        )
                    }
                }
            }
            if (isMicMuted) {
                Surface(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .size(18.dp),
                    shape = CircleShape,
                    color = Color(0xFFD32F2F),
                    border = BorderStroke(1.5.dp, Color(0xE61A1A1A)),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Default.MicOff,
                            contentDescription = stringResource(R.string.mute_mic),
                            tint = Color.White,
                            modifier = Modifier.size(11.dp),
                        )
                    }
                }
            }
        }
    }

    /**
     * The bubble with its gesture: tap expands, drag moves the window, and a
     * long press holds the microphone open until the finger lifts.
     *
     * The hold waits out the long-press timeout on its own terms rather than
     * with Compose's helpers: those treat the drag handler's consumed moves
     * (and a finger that leaves the node) as a cancel, which used to close
     * the microphone mid-sentence.
     */
    @Composable
    private fun BubbleSurface(
        borderWidth: androidx.compose.ui.unit.Dp,
        borderColor: Color,
        onTap: () -> Unit,
        onDrag: (Float, Float) -> Unit,
        onDragEnd: () -> Unit,
        onHoldStart: () -> Unit,
        onHoldEnd: () -> Unit,
        content: @Composable androidx.compose.foundation.layout.BoxScope.() -> Unit,
    ) {
        var dragged by remember { mutableStateOf(false) }
        var suppressClick by remember { mutableStateOf(false) }
        var holdOwnsBubble by remember { mutableStateOf(false) }
        var windowMoved by remember { mutableStateOf(false) }
        val micClosed by rememberUpdatedState(audioBridge.isMuted.value)
        val latestHoldStart by rememberUpdatedState(onHoldStart)
        val latestHoldEnd by rememberUpdatedState(onHoldEnd)
        val haptics = LocalHapticFeedback.current

        Surface(
            modifier = Modifier
                .size(BUBBLE_SIZE)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        dragged = false
                        suppressClick = false
                        windowMoved = false
                        // Only a microphone that starts out closed can be opened by a hold
                        if (!micClosed) return@awaitEachGesture
                        if (!awaitHoldStart(down, dragStarted = { dragged })) return@awaitEachGesture

                        suppressClick = true
                        holdOwnsBubble = true
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        latestHoldStart()
                        try {
                            val escape = awaitHoldEnd(down)
                            if (escape != null) {
                                // The finger is dragging rather than holding:
                                // hand the gesture over, movement included
                                holdOwnsBubble = false
                                windowMoved = true
                                onDrag(escape.x, escape.y)
                            }
                        } finally {
                            holdOwnsBubble = false
                            // A cancelled gesture and a normal lift both have to close the microphone
                            latestHoldEnd()
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { dragged = true },
                        onDragEnd = { if (windowMoved) onDragEnd() },
                        onDragCancel = { if (windowMoved) onDragEnd() },
                    ) { change, amount ->
                        change.consume()
                        // A hold owns the bubble until its escape fires: a
                        // trembling hand must not throw the window across the screen
                        if (holdOwnsBubble) return@detectDragGestures
                        windowMoved = true
                        onDrag(amount.x, amount.y)
                    }
                }
                .clickable {
                    if (dragged || suppressClick) {
                        dragged = false
                        suppressClick = false
                    } else {
                        onTap()
                    }
                },
            shape = CircleShape,
            color = Color(0x991A1A1A),
            border = BorderStroke(borderWidth, borderColor),
        ) {
            Box(contentAlignment = Alignment.Center) {
                content()
            }
        }
    }

    @Composable
    private fun OverlayPanel(
        myId: Int?,
        users: List<User>,
        channels: List<Channel>,
        isMicMuted: Boolean,
        isOutputMuted: Boolean,
    ) {
        val configuration = LocalConfiguration.current
        val panelMaxHeight = minOf(PANEL_MAX_HEIGHT, configuration.screenHeightDp.dp - 24.dp)
        // Derived from the collected roster: the channel view recomposes on a
        // move because this parameter changes, not because it reads a flow value
        val currentChannelId = myId?.let { id -> users.firstOrNull { it.id == id }?.channelId }
        Surface(
            modifier = Modifier
                .width(PANEL_WIDTH)
                .heightIn(max = panelMaxHeight),
            shape = RoundedCornerShape(16.dp),
            color = Color(0xF21A1A1A),
            border = BorderStroke(1.dp, Color(0x33FFFFFF)),
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                PanelHeader()

                if (captureStatus.state == dev.tsdroid.bridge.CaptureState.UNAVAILABLE) {
                    WarningStrip(
                        text = when (captureStatus.reason) {
                            CaptureUnavailableReason.PERMISSION_MISSING -> stringResource(R.string.overlay_mic_permission_missing)
                            CaptureUnavailableReason.SILENCED_BY_SYSTEM -> stringResource(R.string.overlay_mic_silenced)
                            else -> stringResource(R.string.overlay_mic_unavailable)
                        },
                    )
                }

                PanelTabs()
                Divider(color = Color(0x33FFFFFF), thickness = 1.dp)

                Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    when (panelView) {
                        OverlayView.MEMBERS -> MembersView(myId, users)
                        OverlayView.CHANNELS -> ChannelsView(channels, currentChannelId)
                        OverlayView.CHAT -> ChatView(users)
                    }
                }

                Divider(color = Color(0x33FFFFFF), thickness = 1.dp)
                ActionRow(isMicMuted = isMicMuted, isOutputMuted = isOutputMuted)
            }
        }
    }

    @Composable
    private fun PanelHeader() {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragEnd = { endDrag() },
                        onDragCancel = { endDrag() },
                    ) { change, amount ->
                        change.consume()
                        moveBy(amount.x, amount.y)
                    }
                }
                .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(if (connected) Color(0xFF4CAF50) else Color(0xFFF44336), CircleShape),
            )
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = channelName ?: stringResource(R.string.overlay_offline),
                    style = MaterialTheme.typography.titleSmall,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            PanelIconButton(
                icon = Icons.Default.Home,
                contentDescription = stringResource(R.string.overlay_open_app),
                onClick = { openApp() },
            )
            PanelIconButton(
                icon = Icons.Default.KeyboardArrowDown,
                contentDescription = stringResource(R.string.overlay_minimize),
                onClick = { toggleExpanded() },
            )
        }
    }

    @Composable
    private fun PanelTabs() {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            PanelTab(stringResource(R.string.overlay_tab_members), panelView == OverlayView.MEMBERS) {
                selectTab(OverlayView.MEMBERS)
            }
            PanelTab(stringResource(R.string.overlay_tab_channels), panelView == OverlayView.CHANNELS) {
                selectTab(OverlayView.CHANNELS)
            }
            PanelTab(stringResource(R.string.overlay_tab_chat), panelView == OverlayView.CHAT) {
                selectTab(OverlayView.CHAT)
            }
        }
    }

    /** Another list is shown: a password prompt belongs to the channel list and does not travel with it. */
    private fun selectTab(view: OverlayView) {
        if (view != OverlayView.CHANNELS) closeKeyboardAndInput()
        pendingPasswordChannel = null
        panelView = view
    }

    @Composable
    private fun PanelTab(label: String, selected: Boolean, onClick: () -> Unit) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) Color.White else Color(0x99FFFFFF),
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(if (selected) Color(0x33FFFFFF) else Color.Transparent)
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }

    @Composable
    private fun MembersView(myId: Int?, users: List<User>) {
        val activeUsers = users.filter { it.channelId == myChannelId() }
        if (activeUsers.isEmpty()) {
            EmptyHint(stringResource(R.string.overlay_members_empty))
            return
        }
        LazyColumn(modifier = Modifier.fillMaxSize().padding(vertical = 4.dp)) {
            items(activeUsers, key = { it.id }) { user ->
                MemberRow(myId = myId, user = user)
            }
        }
    }

    @Composable
    private fun MemberRow(myId: Int?, user: User) {
        val isSpeaking = if (user.id == myId) {
            delayedLocalSpeaking || activeSpeakerId == myId
        } else {
            user.id == activeSpeakerId
        }
        var avatarBitmap by remember(user.uid) { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(user.uid) {
            if (!user.uid.isNullOrEmpty()) {
                val cached = avatarCache.getAvatar(user.uid, user.avatarId)
                if (cached != null) {
                    avatarBitmap = cached
                } else if (!avatarCache.hasNoAvatar(user.uid, user.avatarId)) {
                    // The download spans several user-list re-emissions: on
                    // resume, skip the write if this slot was recreated —
                    // writing a disposed remember state races composition
                    avatarCache.loadAvatar(user.uid, user.avatarId, tsClient)
                    if (isActive) {
                        avatarBitmap = avatarCache.getAvatar(user.uid, user.avatarId)
                    }
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 3.dp, horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(22.dp)
                    .then(
                        if (isSpeaking) {
                            Modifier.background(Color.Transparent)
                                .border(2.dp, Color(0xFF2196F3), CircleShape)
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (avatarBitmap != null) {
                    androidx.compose.foundation.Image(
                        bitmap = avatarBitmap!!,
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize().clip(CircleShape),
                        contentScale = ContentScale.Crop,
                    )
                } else {
                    Icon(
                        Icons.Default.Person,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = user.nickname,
                style = MaterialTheme.typography.bodySmall,
                color = if (isSpeaking) Color.White else Color(0xCCFFFFFF),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    private fun ChannelsView(channels: List<Channel>, currentChannelId: Long?) {
        val rows = remember(channels, collapsedChannels) { channelRows(channels, collapsedChannels) }
        if (rows.isEmpty()) {
            EmptyHint(stringResource(R.string.overlay_channels_empty))
            return
        }
        val listState = rememberLazyListState()
        val focusRequester = remember { FocusRequester() }
        // The password field is the only text input in the window; the window
        // only takes focus (needed for the IME) while it is open
        LaunchedEffect(passwordChannelId) {
            setKeyboardVisible(passwordChannelId != null)
            val target = passwordChannelId ?: return@LaunchedEffect
            // A lazy list composes only the rows on screen. Bring the row
            // being asked about into view when it is not: the field on it is
            // what takes the focus, and there is nothing to focus before the
            // row is composed
            val index = rows.indexOfFirst { it.channel.id == target }
            val onScreen = listState.layoutInfo.visibleItemsInfo.any { it.index == index }
            if (index >= 0 && !onScreen) listState.scrollToItem(index)
            focusRequester.requestFocusIfThere()
        }
        DisposableEffect(Unit) {
            onDispose { setKeyboardVisible(false) }
        }
        LazyColumn(modifier = Modifier.fillMaxSize().padding(vertical = 4.dp), state = listState) {
            items(rows, key = { it.channel.id }) { row ->
                Column {
                    ChannelTreeRow(
                        row = row,
                        collapsing = row.channel.id in collapsedChannels,
                        onToggle = { toggleCollapsed(row.channel.id) },
                        onClick = { onChannelClick(row.channel) },
                        contentColor = Color(0xE6FFFFFF),
                        indentPerLevel = 10.dp,
                        modifier = Modifier
                            .padding(vertical = 3.dp, horizontal = 10.dp)
                            .then(if (row.channel.id == currentChannelId) Modifier.background(Color(0x26FFFFFF), RoundedCornerShape(6.dp)) else Modifier),
                    )
                    if (passwordChannelId == row.channel.id) {
                        InlinePasswordField(
                            focusRequester = focusRequester,
                            onSubmit = { password -> submitChannelPassword(row.channel.id, password) },
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun InlinePasswordField(focusRequester: FocusRequester, onSubmit: (String) -> Unit) {
        var text by remember { mutableStateOf("") }
        // The field asks for the focus itself as well: being composed means
        // its row is on screen, so by now there is a node to focus — which is
        // not certain where the panel asks
        LaunchedEffect(Unit) {
            focusRequester.requestFocusIfThere()
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 10.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0x33FFFFFF))
                    .padding(horizontal = 8.dp, vertical = 6.dp),
            ) {
                if (text.isEmpty()) {
                    Text(
                        text = stringResource(R.string.overlay_channel_password),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0x80FFFFFF),
                    )
                }
                BasicTextField(
                    value = text,
                    onValueChange = { text = it },
                    singleLine = true,
                    textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { onSubmit(text) }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester),
                )
            }
            IconButton(
                onClick = { onSubmit(text) },
                modifier = Modifier.size(30.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Check,
                    contentDescription = stringResource(R.string.confirm),
                    tint = Color.White,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }

    @Composable
    private fun ChatView(users: List<User>) {
        val preview = chatPreview
        if (preview.isEmpty) {
            EmptyHint(stringResource(R.string.overlay_chat_empty))
            return
        }
        LazyColumn(modifier = Modifier.fillMaxSize().padding(vertical = 4.dp)) {
            if (preview.channel.isNotEmpty()) {
                item { SectionLabel(stringResource(R.string.overlay_chat_channel)) }
                items(preview.channel) { message ->
                    ChatLine(message)
                }
            }
            if (preview.private.isNotEmpty()) {
                item { SectionLabel(stringResource(R.string.overlay_chat_private)) }
                items(preview.private) { conversation ->
                    PrivateLine(preview = conversation, users = users)
                }
            }
        }
    }

    @Composable
    private fun ChatLine(message: ChatMessage) {
        Column(modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp)) {
            Text(
                text = if (message.isMe) stringResource(R.string.overlay_me) else message.sender,
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF90CAF9),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = message.text,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xE6FFFFFF),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    private fun PrivateLine(preview: PrivateChatPreview, users: List<User>) {
        val nickname = users.firstOrNull { it.uid == preview.conversationKey }?.nickname
            ?: preview.conversationKey
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = nickname,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF90CAF9),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = preview.last.text,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (preview.unread > 0) Color.White else Color(0xB3FFFFFF),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (preview.unread > 0) {
                Surface(shape = CircleShape, color = Color(0xFFD32F2F), modifier = Modifier.size(16.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            text = if (preview.unread > 99) "99+" else preview.unread.toString(),
                            style = MaterialTheme.typography.labelSmall,
                            fontSize = 9.sp,
                            color = Color.White,
                        )
                    }
                }
            }
        }
    }

    @Composable
    private fun SectionLabel(text: String) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Medium,
            color = Color(0x99FFFFFF),
            modifier = Modifier.padding(start = 10.dp, end = 10.dp, top = 6.dp, bottom = 2.dp),
        )
    }

    @Composable
    private fun EmptyHint(text: String) {
        Box(modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp), contentAlignment = Alignment.Center) {
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0x80FFFFFF),
            )
        }
    }

    @Composable
    private fun WarningStrip(text: String) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 2.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0x4DFFB300))
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Default.MicOff,
                contentDescription = null,
                tint = Color(0xFFFFB300),
                modifier = Modifier.size(14.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFFFD54F),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    @Composable
    private fun ActionRow(isMicMuted: Boolean, isOutputMuted: Boolean) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(
                onClick = { audioBridge.toggleMute() },
                modifier = Modifier.background(
                    if (isMicMuted) Color(0x66F44336) else Color(0x33FFFFFF),
                    CircleShape,
                ),
            ) {
                Icon(
                    imageVector = if (isMicMuted) Icons.Default.MicOff else Icons.Default.Mic,
                    contentDescription = stringResource(if (isMicMuted) R.string.unmute_mic else R.string.mute_mic),
                    tint = Color.White,
                )
            }
            IconButton(
                onClick = { audioBridge.toggleOutputMute() },
                modifier = Modifier.background(
                    if (isOutputMuted) Color(0x66F44336) else Color(0x33FFFFFF),
                    CircleShape,
                ),
            ) {
                Icon(
                    imageVector = if (isOutputMuted) Icons.Default.HeadsetOff else Icons.Default.Headset,
                    contentDescription = stringResource(if (isOutputMuted) R.string.notif_unmute else R.string.notif_mute),
                    tint = Color.White,
                )
            }
            IconButton(
                onClick = onDisconnect,
                modifier = Modifier.background(Color(0x33FFFFFF), CircleShape),
            ) {
                Icon(
                    imageVector = Icons.Default.ExitToApp,
                    contentDescription = stringResource(R.string.disconnect),
                    tint = Color(0xFFFF5252),
                )
            }
        }
    }

    @Composable
    private fun PanelIconButton(
        icon: androidx.compose.ui.graphics.vector.ImageVector,
        contentDescription: String,
        onClick: () -> Unit,
    ) {
        IconButton(onClick = onClick, modifier = Modifier.size(30.dp)) {
            Icon(
                imageVector = icon,
                contentDescription = contentDescription,
                tint = Color(0xCCFFFFFF),
                modifier = Modifier.size(18.dp),
            )
        }
    }

    companion object {
        private const val TAG = "FloatingOverlay"

        /** How long someone has to keep talking before the bubble shows them. */
        private const val SPEAKER_DELAY_MS = 500L

        /** Gap kept between the docked window and the screen edge. */
        private const val EDGE_MARGIN_DP = 8f

        /** How long the expand/collapse anchor stays armed for the size change it expects. */
        private const val ANCHOR_WINDOW_MS = 400L

        /** How long the window manager gets to apply the focus change before the IME is asked. */
        private const val KEYBOARD_DELAY_MS = 120L

        private val BUBBLE_SIZE = 40.dp
        private val BUBBLE_TOUCH_SIZE = 48.dp
        private val PANEL_WIDTH = 248.dp
        private val PANEL_MAX_HEIGHT = 340.dp

        private const val POSITION_PREFS = "floating_window_prefs"
    }
}

/** [FocusRequester.requestFocus] for a field that may not be composed: nothing happens then, instead of a crash. */
private fun FocusRequester.requestFocusIfThere() {
    runCatching { requestFocus() }
}

/**
 * Where the bubble is while the window shows the panel that opened from it.
 *
 * The panel grows out of the bubble keeping the bubble's docked edge, so the
 * bubble sits at that same edge of the panel; opening the panel moves the
 * window sideways only. Remembering the panel's own corner instead would put
 * the next bubble a panel's width in from its edge — and on a wide screen
 * another panel's width further in with every round of opening and hiding.
 *
 * @param panelY the window's vertical position, which is the bubble's own
 */
internal fun bubblePositionFromPanel(
    panelX: Int,
    panelWidth: Int,
    panelY: Int,
    bubbleWidth: Int,
    screenWidth: Int,
): Pair<Int, Int> {
    val dockedRight = panelX + panelWidth / 2 >= screenWidth / 2
    val x = if (dockedRight) panelX + panelWidth - bubbleWidth else panelX
    return x.coerceIn(0, (screenWidth - bubbleWidth).coerceAtLeast(0)) to panelY
}

/**
 * Whether a password refusal from the server is the floating window's own to
 * answer with its inline field.
 *
 * It is when the window asked for the move — a channel row was tapped, or a
 * password was submitted from the field — from the channel list, and that
 * list is still on screen. Every other refusal (the main screen's move, the
 * service's way back into a protected channel after a reconnect) belongs to
 * whoever made the move.
 */
internal fun passwordPromptIsOwn(
    pendingChannelId: Long?,
    refusedChannelId: Long,
    windowShown: Boolean,
    channelsShown: Boolean,
): Boolean = windowShown && channelsShown && pendingChannelId == refusedChannelId

/**
 * Splits a drag delta into whole pixels to move the window by now, and the
 * fraction to carry into the next event.
 *
 * Truncating each delta on its own throws the sub-pixel movement away event
 * after event, so the window simply refuses to follow a slow, careful drag.
 */
internal fun dragStep(delta: Float, remainder: Float): Pair<Int, Float> {
    val total = delta + remainder
    val whole = total.toInt()
    return whole to (total - whole)
}

/**
 * Where the window lands when the finger lets go: against the nearer side
 * edge, [margin] pixels in from it, and kept inside the screen vertically.
 */
internal fun snapPosition(
    x: Int,
    y: Int,
    windowWidth: Int,
    windowHeight: Int,
    screenWidth: Int,
    screenHeight: Int,
    margin: Int = 0,
): Pair<Int, Int> {
    val maxX = (screenWidth - windowWidth).coerceAtLeast(0)
    val maxY = (screenHeight - windowHeight).coerceAtLeast(0)
    val clampedX = x.coerceIn(0, maxX)
    val clampedY = y.coerceIn(0, maxY)
    val leftDistance = clampedX
    val rightDistance = maxX - clampedX
    val snappedX = if (leftDistance <= rightDistance) {
        margin.coerceAtMost(maxX)
    } else {
        (maxX - margin).coerceAtLeast(0)
    }
    return snappedX to clampedY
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

/**
 * Waits out the long-press timeout that turns a press into push-to-talk.
 *
 * Reads on the [PointerEventPass.Initial] pass and ignores whether the event
 * was consumed, which is the whole point: the drag handler beside this one
 * consumes every movement past the touch slop, and Compose's own
 * `awaitLongPressOrCancellation` reads exactly that consumption as "cancelled".
 *
 * @param dragStarted whether the drag handler has taken the gesture over already
 * @return true when the finger is still down — and still — once the timeout has run out
 */
private suspend fun AwaitPointerEventScope.awaitHoldStart(
    down: PointerInputChange,
    dragStarted: () -> Boolean,
): Boolean {
    val slop = viewConfiguration.touchSlop
    var released = false
    var moved = false
    withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        while (!released && !moved) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id }
            if (change == null || change.changedToUpIgnoreConsumed()) {
                released = true
            } else {
                moved = dragStarted() ||
                    (change.position - down.position).getDistance() > slop
            }
        }
    }
    return !released && !moved
}

/**
 * Waits for a push-to-talk hold to end.
 *
 * Nothing a hand does while holding a button down may end it: trembling,
 * drifting past the touch slop, wandering off the bubble. The single
 * exception is a finger moved on purpose — that is a drag, and the window
 * has to obey it.
 *
 * @return the movement to hand over to the drag, or null when the hold ended
 *         by itself (or the finger lifted)
 */
private suspend fun AwaitPointerEventScope.awaitHoldEnd(down: PointerInputChange): androidx.compose.ui.geometry.Offset? {
    val escape = HOLD_DRAG_ESCAPE_DP.toPx()
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Initial)
        val change = event.changes.firstOrNull { it.id == down.id } ?: return null
        if (change.changedToUpIgnoreConsumed()) return null
        val moved = change.position - down.position
        if (moved.getDistance() >= escape) return moved
    }
}

/** How far a finger has to travel from a held bubble to become a drag again. */
private val HOLD_DRAG_ESCAPE_DP = 24.dp
