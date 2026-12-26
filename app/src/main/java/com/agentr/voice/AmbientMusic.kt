package com.agentr.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.agentr.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Very quiet music that plays for as long as the conversation mode is on, so the user can tell that it is. It is call
 * audio, like the agent's voice: same output, and the echo canceller removes it from the microphone. Off by default;
 * the settings turn it on and set its volume, also while it plays.
 */
object AmbientMusic {
    const val SAMPLE_RATE = 16_000
    private const val CHORD_S = 6
    /** Soft chords (MIDI notes), high enough for the phone's speaker and for a headset in a call. */
    private val CHORDS = listOf(
        listOf(60, 64, 67, 71), // Cmaj7
        listOf(57, 64, 67, 72), // Am7
        listOf(60, 65, 69, 76), // Fmaj7
        listOf(59, 62, 67, 74), // G
    )
    /** Gain at 100 %: the agent's voice is around 0.3-0.5, so the music never covers it. */
    private const val MAX_GAIN = 0.3f
    private const val PREVIEW_MS = 4_000L

    private val pcm by lazy { render() }
    private var track: AudioTrack? = null
    private var follower: Job? = null
    private var previewing: Job? = null

    private fun gain(percent: Int) = MAX_GAIN * percent.coerceIn(0, 100) / 100f

    /** The loop: slow chords that fade into one another, with no jump from the end to the beginning. */
    fun render(): ShortArray {
        val seconds = CHORD_S * CHORDS.size
        val mix = DoubleArray(seconds * SAMPLE_RATE)
        CHORDS.forEachIndexed { c, notes ->
            notes.forEachIndexed { n, midi ->
                // A whole number of cycles in the loop, so it closes on itself.
                val hz = (440 * 2.0.pow((midi - 69) / 12.0) * seconds).roundToInt() / seconds.toDouble()
                // From the middle of the previous chord to the middle of the next one.
                val from = (c * CHORD_S - CHORD_S / 2) * SAMPLE_RATE
                for (i in 0 until 2 * CHORD_S * SAMPLE_RATE) {
                    val at = Math.floorMod(from + i, mix.size)
                    val t = at / SAMPLE_RATE.toDouble()
                    val fade = 0.5 - 0.5 * cos(PI * i / (CHORD_S * SAMPLE_RATE))
                    val sway = 0.8 + 0.2 * sin(2 * PI * (n + 2) * t / seconds)
                    val w = 2 * PI * hz * t
                    mix[at] += fade * sway * (sin(w) + 0.25 * sin(2 * w) + 0.08 * sin(3 * w))
                }
            }
        }
        val peak = mix.maxOf { abs(it) }
        return ShortArray(mix.size) { (mix[it] / peak * 0.9 * Short.MAX_VALUE).toInt().toShort() }
    }

    /** Plays as the settings say until [stop]. */
    @Synchronized
    fun start(graph: AppGraph) {
        stop()
        previewing?.cancel()
        follower = graph.scope.launch(Dispatchers.Default) {
            graph.settings.settings.map { if (it.ambientMusic) it.ambientMusicPercent else 0 }.distinctUntilChanged().collect { percent ->
                if (percent > 0) pcm // made here, outside the lock
                synchronized(this@AmbientMusic) {
                    // The mode may have ended while the music was being made.
                    if (!isActive) return@synchronized
                    val playing = track
                    when {
                        percent == 0 -> release()
                        playing != null -> playing.setVolume(gain(percent))
                        else -> track = runCatching { play(AudioAttributes.USAGE_VOICE_COMMUNICATION, gain(percent)) }.getOrNull()
                    }
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        follower?.cancel()
        follower = null
        release()
    }

    private fun release() {
        track?.let { t ->
            runCatching { t.pause() }
            t.release()
        }
        track = null
    }

    /** A few seconds at [percent], for the settings. During the mode there is no need: the change is heard at once. */
    @Synchronized
    fun preview(graph: AppGraph, percent: Int) {
        previewing?.cancel()
        if (follower != null) return
        previewing = graph.scope.launch(Dispatchers.Default) {
            val t = runCatching { play(AudioAttributes.USAGE_MEDIA, gain(percent)) }.getOrNull() ?: return@launch
            try {
                delay(PREVIEW_MS)
                for (i in 9 downTo 0) {
                    t.setVolume(gain(percent) * i / 10)
                    delay(40)
                }
            } finally {
                t.release()
            }
        }
    }

    @Synchronized
    fun stopPreview() {
        previewing?.cancel()
    }

    private fun play(usage: Int, gain: Float): AudioTrack {
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        t.write(pcm, 0, pcm.size)
        t.setLoopPoints(0, pcm.size, -1)
        t.setVolume(gain)
        t.play()
        return t
    }
}
