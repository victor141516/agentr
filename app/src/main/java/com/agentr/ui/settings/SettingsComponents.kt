package com.agentr.ui.settings

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.AppGraph
import com.agentr.core.settings.AppSettings
import com.agentr.ui.glass.AppAlertDialog
import com.agentr.ui.glass.AppIconButton
import com.agentr.ui.glass.AppScaffold
import com.agentr.ui.glass.AppSlider
import com.agentr.ui.glass.AppSurface
import com.agentr.ui.glass.AppSwitch
import com.agentr.ui.glass.AppTopBar
import com.agentr.graph
import kotlinx.coroutines.launch

// ---- Access to app state ---------------------------------------------------------------------

@Composable
internal fun rememberGraph(): AppGraph {
    val context = LocalContext.current
    return remember(context) { context.graph }
}

@Composable
internal fun AppGraph.collectSettings(): AppSettings = settings.settings.collectAsStateWithLifecycle().value

/** Persists a settings change on the app scope so it completes even if the screen goes away. */
internal fun AppGraph.updateSettings(transform: (AppSettings) -> AppSettings) {
    scope.launch { settings.update(transform) }
}

// ---- Intents ---------------------------------------------------------------------------------

internal fun Context.openCustomTab(url: String) {
    val uri = url.toUri()
    try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, uri)
    } catch (_: ActivityNotFoundException) {
        startActivitySafely(Intent(Intent.ACTION_VIEW, uri))
    }
}

/** Starts [intent]; falls back to [fallback] (if any) when no activity handles it. Returns false when nothing opened. */
internal fun Context.startActivitySafely(intent: Intent, fallback: Intent? = null): Boolean {
    val flagged = intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
        startActivity(flagged)
        true
    } catch (_: ActivityNotFoundException) {
        fallback != null && startActivitySafely(fallback)
    } catch (_: SecurityException) {
        fallback != null && startActivitySafely(fallback)
    }
}

internal fun conversationDeepLink(id: String): Uri = "agentr://conversation/$id".toUri()

// ---- Page scaffold ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsPage(
    title: String,
    onBack: () -> Unit,
    snackbar: SnackbarHostState = remember { SnackbarHostState() },
    actions: @Composable RowScope.() -> Unit = {},
    floatingActionButton: @Composable () -> Unit = {},
    bottomPadding: PaddingValues = PaddingValues(bottom = 24.dp),
    content: LazyListScope.() -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    AppScaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            AppTopBar(
                title = { Text(title) },
                navigationIcon = {
                    AppIconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Atrás")
                    }
                },
                actions = actions,
                large = true,
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = floatingActionButton,
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                top = padding.calculateTopPadding(),
                bottom = padding.calculateBottomPadding() + bottomPadding.calculateBottomPadding(),
            ),
            content = content,
        )
    }
}

// ---- Rows ------------------------------------------------------------------------------------

internal fun LazyListScope.sectionHeader(title: String) {
    item(key = "header_$title", contentType = "header") { SectionHeader(title) }
}

@Composable
internal fun SectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title,
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 24.dp, bottom = 8.dp),
    )
}

@Composable
internal fun SettingsIcon(icon: ImageVector, tint: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Icon(icon, contentDescription = null, tint = tint)
}

/** Icon inside a tonal circle, used for the top-level entries. */
@Composable
internal fun TonalIcon(icon: ImageVector, container: Color, content: Color) {
    Surface(shape = CircleShape, color = container, contentColor = content, modifier = Modifier.size(40.dp)) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp)) }
    }
}

@Composable
internal fun SettingsLink(
    icon: ImageVector?,
    title: String,
    summary: String? = null,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = summary?.let { { Text(it) } },
        leadingContent = icon?.let { { SettingsIcon(it) } },
        modifier = Modifier.clickable(role = Role.Button, onClick = onClick),
    )
}

/** Read-only row (no action). */
@Composable
internal fun SettingsInfo(icon: ImageVector, title: String, summary: String) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(summary) },
        leadingContent = { SettingsIcon(icon) },
    )
}

@Composable
internal fun SettingsSwitch(
    icon: ImageVector?,
    title: String,
    summary: String? = null,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = summary?.let { { Text(it) } },
        leadingContent = icon?.let { { SettingsIcon(it) } },
        trailingContent = { AppSwitch(checked = checked, onCheckedChange = null, enabled = enabled) },
        colors = disabledAwareColors(enabled),
        modifier = Modifier.toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
    )
}

@Composable
internal fun SettingsRadio(
    title: String,
    summary: String? = null,
    selected: Boolean,
    enabled: Boolean = true,
    icon: ImageVector? = null,
    onClick: () -> Unit,
) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = summary?.let { { Text(it) } },
        leadingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        trailingContent = icon?.let { { SettingsIcon(it) } },
        colors = disabledAwareColors(enabled),
        modifier = Modifier.selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
    )
}

/** Slider that keeps a local value while dragging and commits on release. */
@Composable
internal fun SettingsSlider(
    icon: ImageVector?,
    title: String,
    value: Int,
    range: IntRange,
    step: Int = 1,
    label: (Int) -> String = { it.toString() },
    onValueChange: (Int) -> Unit,
) {
    var dragging by remember { mutableStateOf(false) }
    var local by remember { mutableFloatStateOf(value.toFloat()) }
    val shown = if (dragging) local else value.toFloat()
    ListItem(
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, modifier = Modifier.weight(1f))
                Text(
                    label(shown.toInt()),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        },
        supportingContent = {
            AppSlider(
                value = shown,
                onValueChange = {
                    dragging = true
                    local = (Math.round(it / step) * step).toFloat().coerceIn(range.first.toFloat(), range.last.toFloat())
                },
                onValueChangeFinished = {
                    dragging = false
                    onValueChange(local.toInt())
                },
                valueRange = range.first.toFloat()..range.last.toFloat(),
            )
        },
        leadingContent = icon?.let { { SettingsIcon(it) } },
    )
}

/** A row that shows a text value and edits it in a dialog. */
@Composable
internal fun SettingsTextField(
    icon: ImageVector?,
    title: String,
    value: String,
    emptySummary: String,
    dialogDescription: String? = null,
    placeholder: String = "",
    singleLine: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    validate: (String) -> String? = { null },
    onSave: (String) -> Unit,
) {
    var editing by rememberSaveable { mutableStateOf(false) }
    SettingsLink(
        icon = icon,
        title = title,
        summary = value.ifBlank { emptySummary }.let { if (singleLine) it else it.lines().take(3).joinToString("\n") },
        onClick = { editing = true },
    )
    if (editing) {
        TextInputDialog(
            title = title,
            description = dialogDescription,
            initial = value,
            placeholder = placeholder,
            singleLine = singleLine,
            keyboardType = keyboardType,
            validate = validate,
            onDismiss = { editing = false },
            onConfirm = {
                editing = false
                onSave(it)
            },
        )
    }
}

// ---- Dialogs ---------------------------------------------------------------------------------

@Composable
internal fun TextInputDialog(
    title: String,
    initial: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    description: String? = null,
    placeholder: String = "",
    label: String? = null,
    confirmLabel: String = "Guardar",
    singleLine: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    allowEmpty: Boolean = true,
    validate: (String) -> String? = { null },
) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val error = validate(text.trim())
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                description?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = label?.let { { Text(it) } },
                    placeholder = placeholder.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
                    singleLine = singleLine,
                    minLines = if (singleLine) 1 else 4,
                    maxLines = if (singleLine) 1 else 10,
                    isError = error != null && text.isNotEmpty(),
                    supportingText = error?.takeIf { text.isNotEmpty() }?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = keyboardType),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(text.trim()) },
                enabled = error == null && (allowEmpty || text.isNotBlank()),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@Composable
internal fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    destructive: Boolean = true,
    onConfirm: () -> Unit,
) {
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onConfirm()
            }) {
                Text(confirmLabel, color = if (destructive) MaterialTheme.colorScheme.error else Color.Unspecified)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

// ---- Misc ------------------------------------------------------------------------------------

/** Informational note with an icon, shown inside lists. */
@Composable
internal fun InfoNote(text: String, modifier: Modifier = Modifier, icon: ImageVector = Icons.Outlined.Info) {
    AppSurface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = MaterialTheme.shapes.large,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
            Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun EmptyState(icon: ImageVector, title: String, text: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxWidth().padding(horizontal = 32.dp, vertical = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        TonalIcon(icon, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun disabledAwareColors(enabled: Boolean) = if (enabled) {
    ListItemDefaults.colors()
} else {
    val disabled = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    ListItemDefaults.colors(
        headlineColor = disabled,
        supportingColor = disabled,
        leadingIconColor = disabled,
        trailingIconColor = disabled,
    )
}

internal fun String.parseIntIn(range: IntRange): Int? = trim().toIntOrNull()?.takeIf { it in range }
