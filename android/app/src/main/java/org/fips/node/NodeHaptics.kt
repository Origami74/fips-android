package org.fips.node

import android.content.Context
import android.media.AudioAttributes
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager

/** What the phone feels like when the node is switched on or off. */
object NodeHaptics {
    /** One stretch of a pattern: [amplitude] 0 (still) to 255 (full). */
    internal class Buzz(val ms: Long, val amplitude: Int)

    /** A whine that climbs, then a ready click. */
    internal val on = ramp(1_600, 10, 220) + Buzz(100, 0) + Buzz(30, 255)

    /** Winds down to nothing. */
    internal val off = ramp(1_000, 0, 200).reversed()

    /** Play the on or off pattern, in place of one still playing. */
    fun play(context: Context, on: Boolean) {
        val vibrator = vibrator(context)?.takeIf { it.hasVibrator() } ?: return
        val pattern = (if (on) this.on else off)
            .let { if (vibrator.hasAmplitudeControl()) it else dutyCycled(it) }
        val effect = VibrationEffect.createWaveform(
            pattern.map { it.ms }.toLongArray(), pattern.map { it.amplitude }.toIntArray(), -1,
        )
        vibrator.cancel()
        // Touch feedback, said outright: left out, Android guesses by length,
        // and long patterns would follow another vibration setting than short.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
        } else {
            @Suppress("DEPRECATION")
            vibrator.vibrate(
                effect,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build(),
            )
        }
    }

    private fun vibrator(context: Context): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            context.getSystemService(Vibrator::class.java)
        }

    /** For a motor that is only on or off: strength as the share of each
     *  (at most 40 ms) slice it is on. */
    internal fun dutyCycled(pattern: List<Buzz>): List<Buzz> = pattern.flatMap { step ->
        generateSequence(step.ms) { it - 40 }.takeWhile { it > 0 }.flatMap { left ->
            val slice = minOf(left, 40L)
            val on = slice * step.amplitude / 255
            sequenceOf(Buzz(on, 255), Buzz(slice - on, 0))
        }.filter { it.ms > 0 }.toList()
    }

    /** A smooth rise in 20 ms steps, most of it near the end. */
    private fun ramp(ms: Long, from: Int, to: Int): List<Buzz> {
        val n = (ms / 20).toInt()
        return (0 until n).map { i ->
            val x = i / (n - 1.0)
            Buzz(20, (from + (to - from) * x * x).toInt())
        }
    }
}
