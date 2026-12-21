package com.agentr.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.agentr.core.model.Part
import com.agentr.core.model.ToolStatus
import com.agentr.graph
import com.agentr.ui.components.ToolDisplay
import com.agentr.ui.components.categoryIcon
import com.agentr.ui.components.prettyJson
import com.agentr.ui.components.toolDisplay
import com.agentr.tools.interaction.AskUserTool
import com.agentr.tools.shell.ShellJobs
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private const val RESULT_PREVIEW_CHARS = 600

@Composable
fun rememberToolDisplay(name: String, argumentsJson: String): ToolDisplay {
    val graph = LocalContext.current.graph
    return remember(name, argumentsJson) { toolDisplay(graph, name, argumentsJson) }
}

/** A run of consecutive tool calls shown as one card. */
@Composable
fun ToolCallGroup(
    calls: List<ToolCallUi>,
    running: Boolean,
    initiallyExpanded: Boolean,
    onOpenImage: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column {
            calls.forEachIndexed { index, call ->
                if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ToolCallRow(call, running, initiallyExpanded, onOpenImage)
            }
        }
    }
}

@Composable
private fun ToolCallRow(item: ToolCallUi, running: Boolean, initiallyExpanded: Boolean, onOpenImage: (String) -> Unit) {
    val call = item.call
    val result = item.result
    val display = rememberToolDisplay(call.name, call.arguments)
    var expanded by rememberSaveable(call.id) { mutableStateOf(initiallyExpanded) }
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, label = "chevron")

    Column(Modifier.animateContentSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Ocultar detalles" else "Mostrar detalles") {
                    expanded = !expanded
                }
                .heightIn(min = 56.dp)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(32.dp)
                    .clip(MaterialTheme.shapes.small)
                    .background(MaterialTheme.colorScheme.secondaryContainer),
            ) {
                Icon(
                    categoryIcon(display.category),
                    contentDescription = display.category?.title,
                    tint = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(display.title, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!expanded && result != null && result.durationMs > 0 && display.summary.isEmpty()) {
                    Text(formatToolDuration(result.durationMs), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.outline)
                }
                if (display.summary.isNotEmpty()) {
                    Text(
                        display.summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = if (expanded) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // ask_user: show what the user chose under the question.
                if (call.name == AskUserTool.NAME) {
                    result?.let { AskUserTool.answerOf(it.content) }?.let { answer ->
                        Text(
                            "Respuesta: «$answer»",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = if (expanded) Int.MAX_VALUE else 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            Spacer(Modifier.width(8.dp))
            ToolStatusIndicator(call, result, running)
            Icon(
                Icons.Rounded.ExpandMore,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.rotate(rotation),
            )
        }
        AnimatedVisibility(expanded) {
            ToolCallDetailsPretty(call, result, onOpenImage)
        }
    }
}

@Composable
private fun ToolStatusIndicator(call: Part.ToolCall, result: Part.ToolResult?, running: Boolean) {
    val colors = MaterialTheme.colorScheme
    // run_shell that went to the background: follow its job until it ends.
    val jobId = remember(result?.content) {
        result?.takeIf { call.name == "run_shell" }?.content
            ?.takeIf { it.startsWith("Started job") || it.startsWith("Still running") }
            ?.let { Regex("\\b(j\\d+)\\b").find(it.lineSequence().first())?.groupValues?.get(1) }
    }
    val version by ShellJobs.changes.collectAsStateWithLifecycle()
    val job = remember(jobId, version) { jobId?.let { ShellJobs.get(it) } }
    Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
        if (job != null) {
            when {
                !job.done -> BackgroundIcon()
                job.killed -> StatusIcon(Icons.Rounded.Cancel, "Detenido", colors.outline)
                job.exitCode == 0 -> StatusIcon(Icons.Rounded.CheckCircle, "Terminado", colors.primary)
                else -> StatusIcon(Icons.Rounded.ErrorOutline, "Terminó con código ${job.exitCode}", colors.error)
            }
            return@Box
        }
        if (result == null) {
            if (running) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            } else {
                StatusIcon(Icons.Rounded.Cancel, "Interrumpida", colors.outline)
            }
            return@Box
        }
        when {
            result.status == ToolStatus.DENIED -> StatusIcon(Icons.Rounded.Block, "Denegada", colors.error)
            result.status == ToolStatus.CANCELLED -> StatusIcon(Icons.Rounded.Cancel, "Cancelada", colors.outline)
            result.status == ToolStatus.ERROR || result.isError -> StatusIcon(Icons.Rounded.ErrorOutline, "Error", colors.error)
            else -> StatusIcon(Icons.Rounded.CheckCircle, "Hecho", colors.primary)
        }
    }
}

/** A command still running in the background: the same spinner as a tool that is running now. */
@Composable
private fun BackgroundIcon() {
    CircularProgressIndicator(
        Modifier.size(18.dp).semantics { contentDescription = "En segundo plano" },
        strokeWidth = 2.dp,
    )
}

@Composable
private fun StatusIcon(icon: ImageVector, description: String, tint: androidx.compose.ui.graphics.Color) {
    Icon(icon, contentDescription = description, tint = tint, modifier = Modifier.size(20.dp))
}

@Composable
private fun ToolCallDetails(call: Part.ToolCall, result: Part.ToolResult?, onOpenImage: (String) -> Unit) {
    val args = remember(call.arguments) { prettyJson(call.arguments) }
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp),
    ) {
        if (args.isNotBlank() && args != "{}") {
            DetailLabel("Argumentos")
            MonoBox(args)
        }
        if (result != null) {
            val label = buildString {
                append("Resultado")
                if (result.durationMs > 0) append(" · ").append(formatDuration(result.durationMs))
            }
            DetailLabel(label)
            if (result.content.isNotBlank()) {
                var showAll by rememberSaveable(call.id) { mutableStateOf(false) }
                val long = result.content.length > RESULT_PREVIEW_CHARS
                MonoBox(
                    text = if (long && !showAll) result.content.take(RESULT_PREVIEW_CHARS).trimEnd() + "…" else result.content,
                    wrap = true,
                    isError = result.isError || result.status == ToolStatus.ERROR,
                    // Safe mode: read_box handed untrusted content to the agent.
                    dirty = call.name == "read_box" && !result.isError,
                )
                if (long) {
                    TextButton(onClick = { showAll = !showAll }) { Text(if (showAll) "ver menos" else "ver más") }
                }
            }
            if (result.images.isNotEmpty()) {
                ImageStrip(result.images, onOpenImage)
            }
        }
    }
}

@Composable
private fun DetailLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
fun MonoBox(text: String, modifier: Modifier = Modifier, wrap: Boolean = false, isError: Boolean = false, dirty: Boolean = false) {
    val style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 17.sp)
    Surface(
        color = if (dirty) com.agentr.ui.theme.DirtyColors.container else MaterialTheme.colorScheme.surfaceContainerHighest,
        border = if (dirty) androidx.compose.foundation.BorderStroke(1.dp, com.agentr.ui.theme.DirtyColors.accent) else null,
        contentColor = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
        shape = MaterialTheme.shapes.small,
        modifier = modifier.fillMaxWidth(),
    ) {
        SelectionContainer {
            Text(
                text = text,
                style = style,
                softWrap = wrap,
                modifier = (if (wrap) Modifier else Modifier.horizontalScroll(rememberScrollState())).padding(12.dp),
            )
        }
    }
}

private fun formatDuration(ms: Long): String = when {
    ms < 1000 -> "$ms ms"
    ms < 60_000 -> "%.1f s".format(java.util.Locale.forLanguageTag("es"), ms / 1000.0)
    else -> "${ms / 60_000} min ${(ms % 60_000) / 1000} s"
}
