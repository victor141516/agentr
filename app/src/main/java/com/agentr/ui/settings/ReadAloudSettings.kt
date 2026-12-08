package com.agentr.ui.settings

import android.content.Intent
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.RecordVoiceOver
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.agentr.AppGraph
import com.agentr.core.settings.AppSettings
import com.agentr.voice.ReadAloud
import com.agentr.voice.TtsVoiceInfo
import kotlinx.coroutines.launch

private const val SAMPLE = "Hola. Así sonarán las respuestas de Agentr cuando las lea en voz alta."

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
    item(key = "assistant_conversation") {
        SettingsSwitch(
            icon = Icons.Outlined.RecordVoiceOver,
            title = "Asistente en modo conversación",
            summary = "Al abrir Agentr con el botón del asistente, escucha, envía al terminar la frase, lee la respuesta y sigue escuchando. Desactívalo para dictar y pulsar Enviar.",
            checked = settings.assistantConversation,
        ) { on -> graph.updateSettings { it.copy(assistantConversation = on) } }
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
    item(key = "tts_voices") {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var voices by remember { mutableStateOf<List<TtsVoiceInfo>?>(null) }
        LaunchedEffect(Unit) { voices = ReadAloud.voices(context) }
        val list = voices
        when {
            list == null -> ListItem(headlineContent = { Text("Cargando voces…") })
            list.isEmpty() -> SettingsInfo(Icons.Outlined.RecordVoiceOver, "Sin voces en español", "Instala una voz en Ajustes de Android › Texto a voz.")
            else -> {
                val selected = settings.ttsVoice.takeIf { name -> list.any { it.name == name } } ?: list.first().name
                list.forEach { v ->
                    SettingsRadio(
                        title = v.label,
                        summary = if (v.network) "Más natural; necesita conexión" else "Funciona sin conexión",
                        selected = v.name == selected,
                        icon = Icons.Outlined.RecordVoiceOver,
                    ) {
                        graph.updateSettings { it.copy(ttsVoice = v.name) }
                        scope.launch { ReadAloud.speak(context, "preview", SAMPLE, v.name, settings.ttsRatePercent, preview = true) }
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
