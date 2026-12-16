package com.agentr.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mikepenz.markdown.m3.Markdown
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.withContext
import java.io.File

private val TASK = Regex("""^(\s*(?:[-*+]|\d+[.)])\s+)\[( |x|X)\](\s?)(.*)$""")

/** The source split into runs: plain Markdown blocks, and task-list lines (kept apart so they can be toggled). */
private sealed interface Block {
    data class Text(val markdown: String) : Block
    data class Task(val line: Int, val checked: Boolean, val text: String, val indent: Int) : Block
}

private fun blocks(source: String): List<Block> {
    val out = mutableListOf<Block>()
    val buf = StringBuilder()
    var inFence = false
    fun flush() { if (buf.isNotBlank()) out += Block.Text(buf.toString().trimEnd()); buf.setLength(0) }
    source.lines().forEachIndexed { i, line ->
        if (line.trimStart().startsWith("```")) inFence = !inFence
        val m = if (inFence) null else TASK.matchEntire(line)
        if (m != null) {
            flush()
            out += Block.Task(i, m.groupValues[2].isNotBlank(), m.groupValues[4], m.groupValues[1].takeWhile { it == ' ' }.length / 2)
        } else buf.append(line).append('\n')
    }
    flush()
    return out
}

/** Flips the checkbox on [line] of [source]. */
private fun toggle(source: String, line: Int): String {
    val lines = source.lines().toMutableList()
    val m = TASK.matchEntire(lines.getOrNull(line) ?: return source) ?: return source
    val mark = if (m.groupValues[2].isBlank()) "x" else " "
    lines[line] = "${m.groupValues[1]}[$mark]${m.groupValues[3]}${m.groupValues[4]}"
    return lines.joinToString("\n")
}

/** Files the viewer opens: Markdown (formatted view + editor) and other plain text (editor only). */
fun isTextFile(file: File): Boolean = file.extension.lowercase() in TEXT_EXTENSIONS || isMarkdown(file)

fun isMarkdown(file: File): Boolean = file.extension.lowercase() in setOf("md", "markdown")

private val TEXT_EXTENSIONS = setOf(
    "txt", "text", "log", "csv", "tsv", "json", "jsonl", "yaml", "yml", "toml", "ini", "cfg", "conf", "properties", "env",
    "xml", "html", "htm", "css", "js", "ts", "tsx", "jsx", "kt", "kts", "java", "py", "sh", "bash", "rb", "go", "rs",
    "c", "h", "cpp", "hpp", "swift", "sql", "gradle", "srt", "vtt",
)

/**
 * A text file delivered by the agent, full screen. Markdown shows formatted (mikepenz multiplatform-markdown-renderer)
 * with task-list checkboxes that toggle with a tap; the top-bar button switches to a plain editor of the raw file.
 * Other text files open straight in the editor. Changes are written back to the file shortly after each edit.
 */
@OptIn(ExperimentalMaterial3Api::class, FlowPreview::class)
@Composable
fun MarkdownFileViewer(file: File, onDismiss: () -> Unit) {
    val markdown = remember(file) { isMarkdown(file) }
    var text by remember(file) { mutableStateOf(runCatching { file.readText() }.getOrElse { "No se pudo leer el archivo: ${it.message}" }) }
    var editing by remember { mutableStateOf(!markdown) }
    var saved by remember { mutableStateOf(true) }

    // Save a moment after each change.
    LaunchedEffect(file) {
        snapshotFlow { text }.drop(1).debounce(400).collect { t ->
            saved = withContext(Dispatchers.IO) { runCatching { file.writeText(t) }.isSuccess }
        }
    }

    // The Glass style makes surface colours transparent inside its pages; this sheet must be opaque, so it takes the
    // real surface colour back (kept in LocalGlassSurface) and restores it for its content.
    val glassSurface = com.agentr.ui.glass.LocalGlassSurface.current
    val surface = if (glassSurface != androidx.compose.ui.graphics.Color.Unspecified) glassSurface else MaterialTheme.colorScheme.surface
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
     MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy(surface = surface, background = surface)) {
      androidx.compose.material3.Surface(color = surface, modifier = Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(file.name, maxLines = 1, style = MaterialTheme.typography.titleMedium)
                            Text(
                                if (!saved) "No se pudo guardar" else if (editing) "Editando · se guarda solo" else "Vista · toca las casillas para marcarlas",
                                style = MaterialTheme.typography.bodySmall,
                                color = if (!saved) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    navigationIcon = { IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, contentDescription = "Cerrar") } },
                    actions = {
                        if (markdown) IconButton(onClick = { editing = !editing }) {
                            Icon(
                                if (editing) Icons.Rounded.Visibility else Icons.Rounded.Edit,
                                contentDescription = if (editing) "Ver formateado" else "Editar",
                            )
                        }
                    },
                )
            },
        ) { padding ->
            if (editing) {
                // Plain editor of the raw file.
                Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
                    TextField(
                        value = text,
                        onValueChange = { text = it },
                        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
                        keyboardOptions = KeyboardOptions(
                            capitalization = if (markdown || file.extension.lowercase() == "txt") KeyboardCapitalization.Sentences else KeyboardCapitalization.None,
                            autoCorrectEnabled = markdown || file.extension.lowercase() == "txt",
                        ),
                        colors = TextFieldDefaults.colors(
                            focusedContainerColor = MaterialTheme.colorScheme.surface,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                        ),
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            } else {
                Column(
                    Modifier.padding(padding).fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val typography = readableTypography()
                    blocks(text).forEach { b ->
                        when (b) {
                            is Block.Text -> Markdown(b.markdown, modifier = Modifier.fillMaxWidth(), typography = typography)
                            is Block.Task -> TaskRow(b) { text = toggle(text, b.line) }
                        }
                    }
                }
            }
        }
      }
     }
    }
}

/** Heading sizes for reading on a phone (the library's defaults use the display styles, far too big). */
@Composable
private fun readableTypography() = com.mikepenz.markdown.m3.markdownTypography(
    h1 = MaterialTheme.typography.headlineSmall,
    h2 = MaterialTheme.typography.titleLarge,
    h3 = MaterialTheme.typography.titleMedium,
    h4 = MaterialTheme.typography.titleSmall,
    h5 = MaterialTheme.typography.titleSmall,
    h6 = MaterialTheme.typography.titleSmall,
    text = MaterialTheme.typography.bodyLarge,
    paragraph = MaterialTheme.typography.bodyLarge,
    code = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
)

@Composable
private fun TaskRow(task: Block.Task, onToggle: () -> Unit) {
    Row(
        verticalAlignment = Alignment.Top,
        modifier = Modifier.fillMaxWidth().clickable(onClickLabel = if (task.checked) "Desmarcar" else "Marcar", onClick = onToggle)
            .padding(start = (task.indent * 20).dp, top = 4.dp, bottom = 4.dp),
    ) {
        Icon(
            if (task.checked) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
            contentDescription = if (task.checked) "Hecha" else "Pendiente",
            tint = if (task.checked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Markdown(
            task.text,
            modifier = Modifier.padding(start = 8.dp).fillMaxWidth(),
            typography = com.mikepenz.markdown.m3.markdownTypography(
                paragraph = MaterialTheme.typography.bodyLarge.copy(
                    textDecoration = if (task.checked) TextDecoration.LineThrough else null,
                    color = if (task.checked) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                ),
            ),
        )
    }
}
