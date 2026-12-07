package com.agentr.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.agentr.ui.components.Markdown

/** Discreet divider marking a compaction point; expands to show the summary the model now sees. */
@Composable
fun SummarySeparator(text: String, compactedMessages: Int, encrypted: Boolean, modifier: Modifier = Modifier) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val rotation by animateFloatAsState(if (expanded) 180f else 0f, label = "chevron")
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = if (expanded) "Ocultar resumen" else "Ver resumen") { expanded = !expanded },
        ) {
            HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
            Icon(Icons.Rounded.Compress, contentDescription = null, tint = muted, modifier = Modifier.size(16.dp))
            Text(
                "Contexto resumido · $compactedMessages mensajes anteriores",
                style = MaterialTheme.typography.labelMedium,
                color = muted,
            )
            Icon(Icons.Rounded.ExpandMore, contentDescription = null, tint = muted, modifier = Modifier.size(18.dp).rotate(rotation))
            HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
        }
        AnimatedVisibility(expanded) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (encrypted) {
                    Text(
                        "Codex resumió esta parte con su compactación nativa: el resumen está cifrado y solo lo puede leer el modelo.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = muted,
                        modifier = Modifier.padding(12.dp),
                    )
                } else {
                    Markdown(
                        text = text,
                        style = MaterialTheme.typography.bodyMedium.copy(color = muted),
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }
        }
    }
}
