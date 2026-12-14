package com.agentr.ui.chat

import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Autorenew
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agentr.tools.BackgroundTask

/** The agent's status line, reused while it is idle but work it started keeps running in the background. */
@Composable
fun BackgroundStrip(tasks: List<BackgroundTask>, modifier: Modifier = Modifier) {
    // While the strip animates out after the last task ended, keep showing that task instead of an empty list.
    var shown by remember { mutableStateOf(tasks) }
    if (tasks.isNotEmpty()) shown = tasks
    val first = shown.minByOrNull { it.startedAt } ?: return
    val tasks = shown
    val status = if (tasks.size == 1) "En segundo plano: ${first.title}" else "${tasks.size} tareas en segundo plano"
    StatusLine(Icons.Rounded.Autorenew, status, first.startedAt, modifier = modifier.padding(horizontal = 20.dp))
}
