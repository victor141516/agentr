package com.agentr.ui.chat

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ChatBubbleOutline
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
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentr.core.stripMarkdown
import com.agentr.graph
import com.agentr.tools.history.ConversationLink
import com.agentr.ui.components.relativeTime

/** Opens another conversation from inside a chat. */
internal val LocalOpenConversation = staticCompositionLocalOf<(String) -> Unit> { {} }

private const val MAX_LINKS = 10

/** Conversations as cards that open them; long lists start folded. */
@Composable
internal fun ConversationLinkList(links: List<ConversationLink>) {
    var all by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        (if (all) links else links.take(MAX_LINKS)).forEach { ConversationLinkCard(it) }
        if (links.size > MAX_LINKS && !all) TextButton(onClick = { all = true }) { Text("Ver todas (${links.size})") }
    }
}

@Composable
private fun ConversationLinkCard(link: ConversationLink) {
    val graph = LocalContext.current.graph
    val open = LocalOpenConversation.current
    val conversation = remember(link.id) { graph.conversations.get(link.id) }
    Surface(
        onClick = { if (graph.conversations.get(link.id) != null) open(link.id) },
        enabled = conversation != null,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            Icon(Icons.Rounded.ChatBubbleOutline, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    conversation?.title ?: "Conversación eliminada",
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (link.detail.isNotEmpty()) Text(
                    remember(link.detail) { link.detail.stripMarkdown() },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (conversation != null) Text(
                    relativeTime(conversation.updatedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }
            if (conversation != null) Icon(
                Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = "Abrir conversación",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
