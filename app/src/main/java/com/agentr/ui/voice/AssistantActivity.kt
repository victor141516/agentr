package com.agentr.ui.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.agentr.graph
import com.agentr.ui.theme.AgentrTheme
import com.agentr.voice.ConversationMode
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Full-screen assistant over the current app, running the hands-free conversation mode: it listens, sends when
 * the phrase ends, reads the answer and listens again.
 *
 * Opened by the phone's assistant gesture (a new conversation every time) or by tapping the floating bubble
 * ([EXTRA_CONVERSATION]: continues the bubble's conversation). It gets out of the way when the agent needs the
 * screen; leaving it by hand ends the conversation mode.
 */
class AssistantActivity : ComponentActivity() {

    /** Conversation to continue (from the bubble); null starts a new one. */
    private var conversationId: String? = null
    private var overlayShown = false
    /** The overlay is being closed by the app (the agent needs the screen, or the mode ended), not by the user. */
    private var closedByApp = false
    /** The microphone permission prompt is on top: onStop is not the user leaving. */
    private var awaitingPermission = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        awaitingPermission = false
        if (granted) start() else {
            Toast.makeText(applicationContext, "Agentr necesita permiso de micrófono para escucharte", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        conversationId = intent.getStringExtra(EXTRA_CONVERSATION)
        val active = ConversationMode.activeConversationId
        // Pressed again while it is already talking in this conversation: interrupt the reading so the user can speak.
        if (active != null && (conversationId == null || conversationId == active)) {
            ConversationMode.interrupt()
            finish()
            return
        }
        val method = graph.settings.current.authMethod
        if (method == null || !graph.auth.state.value.isConfigured(method)) {
            Toast.makeText(applicationContext, "Conecta una cuenta en Agentr para usar el asistente", Toast.LENGTH_LONG).show()
            // The app shows the "connect an account" banner on open.
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("agentr://open"))
                    .setPackage(packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            finish()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) start()
        else {
            awaitingPermission = true
            permission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun start() {
        val id = conversationId ?: graph.conversations.create().id
        ConversationMode.start(this, graph, id)
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        overlayShown = true
        ConversationMode.overlayVisible.value = true
        frostBackground()
        setContent { AgentrTheme { Overlay() } }
        // The overlay stays for the whole conversation (questions, answers, background commands) and only gets out
        // of the way when the mode ends or the agent starts using the screen (tapping, opening apps…).
        lifecycleScope.launch {
            combine(ConversationMode.state, ConversationMode.usingScreen) { s, screen -> s == null || screen }.first { it }
            closedByApp = true
            finish()
        }
    }

    @Composable
    private fun Overlay() {
        val s by ConversationMode.state.collectAsState()
        val level by ConversationMode.level.collectAsState()
        AssistantOverlay(state = s, level = level, onCancel = { ConversationMode.stop(null); finish() })
    }

    /**
     * Frosted glass: the app behind is subtly blurred (Android 12+ cross-window blur) while the assistant stays
     * sharp. When the device or battery saver disables blur, the overlay's own gradient is enough.
     */
    private fun frostBackground() {
        val radius = (7 * resources.displayMetrics.density).toInt()
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
        fun apply(enabled: Boolean) {
            window.attributes = window.attributes.apply { blurBehindRadius = if (enabled) radius else 0 }
        }
        val wm = getSystemService(android.view.WindowManager::class.java)
        apply(wm.isCrossWindowBlurEnabled)
        val listener = java.util.function.Consumer<Boolean> { apply(it) }
        window.decorView.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) = wm.addCrossWindowBlurEnabledListener(listener)
            override fun onViewDetachedFromWindow(v: android.view.View) = wm.removeCrossWindowBlurEnabledListener(listener)
        })
    }

    override fun onStop() {
        super.onStop()
        if (awaitingPermission || isChangingConfigurations) return
        if (overlayShown) {
            ConversationMode.overlayVisible.value = false
            // The user left the assistant (back, home, recents…): end the conversation mode too.
            if (!closedByApp) ConversationMode.stop(null)
        }
        finish()
    }

    override fun onDestroy() {
        if (overlayShown) ConversationMode.overlayVisible.value = false
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_CONVERSATION = "conversation"

        /** From the floating bubble: talk hands-free in [conversationId]. */
        fun intent(context: Context, conversationId: String): Intent =
            Intent(context, AssistantActivity::class.java)
                .putExtra(EXTRA_CONVERSATION, conversationId)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}
