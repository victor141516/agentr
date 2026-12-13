package com.agentr.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardReturn
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.SettingsBrightness
import androidx.compose.material.icons.outlined.Title
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material3.Icon
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agentr.core.settings.ThemeMode
import com.agentr.core.settings.UiStyle
import com.agentr.ui.glass.GlassSupport
import androidx.compose.material.icons.outlined.BlurOn
import androidx.compose.material.icons.outlined.Tune

@Composable
internal fun AppearanceScreen(onBack: () -> Unit, onOpenGlass: () -> Unit) {
    val graph = rememberGraph()
    val settings = graph.collectSettings()

    SettingsPage(title = "Apariencia", onBack = onBack) {
        sectionHeader("Estilo de interfaz")
        UiStyle.entries.forEach { style ->
            val glassOption = style == UiStyle.GLASS
            val supported = !glassOption || GlassSupport.available
            item(key = "style_${style.name}") {
                SettingsRadio(
                    title = style.label,
                    summary = when {
                        !supported -> GlassSupport.UNAVAILABLE_REASON
                        glassOption -> "Barras, botones y paneles de cristal con refracción, como iOS 26"
                        else -> "El aspecto Material de siempre"
                    },
                    selected = settings.uiStyle == style && supported,
                    enabled = supported,
                    icon = if (glassOption) Icons.Outlined.BlurOn else Icons.Outlined.Palette,
                ) { graph.updateSettings { it.copy(uiStyle = style) } }
            }
        }
        if (settings.uiStyle == UiStyle.GLASS && GlassSupport.available) {
            item(key = "glass_settings") {
                SettingsLink(
                    icon = Icons.Outlined.Tune,
                    title = "Ajustes del cristal",
                    summary = "Desenfoque, refracción, opacidad y más, con vista previa en vivo",
                    onClick = onOpenGlass,
                )
            }
        }

        sectionHeader("Tema")
        item(key = "theme") {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                ThemeMode.entries.forEachIndexed { index, mode ->
                    SegmentedButton(
                        selected = settings.themeMode == mode,
                        onClick = { graph.updateSettings { it.copy(themeMode = mode) } },
                        shape = SegmentedButtonDefaults.itemShape(index, ThemeMode.entries.size),
                        icon = {
                            Icon(
                                when (mode) {
                                    ThemeMode.SYSTEM -> Icons.Outlined.SettingsBrightness
                                    ThemeMode.LIGHT -> Icons.Outlined.LightMode
                                    ThemeMode.DARK -> Icons.Outlined.DarkMode
                                },
                                contentDescription = null,
                                modifier = Modifier.padding(end = 4.dp),
                            )
                        },
                    ) {
                        Text(
                            when (mode) {
                                ThemeMode.SYSTEM -> "Sistema"
                                ThemeMode.LIGHT -> "Claro"
                                ThemeMode.DARK -> "Oscuro"
                            },
                        )
                    }
                }
            }
        }
        item(key = "dynamic") {
            SettingsSwitch(
                icon = Icons.Outlined.Palette,
                title = "Color dinámico",
                summary = "Usa los colores de tu fondo de pantalla (Material You)",
                checked = settings.dynamicColor,
            ) { on -> graph.updateSettings { it.copy(dynamicColor = on) } }
        }
        item(key = "black") {
            SettingsSwitch(
                icon = Icons.Outlined.Contrast,
                title = "Negro puro",
                summary = "Fondo totalmente negro en el tema oscuro; ahorra batería en pantallas OLED",
                checked = settings.pureBlack,
                enabled = settings.themeMode != ThemeMode.LIGHT,
            ) { on -> graph.updateSettings { it.copy(pureBlack = on) } }
        }

        sectionHeader("Chat")
        item(key = "reasoning") {
            SettingsSwitch(
                icon = Icons.Outlined.Psychology,
                title = "Mostrar razonamiento",
                summary = "Muestra el resumen del razonamiento del modelo en las respuestas",
                checked = settings.showReasoning,
            ) { on -> graph.updateSettings { it.copy(showReasoning = on) } }
        }
        item(key = "tools") {
            SettingsSwitch(
                icon = Icons.Outlined.Build,
                title = "Expandir herramientas",
                summary = "Muestra desplegados los detalles de cada herramienta usada",
                checked = settings.expandToolCalls,
            ) { on -> graph.updateSettings { it.copy(expandToolCalls = on) } }
        }
        item(key = "enter") {
            SettingsSwitch(
                icon = Icons.AutoMirrored.Outlined.KeyboardReturn,
                title = "Enviar con Intro",
                summary = "La tecla Intro envía el mensaje en lugar de crear una línea nueva",
                checked = settings.sendWithEnter,
            ) { on -> graph.updateSettings { it.copy(sendWithEnter = on) } }
        }
        item(key = "title") {
            SettingsSwitch(
                icon = Icons.Outlined.Title,
                title = "Títulos automáticos",
                summary = "Pone nombre a las conversaciones a partir del primer mensaje",
                checked = settings.autoTitle,
            ) { on -> graph.updateSettings { it.copy(autoTitle = on) } }
        }
        item(key = "haptics") {
            SettingsSwitch(
                icon = Icons.Outlined.Vibration,
                title = "Vibración",
                summary = "Respuesta háptica al enviar, al terminar y al pedir confirmación",
                checked = settings.haptics,
            ) { on -> graph.updateSettings { it.copy(haptics = on) } }
        }
    }
}
