package org.skepsun.kototoro.video.ui.compose

import android.view.KeyEvent

/**
 * The part of player key routing that is independent from Media3 and the Activity lifecycle.
 *
 * Controls own directional keys while they are visible. When the chrome is hidden, the same
 * keys are interpreted as a small seek or as a request to reveal the controls, which leaves the
 * Activity responsible only for the side effect.
 */
internal enum class VideoPlayerTvKeyAction {
    PASS_TO_FOCUS,
    SHOW_CONTROLS,
    TOGGLE_PLAYBACK,
    PLAY,
    PAUSE,
    PREVIOUS_CHAPTER,
    NEXT_CHAPTER,
    SEEK_BACKWARD,
    SEEK_FORWARD,
    SEEK_BACKWARD_10,
    SEEK_FORWARD_10,
    SEEK_BACKWARD_15,
    SEEK_FORWARD_15,
    SEEK_BACKWARD_30,
    SEEK_FORWARD_30,
    CONSUME,
}

internal fun resolveVideoPlayerTvKeyAction(
    keyCode: Int,
    controlsVisible: Boolean,
    screenLocked: Boolean,
): VideoPlayerTvKeyAction {
    val action = when (keyCode) {
        KeyEvent.KEYCODE_DPAD_CENTER,
        KeyEvent.KEYCODE_ENTER,
        KeyEvent.KEYCODE_NUMPAD_ENTER,
        // While locked the overlay's unlock target is the only focusable, and it owns OK.
        -> if (screenLocked || controlsVisible) {
            VideoPlayerTvKeyAction.PASS_TO_FOCUS
        } else {
            VideoPlayerTvKeyAction.SHOW_CONTROLS
        }

        KeyEvent.KEYCODE_DPAD_UP,
        KeyEvent.KEYCODE_DPAD_DOWN,
        -> if (controlsVisible && !screenLocked) {
            VideoPlayerTvKeyAction.PASS_TO_FOCUS
        } else {
            VideoPlayerTvKeyAction.SHOW_CONTROLS
        }

        KeyEvent.KEYCODE_MEDIA_PLAY -> VideoPlayerTvKeyAction.PLAY
        KeyEvent.KEYCODE_MEDIA_PAUSE -> VideoPlayerTvKeyAction.PAUSE
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        -> VideoPlayerTvKeyAction.TOGGLE_PLAYBACK

        KeyEvent.KEYCODE_MEDIA_PREVIOUS -> VideoPlayerTvKeyAction.PREVIOUS_CHAPTER
        KeyEvent.KEYCODE_MEDIA_NEXT -> VideoPlayerTvKeyAction.NEXT_CHAPTER

        KeyEvent.KEYCODE_MEDIA_REWIND -> VideoPlayerTvKeyAction.SEEK_BACKWARD
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> VideoPlayerTvKeyAction.SEEK_FORWARD

        // Explicit 10/15/30s seeks for TV remotes (color keys / media step keys).
        // These work both when controls are hidden and visible (they are direct commands).
        KeyEvent.KEYCODE_PROG_RED,
        KeyEvent.KEYCODE_MEDIA_STEP_BACKWARD,
        -> VideoPlayerTvKeyAction.SEEK_BACKWARD_10
        KeyEvent.KEYCODE_PROG_GREEN,
        KeyEvent.KEYCODE_MEDIA_STEP_FORWARD,
        -> VideoPlayerTvKeyAction.SEEK_FORWARD_10
        KeyEvent.KEYCODE_PROG_YELLOW -> VideoPlayerTvKeyAction.SEEK_BACKWARD_15
        KeyEvent.KEYCODE_PROG_BLUE -> VideoPlayerTvKeyAction.SEEK_FORWARD_15
        KeyEvent.KEYCODE_CHANNEL_DOWN -> VideoPlayerTvKeyAction.SEEK_BACKWARD_30
        KeyEvent.KEYCODE_CHANNEL_UP -> VideoPlayerTvKeyAction.SEEK_FORWARD_30

        KeyEvent.KEYCODE_DPAD_LEFT -> if (controlsVisible && !screenLocked) {
            VideoPlayerTvKeyAction.PASS_TO_FOCUS
        } else {
            VideoPlayerTvKeyAction.SEEK_BACKWARD
        }

        KeyEvent.KEYCODE_DPAD_RIGHT -> if (controlsVisible && !screenLocked) {
            VideoPlayerTvKeyAction.PASS_TO_FOCUS
        } else {
            VideoPlayerTvKeyAction.SEEK_FORWARD
        }

        else -> VideoPlayerTvKeyAction.PASS_TO_FOCUS
    }
    // Lock only player commands; Back and the overlay's unlock target must stay reachable,
    // and volume belongs to the system.
    return if (screenLocked && action != VideoPlayerTvKeyAction.PASS_TO_FOCUS) {
        VideoPlayerTvKeyAction.CONSUME
    } else {
        action
    }
}
