package com.agentr.ui.chat

import android.content.ClipData
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentr.core.AppJson
import com.agentr.core.model.Part
import com.agentr.core.model.ToolStatus
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

private const val PREVIEW_LINES = 14
private const val PREVIEW_CHARS = 1_200

private val mono @Composable get() = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)

/** Arguments that are long text: shown as code blocks instead of inline values. */
private val BLOCK_KEYS = setOf("content", "command", "old_string", "new_string", "text", "body", "prompt", "code", "script")

private fun JsonElement.text(): String = when (this) {
    is JsonPrimitive -> contentOrNull ?: "null"
    else -> com.agentr.ui.components.prettyJson(toString())
}

private fun isGreen(dark: Boolean) = if (dark) Color(0xFF7EE2A8) else Color(0xFF1B7F3B)

/** Readable details of a tool call: arguments as fields, special views for shell and edits, styled result. */
@Composable
internal fun ToolCallDetailsPretty(call: Part.ToolCall, result: Part.ToolResult?, onOpenImage: (String) -> Unit) {
    val args = remember(call.arguments) { runCatching { AppJson.parseToJsonElement(call.arguments).jsonObject }.getOrNull() }
    Column(
        verticalArrangement = Arrangement.spacedBy(10.dp),
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
    ) {
        when {
            args == null -> if (call.arguments.isNotBlank()) CodeBlock(call.arguments)
            call.name == "run_shell" -> ShellArgs(args)
            call.name == "edit_file" -> EditArgs(args)
            else -> GenericArgs(args)
        }
        if (result != null) ResultSection(call, result, onOpenImage)
    }
}

// ---- Arguments ------------------------------------------------------------------------------------

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun GenericArgs(args: JsonObject, skip: Set<String> = emptySet()) {
    val entries = args.entries.filter { it.key !in skip }
    if (entries.isEmpty()) return
    val (blocks, fields) = entries.partition { (k, v) ->
        k in BLOCK_KEYS || v !is JsonPrimitive || (v.contentOrNull?.let { it.length > 60 || '\n' in it } == true)
    }
    if (fields.isNotEmpty()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            fields.forEach { (k, v) -> Field(k, v.text()) }
        }
    }
    blocks.forEach { (k, v) ->
        Label(humanKey(k))
        CodeBlock(v.text())
    }
}

@Composable
private fun Field(key: String, value: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            humanKey(key),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(110.dp).padding(top = 2.dp),
        )
        SelectionContainer {
            Text(
                value,
                style = if (value.startsWith("/") || value.contains("://")) mono else MaterialTheme.typography.bodyMedium,
                color = when (value) {
                    "true" -> MaterialTheme.colorScheme.primary
                    "false" -> MaterialTheme.colorScheme.outline
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

private fun humanKey(k: String) = k.replace('_', ' ').replaceFirstChar { it.uppercase() }

@Composable
private fun ShellArgs(args: JsonObject) {
    val command = (args["command"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    val green = isGreen(MaterialTheme.colorScheme.background.luminanceIsDark())
    Terminal {
        Text(
            buildAnnotatedString {
                withStyle(SpanStyle(color = green, fontWeight = FontWeight.Bold)) { append("$ ") }
                append(command)
            },
            style = mono,
            color = Color(0xFFE6E6E6),
        )
    }
    GenericArgs(args, skip = setOf("command"))
}

@Composable
private fun EditArgs(args: JsonObject) {
    GenericArgs(args, skip = setOf("old_string", "new_string", "edits"))
    val edits = buildList {
        val old = (args["old_string"] as? JsonPrimitive)?.contentOrNull
        val new = (args["new_string"] as? JsonPrimitive)?.contentOrNull
        if (old != null) add(old to new.orEmpty())
        (args["edits"] as? JsonArray)?.forEach { e ->
            val o = e as? JsonObject ?: return@forEach
            add(((o["old_string"] as? JsonPrimitive)?.contentOrNull.orEmpty()) to ((o["new_string"] as? JsonPrimitive)?.contentOrNull.orEmpty()))
        }
    }
    edits.forEachIndexed { i, (old, new) ->
        if (edits.size > 1) Label("Cambio ${i + 1}")
        Diff(old, new)
    }
}

/** Removed lines in red, added lines in green, like a unified diff. */
@Composable
private fun Diff(old: String, new: String) {
    val dark = MaterialTheme.colorScheme.background.luminanceIsDark()
    val delBg = if (dark) Color(0x33FF5A5A) else Color(0x1FD32F2F)
    val addBg = if (dark) Color(0x3340C463) else Color(0x1F2E7D32)
    val delFg = if (dark) Color(0xFFFFB4AB) else Color(0xFFB3261E)
    val addFg = isGreen(dark)
    Surface(shape = RoundedCornerShape(10.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.fillMaxWidth()) {
        SelectionContainer {
            Column(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 6.dp)) {
                if (old.isNotEmpty()) old.lines().forEach { DiffLine("−", it, delBg, delFg) }
                if (new.isNotEmpty()) new.lines().forEach { DiffLine("+", it, addBg, addFg) }
            }
        }
    }
}

@Composable
private fun DiffLine(sign: String, text: String, bg: Color, fg: Color) {
    Row(Modifier.background(bg).padding(horizontal = 10.dp)) {
        Text(sign, style = mono, color = fg, fontWeight = FontWeight.Bold, modifier = Modifier.width(16.dp))
        Text(text.ifEmpty { " " }, style = mono, color = fg, softWrap = false)
    }
}

// ---- Result ---------------------------------------------------------------------------------------

@Composable
private fun ResultSection(call: Part.ToolCall, result: Part.ToolResult, onOpenImage: (String) -> Unit) {
    val error = result.isError || result.status == ToolStatus.ERROR
    val exitCode = remember(result.content) { Regex("^Exit code (-?\\d+)").find(result.content)?.groupValues?.get(1)?.toIntOrNull() }
    val body = remember(result.content) {
        result.content.replaceFirst(Regex("^Exit code -?\\d+ \\([^)]*\\)\\n?"), "").trimEnd()
    }
    val (label, color) = when {
        result.status == ToolStatus.DENIED -> "Denegada" to MaterialTheme.colorScheme.error
        result.status == ToolStatus.CANCELLED -> "Cancelada" to MaterialTheme.colorScheme.outline
        error -> "Error" to MaterialTheme.colorScheme.error
        exitCode != null && exitCode != 0 -> "Código $exitCode" to MaterialTheme.colorScheme.error
        else -> "Hecho" to MaterialTheme.colorScheme.primary
    }
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Label("Resultado")
        Spacer(Modifier.width(8.dp))
        Pill(label, color)
        if (result.durationMs > 0) {
            Spacer(Modifier.width(6.dp))
            Pill(formatToolDuration(result.durationMs), MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.weight(1f))
        if (body.isNotBlank()) {
            IconButton(onClick = { scope.launch { clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(call.name, result.content))) } }, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = "Copiar resultado", modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    val links = remember(call.id, result.content) { com.agentr.tools.history.ConversationLinks.of(call, result) }
    if (links.isNotEmpty()) ConversationLinkList(links)
    val cardsOnly = links.isNotEmpty() && com.agentr.tools.history.ConversationLinks.replaceText(call.name)
    if (body.isNotBlank() && !cardsOnly) {
        var showAll by rememberSaveable(call.id) { mutableStateOf(false) }
        val lines = body.lines()
        val long = lines.size > PREVIEW_LINES || body.length > PREVIEW_CHARS
        val shown = if (long && !showAll) lines.take(PREVIEW_LINES).joinToString("\n").take(PREVIEW_CHARS).trimEnd() else body
        if (call.name == "run_shell" || call.name == "shell_output") {
            Terminal(scrollable = showAll) { Text(shown, style = mono, color = if (error) Color(0xFFFFB4AB) else Color(0xFFE6E6E6)) }
        } else {
            CodeBlock(shown, isError = error, scrollable = showAll)
        }
        if (long) {
            TextButton(onClick = { showAll = !showAll }) {
                Text(if (showAll) "Ver menos" else "Ver todo (${lines.size} líneas)")
            }
        }
    }
    if (result.images.isNotEmpty()) ImageStrip(result.images, onOpenImage)
}

// ---- Building blocks ------------------------------------------------------------------------------

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Pill(text: String, color: Color) {
    Box(
        Modifier.background(color.copy(alpha = 0.14f), RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@Composable
private fun CodeBlock(text: String, isError: Boolean = false, scrollable: Boolean = false) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        contentColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(10.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Text(
                text,
                style = mono,
                modifier = Modifier
                    .then(if (scrollable) Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()) else Modifier)
                    .padding(12.dp),
            )
        }
    }
}

/** Dark "terminal" box used for shell commands and their output. */
@Composable
private fun Terminal(scrollable: Boolean = false, content: @Composable () -> Unit) {
    Surface(color = Color(0xFF1E1F22), shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
        SelectionContainer {
            Box(
                Modifier
                    .then(if (scrollable) Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()) else Modifier)
                    .padding(12.dp),
            ) { content() }
        }
    }
}

private fun Color.luminanceIsDark(): Boolean = (0.299 * red + 0.587 * green + 0.114 * blue) < 0.5

internal fun formatToolDuration(ms: Long): String = when {
    ms < 1000 -> "$ms ms"
    ms < 60_000 -> "%.1f s".format(java.util.Locale.forLanguageTag("es"), ms / 1000.0)
    else -> "${ms / 60_000} min ${(ms % 60_000) / 1000} s"
}
