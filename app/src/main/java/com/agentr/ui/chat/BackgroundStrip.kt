package com.agentr.ui.chat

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
    val first = tasks.minBy { it.startedAt }
    val status = if (tasks.size == 1) "En segundo plano: ${first.title}" else "${tasks.size} tareas en segundo plano"
    StatusLine(Icons.Rounded.Autorenew, status, first.startedAt, modifier = modifier.padding(horizontal = 20.dp))
}
