package com.agentr.ui.home

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.agentr.ui.glass.AppGlassPanel
import com.agentr.web.WebRemote
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The web remote while it is on: where to connect, who is connected or waiting, and the off switch. */
@Composable
fun WebRemoteCard(
    state: WebRemote.State,
    onStop: () -> Unit,
    onApprove: (String) -> Unit,
    onReject: (String) -> Unit,
    onKick: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    AppGlassPanel(
        classicColor = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(20.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Computer, contentDescription = null)
                Column(Modifier.weight(1f)) {
                    Text("Acceso web activo", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    val waiting = state.idleSecondsLeft
                    val connected = state.clients.count { it.status == WebRemote.Status.APPROVED && it.connected }
                    Text(
                        when {
                            waiting != null -> "Nadie conectado · se apaga en $waiting s"
                            connected == 0 -> "Esperando tu aprobación"
                            connected == 1 -> "1 navegador conectado"
                            else -> "$connected navegadores conectados"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TextButton(onClick = onStop) { Text("Apagar") }
            }
            SelectionContainer {
                Column {
                    state.addresses.forEach { ip ->
                        Text("https://$ip:${WebRemote.HTTPS_PORT}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                        Text("http://$ip:${WebRemote.HTTP_PORT}  (sin micrófono)", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text(
                "Por HTTPS el navegador avisará de que el certificado no es de confianza la primera vez: acéptalo.",
                style = MaterialTheme.typography.bodySmall,
            )
            state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (state.clients.isNotEmpty()) {
                HorizontalDivider()
                state.clients.forEach { client -> ClientRow(client, onApprove, onReject, onKick) }
            }
        }
    }
}

@Composable
private fun ClientRow(client: WebRemote.Client, onApprove: (String) -> Unit, onReject: (String) -> Unit, onKick: (String) -> Unit) {
    val time = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(client.since))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (client.status == WebRemote.Status.PENDING) CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
        Column(Modifier.weight(1f)) {
            Text(client.browser, style = MaterialTheme.typography.bodyMedium)
            Text(
                when {
                    client.status == WebRemote.Status.PENDING -> "${client.ip} · quiere conectarse"
                    client.connected -> "${client.ip} · conectado desde las $time"
                    else -> "${client.ip} · desconectado"
                },
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (client.status == WebRemote.Status.PENDING) {
            TextButton(onClick = { onReject(client.token) }) { Text("Rechazar") }
            TextButton(onClick = { onApprove(client.token) }) { Text("Permitir") }
        } else {
            TextButton(onClick = { onKick(client.token) }) { Text("Desconectar") }
        }
    }
}
