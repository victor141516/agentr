package com.agentr.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.RadioButtonUnchecked
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentr.core.model.TodoItem
import com.agentr.core.model.TodoStatus
import com.agentr.ui.glass.AppGlassPanel

/**
 * The agent's task list above the composer. Folded: the item in progress (with a small spinner while the agent works)
 * and a thin bar with the progress of the whole list. Tapped: unfolds every item with its state.
 */
@Composable
fun TodoCard(items: List<TodoItem>, running: Boolean, modifier: Modifier = Modifier) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val done = items.count { it.status == TodoStatus.DONE }
    val progress by animateFloatAsState(if (items.isEmpty()) 0f else done.toFloat() / items.size, label = "todo progress")
    val current = items.firstOrNull { it.status == TodoStatus.IN_PROGRESS }
        ?: items.firstOrNull { it.status == TodoStatus.PENDING }
    AppGlassPanel(
        classicColor = MaterialTheme.colorScheme.surfaceContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(
            Modifier
                .clip(RoundedCornerShape(20.dp))
                .clickable(onClickLabel = if (expanded) "Plegar la lista de tareas" else "Ver la lista de tareas") { expanded = !expanded }
                .animateContentSize()
                .padding(horizontal = 16.dp, vertical = 10.dp)
                .semantics { contentDescription = "Lista de tareas: $done de ${items.size} hechas" },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when {
                    current == null -> Icon(Icons.Rounded.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
                    running -> CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                    else -> Icon(Icons.Rounded.RadioButtonUnchecked, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
                }
                Text(
                    current?.text ?: "Todas las tareas hechas",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text("$done/${items.size}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            LinearProgressIndicator(
                progress = { progress },
                strokeCap = StrokeCap.Round,
                drawStopIndicator = {},
                gapSize = 0.dp,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(3.dp),
            )
            AnimatedVisibility(expanded) {
                Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items.forEach { item -> TodoRow(item, running) }
                }
            }
        }
    }
}

@Composable
private fun TodoRow(item: TodoItem, running: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        when (item.status) {
            TodoStatus.DONE -> Icon(Icons.Rounded.CheckCircle, "Hecha", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
            TodoStatus.IN_PROGRESS -> if (running) CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
                else Icon(Icons.Rounded.RadioButtonUnchecked, "En curso", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
            TodoStatus.PENDING -> Icon(Icons.Rounded.RadioButtonUnchecked, "Pendiente", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(16.dp))
        }
        Text(
            item.text,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (item.status == TodoStatus.IN_PROGRESS) FontWeight.SemiBold else null,
            color = if (item.status == TodoStatus.DONE) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
            textDecoration = if (item.status == TodoStatus.DONE) TextDecoration.LineThrough else null,
        )
    }
}
