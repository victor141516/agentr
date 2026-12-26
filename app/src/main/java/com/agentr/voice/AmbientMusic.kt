package com.agentr.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Very quiet music that plays for as long as the conversation mode is on, so the user can tell that it is. It is call
 * audio, like the agent's voice: same output, and the echo canceller removes it from the microphone.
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
    /** The agent's voice is around 0.3-0.5: this stays well under it. */
    private const val VOLUME = 0.09f

    private var track: AudioTrack? = null
    private var wanted = false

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

    fun start(scope: CoroutineScope) {
        synchronized(this) { wanted = true }
        scope.launch(Dispatchers.Default) {
            val pcm = render()
            synchronized(this@AmbientMusic) {
                // The mode may have ended while it was being made.
                if (wanted && track == null) track = runCatching { play(pcm) }.getOrNull()
            }
        }
    }

    @Synchronized
    fun stop() {
        wanted = false
        track?.let { t ->
            runCatching { t.pause() }
            t.release()
        }
        track = null
    }

    private fun play(pcm: ShortArray): AudioTrack {
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(AudioFormat.Builder().setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        t.write(pcm, 0, pcm.size)
        t.setLoopPoints(0, pcm.size, -1)
        t.setVolume(VOLUME)
        t.play()
        return t
    }
}
