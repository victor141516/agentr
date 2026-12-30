package com.agentr.ui.chat

import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableIntStateOf
import com.agentr.ui.glass.isGlass
import com.agentr.ui.glass.AppSmallFab
import com.agentr.ui.glass.AppIconButton
import com.agentr.ui.glass.AppTopBar
import com.agentr.ui.glass.AppScaffold
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.agentr.agent.LiveRun
import com.agentr.core.AppVisibility
import com.agentr.core.model.Conversation
import com.agentr.core.model.Role as MessageRole
import com.agentr.core.settings.AppSettings
import com.agentr.core.settings.VoiceEngine
import com.agentr.voice.ReadAloud
import com.agentr.voice.ConversationMode
import androidx.compose.material.icons.rounded.Headset
import androidx.compose.material.icons.rounded.HeadsetOff
import com.agentr.graph
import com.agentr.ui.components.ConfirmDialog
import com.agentr.ui.components.ImageViewerDialog
import com.agentr.ui.components.Markdown
import com.agentr.ui.components.TextInputDialog
import com.agentr.ui.components.formatDateTime
import com.agentr.ui.components.formatTokens
import com.agentr.ui.components.shareConversation
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

private val Suggestions = listOf(
    "¿Cuánta batería me queda?",
    "Abre YouTube y busca música lo-fi",
    "Lee mis notificaciones",
    "Pon una alarma a las 7:30",
    "Resume lo que hay en mi pantalla",
)

/** Process-wide: the notification permission prompt is shown at most once per app launch. */
private object NotificationPrompt {
    var asked = false
}

private sealed interface ChatDialog {
    data object Rename : ChatDialog
    data object Delete : ChatDialog
    data object Info : ChatDialog
    data class Edit(val messageId: String, val text: String) : ChatDialog
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    conversationId: String,
    startVoice: Boolean,
    onBack: () -> Unit,
    onNavigate: (route: String) -> Unit,
    onOpenConversation: (id: String) -> Unit = {},
) {
    val context = LocalContext.current
    val graph = context.graph
    val vm = viewModel { ChatViewModel(graph, conversationId) }
    val conversation by vm.conversation.collectAsStateWithLifecycle()
    val items by vm.items.collectAsStateWithLifecycle()
    val run by vm.run.collectAsStateWithLifecycle()
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    val auth by graph.auth.state.collectAsStateWithLifecycle()
    val catalogs by graph.models.catalogs.collectAsStateWithLifecycle()

    val method = settings.authMethod
    val authReady = method != null && auth.isConfigured(method)
    val models = method?.let { catalogs[it] ?: graph.models.models(it) }.orEmpty()
    val modelId = method?.let(settings::modelFor)
    val modelInfo = models.firstOrNull { it.id == modelId }
    val reasoningLevels = remember(method, modelId, catalogs) {
        if (method != null && modelId != null) graph.models.reasoningLevels(method, modelId) else emptyList()
    }
    val reasoning = effectiveReasoning(settings, modelInfo, reasoningLevels)

    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val haptics = LocalHapticFeedback.current
    var dialog by remember { mutableStateOf<ChatDialog?>(null) }
    var menuOpen by remember { mutableStateOf(false) }
    var modelSheet by rememberSaveable { mutableStateOf(false) }
    var routinesSheet by rememberSaveable { mutableStateOf(false) }
    // The side conversation that is open, and the one drawn: the same, or the one sliding out.
    var sideId by rememberSaveable { mutableStateOf<String?>(null) }
    var sideShown by rememberSaveable { mutableStateOf<String?>(null) }
    val sideProgress = androidx.compose.animation.core.animateFloatAsState(
        if (sideId != null) 1f else 0f,
        // Slow at both ends.
        androidx.compose.animation.core.tween(durationMillis = 450, easing = androidx.compose.animation.core.EaseInOutCubic),
        label = "side",
        finishedListener = { if (it == 0f) sideShown = null },
    )
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    fun openSide(id: String) {
        focusManager.clearFocus()
        vm.finishDictation()
        sideShown = id
        sideId = id
    }
    var viewerImage by remember { mutableStateOf<Any?>(null) }

    LaunchedEffect(conversation == null) {
        if (conversation == null) onBack()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, conversationId) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> AppVisibility.visibleConversationId = conversationId
                Lifecycle.Event.ON_STOP -> {
                    if (AppVisibility.visibleConversationId == conversationId) AppVisibility.visibleConversationId = null
                    // Background apps cannot record; keep what was said so far. A rotation also stops the screen,
                    // but the dictation lives in VoiceInput and the recreated screen picks it up: keep recording.
                    var c = context
                    while (c is android.content.ContextWrapper && c !is android.app.Activity) c = c.baseContext
                    if ((c as? android.app.Activity)?.isChangingConfigurations != true) vm.finishDictation()
                    // The conversation mode keeps talking in the background; plain read-aloud stops.
                    if (ConversationMode.activeConversationId == null) ReadAloud.stop()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (AppVisibility.visibleConversationId == conversationId) AppVisibility.visibleConversationId = null
        }
    }

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val pickImages = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(maxItems = 8)) { uris ->
        vm.addAttachments(uris)
    }
    /** Dictation into the box in front: the side conversation's when it is open. */
    fun dictationInFront() = sideId?.let { vm.sideComposer(it).dictation } ?: vm.dictation
    val voice = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { dictationInFront().append(it) }
    }
    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) dictationInFront().start(settings.voiceEngine)
        else dictationInFront().error = "Agentr necesita permiso de micrófono para dictar"
    }
    val dictationError = vm.dictation.error
    LaunchedEffect(dictationError) {
        if (dictationError != null) {
            snackbar.showSnackbar(dictationError)
            vm.dictation.error = null
        }
    }
    fun launchVoice() {
        ReadAloud.stop()
        if (settings.voiceEngine != VoiceEngine.SYSTEM) {
            // Claude / Codex: the transcript streams straight into the composer.
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                dictationInFront().start(settings.voiceEngine)
            } else {
                microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
            }
            return
        }
        val default = Locale.getDefault()
        val language = if (default.language == "es") default.toLanguageTag() else "es-ES"
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Habla con Agentr")
        try {
            voice.launch(intent)
        } catch (_: ActivityNotFoundException) {
            dictationInFront().error = "El dictado por voz no está disponible en este dispositivo"
        }
    }
    var voiceStarted by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(startVoice) {
        if (startVoice && !voiceStarted) {
            voiceStarted = true
            launchVoice()
        }
    }

    fun afterSend() {
        if (settings.haptics) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        scope.launch { listState.animateScrollToItem(0) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !NotificationPrompt.asked &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            NotificationPrompt.asked = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    fun submit(text: String? = null) {
        if (!authReady) {
            scope.launch {
                val r = snackbar.showSnackbar("Conecta una cuenta para hablar con el agente", actionLabel = "Conectar")
                if (r == SnackbarResult.ActionPerformed) onNavigate("settings/account")
            }
            return
        }
        val sent = if (text != null) vm.sendText(text) else vm.sendComposer()
        if (sent) { ReadAloud.stop(); afterSend() }
    }

    val speakingKey by ReadAloud.speaking.collectAsStateWithLifecycle()
    val conversationState by ConversationMode.state.collectAsStateWithLifecycle()
    val inConversation = conversationState?.conversationId == conversationId
    val conversationEnd by ConversationMode.lastEnd.collectAsStateWithLifecycle()
    LaunchedEffect(conversationEnd) {
        conversationEnd?.let { ConversationMode.lastEnd.value = null; snackbar.showSnackbar(it) }
    }
    val conversationMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) ConversationMode.start(context, graph, conversationId)
        else scope.launch { snackbar.showSnackbar("Agentr necesita permiso de micrófono para el modo conversación") }
    }
    fun toggleConversation() {
        if (inConversation) { ConversationMode.stop(null); return }
        if (!authReady) { submit(); return }
        ReadAloud.stop()
        if (settings.haptics) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            ConversationMode.start(context, graph, conversationId)
        } else {
            conversationMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    fun readAloud(key: String, text: String) {
        if (speakingKey == key) { ReadAloud.stop(); return }
        scope.launch { ReadAloud.speak(context, key, text, settings.ttsVoice, settings.ttsRatePercent) }
    }
    // Auto-read: when a run ends while this chat is on screen, read the turn that just finished.
    var wasRunning by remember { mutableStateOf(run != null) }
    LaunchedEffect(run != null) {
        val running = run != null
        if (wasRunning && !running && settings.ttsAutoRead) {
            items.lastOrNull { it is ChatItem.TurnFooter }?.let { it as ChatItem.TurnFooter }
                ?.takeIf { it.text.isNotBlank() }?.let { readAloud(it.key, it.text) }
        }
        wasRunning = running
    }

    fun regenerate() {
        if (settings.haptics) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        vm.regenerate()
    }

    fun fork(upToMessageId: String) {
        if (settings.haptics) haptics.performHapticFeedback(HapticFeedbackType.Confirm)
        vm.fork(upToMessageId, onCreated = onOpenConversation)
    }

    val c = conversation ?: return
    val running = run != null

    val glass = isGlass()
    val showJump by remember { derivedStateOf { listState.canScrollBackward } }
    // Glass layout: height of the bottom stack (jump button, banners, composer) the messages scroll under.
    var bottomStackPx by remember { mutableIntStateOf(0) }
    val density = androidx.compose.ui.platform.LocalDensity.current

    // The banners and the composer, shared by the Classic column and the Glass overlay.
    val queuedMessage by vm.queued.collectAsStateWithLifecycle()
    val suggestions by graph.suggestions.byConversation.collectAsStateWithLifecycle()
    val suggestion = suggestions[conversationId]
    val bottomArea: @Composable () -> Unit = {
        if (!authReady) {
            AuthBanner(onConnect = { onNavigate("settings/account") })
        }
        val background by com.agentr.tools.BackgroundTasks.running.collectAsStateWithLifecycle()
        val mine = background.filter { it.conversationId == conversationId }
        androidx.compose.animation.AnimatedVisibility(mine.isNotEmpty() && !running) {
            BackgroundStrip(mine)
        }
        Composer(
            value = vm.input,
            onValueChange = { vm.input = it },
            attachments = vm.attachments,
            running = running,
            canSend = vm.canSend,
            sendWithEnter = settings.sendWithEnter,
            onAttach = {
                pickImages.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onRemoveAttachment = vm::removeAttachment,
            onOpenAttachment = { viewerImage = it },
            onVoice = ::launchVoice,
            dictation = vm.dictation.session,
            onFinishDictation = vm.dictation::finish,
            onCancelDictation = vm.dictation::cancel,
            onSend = { submit() },
            onStop = vm::stop,
            queued = queuedMessage,
            onQueue = { vm.queueComposer() },
            onEditQueued = vm::editQueued,
            conversation = conversationState?.takeIf { it.conversationId == conversationId },
            onEndConversation = { ConversationMode.stop(null) },
            onInterruptConversation = ConversationMode::interrupt,
            onSendHeld = ConversationMode::sendNow,
            todo = c.todo,
            suggestion = suggestion?.text?.takeIf { s -> c.messages.lastOrNull()?.id == suggestion?.afterMessageId && run == null && !s.isBlank() },
        )
    }

    AppScaffold(
        modifier = if (sideShown != null) Modifier.behindSideChat(sideProgress) else Modifier,
        topBar = {
            AppTopBar(
                title = {
                    ChatTitle(
                        title = c.title,
                        subtitle = (when {
                            !c.safeMode -> ""
                            // Tainted: the agent read untrusted content, so every action is confirmed.
                            c.tainted -> "⚠ Contaminada: todo se confirma · "
                            else -> "🛡 Modo seguro · "
                        }) + when {
                            // The working directory is what matters most in a project conversation.
                            c.workingDirectory != null -> "📁 " + c.workingDirectory.substringAfterLast('/').ifEmpty { c.workingDirectory }
                            method == null -> "Sin cuenta conectada"
                            else -> listOfNotNull(modelInfo?.name ?: modelId, reasoning?.let { "razonamiento ${it.label.lowercase()}" })
                                .joinToString(" · ")
                        },
                        onRename = { dialog = ChatDialog.Rename },
                        onOpenModels = { modelSheet = true },
                        // Tainted: the untrusted colour.
                        subtitleColor = if (c.safeMode && c.tainted) com.agentr.ui.theme.DirtyColors.accent else null,
                    )
                },
                navigationIcon = {
                    AppIconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Volver") }
                },
                actions = {
                    AppIconButton(onClick = ::toggleConversation) {
                        Icon(
                            if (inConversation) Icons.Rounded.HeadsetOff else Icons.Rounded.Headset,
                            contentDescription = if (inConversation) "Terminar modo conversación" else "Modo conversación",
                            tint = if (inConversation) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Unspecified,
                        )
                    }
                    Box {
                        AppIconButton(onClick = { menuOpen = true }) {
                            Icon(Icons.Rounded.MoreVert, contentDescription = "Más opciones")
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("BTW") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Rounded.CallSplit, contentDescription = null) },
                                enabled = c.messages.isNotEmpty(),
                                onClick = { menuOpen = false; openSide(vm.newSideId()) },
                            )
                            DropdownMenuItem(
                                text = { Text("Modelo y razonamiento") },
                                leadingIcon = { Icon(Icons.Rounded.Tune, contentDescription = null) },
                                onClick = { menuOpen = false; modelSheet = true },
                            )
                            val routines by graph.routines.items.collectAsStateWithLifecycle()
                            val waiting = com.agentr.agent.ConversationRoutines.of(c, routines).count { graph.routineScheduler.nextRun(it) != null }
                            DropdownMenuItem(
                                text = { Text("Tareas programadas" + if (waiting > 0) " ($waiting)" else "") },
                                leadingIcon = { Icon(Icons.Rounded.Schedule, contentDescription = null) },
                                onClick = { menuOpen = false; routinesSheet = true },
                            )
                            DropdownMenuItem(
                                text = { Text("Compactar ahora") },
                                leadingIcon = { Icon(Icons.Rounded.Compress, contentDescription = null) },
                                enabled = !running && c.messages.count { it.role == MessageRole.USER } >= 2,
                                onClick = { menuOpen = false; graph.agent.compactNow(c.id) },
                            )
                            DropdownMenuItem(
                                text = { Text("Exportar") },
                                leadingIcon = { Icon(Icons.Rounded.IosShare, contentDescription = null) },
                                enabled = c.messages.isNotEmpty(),
                                onClick = { menuOpen = false; shareConversation(context, c) },
                            )
                            DropdownMenuItem(
                                text = { Text("Información") },
                                leadingIcon = { Icon(Icons.Outlined.Info, contentDescription = null) },
                                onClick = { menuOpen = false; dialog = ChatDialog.Info },
                            )
                            DropdownMenuItem(
                                text = { Text("Eliminar", color = MaterialTheme.colorScheme.error) },
                                leadingIcon = { Icon(Icons.Rounded.DeleteOutline, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                                onClick = { menuOpen = false; dialog = ChatDialog.Delete },
                            )
                        }
                    }
                },
                classicContainerColor = MaterialTheme.colorScheme.surface,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        overlay = if (glass) {
            {
                // Over the messages and OUTSIDE the backdrop layer, so the glass refracts them. Moves up with the
                // keyboard and clears the navigation bar; its measured height is the messages' bottom padding.
                Column(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .onSizeChanged { bottomStackPx = it.height }
                        .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime)),
                ) {
                    bottomArea()
                }
                // The jump button floats just above the bottom stack instead of being part of it: its height is the
                // messages' bottom padding, so showing or hiding the button would make the list jump.
                androidx.compose.animation.AnimatedVisibility(
                    visible = showJump,
                    enter = fadeIn() + scaleIn(),
                    exit = fadeOut() + scaleOut(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .offset { androidx.compose.ui.unit.IntOffset(0, -bottomStackPx) }
                        .padding(bottom = 8.dp),
                ) {
                    AppSmallFab(onClick = { scope.launch { listState.animateScrollToItem(0) } }) {
                        Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Ir al final")
                    }
                }
            }
        } else null,
    ) { padding ->
        if (glass) {
            val extra = PaddingValues(top = padding.calculateTopPadding(), bottom = with(density) { bottomStackPx.toDp() })
            if (items.isEmpty() && run == null) {
                Box(Modifier.fillMaxSize().padding(extra)) { EmptyChat(settings.userName, onSuggestion = { submit(it) }) }
            } else {
                MessageList(
                    items = items,
                    run = run,
                    settings = settings,
                    listState = listState,
                    lastIsUser = c.messages.lastOrNull { it.role != MessageRole.TOOL }?.role == MessageRole.USER,
                    onEdit = { id, text -> dialog = ChatDialog.Edit(id, text) },
                    onRegenerate = ::regenerate,
                    onFork = ::fork,
                    speakingKey = speakingKey,
                    onReadAloud = ::readAloud,
                    onApproval = { approved, always -> vm.respondApproval(approved, always) },
                    onAnswer = vm::answerQuestion,
                    onOpenImage = { viewerImage = File(it) },
                    onOpenConversation = { id -> if (id != conversationId) onOpenConversation(id) },
                    conversationId = conversationId,
                    onOpenSide = ::openSide,
                    extraPadding = extra,
                )
            }
            return@AppScaffold
        }
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (items.isEmpty() && run == null) {
                    EmptyChat(settings.userName, onSuggestion = { submit(it) })
                } else {
                    MessageList(
                        items = items,
                        run = run,
                        settings = settings,
                        listState = listState,
                        lastIsUser = c.messages.lastOrNull { it.role != MessageRole.TOOL }?.role == MessageRole.USER,
                        onEdit = { id, text -> dialog = ChatDialog.Edit(id, text) },
                        onRegenerate = ::regenerate,
                        onFork = ::fork,
                        speakingKey = speakingKey,
                        onReadAloud = ::readAloud,
                        onApproval = { approved, always -> vm.respondApproval(approved, always) },
                        onAnswer = vm::answerQuestion,
                        onOpenImage = { viewerImage = File(it) },
                    onOpenConversation = { id -> if (id != conversationId) onOpenConversation(id) },
                    conversationId = conversationId,
                    onOpenSide = ::openSide,
                    )
                    androidx.compose.animation.AnimatedVisibility(
                        visible = showJump,
                        enter = fadeIn() + scaleIn(),
                        exit = fadeOut() + scaleOut(),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 8.dp),
                    ) {
                        SmallFloatingActionButton(
                            onClick = { scope.launch { listState.animateScrollToItem(0) } },
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        ) {
                            Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Ir al final")
                        }
                    }
                }
            }
            bottomArea()
        }
    }

    if (modelSheet) {
        ModelSheet(
            settings = settings,
            method = method,
            models = models,
            reasoningLevels = reasoningLevels,
            onSelectModel = vm::selectModel,
            onSelectReasoning = vm::selectReasoning,
            onRefresh = vm::refreshModels,
            onConnectAccount = { modelSheet = false; onNavigate("settings/account") },
            onMoreSettings = { modelSheet = false; onNavigate("settings/model") },
            onDismiss = { modelSheet = false },
        )
    }

    if (routinesSheet) {
        com.agentr.ui.settings.ConversationRoutinesSheet(
            conversation = c,
            onRunNow = { routine ->
                routinesSheet = false
                scope.launch {
                    val id = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { graph.routineScheduler.runNow(routine.id) }
                    val r = snackbar.showSnackbar("«${routine.name}» en ejecución", actionLabel = "Abrir")
                    if (r == SnackbarResult.ActionPerformed) onOpenConversation(id)
                }
            },
            onDismiss = { routinesSheet = false },
        )
    }

    sideShown?.let { id ->
        SideChatPanel(
            c, id, settings, vm.sideComposer(id), open = sideId != null, progress = sideProgress, onVoice = ::launchVoice,
            onClose = { focusManager.clearFocus(); vm.finishDictation(); sideId = null },
        )
    }

    viewerImage?.let { model -> ImageViewerDialog(model, onDismiss = { viewerImage = null }) }

    when (val d = dialog) {
        ChatDialog.Rename -> TextInputDialog(
            title = "Renombrar conversación",
            initial = c.title,
            confirmLabel = "Guardar",
            label = "Título",
            onDismiss = { dialog = null },
            onConfirm = { vm.rename(it); dialog = null },
        )

        ChatDialog.Delete -> ConfirmDialog(
            title = "¿Eliminar conversación?",
            text = "Se borrarán «${c.title}» y sus imágenes. Esta acción no se puede deshacer.",
            confirmLabel = "Eliminar",
            destructive = true,
            onDismiss = { dialog = null },
            onConfirm = { dialog = null; vm.delete() },
        )

        ChatDialog.Info -> InfoDialog(c, onDismiss = { dialog = null })

        is ChatDialog.Edit -> TextInputDialog(
            title = "Editar mensaje",
            initial = d.text,
            confirmLabel = "Reenviar",
            singleLine = false,
            onDismiss = { dialog = null },
            onConfirm = { text ->
                dialog = null
                vm.editAndResend(d.messageId, text)
                afterSend()
            },
        )

        null -> Unit
    }
}

@Composable
private fun ChatTitle(
    title: String,
    subtitle: String,
    onRename: () -> Unit,
    onOpenModels: () -> Unit,
    subtitleColor: androidx.compose.ui.graphics.Color? = null,
) {
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.clickable(onClickLabel = "Renombrar conversación", role = Role.Button, onClick = onRename),
        )
        if (subtitle.isNotEmpty()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.labelMedium,
                color = subtitleColor ?: MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clickable(onClickLabel = "Cambiar modelo", role = Role.Button, onClick = onOpenModels),
            )
        }
    }
}

@Composable
private fun MessageList(
    items: List<ChatItem>,
    run: LiveRun?,
    settings: AppSettings,
    listState: LazyListState,
    lastIsUser: Boolean,
    onEdit: (messageId: String, text: String) -> Unit,
    onRegenerate: () -> Unit,
    onFork: (upToMessageId: String) -> Unit,
    speakingKey: String?,
    onReadAloud: (key: String, text: String) -> Unit,
    onApproval: (approved: Boolean, always: Boolean) -> Unit,
    onAnswer: (String) -> Unit,
    onOpenImage: (String) -> Unit,
    onOpenConversation: (id: String) -> Unit,
    conversationId: String,
    onOpenSide: (sideId: String) -> Unit,
    /** Space the glass bars take at the top and bottom: the messages scroll underneath them. */
    extraPadding: PaddingValues = PaddingValues(),
) {
    val running = run != null
    val showReasoning = settings.showReasoning
    // Hidden rows are filtered out so they don't leave empty gaps; the list is reversed for bottom anchoring.
    val reversed = remember(items, showReasoning, running) {
        items.filter { item ->
            when (item) {
                is ChatItem.Reasoning -> showReasoning
                // Error-only turns already offer "Reintentar" in their card.
                is ChatItem.TurnFooter -> !(item.isLast && running) && (item.text.isNotEmpty() || item.usage.inputTokens + item.usage.outputTokens > 0)
                else -> true
            }
        }.asReversed()
    }
    // Streaming grows the live block at the bottom. The list is bottom-anchored, so at the very end it follows the text
    // by itself; when the user has scrolled up into the live block, compensate the growth so what they read stays put
    // instead of being pushed up. Scrolled further up (live block off-screen) nothing moves anyway.
    var liveHeight by remember { mutableIntStateOf(0) }
    val followScope = rememberCoroutineScope()
    fun onLiveResized(height: Int) {
        val delta = height - liveHeight
        liveHeight = height
        val readingLive = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset > 0
        if (delta > 0 && readingLive) followScope.launch { listState.scrollBy(delta.toFloat()) }
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalOpenConversation provides onOpenConversation) {
    LazyColumn(
        state = listState,
        reverseLayout = true,
        contentPadding = PaddingValues(
            start = 16.dp,
            end = 16.dp,
            top = 8.dp + extraPadding.calculateTopPadding(),
            bottom = 8.dp + extraPadding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        // Stable bottom anchor: keeps the list pinned to the end while content streams in.
        item(key = "live", contentType = "live") {
            if (run != null) {
                LiveRunBlock(
                    run = run,
                    showHeader = lastIsUser,
                    showReasoning = settings.showReasoning,
                    haptics = settings.haptics,
                    onApproval = onApproval,
                    onAnswer = onAnswer,
                    modifier = Modifier.padding(bottom = 8.dp).onSizeChanged { onLiveResized(it.height) },
                )
            } else {
                Spacer(Modifier.height(1.dp))
                LaunchedEffect(Unit) { liveHeight = 0 }
            }
        }
        items(reversed, key = { it.key }, contentType = { it::class }) { item ->
            when (item) {
                is ChatItem.User -> UserMessage(
                    message = item.message,
                    canEdit = !running,
                    onEdit = { onEdit(item.message.id, item.message.text) },
                    onOpenImage = onOpenImage,
                    modifier = Modifier.padding(top = 8.dp),
                )

                is ChatItem.AssistantHeader -> AssistantHeader(item.model)
                is ChatItem.Reasoning -> ReasoningSection(item.text)
                is ChatItem.Text -> Markdown(item.text)
                is ChatItem.Images -> ImageStrip(item.paths, onOpenImage)
                is ChatItem.Files -> FileCards(item.paths, onOpenImage)
                is ChatItem.Shown -> ShownCard(item.box)
                is ChatItem.Conversations -> ConversationLinkList(item.links)
                is ChatItem.Side -> SideChatCard(conversationId, item.side, onOpen = { onOpenSide(item.side.id) })
                is ChatItem.SideDelivered -> SideDeliveredCard(item.side, onOpenSide)
                is ChatItem.Tools -> ToolCallGroup(
                    calls = item.calls,
                    running = running,
                    initiallyExpanded = settings.expandToolCalls,
                    onOpenImage = onOpenImage,
                )

                is ChatItem.Error -> ErrorCard(item.message, canRetry = !running, onRetry = onRegenerate)
                is ChatItem.TurnFooter -> TurnFooter(
                    text = item.text,
                    usage = item.usage,
                    canRegenerate = item.isLast && !running,
                    onRegenerate = onRegenerate,
                    canFork = !(item.isLast && running),
                    onFork = { onFork(item.lastMessageId) },
                    speaking = speakingKey == item.key,
                    onReadAloud = { onReadAloud(item.key, item.text) },
                )

                is ChatItem.Summary -> SummarySeparator(item.text, item.compactedMessages, item.encrypted)
            }
        }
    }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EmptyChat(userName: String, onSuggestion: (String) -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(24.dp),
    ) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = MaterialTheme.shapes.extraLarge,
            modifier = Modifier.size(72.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(36.dp),
                )
            }
        }
        Spacer(Modifier.height(24.dp))
        Text(
            text = if (userName.isNotBlank()) "Hola, ${userName.trim()}" else "Hola",
            style = MaterialTheme.typography.headlineMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = "¿Qué hago por ti? Puedo usar tus apps, leer la pantalla y cambiar ajustes del móvil.",
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(24.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(0.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Suggestions.forEach { suggestion ->
                SuggestionChip(onClick = { onSuggestion(suggestion) }, label = { Text(suggestion) })
            }
        }
    }
}

@Composable
private fun AuthBanner(onConnect: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)) {
            Icon(Icons.Rounded.Key, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(
                "Conecta una cuenta para empezar",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            FilledTonalButton(onClick = onConnect) { Text("Conectar") }
        }
    }
}

@Composable
private fun InfoDialog(conversation: Conversation, onDismiss: () -> Unit) {
    val usage = conversation.usage
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Información") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                InfoRow("Creada", formatDateTime(conversation.createdAt))
                InfoRow("Actualizada", formatDateTime(conversation.updatedAt))
                InfoRow("Mensajes", conversation.messages.count { it.role == MessageRole.USER || it.role == MessageRole.ASSISTANT }.toString())
                InfoRow("Contexto actual", if (conversation.contextTokens > 0) "${formatTokens(conversation.contextTokens)} tokens" else "—")
                InfoRow("Tokens de entrada", formatTokens(usage.inputTokens))
                InfoRow("Tokens en caché", formatTokens(usage.cachedTokens))
                InfoRow("Tokens de salida", formatTokens(usage.outputTokens))
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cerrar") } },
    )
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
