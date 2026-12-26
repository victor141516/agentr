package com.agentr.voice

import android.annotation.SuppressLint
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import com.agentr.AppGraph
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.sqrt

/** Records the microphone as 16 kHz mono PCM16. Only [VoiceInput] and [CloudDictation] use it. */
internal object MicRecorder {
    private const val SAMPLE_RATE = 16_000
    /** 100 ms of 16-bit mono audio. */
    private const val CHUNK_BYTES = SAMPLE_RATE * 2 / 10
    /** Louder than this (dBFS) counts as speech. */
    const val SPEECH_DBFS = -42f

    /**
     * The microphone to record from; null = the phone's own. The one the user chose (long press on the mic button), when
     * connected. Without a choice, in the car prefer the car's own microphone (Bluetooth hands-free): it sits by the
     * driver and the car cancels its own speakers' echo; the phone's mic in a holder or pocket hears the speakers loudly.
     */
    fun device(graph: AppGraph): AudioDeviceInfo? {
        val setting = graph.settings.current.microphone
        Microphones.resolve(graph.app, setting).device?.let { return it }
        if (setting.isNotEmpty() || !AudioRoute.external(graph.app)) return null
        return graph.app.getSystemService(AudioManager::class.java).getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BUS }
    }

    /**
     * Records until [keepGoing] says no (asked every ~100 ms) or it is cancelled, giving every chunk and its volume in
     * dBFS to [onChunk]. [echoCancel]: record as in a call, to listen while the phone itself is speaking.
     */
    @SuppressLint("MissingPermission") // Callers check RECORD_AUDIO before starting.
    suspend fun record(
        graph: AppGraph, echoCancel: Boolean, keepGoing: () -> Boolean, onStart: () -> Unit = {}, onChunk: suspend (ByteArray, Float) -> Unit,
    ) = withContext(Dispatchers.IO) {
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = AudioRecord(
            if (echoCancel) MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, CHUNK_BYTES * 4),
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw DictationException("No se pudo abrir el micrófono.")
        }
        val am = graph.app.getSystemService(AudioManager::class.java)
        val mic = device(graph)
        if (mic != null) runCatching { record.preferredDevice = mic }
        // A Bluetooth microphone only records in communication mode (hands-free profile). The conversation mode is
        // already in it; a plain dictation enters it just while recording.
        val bluetooth = mic?.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
        val ownCall = bluetooth && am.mode != AudioManager.MODE_IN_COMMUNICATION
        if (ownCall) am.mode = AudioManager.MODE_IN_COMMUNICATION
        if (bluetooth) {
            // Asking again for the device already in use would restart the Bluetooth link.
            val current = am.communicationDevice
            if (ownCall || current?.type != mic?.type || current?.productName != mic?.productName) {
                am.availableCommunicationDevices.firstOrNull { it.type == mic?.type && it.productName == mic.productName }
                    ?.let { am.setCommunicationDevice(it) }
            }
        }
        val aec = if (echoCancel && AcousticEchoCanceler.isAvailable()) {
            runCatching { AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true } }.getOrNull()
        } else null
        try {
            record.startRecording()
            VoiceTrace.mark(
                "mic_recording",
                listOfNotNull(
                    if (echoCancel) "con cancelación de eco (${aec != null})" else null,
                    mic?.let { "micrófono: ${it.productName} (tipo ${it.type})" } ?: "micrófono del móvil",
                    if (AudioRoute.external(graph.app)) "altavoces externos" else null,
                ).joinToString(", "),
            )
            onStart()
            val buffer = ByteArray(CHUNK_BYTES)
            while (isActive && keepGoing()) {
                val n = record.read(buffer, 0, buffer.size)
                if (n < 0) throw DictationException("Error del micrófono ($n).")
                if (n == 0) continue
                val chunk = buffer.copyOf(n)
                val db = dbfs(chunk)
                if (db > SPEECH_DBFS) VoiceTrace.markSpeech()
                VoiceTrace.voiceActivity(db > SPEECH_DBFS)
                onChunk(chunk, db)
            }
        } finally {
            runCatching { aec?.release() }
            runCatching { record.stop() }
            record.release()
            if (ownCall) runCatching { am.clearCommunicationDevice(); am.mode = AudioManager.MODE_NORMAL }
        }
    }

    fun dbfs(pcm: ByteArray): Float {
        val samples = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var sum = 0.0
        val count = samples.remaining()
        if (count == 0) return -90f
        while (samples.hasRemaining()) {
            val s = samples.get() / 32768.0
            sum += s * s
        }
        val rms = sqrt(sum / count)
        return if (rms <= 1e-6) -90f else (20 * log10(rms)).toFloat()
    }
}
