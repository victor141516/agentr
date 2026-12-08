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
        if (turnStart == 0L) return
        val now = System.currentTimeMillis()
        marks.putIfAbsent(event, now)
        marks["last:$event"] = now
        lines.append(clock.format(Date(now))).append("  +").append(now - turnStart).append(" ms  ").append(event)
        if (detail.isNotEmpty()) lines.append("  ").append(detail.replace('\n', ' ').take(120))
        lines.append('\n')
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
