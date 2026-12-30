package com.agentr

import android.app.Application
import android.content.Context
import com.agentr.agent.AgentManager
import com.agentr.agent.RoutineScheduler
import com.agentr.auth.AuthManager
import com.agentr.auth.ClaudeCodeVersion
import com.agentr.auth.CredentialStore
import com.agentr.core.settings.SettingsRepository
import com.agentr.core.store.ConversationRepository
import com.agentr.core.store.MemoryRepository
import com.agentr.core.store.RoutineRepository
import com.agentr.llm.ModelCatalog
import com.agentr.llm.ProviderFactory
import com.agentr.tools.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Process-wide singletons. Access with `context.graph`. */
class AppGraph(val app: Application) {
    /** Outlives screens: agent runs keep going while the user is in other apps. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    val settings by lazy { SettingsRepository(app, scope) }
    val credentials by lazy { CredentialStore(app) }
    /** Side conversations ("BTW"). */
    val sideChats by lazy { com.agentr.agent.SideChats(this) }
    /** The audio device of dictation and the conversation mode, remembered per headset, car… */
    val audioDevices by lazy { com.agentr.voice.AudioDevices(app) }
    /** The user's keys and passwords the agent uses by name (docs/secrets.md). */
    val secrets by lazy {
        val claude = com.agentr.secrets.SecretStore.Live(
            name = "CLAUDE_TOKEN",
            purpose = "temporary access token of the Claude account signed in to Agentr, always current; only in run_shell, for the transcribe program",
            available = { credentials.current.claude != null },
            fetch = { auth.claudeAccessToken() },
        )
        com.agentr.secrets.SecretStore(app, live = listOf(claude))
    }
    val auth by lazy { AuthManager(this) }
    val conversations by lazy { ConversationRepository(app, scope).also { it.safeModeDefault = { settings.current.safeMode }; it.copyExtras = { from, to -> safety.boxes.copyAll(from, to) } } }
    val memory by lazy { MemoryRepository(app) }
    val routines by lazy { RoutineRepository(app) }
    val claudeCode by lazy { ClaudeCodeVersion(this) }
    val routineScheduler by lazy { RoutineScheduler(this) }
    val providers by lazy { ProviderFactory(this) }
    val models by lazy { ModelCatalog(this) }
    val tools by lazy { ToolRegistry() }
    val agent by lazy { AgentManager(this) }
    val suggestions by lazy { com.agentr.agent.ReplySuggestions(this) }
    val updater by lazy { com.agentr.update.AppUpdater(this) }
    val safety by lazy { com.agentr.safety.SafeRuntime(this) }
}

val Context.graph: AppGraph get() = (applicationContext as AgentrApp).graph
