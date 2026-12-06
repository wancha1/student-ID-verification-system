package com.example.util

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

object FeedbackHelper {

    fun playStartupSound(context: Context?) {
        context?.let {
            playTone(it, ToneGenerator.TONE_PROP_BEEP, 110, 55, vibrate = false)
        }
    }

    /** Positive acknowledgement that a signed student identity was recognised.
     * This does not mean gate movement or meal eligibility was authorised.
     */
    fun playVerifiedSoundAndHaptic(context: Context?) {
        context?.let {
            playTone(it, ToneGenerator.TONE_PROP_ACK, 170, 75, vibrate = true)
        }
    }

    fun playApprovedSoundAndHaptic(context: Context?) {
        context?.let {
            playTone(it, ToneGenerator.TONE_PROP_BEEP2, 180, 80, vibrate = true)
        }
    }

    fun playDeniedSoundAndHaptic(context: Context?) {
        context?.let {
            playTone(it, ToneGenerator.TONE_PROP_NACK, 330, 85, vibrate = true)
        }
    }

    fun playInvalidSoundAndHaptic(context: Context?) {
        context?.let {
            playTone(it, ToneGenerator.TONE_PROP_PROMPT, 430, 90, vibrate = true)
        }
    }

    fun playWarningSoundAndHaptic(context: Context?) {
        context?.let {
            playTone(it, ToneGenerator.TONE_PROP_BEEP, 260, 65, vibrate = true)
        }
    }

    fun playFeedback(context: Context, isApproved: Boolean) {
        if (isApproved) playApprovedSoundAndHaptic(context)
        else playDeniedSoundAndHaptic(context)
    }

    private fun playTone(
        context: Context,
        toneType: Int,
        durationMs: Int,
        volume: Int,
        vibrate: Boolean
    ) {
        try {
            if (vibrate) {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    manager?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                }

                vibrator?.let {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        val timings = if (toneType == ToneGenerator.TONE_PROP_ACK ||
                            toneType == ToneGenerator.TONE_PROP_BEEP2
                        ) longArrayOf(0, 100) else longArrayOf(0, 100, 70, 140)
                        val amplitudes = if (timings.size == 2) intArrayOf(0, 180)
                        else intArrayOf(0, 220, 0, 220)
                        it.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
                    } else {
                        @Suppress("DEPRECATION")
                        it.vibrate(durationMs.toLong())
                    }
                }
            }

            val generator = ToneGenerator(AudioManager.STREAM_NOTIFICATION, volume)
            if (generator.startTone(toneType, durationMs)) {
                Handler(Looper.getMainLooper()).postDelayed(
                    { runCatching { generator.release() } },
                    durationMs.toLong() + 100L
                )
            } else {
                generator.release()
            }
        } catch (_: Exception) {
            // Audio and haptic feedback are best-effort and must never block scanning.
        }
    }
}
