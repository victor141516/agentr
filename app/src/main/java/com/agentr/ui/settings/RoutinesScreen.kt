package com.agentr.ui.settings

import com.agentr.ui.glass.AppSwitch
import com.agentr.ui.glass.AppAlertDialog
import com.agentr.ui.glass.AppModalBottomSheet
import com.agentr.agent.ConversationRoutines
import com.agentr.core.model.Conversation
import androidx.compose.foundation.layout.navigationBarsPadding
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Update
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.core.model.Routine
import com.agentr.core.model.RoutineKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

private const val MIN_INTERVAL = 15
private const val MAX_INTERVAL = 7 * 24 * 60
private val DAY_LETTERS = listOf("L", "M", "X", "J", "V", "S", "D")
private val DAY_NAMES = listOf("lun", "mar", "mié", "jue", "vie", "sáb", "dom")
private val dateFormat = DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.forLanguageTag("es"))

private fun formatMinuteOfDay(minute: Int) = "%02d:%02d".format(Locale.ROOT, minute / 60, minute % 60)

private fun formatInterval(minutes: Int): String = when {
    minutes < 60 -> "$minutes min"
    minutes % 60 == 0 -> "${minutes / 60} h"
    else -> "${minutes / 60} h ${minutes % 60} min"
}

internal fun Routine.scheduleDescription(): String = when (kind) {
    RoutineKind.ONCE -> at?.let { "Una vez · ${formatDateTime(it)}" } ?: "Una vez"
    RoutineKind.DAILY -> {
        val time = formatMinuteOfDay(minuteOfDay)
        if (days.isEmpty() || days.size == 7) "Todos los días a las $time"
        else "${days.sorted().joinToString(", ") { DAY_NAMES[it - 1] }} a las $time"
    }
    RoutineKind.INTERVAL -> intervalMinutes?.let { "Cada ${formatInterval(it)}" } ?: "Por intervalo"
}

@Composable
internal fun RoutinesScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val graph = rememberGraph()
    val routines by remember(graph) { graph.routines.items }.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var editorId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }

    fun save(routine: Routine) {
        graph.scope.launch(Dispatchers.IO) { graph.routineScheduler.save(routine) }
    }

    SettingsPage(
        title = "Rutinas",
        onBack = onBack,
        snackbar = snackbar,
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { editorId = UUID.randomUUID().toString() },
                icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                text = { Text("Nueva rutina") },
            )
        },
        bottomPadding = PaddingValues(bottom = 96.dp),
    ) {
        item {
            Text(
                "Tareas que el agente ejecuta solo en el momento indicado, como un resumen diario o revisar el correo cada hora.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        if (routines.isEmpty()) {
            item {
                EmptyState(
                    icon = Icons.Outlined.Schedule,
                    title = "Sin rutinas",
                    text = "Crea una o pídele al agente que la programe («todos los días a las 8 dime el tiempo»).",
                )
            }
        }
        items(routines, key = { it.id }) { routine ->
            RoutineCard(
                routine = routine,
                nextRun = graph.routineScheduler.nextRun(routine),
                onToggle = { save(routine.copy(enabled = it)) },
                onEdit = { editorId = routine.id },
                onDelete = { deleteId = routine.id },
                onRunNow = {
                    scope.launch {
                        val conversationId = withContext(Dispatchers.IO) { graph.routineScheduler.runNow(routine.id) }
                        val result = snackbar.showSnackbar("«${routine.name}» en ejecución", actionLabel = "Abrir")
                        if (result == SnackbarResult.ActionPerformed) {
                            context.startActivitySafely(
                                Intent(Intent.ACTION_VIEW, conversationDeepLink(conversationId)).setPackage(context.packageName),
                            )
                        }
                    }
                },
            )
        }
    }

    editorId?.let { id ->
        RoutineEditor(
            initial = routines.firstOrNull { it.id == id } ?: Routine(id = id, name = "", prompt = ""),
            onDismiss = { editorId = null },
        ) { routine ->
            editorId = null
            save(routine)
        }
    }
    deleteId?.let { id -> routines.firstOrNull { it.id == id } }?.let { routine ->
        ConfirmDialog(
            title = "Eliminar rutina",
            text = "Se eliminará «${routine.name}» y dejará de ejecutarse.",
            confirmLabel = "Eliminar",
            onDismiss = { deleteId = null },
        ) { graph.scope.launch(Dispatchers.IO) { graph.routineScheduler.delete(routine.id) } }
    }
}

/** The scheduled tasks of one conversation, opened from its menu: same cards and editor as the settings page. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConversationRoutinesSheet(conversation: Conversation, onRunNow: (Routine) -> Unit, onDismiss: () -> Unit) {
    val graph = rememberGraph()
    val all by remember(graph) { graph.routines.items }.collectAsStateWithLifecycle()
    val routines = ConversationRoutines.of(conversation, all)
    var editorId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleteId by rememberSaveable { mutableStateOf<String?>(null) }

    fun save(routine: Routine) {
        graph.scope.launch(Dispatchers.IO) { graph.routineScheduler.save(routine) }
    }

    AppModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Text(
                "Tareas programadas",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
            )
            if (routines.isEmpty()) EmptyState(
                icon = Icons.Outlined.Schedule,
                title = "Sin tareas programadas",
                text = "Pídele al agente que programe algo en esta conversación («mañana a las 8 dime el tiempo»).",
            )
            routines.forEach { routine ->
                RoutineCard(
                    routine = routine,
                    nextRun = graph.routineScheduler.nextRun(routine),
                    onToggle = { save(routine.copy(enabled = it)) },
                    onEdit = { editorId = routine.id },
                    onDelete = { deleteId = routine.id },
                    onRunNow = { onRunNow(routine) },
                )
            }
        }
    }

    editorId?.let { id -> routines.firstOrNull { it.id == id } }?.let { routine ->
        RoutineEditor(initial = routine, onDismiss = { editorId = null }) { edited ->
            editorId = null
            save(edited)
        }
    }
    deleteId?.let { id -> routines.firstOrNull { it.id == id } }?.let { routine ->
        ConfirmDialog(
            title = "Eliminar tarea",
            text = "Se eliminará «${routine.name}» y dejará de ejecutarse.",
            confirmLabel = "Eliminar",
            onDismiss = { deleteId = null },
        ) { graph.scope.launch(Dispatchers.IO) { graph.routineScheduler.delete(routine.id) } }
    }
}

@Composable
private fun RoutineCard(
    routine: Routine,
    nextRun: Long?,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onRunNow: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
        shape = MaterialTheme.shapes.extraLarge,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clickable(onClick = onEdit),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(routine.name, style = MaterialTheme.typography.titleMedium)
                    Text(
                        routine.prompt,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // Nothing to switch on or off once a one-time task has run.
                if (!ConversationRoutines.finished(routine)) {
                    AppSwitch(checked = routine.enabled, onCheckedChange = onToggle, modifier = Modifier.padding(horizontal = 8.dp))
                }
            }
            Spacer(Modifier.size(8.dp))
            DetailLine(Icons.Outlined.Schedule, routine.scheduleDescription())
            DetailLine(
                Icons.Outlined.Update,
                when {
                    ConversationRoutines.finished(routine) -> "Ya ejecutada"
                    !routine.enabled -> "Desactivada"
                    nextRun != null -> "Próxima: ${formatDateTime(nextRun)}"
                    else -> "Sin ejecuciones pendientes"
                },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    routine.lastRunAt?.let { "Última: ${formatDateTime(it)}" } ?: "Nunca ejecutada",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onRunNow) { Icon(Icons.Outlined.PlayArrow, contentDescription = "Ejecutar ahora") }
                IconButton(onClick = onDelete) { Icon(Icons.Outlined.DeleteOutline, contentDescription = "Eliminar") }
            }
        }
    }
}

@Composable
private fun DetailLine(icon: ImageVector, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(16.dp))
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

// ---- Editor ------------------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun RoutineEditor(initial: Routine, onDismiss: () -> Unit, onSave: (Routine) -> Unit) {
    val zone = ZoneId.systemDefault()
    val initialOnce = initial.at?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDateTime() }
        ?: LocalDateTime.now(zone).plusHours(1).withMinute(0).withSecond(0).withNano(0)

    var name by rememberSaveable { mutableStateOf(initial.name) }
    var prompt by rememberSaveable { mutableStateOf(initial.prompt) }
    var kind by rememberSaveable { mutableStateOf(initial.kind) }
    var minuteOfDay by rememberSaveable {
        mutableIntStateOf(if (initial.kind == RoutineKind.ONCE) initialOnce.hour * 60 + initialOnce.minute else initial.minuteOfDay)
    }
    var epochDay by rememberSaveable { mutableLongStateOf(initialOnce.toLocalDate().toEpochDay()) }
    var days by rememberSaveable { mutableStateOf(initial.days.sorted()) }
    var interval by rememberSaveable { mutableStateOf((initial.intervalMinutes ?: 60).toString()) }
    var notify by rememberSaveable { mutableStateOf(initial.notify) }
    var pickDate by rememberSaveable { mutableStateOf(false) }
    var pickTime by rememberSaveable { mutableStateOf(false) }

    val onceAt = LocalDateTime.of(LocalDate.ofEpochDay(epochDay), LocalTime.of(minuteOfDay / 60, minuteOfDay % 60))
        .atZone(zone).toInstant().toEpochMilli()
    val intervalValue = interval.parseIntIn(MIN_INTERVAL..MAX_INTERVAL)
    val scheduleError = when (kind) {
        RoutineKind.ONCE -> if (onceAt <= System.currentTimeMillis()) "Elige un momento futuro" else null
        RoutineKind.INTERVAL -> if (intervalValue == null) "Entre $MIN_INTERVAL y $MAX_INTERVAL minutos" else null
        RoutineKind.DAILY -> null
    }
    val valid = name.isNotBlank() && prompt.isNotBlank() && scheduleError == null

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(if (initial.name.isEmpty()) "Nueva rutina" else "Editar rutina") },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) { Icon(Icons.Outlined.Close, contentDescription = "Cerrar") }
                    },
                    actions = {
                        TextButton(
                            enabled = valid,
                            onClick = {
                                onSave(
                                    initial.copy(
                                        name = name.trim(),
                                        prompt = prompt.trim(),
                                        kind = kind,
                                        minuteOfDay = minuteOfDay,
                                        days = if (kind == RoutineKind.DAILY) days.toSet() else initial.days,
                                        at = if (kind == RoutineKind.ONCE) onceAt else null,
                                        intervalMinutes = if (kind == RoutineKind.INTERVAL) intervalValue else null,
                                        notify = notify,
                                    ),
                                )
                            },
                        ) { Text("Guardar") }
                    },
                )
            },
        ) { padding ->
            Column(
                verticalArrangement = Arrangement.spacedBy(16.dp),
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Nombre") },
                    placeholder = { Text("Resumen de la mañana") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = prompt,
                    onValueChange = { prompt = it },
                    label = { Text("Instrucciones para el agente") },
                    placeholder = { Text("Dime el tiempo de hoy y mis eventos del calendario") },
                    minLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("Cuándo", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                val kinds = listOf(RoutineKind.ONCE to "Una vez", RoutineKind.DAILY to "Diaria", RoutineKind.INTERVAL to "Intervalo")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    kinds.forEachIndexed { index, (k, label) ->
                        SegmentedButton(
                            selected = kind == k,
                            onClick = { kind = k },
                            shape = SegmentedButtonDefaults.itemShape(index, kinds.size),
                        ) { Text(label) }
                    }
                }

                when (kind) {
                    RoutineKind.ONCE -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { pickDate = true }) {
                            Icon(Icons.Outlined.CalendarMonth, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(dateFormat.format(LocalDate.ofEpochDay(epochDay)))
                        }
                        OutlinedButton(onClick = { pickTime = true }) {
                            Icon(Icons.Outlined.Schedule, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(formatMinuteOfDay(minuteOfDay))
                        }
                    }
                    RoutineKind.DAILY -> {
                        OutlinedButton(onClick = { pickTime = true }) {
                            Icon(Icons.Outlined.Schedule, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("A las ${formatMinuteOfDay(minuteOfDay)}")
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            DAY_LETTERS.forEachIndexed { index, letter ->
                                val day = index + 1
                                FilterChip(
                                    selected = day in days,
                                    onClick = { days = if (day in days) days - day else (days + day).sorted() },
                                    label = { Text(letter) },
                                )
                            }
                        }
                        Text(
                            if (days.isEmpty() || days.size == 7) "Se ejecutará todos los días" else "Solo los días marcados",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    RoutineKind.INTERVAL -> OutlinedTextField(
                        value = interval,
                        onValueChange = { v -> interval = v.filter(Char::isDigit).take(5) },
                        label = { Text("Cada cuántos minutos") },
                        suffix = { Text("min") },
                        singleLine = true,
                        isError = scheduleError != null,
                        supportingText = { Text(scheduleError ?: intervalValue?.let { "Cada ${formatInterval(it)}" }.orEmpty()) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (kind == RoutineKind.ONCE && scheduleError != null) {
                    Text(scheduleError, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }

                ListItem(
                    headlineContent = { Text("Notificar el resultado") },
                    supportingContent = { Text("Muestra una notificación con la respuesta final") },
                    leadingContent = { SettingsIcon(Icons.Outlined.NotificationsActive) },
                    trailingContent = { AppSwitch(checked = notify, onCheckedChange = null) },
                    modifier = Modifier.toggleable(value = notify, role = Role.Switch) { notify = it },
                )
            }
        }
    }

    if (pickDate) {
        val today = LocalDate.now(zone)
        val state = rememberDatePickerState(
            initialSelectedDateMillis = LocalDate.ofEpochDay(epochDay).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) =
                    !Instant.ofEpochMilli(utcTimeMillis).atZone(ZoneOffset.UTC).toLocalDate().isBefore(today)

                override fun isSelectableYear(year: Int) = year >= today.year
            },
        )
        DatePickerDialog(
            onDismissRequest = { pickDate = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let {
                        epochDay = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toEpochDay()
                    }
                    pickDate = false
                }) { Text("Aceptar") }
            },
            dismissButton = { TextButton(onClick = { pickDate = false }) { Text("Cancelar") } },
        ) { DatePicker(state = state) }
    }
    if (pickTime) {
        val state = rememberTimePickerState(initialHour = minuteOfDay / 60, initialMinute = minuteOfDay % 60, is24Hour = true)
        AppAlertDialog(
            onDismissRequest = { pickTime = false },
            title = { Text("Hora") },
            text = { TimePicker(state = state) },
            confirmButton = {
                TextButton(onClick = {
                    minuteOfDay = state.hour * 60 + state.minute
                    pickTime = false
                }) { Text("Aceptar") }
            },
            dismissButton = { TextButton(onClick = { pickTime = false }) { Text("Cancelar") } },
        )
    }
}
