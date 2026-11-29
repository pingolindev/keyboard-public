// SPDX-FileCopyrightText: 2026 Pingolin LLC
// SPDX-License-Identifier: GPL-3.0-or-later

package com.pingolin.keyboard

import android.media.AudioManager
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * What a key press feels and sounds like, as the settings say. The vibration
 * is the phone's own for keyboards: it is felt only where touch vibration is
 * on in the phone's settings.
 */
object KeyFeedback {
    @Volatile
    var vibrate = true

    @Volatile
    var sound = false

    /** A key goes down. [effect] is one of AudioManager's key sounds. */
    fun tap(view: View, effect: Int = AudioManager.FX_KEYPRESS_STANDARD) {
        if (vibrate) view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        if (sound) {
            val audio = view.context.getSystemService(AudioManager::class.java) ?: return
            // Quiet while the phone is silent or on vibrate.
            if (audio.ringerMode == AudioManager.RINGER_MODE_NORMAL) audio.playSoundEffect(effect, -1f)
        }
    }

    /** The cursor moved a step under a finger sliding on Space. */
    fun step(view: View) {
        if (!vibrate) return
        val tick = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) HapticFeedbackConstants.TEXT_HANDLE_MOVE else HapticFeedbackConstants.CLOCK_TICK
        view.performHapticFeedback(tick)
    }

    /** A press held long enough to do something else. */
    fun longPress(view: View) {
        if (vibrate) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }
}
