package com.agentr.ui.home

import com.agentr.ui.glass.AppSurface
import com.agentr.ui.glass.AppExtendedFab
import com.agentr.ui.glass.AppIconButton
import com.agentr.ui.glass.AppTopBar
import com.agentr.ui.glass.AppScaffold
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Alarm
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material3.LocalContentColor
import com.agentr.web.WebRemote
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.agentr.AppGraph
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import com.agentr.core.ConversationSearch
import com.agentr.core.stripMarkdown
import com.agentr.core.model.Conversation
import com.agentr.core.model.Part
import com.agentr.core.model.Role
import com.agentr.graph
import com.agentr.ui.components.ConfirmDialog
import com.agentr.ui.components.TextInputDialog
import com.agentr.ui.components.shareConversation
import com.agentr.ui.components.toolDisplay
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private data class Example(val icon: ImageVector, val prompt: String)

private val Examples = listOf(
    Example(Icons.Rounded.BatteryChargingFull, "¿Cuánta batería me queda?"),
    Example(Icons.Rounded.PlayCircle, "Abre YouTube y busca música lo-fi"),
    Example(Icons.Rounded.Notifications, "Lee mis notificaciones"),
    Example(Icons.Rounded.Alarm, "Pon una alarma a las 7:30"),
)

private sealed interface HomeDialog {
    data class Rename(val conversation: Conversation) : HomeDialog
    data class Delete(val conversation: Conversation) : HomeDialog
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    onOpenConversation: (id: String) -> Unit,
    onNewConversation: (draft: String) -> Unit,
    onNavigate: (route: String) -> Unit,
) {
    val context = LocalContext.current
    val graph = context.graph
    val conversations by graph.conversations.conversations.collectAsStateWithLifecycle()
    val runs by graph.agent.runs.collectAsStateWithLifecycle()
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    val auth by graph.auth.state.collectAsStateWithLifecycle()
    val needsAuth = settings.authMethod?.let { !auth.isConfigured(it) } ?: true
    val webRemote by WebRemote.state.collectAsStateWithLifecycle()

    var query by rememberSaveable { mutableStateOf("") }
    val hidden = remember { mutableStateListOf<String>() }
    var dialog by remember { mutableStateOf<HomeDialog?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val fabExpanded by remember { derivedStateOf { listState.firstVisibleItemIndex == 0 } }
    // A LazyColumn keeps its first visible item in place when an item is inserted above it, so the web access card
    // would appear off screen. If the list was at the top, bring it back so the card shows and the rest moves down.
    val webOn = WebRemote.state.collectAsStateWithLifecycle().value != null
    var wasAtTop by remember { mutableStateOf(true) }
    LaunchedEffect(listState) {
        snapshotFlow { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
            .collect { wasAtTop = it }
    }
    LaunchedEffect(webOn) {
        if (webOn && wasAtTop) listState.scrollToItem(0)
    }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(30_000)
            value = System.currentTimeMillis()
        }
    }

    val routines by graph.routines.items.collectAsStateWithLifecycle()
    // Also by the clock: a one-time task stops waiting when its time comes.
    val scheduled = remember(routines, now) {
        com.agentr.agent.ConversationRoutines.waiting(routines, graph.routineScheduler::nextRun)
    }
    val previews = remember(conversations) { conversations.associate { it.id to previewOf(graph, it) } }
    val searchFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    val searched = query.trim()
    val lastHits by produceState<Map<String, ConversationSearch.Hit>?>(null, searched, conversations) {
        if (searched.isEmpty()) { value = null; return@produceState }
        delay(150)
        value = withContext(Dispatchers.Default) { ConversationSearch.search(conversations, searched).associateBy { it.conversation.id } }
    }
    // Null: not searching, or the first results are on their way.
    val hits = lastHits.takeIf { searched.isNotEmpty() }
    val visible = remember(conversations, hits, hidden.toList()) {
        conversations.filter { c -> c.id !in hidden && (hits == null || c.id in hits) }
    }
    val matchStyle = SpanStyle(color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)

    fun requestDelete(c: Conversation) {
        dialog = null
        graph.agent.runs.value[c.id]?.let { graph.agent.stop(c.id) }
        hidden += c.id
        scope.launch {
            var undone = false
            try {
                undone = snackbar.showSnackbar(
                    message = "Conversación eliminada",
                    actionLabel = "Deshacer",
                    duration = SnackbarDuration.Short,
                ) == SnackbarResult.ActionPerformed
            } finally {
                if (!undone) graph.conversations.delete(c.id)
                hidden -= c.id
            }
        }
    }

    AppScaffold(
        scrollBehavior = scrollBehavior,
        topBar = {
            AppTopBar(
                title = { Text("Agentr") },
                actions = {
                    if (conversations.isNotEmpty()) AppIconButton(onClick = {
                        scope.launch {
                            listState.scrollToItem((if (webRemote != null) 1 else 0) + (if (needsAuth) 1 else 0))
                            runCatching { searchFocus.requestFocus() }
                        }
                    }) {
                        Icon(Icons.Rounded.Search, contentDescription = "Buscar conversaciones")
                    }
                    AppIconButton(onClick = {
                        if (WebRemote.isOn) WebRemote.stop(context)
                        else runCatching { WebRemote.start(context, graph) }
                            .onFailure { e -> scope.launch { snackbar.showSnackbar("No se pudo encender el acceso web: ${e.message}") } }
                    }) {
                        Icon(
                            Icons.Rounded.Computer,
                            contentDescription = if (webRemote != null) "Apagar el acceso web" else "Encender el acceso web",
                            tint = if (webRemote != null) MaterialTheme.colorScheme.primary else LocalContentColor.current,
                        )
                    }
                    AppIconButton(onClick = { onNavigate("settings") }) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Ajustes")
                    }
                },
                large = true,
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            AppExtendedFab(
                text = { Text("Nueva conversación") },
                icon = { Icon(Icons.Rounded.Edit, contentDescription = null) },
                expanded = fabExpanded,
                onClick = { onNewConversation("") },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 96.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            webRemote?.let { web ->
                item(key = "web") {
                    WebRemoteCard(
                        state = web,
                        onStop = { WebRemote.stop(context) },
                        onApprove = { WebRemote.approve(context, it) },
                        onReject = { WebRemote.reject(context, it) },
                        onKick = { WebRemote.kick(context, it) },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
            if (needsAuth) {
                item(key = "auth") {
                    AuthBannerCard(onClick = { onNavigate("settings/account") }, modifier = Modifier.animateItem())
                }
            }
            if (conversations.isEmpty()) {
                item(key = "empty") {
                    EmptyState(onExample = onNewConversation, modifier = Modifier.animateItem())
                }
            } else {
                item(key = "search") {
                    SearchField(query, onQueryChange = { query = it }, modifier = Modifier.padding(bottom = 8.dp).focusRequester(searchFocus))
                }
                if (visible.isEmpty() && hits != null) {
                    item(key = "noResults") { NoResults(query) }
                }
                val showSections = query.isBlank() && visible.any { it.pinned } && visible.any { !it.pinned }
                visible.forEachIndexed { index, c ->
                    if (showSections && (index == 0 || visible[index - 1].pinned != c.pinned)) {
                        item(key = "section-${c.pinned}") {
                            SectionHeader(if (c.pinned) "Fijadas" else "Recientes", Modifier.animateItem())
                        }
                    }
                    item(key = c.id) {
                        ConversationCard(
                            conversation = c,
                            preview = hits?.get(c.id)?.let { matchOf(it, searched, matchStyle) } ?: AnnotatedString(previews[c.id].orEmpty()),
                            run = runs[c.id],
                            scheduled = c.id in scheduled,
                            now = now,
                            onOpen = { onOpenConversation(c.id) },
                            onRename = { dialog = HomeDialog.Rename(c) },
                            onTogglePin = { graph.conversations.setPinned(c.id, !c.pinned) },
                            onClone = {
                                scope.launch {
                                    val copy = withContext(Dispatchers.IO) { graph.conversations.duplicate(c.id) } ?: return@launch
                                    val r = snackbar.showSnackbar("Creada «${copy.title}»", actionLabel = "Abrir", duration = SnackbarDuration.Short)
                                    if (r == SnackbarResult.ActionPerformed) onOpenConversation(copy.id)
                                }
                            },
                            onExport = { shareConversation(context, c) },
                            onDelete = { dialog = HomeDialog.Delete(c) },
                            modifier = Modifier.animateItem(),
                        )
                    }
                }
            }
        }
    }

    when (val d = dialog) {
        is HomeDialog.Rename -> TextInputDialog(
            title = "Renombrar conversación",
            initial = d.conversation.title,
            confirmLabel = "Guardar",
            label = "Título",
            onDismiss = { dialog = null },
            onConfirm = { graph.conversations.rename(d.conversation.id, it); dialog = null },
        )

        is HomeDialog.Delete -> ConfirmDialog(
            title = "¿Eliminar conversación?",
            text = "Se borrará «${d.conversation.title}» y sus imágenes.",
            confirmLabel = "Eliminar",
            destructive = true,
            onDismiss = { dialog = null },
            onConfirm = { requestDelete(d.conversation) },
        )

        null -> Unit
    }
}

@Composable
private fun SearchField(query: String, onQueryChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val focus = LocalFocusManager.current
    TextField(
        value = query,
        onValueChange = onQueryChange,
        placeholder = { Text("Buscar conversaciones") },
        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }) {
                    Icon(Icons.Rounded.Close, contentDescription = "Borrar búsqueda")
                }
            }
        },
        singleLine = true,
        shape = CircleShape,
        colors = TextFieldDefaults.colors(
            focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            focusedIndicatorColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0f),
            unfocusedIndicatorColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0f),
        ),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
        modifier = modifier.fillMaxWidth(),
    )
}

@Composable
private fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier.padding(start = 8.dp, top = 8.dp, bottom = 4.dp),
    )
}

@Composable
private fun NoResults(query: String) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.fillMaxWidth().padding(vertical = 48.dp),
    ) {
        Icon(
            Icons.Rounded.SearchOff,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(40.dp),
        )
        Spacer(Modifier.height(12.dp))
        Text(
            "Sin resultados para «${query.trim()}»",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

@Composable
private fun AuthBannerCard(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        onClick = onClick,
        color = MaterialTheme.colorScheme.primaryContainer,
        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Key, contentDescription = null)
                Spacer(Modifier.width(12.dp))
                Text("Conecta tu cuenta", style = MaterialTheme.typography.titleMedium)
            }
            Text(
                "Inicia sesión con ChatGPT o Claude, o añade una clave de API, para que el agente pueda trabajar.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onClick, modifier = Modifier.align(Alignment.End)) {
                Text("Configurar")
                Spacer(Modifier.width(8.dp))
                Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun EmptyState(onExample: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.fillMaxWidth().padding(top = 32.dp),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(112.dp)
                .background(
                    Brush.linearGradient(listOf(colors.primaryContainer, colors.tertiaryContainer)),
                    CircleShape,
                ),
        ) {
            Icon(
                Icons.Rounded.AutoAwesome,
                contentDescription = null,
                tint = colors.onPrimaryContainer,
                modifier = Modifier.size(56.dp),
            )
        }
        Spacer(Modifier.height(24.dp))
        Text("Tu agente en el móvil", style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(
            "Pídele que abra apps, lea tus notificaciones, ponga alarmas o maneje la pantalla por ti.",
            style = MaterialTheme.typography.bodyLarge,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
        Spacer(Modifier.height(24.dp))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Examples.forEach { example ->
                Surface(
                    color = colors.surfaceContainerLow,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .clickable(onClickLabel = "Empezar con este ejemplo") { onExample(example.prompt) }
                            .heightIn(min = 56.dp)
                            .padding(horizontal = 16.dp),
                    ) {
                        Icon(example.icon, contentDescription = null, tint = colors.primary)
                        Spacer(Modifier.width(16.dp))
                        Text(example.prompt, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

/** Where a search matched, with the words found highlighted; null when it was only the title. */
private fun matchOf(hit: ConversationSearch.Hit, query: String, style: SpanStyle): AnnotatedString? {
    val text = when {
        hit.snippet != null -> (if (hit.fromUser) "Tú: " else "") + hit.snippet.stripMarkdown()
        hit.folder != null -> "Carpeta: ${hit.folder}"
        else -> return null
    }
    val q = ConversationSearch.fold(query).trim()
    val at = ConversationSearch.fold(text).indexOf(q)
    return if (at < 0) AnnotatedString(text)
    else AnnotatedString(text, listOf(AnnotatedString.Range(style, at, (at + q.length).coerceAtMost(text.length))))
}

/** One-line preview of the last visible message. */
private fun previewOf(graph: AppGraph, c: Conversation): String {
    val last = c.messages.lastOrNull { it.role == Role.USER || it.role == Role.ASSISTANT } ?: return ""
    val prefix = if (last.role == Role.USER) "Tú: " else ""
    val text = com.agentr.agent.SideChats.visibleText(last).trim()
    val body = when {
        text.isNotEmpty() -> text.stripMarkdown().replace(Regex("\\s+"), " ")
        last.error != null -> "Error: ${last.error}"
        last.parts.any { it is Part.Image } -> "Imagen"
        else -> last.parts.filterIsInstance<Part.ToolCall>().lastOrNull()
            ?.let { "Usó «${toolDisplay(graph, it.name, it.arguments).title}»" }
            .orEmpty()
    }
    return if (body.isEmpty()) "" else prefix + body.take(200)
}
