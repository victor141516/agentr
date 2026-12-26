package com.agentr.ui.settings

import android.content.Intent
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.agentr.AppGraph
import com.agentr.core.settings.AppSettings
import com.agentr.voice.AmbientMusic
import com.agentr.voice.ReadAloud
import com.agentr.voice.TtsVoiceInfo
import kotlinx.coroutines.launch

private const val SAMPLE = "Hola. Así sonarán las respuestas de Agentr cuando las lea en voz alta."

/** The preview phrase in the voice's own language (Spanish for the rest, which still shows the voice's timbre). */
private fun sampleFor(language: String) = when (language) {
    "en" -> "Hello. This is how Agentr will sound when it reads its answers aloud."
    "fr" -> "Bonjour. Voici comment Agentr lira ses réponses à voix haute."
    "de" -> "Hallo. So klingt Agentr, wenn es seine Antworten vorliest."
    "it" -> "Ciao. Ecco come Agentr leggerà le sue risposte ad alta voce."
    "pt" -> "Olá. É assim que o Agentr vai ler as respostas em voz alta."
    "ca" -> "Hola. Així sonaran les respostes de l'Agentr quan les llegeixi en veu alta."
    else -> SAMPLE
}

internal fun LazyListScope.conversationModeSection(graph: AppGraph, settings: AppSettings) {
    sectionHeader("Modo conversación")
    item(key = "ambient_music") {
        SettingsSwitch(
            icon = Icons.Outlined.MusicNote,
            title = "Música de fondo",
            summary = "Suena muy bajita mientras el modo está activo, para que sepas que sigue escuchando",
            checked = settings.ambientMusic,
        ) { on ->
            graph.updateSettings { it.copy(ambientMusic = on) }
            if (on) AmbientMusic.preview(graph, settings.ambientMusicPercent) else AmbientMusic.stopPreview()
        }
    }
    if (settings.ambientMusic) item(key = "ambient_music_volume") {
        SettingsSlider(
            icon = Icons.AutoMirrored.Outlined.VolumeUp,
            title = "Volumen de la música",
            value = settings.ambientMusicPercent,
            range = 5..100,
            step = 5,
            label = { "${it}%" },
        ) { v ->
            graph.updateSettings { it.copy(ambientMusicPercent = v) }
            AmbientMusic.preview(graph, v)
        }
    }
}

internal fun LazyListScope.readAloudSection(graph: AppGraph, settings: AppSettings) {
    sectionHeader("Lectura en voz alta")
    item(key = "tts_auto") {
        SettingsSwitch(
            icon = Icons.AutoMirrored.Outlined.VolumeUp,
            title = "Leer las respuestas automáticamente",
            summary = "Cada respuesta se lee al terminar, mientras la conversación está en pantalla. Siempre puedes usar el botón del altavoz.",
            checked = settings.ttsAutoRead,
        ) { on -> graph.updateSettings { it.copy(ttsAutoRead = on) } }
    }
    item(key = "tts_rate") {
        SettingsSlider(
            icon = Icons.Outlined.Speed,
            title = "Velocidad",
            value = settings.ttsRatePercent,
            range = 50..200,
            step = 10,
            label = { "${it}%" },
        ) { v -> graph.updateSettings { it.copy(ttsRatePercent = v) } }
    }
    item(key = "tts_provider") {
        val signedIn = graph.auth.state.collectAsState().value.claude != null
        com.agentr.core.settings.TtsProvider.entries.forEach { p ->
            SettingsRadio(
                title = if (p == com.agentr.core.settings.TtsProvider.CLAUDE) "Voz de Claude" else "Voz de Android",
                summary = when {
                    p == com.agentr.core.settings.TtsProvider.ANDROID -> "El motor de texto a voz del móvil. Funciona sin conexión."
                    signedIn -> "La voz de la app de Claude, con tu cuenta de Claude. Más natural; lee cualquier idioma. Necesita conexión."
                    else -> "Inicia sesión con tu cuenta de Claude para usarla."
                },
                selected = settings.ttsProvider == p,
                enabled = p == com.agentr.core.settings.TtsProvider.ANDROID || signedIn,
                icon = Icons.Outlined.RecordVoiceOver,
            ) { graph.updateSettings { it.copy(ttsProvider = p) } }
        }
    }
    if (settings.ttsProvider == com.agentr.core.settings.TtsProvider.CLAUDE) {
        item(key = "claude_language") {
            com.agentr.voice.ClaudeTts.LANGUAGES.forEach { (code, label) ->
                SettingsRadio(
                    title = "Idioma: ${label.lowercase()}",
                    summary = if (code.isEmpty()) "Claude lo deduce de cada texto. En frases cortas puede equivocarse y poner acento inglés."
                    else "Siempre con acento español",
                    selected = settings.claudeVoiceLanguage == code,
                    icon = Icons.Outlined.Language,
                ) { graph.updateSettings { it.copy(claudeVoiceLanguage = code) } }
            }
        }
        item(key = "claude_voices") {
            val context = LocalContext.current
            val scope = rememberCoroutineScope()
            com.agentr.voice.ClaudeTts.VOICES.forEach { v ->
                SettingsRadio(
                    title = v.label,
                    summary = null,
                    selected = settings.claudeVoice == v.id,
                    icon = Icons.Outlined.RecordVoiceOver,
                ) {
                    graph.updateSettings { it.copy(claudeVoice = v.id) }
                    // Preview with the new voice (the settings write may not have landed yet).
                    scope.launch {
                        kotlinx.coroutines.delay(150)
                        ReadAloud.speak(context, "preview", SAMPLE, settings.ttsVoice, settings.ttsRatePercent, preview = true)
                    }
                }
            }
        }
        return
    }
    item(key = "tts_voices") {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var voices by remember { mutableStateOf<List<TtsVoiceInfo>?>(null) }
        LaunchedEffect(Unit) { voices = ReadAloud.voices(context) }
        val all = voices
        when {
            all == null -> ListItem(headlineContent = { Text("Cargando voces…") })
            all.isEmpty() -> SettingsInfo(Icons.Outlined.RecordVoiceOver, "Sin voces", "Instala una voz en Ajustes de Android › Texto a voz.")
            else -> {
                val selected = settings.ttsVoice.takeIf { name -> all.any { it.name == name } } ?: all.first().name
                // Voices of many languages: pick the language first (starts at the saved voice's), then the voice.
                val languages = remember(all) { all.map { it.language to it.languageLabel }.distinct() }
                var language by remember(all) { mutableStateOf(all.first { it.name == selected }.language) }
                var open by remember { mutableStateOf(false) }
                androidx.compose.foundation.layout.Box {
                    SettingsLink(
                        icon = Icons.Outlined.Language,
                        title = "Idioma de la voz",
                        summary = languages.firstOrNull { it.first == language }?.second ?: language,
                    ) { open = true }
                    androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        languages.forEach { (code, label) ->
                            androidx.compose.material3.DropdownMenuItem(
                                text = { Text(label + if (all.any { it.name == selected && it.language == code }) " ✓" else "") },
                                onClick = { language = code; open = false },
                            )
                        }
                    }
                }
                all.filter { it.language == language }.forEach { v ->
                    SettingsRadio(
                        title = v.label,
                        summary = if (v.network) "Más natural; necesita conexión" else "Funciona sin conexión",
                        selected = v.name == selected,
                        icon = Icons.Outlined.RecordVoiceOver,
                    ) {
                        graph.updateSettings { it.copy(ttsVoice = v.name) }
                        scope.launch { ReadAloud.speak(context, "preview", sampleFor(v.language), v.name, settings.ttsRatePercent, preview = true) }
                    }
                }
            }
        }
    }
    item(key = "tts_install") {
        val context = LocalContext.current
        SettingsLink(
            icon = Icons.Outlined.Download,
            title = "Más voces",
            summary = "Descargar voces en los ajustes de texto a voz de Android",
        ) {
            context.startActivitySafely(Intent("com.android.settings.TTS_SETTINGS"), Intent(android.provider.Settings.ACTION_SETTINGS))
        }
    }
}
