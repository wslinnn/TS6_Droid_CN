package dev.tsdroid.ui.component

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.tsdroid.ui.theme.LocalNightMode
import dev.tsdroid.ui.theme.LocalReducedMotion
import kotlin.math.roundToInt

/**
 * The screen's overlay slot: at most one dialog or bottom sheet draws here at
 * a time.
 *
 * A single slot is enough because every dialog in the app is modal — no
 * screen opens a second one while the first is still up.
 */
@Stable
class GlassOverlayHostState {
    internal var content: (@Composable () -> Unit)? by mutableStateOf(null)
        private set

    internal fun show(block: @Composable () -> Unit) {
        content = block
    }

    internal fun clear() {
        content = null
    }
}

@Composable
fun rememberGlassOverlayHostState(): GlassOverlayHostState = remember { GlassOverlayHostState() }

/**
 * Where [GlassDialog] and [GlassBottomSheet] draw themselves.
 *
 * A dialog declared deep in the tree — inside a settings tab, inside a panel
 * that slides over the screen — would otherwise be clipped by whatever
 * contains it, and the floating bar (a sibling of the content, drawn above
 * it) would sit on top of its scrim. Through this host the dialog is
 * composed at the root of the window instead, wherever in the tree it was
 * declared.
 */
val LocalGlassOverlayHost = compositionLocalOf<GlassOverlayHostState?> { null }

/** The blur source the overlay draws its frosted panels over; null outside the host. */
private val LocalGlassOverlayHaze = compositionLocalOf<HazeState?> { null }

/**
 * Renders whatever a dialog or sheet currently wants on top. Put one at the
 * root of the window, after the content so that it draws last.
 */
@Composable
fun GlassOverlayHost(state: GlassOverlayHostState, hazeState: HazeState? = null) {
    CompositionLocalProvider(LocalGlassOverlayHaze provides hazeState) {
        state.content?.invoke()
    }
}

/**
 * In-app frosted dialog, drawn inside the app's own window (unlike the
 * platform dialog window, which cannot be blurred behind).
 *
 * Through [LocalGlassOverlayHost] the panel is composed at the window root,
 * over the whole screen; without a host it draws itself where it was
 * declared. The panel itself is [GlassSurface]: real-time backdrop blur on
 * Android 12+ when the host offers a [HazeState], a translucent pane below.
 */
@Composable
fun GlassDialog(
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.extraLarge,
    /** Shown between the title and the buttons: a list, a tree, text fields — anything. */
    body: (@Composable ColumnScope.() -> Unit)? = null,
    dismissButton: (@Composable () -> Unit)? = null,
    confirmButton: @Composable () -> Unit = {},
) {
    val host = LocalGlassOverlayHost.current
    val panel: @Composable () -> Unit = {
        GlassDialogPanel(onDismissRequest, title, modifier, shape, body, dismissButton, confirmButton)
    }
    if (host == null) {
        panel()
        return
    }
    // Hand this dialog to the window's slot, and drop it again when the dialog
    // leaves the composition
    SideEffect { host.show(panel) }
    DisposableEffect(host) { onDispose { host.clear() } }
}

@Composable
private fun GlassDialogPanel(
    onDismissRequest: () -> Unit,
    title: String,
    modifier: Modifier,
    shape: Shape,
    body: (@Composable ColumnScope.() -> Unit)?,
    dismissButton: (@Composable () -> Unit)?,
    confirmButton: @Composable () -> Unit,
) {
    // Without this a dialog the user cannot dismiss with the back gesture is a trap
    BackHandler(enabled = true) { onDismissRequest() }
    val dark = LocalNightMode.current
    val haze = LocalGlassOverlayHaze.current
    Box(modifier = modifier.fillMaxSize().zIndex(8f)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.42f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismissRequest,
                ),
        )
        // The panel takes the touch itself, even where it has nothing to
        // handle: without a pointer node of its own it is no hit target, and
        // a tap on the title, the text or the padding goes straight through
        // to the scrim behind it — which closes the dialog
        GlassSurface(
            wallpaper = null,
            shape = shape,
            elevation = 12.dp,
            backgroundColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            paneColor = overlayPaneColor(dark),
            hazeState = haze,
            hazeStyle = overlayHazeStyle(dark),
            modifier = Modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp)
                .widthIn(max = 420.dp)
                .pointerInput(Unit) {},
        ) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                Column(modifier = Modifier.padding(24.dp)) {
                    Text(text = title, style = MaterialTheme.typography.headlineSmall)
                    body?.invoke(this)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    }
}

/**
 * In-app frosted bottom sheet: drag the sheet down past [SHEET_DISMISS_DP] to
 * dismiss, tap the scrim or use back to dismiss otherwise.
 */
@Composable
fun GlassBottomSheet(
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    body: @Composable ColumnScope.() -> Unit,
) {
    val host = LocalGlassOverlayHost.current
    val panel: @Composable () -> Unit = {
        GlassBottomSheetPanel(onDismissRequest, modifier, body)
    }
    if (host == null) {
        panel()
        return
    }
    SideEffect { host.show(panel) }
    DisposableEffect(host) { onDispose { host.clear() } }
}

@Composable
private fun GlassBottomSheetPanel(
    onDismissRequest: () -> Unit,
    modifier: Modifier,
    body: @Composable ColumnScope.() -> Unit,
) {
    BackHandler(enabled = true) { onDismissRequest() }
    val dark = LocalNightMode.current
    val haze = LocalGlassOverlayHaze.current
    val reducedMotion = LocalReducedMotion.current
    // The offset is plain state while the finger is down (the sheet has to
    // track it exactly, which an animation cannot do), and is animated back
    // only on release
    var dragOffset by remember { mutableFloatStateOf(0f) }
    val dismissThresholdPx = with(LocalDensity.current) { SHEET_DISMISS_DP.dp.toPx() }
    Box(modifier = modifier.fillMaxSize().zIndex(8f)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.42f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismissRequest,
                ),
        )
        GlassSurface(
            wallpaper = null,
            // Only the top corners are rounded: the panel meets the bottom edge of the screen
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            elevation = 12.dp,
            backgroundColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            paneColor = overlayPaneColor(dark),
            hazeState = haze,
            hazeStyle = overlayHazeStyle(dark),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .offset { IntOffset(0, dragOffset.roundToInt()) }
                .draggable(
                    orientation = Orientation.Vertical,
                    state = rememberDraggableState { delta ->
                        dragOffset = (dragOffset + delta).coerceAtLeast(0f)
                    },
                    onDragStopped = {
                        if (dragOffset > dismissThresholdPx) {
                            onDismissRequest()
                        } else if (reducedMotion) {
                            dragOffset = 0f
                        } else {
                            // Suspend animation: no scope needed, and it runs to completion
                            // before the next drag can start
                            animate(initialValue = dragOffset, targetValue = 0f) { value, _ ->
                                dragOffset = value
                            }
                        }
                    },
                ),
        ) {
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        // The glass itself reaches the bottom edge; only its content has to
                        // clear the gesture bar, otherwise the panel would float above it
                        .navigationBarsPadding()
                        .padding(horizontal = 24.dp)
                        .padding(top = 10.dp)
                        .padding(bottom = 24.dp),
                ) {
                    // Grabber: the drag affordance Material's sheet draws, so the sheet still
                    // reads as draggable now that it is our own panel
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .padding(bottom = 12.dp)
                            .size(width = 32.dp, height = 4.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f)),
                    )
                    body()
                }
            }
        }
    }
}

/** Let the sheet be dragged down this far before letting go closes it. */
internal const val SHEET_DISMISS_DP = 96

/** 弹窗/底弹层底板：比悬浮 bar 更实一些，正文要清楚可读。 */
@Composable
private fun overlayPaneColor(dark: Boolean): Color =
    if (dark) MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.86f)
    else Color.White.copy(alpha = 0.88f)

/** 实时背板模糊样式：与悬浮 bar 同一档模糊，罩层更厚以保住可读性。 */
@Composable
private fun overlayHazeStyle(dark: Boolean): HazeStyle =
    if (dark) {
        HazeStyle(
            backgroundColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            tints = listOf(HazeTint(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f))),
            blurRadius = 28.dp,
            noiseFactor = 0.02f,
        )
    } else {
        HazeStyle(
            backgroundColor = Color.White,
            tints = listOf(HazeTint(Color.White.copy(alpha = 0.80f))),
            blurRadius = 28.dp,
            noiseFactor = 0.02f,
        )
    }
