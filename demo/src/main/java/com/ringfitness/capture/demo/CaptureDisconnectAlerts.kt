package com.ringfitness.capture.demo

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import java.util.ArrayDeque

/** One instance per session. All playback and outage transitions are serialized on the main looper. */
internal class CaptureDisconnectAlerts(
    private val output: Output,
    private val main: Handler = Handler(Looper.getMainLooper())
) : AutoCloseable {
    constructor(context: Context) : this(DeviceOutput(context.applicationContext))

    internal interface Output {
        fun vibrate()
        fun play(resource: Int, finished: () -> Unit)
        fun release()
    }

    private val disconnected = mutableSetOf<String>()
    private val pending = ArrayDeque<Int>()
    private var playing = false
    @Volatile private var closed = false

    fun lost(device: String) {
        val clip = when (device) {
            "ring" -> R.raw.ring_disconnected
            "polar" -> R.raw.polar_disconnected
            else -> return
        }
        onMain {
            if (!closed && disconnected.add(device)) {
                output.vibrate()
                pending.addLast(clip)
                playNext()
            }
        }
    }

    fun restored(device: String) = onMain { disconnected.remove(device) }

    fun remindShake() = onMain {
        if (!closed && disconnected.isEmpty()) output.vibrate()
    }

    private fun playNext() {
        if (closed || playing) return
        val clip = pending.pollFirst() ?: return
        playing = true
        output.play(clip) {
            main.post {
                playing = false
                playNext()
            }
        }
    }

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == main.looper) block() else main.post(block)
    }

    override fun close() {
        if (closed) return
        closed = true
        onMain {
            pending.clear()
            output.release()
        }
    }

    private class DeviceOutput(private val app: Context) : Output {
        @Suppress("DEPRECATION")
        private val vibrator: Vibrator? =
            if (Build.VERSION.SDK_INT >= 31) app.getSystemService(VibratorManager::class.java)?.defaultVibrator
            else app.getSystemService(Vibrator::class.java)

        private val attributes = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
            .build()
        private var player: MediaPlayer? = null
        private var didVibrate = false

        @Suppress("DEPRECATION")
        override fun vibrate() {
            try {
                if (vibrator?.hasVibrator() == true) {
                    val effect = VibrationEffect.createWaveform(longArrayOf(0, 220, 120, 320), -1)
                    val alert = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build()
                    vibrator.vibrate(effect, alert)
                    didVibrate = true
                }
            } catch (e: RuntimeException) {
                Log.w("CaptureAlerts", "Could not vibrate", e)
            }
        }

        override fun play(resource: Int, finished: () -> Unit) {
            try {
                val current = checkNotNull(MediaPlayer.create(app, resource, attributes, AudioManager.AUDIO_SESSION_ID_GENERATE))
                player = current
                fun complete() {
                    if (player !== current) return
                    player = null
                    current.release()
                    finished()
                }
                current.setOnCompletionListener { complete() }
                current.setOnErrorListener { _, what, extra ->
                    Log.w("CaptureAlerts", "Alert playback failed ($what, $extra)")
                    complete()
                    true
                }
                current.start()
            } catch (e: RuntimeException) {
                Log.w("CaptureAlerts", "Could not play disconnect prompt", e)
                releasePlayer()
                finished()
            }
        }

        private fun releasePlayer() {
            val current = player
            player = null
            current?.release()
        }

        override fun release() {
            releasePlayer()
            if (didVibrate) vibrator?.cancel()
        }
    }
}
