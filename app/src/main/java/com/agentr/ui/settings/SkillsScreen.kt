package com.agentr.ui.settings

import com.agentr.ui.glass.AppModalBottomSheet
import com.agentr.ui.glass.AppAlertDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentr.skills.Skill
import com.agentr.skills.Skills
import com.agentr.skills.SkillsSh
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** Global skills: list, search and install from skills.sh, create from scratch, edit and delete. */
@Composable
internal fun SkillsScreen(onBack: () -> Unit) {
    val graph = rememberGraph()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var version by remember { mutableIntStateOf(0) }
    var skills by remember { mutableStateOf<List<Skill>>(emptyList()) }
    LaunchedEffect(version) { skills = withContext(Dispatchers.IO) { Skills.global(context) } }

    var searching by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Editor?>(null) }
    var deleting by remember { mutableStateOf<Skill?>(null) }

    SettingsPage(
        title = "Skills",
        onBack = onBack,
        snackbar = snackbar,
        actions = {
            IconButton(onClick = { searching = true }) { Icon(Icons.Outlined.Search, contentDescription = "Buscar en skills.sh") }
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                onClick = { editing = Editor(null, "", "", "") },
                icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                text = { Text("Crear") },
            )
        },
        bottomPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 96.dp),
    ) {
        item(key = "intro") {
            Text(
                "Las skills son instrucciones reutilizables (formato Agent Skills: una carpeta con SKILL.md). Las globales " +
                    "están disponibles en todas las conversaciones; además, al trabajar en un proyecto, el agente usa su " +
                    "AGENTS.md y sus skills (.agents/skills y .claude/skills).",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        sectionHeader("Instaladas")
        if (skills.isEmpty()) {
            item(key = "empty") {
                SettingsInfo(Icons.Outlined.AutoStories, "Ninguna todavía", "Busca en skills.sh con la lupa o crea una con «Crear».")
            }
        }
        skills.forEach { s ->
            item(key = "skill_${s.name}") {
                val source = remember(s.path) { File(File(s.path).parentFile, ".source").takeIf { it.isFile }?.readText()?.trim() }
                ListItem(
                    headlineContent = { Text(s.name) },
                    supportingContent = {
                        Column {
                            Text(s.description.ifBlank { "Sin descripción" }, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            if (source != null) Text("skills.sh · $source", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline)
                        }
                    },
                    leadingContent = { SettingsIcon(if (source != null) Icons.Outlined.CloudDownload else Icons.Outlined.AutoStories) },
                    trailingContent = {
                        Row {
                            IconButton(onClick = {
                                val text = File(s.path).readText()
                                editing = Editor(s.name, s.name, Skills.parseFrontmatter(text)["description"].orEmpty(), Skills.body(text))
                            }) { Icon(Icons.Outlined.Edit, contentDescription = "Editar ${s.name}") }
                            IconButton(onClick = { deleting = s }) { Icon(Icons.Outlined.DeleteOutline, contentDescription = "Borrar ${s.name}") }
                        }
                    },
                )
            }
        }
    }

    if (searching) {
        SearchSheet(
            installed = skills.map { it.name }.toSet(),
            onDismiss = { searching = false },
            onInstall = { id ->
                scope.launch {
                    val msg = try {
                        val name = SkillsSh.install(context, graph, id)
                        version++
                        "Instalada «$name»"
                    } catch (e: Exception) {
                        "No se pudo instalar: ${e.message}"
                    }
                    snackbar.showSnackbar(msg)
                }
            },
        )
    }

    editing?.let { e ->
        EditorDialog(
            initial = e,
            existing = skills.map { it.name }.toSet(),
            onDismiss = { editing = null },
            onSave = { name, description, body ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        if (e.originalName != null && e.originalName != name) Skills.deleteGlobal(context, e.originalName)
                        // Keep extra files of the skill; rewrite only SKILL.md.
                        Skills.saveGlobal(context, name, Skills.template(name, description, body))
                    }
                    editing = null
                    version++
                    snackbar.showSnackbar("Guardada «$name»")
                }
            },
        )
    }

    deleting?.let { s ->
        AppAlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("¿Borrar «${s.name}»?") },
            text = { Text("Se elimina la carpeta de la skill con todos sus archivos.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { Skills.deleteGlobal(context, s.name) }
                        deleting = null
                        version++
                    }
                }) { Text("Borrar") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancelar") } },
        )
    }
}

private data class Editor(val originalName: String?, val name: String, val description: String, val body: String)

@Composable
private fun EditorDialog(initial: Editor, existing: Set<String>, onDismiss: () -> Unit, onSave: (String, String, String) -> Unit) {
    var name by remember { mutableStateOf(initial.name) }
    var description by remember { mutableStateOf(initial.description) }
    var body by remember { mutableStateOf(initial.body) }
    val slug = Skills.slug(name)
    val error = when {
        name.isBlank() -> null
        slug.isEmpty() -> "Usa letras o números"
        slug != initial.originalName && slug in existing -> "Ya existe una skill «$slug»"
        else -> null
    }
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial.originalName == null) "Nueva skill" else "Editar skill") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Nombre") },
                    supportingText = { Text(error ?: if (slug.isNotEmpty() && slug != name) "Se guardará como «$slug»" else "Minúsculas y guiones") },
                    isError = error != null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Cuándo usarla (descripción)") },
                    supportingText = { Text("El agente decide usarla por esta frase") },
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    label = { Text("Instrucciones (Markdown)") },
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 260.dp),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(slug, description.trim(), body) }, enabled = slug.isNotEmpty() && error == null && body.isNotBlank()) {
                Text("Guardar")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchSheet(installed: Set<String>, onDismiss: () -> Unit, onInstall: (String) -> Unit) {
    val graph = rememberGraph()
    val scope = rememberCoroutineScope()
    var query by rememberSaveable { mutableStateOf("") }
    var results by remember { mutableStateOf<List<SkillsSh.Result>?>(null) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val installing = remember { mutableStateOf(setOf<String>()) }
    fun search() {
        if (query.isBlank()) return
        loading = true
        error = null
        scope.launch {
            try { results = SkillsSh.search(graph, query.trim(), 30) } catch (e: Exception) { error = e.message }
            loading = false
        }
    }
    AppModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.padding(horizontal = 16.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Buscar en skills.sh", style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                placeholder = { Text("react, pdf, revisión de código…") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search() }),
                modifier = Modifier.fillMaxWidth(),
            )
            when {
                loading -> Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.Center) { CircularProgressIndicator() }
                error != null -> Text("Error: $error", color = MaterialTheme.colorScheme.error)
                results?.isEmpty() == true -> Text("Sin resultados", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                results.orEmpty().forEach { r ->
                    val isInstalled = r.name in installed
                    ListItem(
                        headlineContent = { Text(r.name) },
                        supportingContent = { Text("${r.source} · ${formatInstalls(r.installs)} instalaciones", maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        trailingContent = {
                            when {
                                r.id in installing.value -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                                isInstalled -> Text("Instalada", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                                else -> IconButton(onClick = {
                                    installing.value = installing.value + r.id
                                    onInstall(r.id)
                                }) { Icon(Icons.Outlined.Download, contentDescription = "Instalar ${r.name}") }
                            }
                        },
                    )
                }
            }
        }
    }
}

private fun formatInstalls(n: Long): String = when {
    n >= 1_000_000 -> "%.1f M".format(n / 1_000_000.0)
    n >= 1_000 -> "%.0f k".format(n / 1_000.0)
    else -> n.toString()
}
