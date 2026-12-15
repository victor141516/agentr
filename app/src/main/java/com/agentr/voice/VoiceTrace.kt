package com.agentr.voice

import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Timing trace of the conversation mode, one block per turn, appended to Download/agentr-voice-trace.log.
 * Each line: wall clock, ms since the turn started, event and detail. A summary closes every turn.
 */
object VoiceTrace {
    private val io = Executors.newSingleThreadExecutor()
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT)
    private val file get() = File(Environment.getExternalStorageDirectory(), "Download/agentr-voice-trace.log")

    @Volatile private var turnStart = 0L
    private val marks = LinkedHashMap<String, Long>()
    private val lines = StringBuilder()
    private var turn = 0

    @Synchronized fun newTurn(detail: String) {
        flush()
        turn++
        turnStart = System.currentTimeMillis()
        marks.clear()
        lines.append("\n=== Turno $turn · ${SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(turnStart))} · $detail ===\n")
        mark("listen_start")
    }

    /** Records [event]; the first time of each event name is kept for the summary. */
    @Synchronized fun mark(event: String, detail: String = "") {
        val now = System.currentTimeMillis()
        // Outside a turn (e.g. phrases heard while the agent works): logged anyway, with no offset.
        if (turnStart == 0L) {
            lines.append(clock.format(Date(now))).append("  (fuera de turno)  ").append(event)
            if (detail.isNotEmpty()) lines.append("  ").append(detail.replace('\n', ' ').take(120))
            lines.append('\n')
            flush()
            return
        }
        marks.putIfAbsent(event, now)
        marks["last:$event"] = now
        lines.append(clock.format(Date(now))).append("  +").append(now - turnStart).append(" ms  ").append(event)
        if (detail.isNotEmpty()) lines.append("  ").append(detail.replace('\n', ' ').take(120))
        lines.append('\n')
        // Written at once (not at the end of the turn), so a turn that hangs can still be read.
        flush()
    }

    private val rawFile get() = File(Environment.getExternalStorageDirectory(), "Download/agentr-claude-ws.log")

    /**
     * Every frame received from Claude's voice WebSocket, untruncated, to Download/agentr-claude-ws.log. Also
     * the moments the microphone hears speech start or stop (by volume), so pauses can be lined up with frames.
     */
    fun raw(line: String) {
        val now = System.currentTimeMillis()
        val text = "${clock.format(Date(now))}  ${line.replace('\n', ' ')}\n"
        io.execute { runCatching { rawFile.appendText(text) } }
    }

    @Volatile private var speechOn = false
    @Volatile private var lastSpeechAt = 0L

    /** Volume-based voice activity, logged to the raw file only when it changes (with 300 ms of hysteresis). */
    fun voiceActivity(speech: Boolean) {
        val now = System.currentTimeMillis()
        if (speech) {
            lastSpeechAt = now
            if (!speechOn) { speechOn = true; raw("--- VOZ (micrófono) empieza") }
        } else if (speechOn && now - lastSpeechAt > 300) {
            speechOn = false
            raw("--- SILENCIO (micrófono) desde hace 300 ms")
        }
    }

    /** Speech chunk (100 ms) above the volume threshold: only the last one matters, so it is not logged per chunk. */
    @Synchronized fun markSpeech() {
        if (turnStart == 0L) return
        val now = System.currentTimeMillis()
        marks.putIfAbsent("speech", now)
        marks["last:speech"] = now
    }

    /** Closes the turn with the durations between the key steps. */
    @Synchronized fun endTurn() {
        if (turnStart == 0L) return
        mark("turn_end")
        fun gap(label: String, from: String, to: String) {
            val a = marks[from] ?: return
            val b = marks[to] ?: return
            lines.append(String.format(Locale.ROOT, "  %-34s %6d ms\n", label, b - a))
        }
        lines.append("--- Resumen ---\n")
        gap("abrir micrófono", "listen_start", "mic_recording")
        gap("conectar con Claude", "listen_start", "ws_open")
        gap("última voz → fin de frase (Claude)", "last:speech", "endpoint")
        gap("última voz → decisión de enviar", "last:speech", "stop")
        gap("decisión → texto final", "stop", "transcript_final")
        gap("texto final → enviado al agente", "transcript_final", "send")
        gap("enviado → agente empieza", "send", "agent_start")
        gap("agente trabajando (modelo + tools)", "agent_start", "agent_end")
        gap("  modelo: petición → primer token", "llm_request", "llm_first_token")
        gap("  modelo: última llamada completa", "last:llm_request", "last:llm_done")
        gap("agente termina → empieza a sonar", "agent_end", "tts_playing")
        gap("voz leyendo la respuesta", "tts_playing", "tts_done")
        gap("TOTAL: última voz → empieza a sonar", "last:speech", "tts_playing")
        flush()
        turnStart = 0L
    }

    @Synchronized private fun flush() {
        if (lines.isEmpty()) return
        val text = lines.toString()
        lines.clear()
        io.execute { runCatching { file.appendText(text) } }
    }
}
