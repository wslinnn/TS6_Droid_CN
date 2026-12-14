package dev.tsdroid.bridge

/**
 * Whether a captured frame may be encoded and sent.
 *
 * Three inputs, all of which have to agree:
 * - [muted] is the mute flag behind the microphone button and the notification
 *   toggle. Push-to-talk borrows it — holding temporarily clears it, releasing
 *   restores it — so "push-to-talk is held" is already folded into it.
 * - [doNotDisturb] blocks every microphone mode: nothing leaves the device
 *   while it is on, whatever the mute flag says.
 * - [whisperHeld] is a deliberate act of speaking, like a push-to-talk hold,
 *   so it gets past the mute flag. In push-to-talk mode that flag is the
 *   resting state; without this a whisper could never open the microphone.
 *
 * ```
 * muted | doNotDisturb | whisperHeld | transmit
 *   1   |      0       |      0      |   no
 *   1   |      0       |      1      |   yes
 *   0   |      0       |      0      |   yes
 *   0   |      0       |      1      |   yes
 *   any |      1       |     any     |   no
 * ```
 *
 * Voice activation still decides per frame in [MicMode.VAD] once permitted.
 */
internal fun transmitPermitted(muted: Boolean, doNotDisturb: Boolean, whisperHeld: Boolean): Boolean =
    !doNotDisturb && (!muted || whisperHeld)
