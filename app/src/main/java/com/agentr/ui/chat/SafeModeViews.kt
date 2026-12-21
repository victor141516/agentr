package com.agentr.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.agentr.safety.ShownBox
import com.agentr.ui.components.Markdown

/** The real content of a safe-mode confirmation, scrollable when long. */
@Composable
internal fun SafeContentBox(content: String) {
    androidx.compose.foundation.layout.Box(
        Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState()),
    ) { MonoBox(content) }
}

/**
 * Safe mode: content the agent showed the user without reading it (show_to_user). Sanitized already (no links or
 * images); marked as coming from untrusted sources.
 */
@Composable
fun ShownCard(box: ShownBox) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Rounded.Shield, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Text(box.title, style = MaterialTheme.typography.labelLarge)
            }
            SelectionContainer { Markdown(box.text) }
            Text(
                "Generado a partir de contenido no fiable. El agente no lo ha leído; los enlaces se han quitado.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
