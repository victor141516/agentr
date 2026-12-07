package com.agentr.ui.chat

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentr.voice.ConversationMode

/** Status of the hands-free mode above the composer: tap to interrupt, X to end it. */
@Composable
fun ConversationPanel(state: ConversationMode.State, onTap: () -> Unit, onStop: () -> Unit) {
    val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
        initialValue = 0.4f, targetValue = 1f, label = "alpha",
        animationSpec = infiniteRepeatable(tween(700), RepeatMode.Reverse),
    )
    val (icon, title, hint) = when (state.phase) {
        ConversationMode.Phase.LISTENING -> Triple(Icons.Rounded.Mic, "Escuchando${state.engine.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()}", "Habla; se envía al hacer una pausa. Di «terminar» para salir.")
        ConversationMode.Phase.THINKING -> Triple(Icons.Rounded.HourglassTop, "Pensando…", "Agentr está trabajando en tu petición.")
        ConversationMode.Phase.SPEAKING -> Triple(Icons.AutoMirrored.Rounded.VolumeUp, "Respondiendo", "Toca para interrumpir y hablar.")
    }
    Surface(
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clickable(onClickLabel = "Interrumpir", onClick = onTap),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(26.dp).alpha(if (state.phase == ConversationMode.Phase.THINKING) 1f else pulse))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                Text(
                    state.partial.takeIf { it.isNotBlank() }?.let { "«$it»" } ?: hint,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            IconButton(onClick = onStop) { Icon(Icons.Rounded.Close, contentDescription = "Terminar modo conversación") }
        }
    }
}
