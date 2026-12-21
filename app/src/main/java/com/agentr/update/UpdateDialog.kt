package com.agentr.update

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.BuildConfig
import com.agentr.ui.components.Markdown
import com.agentr.ui.glass.AppAlertDialog
import kotlinx.coroutines.launch

/**
 * Checks for updates when the app comes to the front (at most every 5 minutes) and shows the update pop-up, also for
 * a manual check from the settings. Lives at the root of the UI so it appears over any screen.
 */
@Composable
fun UpdateHost(updater: AppUpdater) {
    val scope = rememberCoroutineScope()
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { scope.launch { updater.check() } }
    val prompt by updater.prompt.collectAsStateWithLifecycle()
    val state by updater.state.collectAsStateWithLifecycle()
    val downloading = state as? AppUpdater.State.Downloading
    // The downloaded APK goes to the system installer from here, the visible screen.
    val context = androidx.compose.ui.platform.LocalContext.current
    val ready by updater.readyApk.collectAsStateWithLifecycle()
    LaunchedEffect(ready) {
        val apk = ready ?: return@LaunchedEffect
        updater.apkHandled()
        runCatching { context.startActivity(updater.installIntent(apk)) }.onFailure {
            android.widget.Toast.makeText(context, "No se pudo abrir el instalador: ${it.message}", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    (state as? AppUpdater.State.Failed)?.let { f ->
        LaunchedEffect(f) { android.widget.Toast.makeText(context, f.message, android.widget.Toast.LENGTH_LONG).show() }
    }
    (state as? AppUpdater.State.Installing)?.let { i ->
        AppAlertDialog(
            onDismissRequest = {},
            title = { Text("Instalando Agentr ${i.release.version}") },
            text = { Text("La app se cerrará y se volverá a abrir con la nueva versión en unos segundos.") },
            confirmButton = {},
        )
    }
    prompt?.let { release -> UpdateDialog(release, updater) }
    downloading?.let { d ->
        AppAlertDialog(
            onDismissRequest = {},
            title = { Text("Descargando Agentr ${d.release.version}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearProgressIndicator(progress = { d.progress }, modifier = Modifier.fillMaxWidth())
                    Text("${(d.progress * 100).toInt()} %", style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {},
        )
    }
}

@Composable
private fun UpdateDialog(release: AppUpdater.Release, updater: AppUpdater) {
    val scope = rememberCoroutineScope()
    AppAlertDialog(
        onDismissRequest = { updater.dismiss() },
        title = { Text("Nueva versión de Agentr") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Tienes la ${BuildConfig.VERSION_NAME} y está disponible la ${release.version}" +
                        if (release.apkSize > 0) " (${"%.1f".format(release.apkSize / 1_048_576.0)} MB)." else ".",
                )
                if (release.notes.isNotBlank()) {
                    Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                        Markdown(release.notes)
                    }
                }
            }
        },
        // Not the dialog's scope: install() hides this dialog at once, which would cancel the download.
        confirmButton = { TextButton(onClick = { updater.installInBackground(release) }) { Text("Actualizar") } },
        dismissButton = {
            Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                TextButton(onClick = { updater.dismiss() }) { Text("No ahora") }
                TextButton(onClick = { updater.skip(release) }) { Text("Saltar esta versión") }
            }
        },
    )
}

/** For the settings button: checks now and reports the result through [onResult] when there is no update. */
@Composable
fun UpdateCheckEffect(updater: AppUpdater, onResult: (String) -> Unit) {
    val state by updater.state.collectAsStateWithLifecycle()
    LaunchedEffect(state) {
        when (val s = state) {
            AppUpdater.State.UpToDate -> onResult("Tienes la última versión (${BuildConfig.VERSION_NAME}).")
            is AppUpdater.State.Failed -> onResult(s.message)
            else -> Unit
        }
    }
}
