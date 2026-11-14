package org.flick.android.ui

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** Light tick on pickup, medium tick on a successful send, a short buzz on failure. */
class Haptics(context: Context) {
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31)
        context.getSystemService(VibratorManager::class.java)?.defaultVibrator
    else @Suppress("DEPRECATION") context.getSystemService(Vibrator::class.java)

    private fun play(e: VibrationEffect) {
        val v = vibrator ?: return
        if (v.hasVibrator()) runCatching { v.vibrate(e) }
    }

    fun pickup() = play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK))
    fun sent() = play(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
    fun error() = play(VibrationEffect.createWaveform(longArrayOf(0, 45, 35, 45, 35, 90), intArrayOf(0, 200, 0, 200, 0, 255), -1))
}
