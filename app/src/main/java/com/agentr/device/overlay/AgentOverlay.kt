package com.agentr.device.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.agentr.AppGraph
import com.agentr.R
import com.agentr.agent.LiveRun
import com.agentr.agent.RunPhase
import com.agentr.core.AppVisibility
import com.agentr.core.model.Role
import com.agentr.core.stripMarkdown
import com.agentr.safety.SafePolicy
import com.agentr.device.AgentAccessibilityService
import com.agentr.ui.theme.AgentrTheme
import com.agentr.ui.voice.AssistantActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.math.hypot
import kotlin.math.roundToInt

internal data class BubbleUi(
    val conversationId: String,
    /** Without the text being streamed: the bubble only shows what is complete. */
    val run: LiveRun?,
    /** The agent's latest message, complete. */
    val message: BubbleMessage?,
    /** What the agent is doing with a tool since that message, e.g. "Tocando «Enviar»". */
    val step: String?,
    /** Other conversations running at the same time. */
    val others: Int,
    val outcome: Outcome?,
    /** Voice messages waiting for the current run to finish. */
    val queued: List<String>,
)

internal sealed interface Outcome {
    data object Done : Outcome
    data object Stopped : Outcome
    data class Failed(val message: String) : Outcome
}

/**
 * Floating bubble over other apps. It appears when the agent starts working and stays afterwards: tapping it
 * dictates a voice message for the same conversation. With AppSettings.overlayMessages, a callout beside it shows the
 * agent's messages (each one whole, never while it is being written), its steps and its questions. Without it, tapping
 * the bubble while the agent waits for an answer opens the conversation in the app. The bubble has a fixed size and its own window; the callout lives in another window placed
 * next to it (towards the screen centre), so a long text never resizes or moves the bubble. Drag it anywhere:
 * on release it docks to the nearest side edge and remembers the spot. While dragging, two drop targets appear:
 * ✕ hides the bubble until the next run and ⓘ toggles the callout.
 *
 * Hosted by the accessibility service (no extra permission) or, without it, as an app overlay
 * ("Mostrar sobre otras apps"). Hidden while Agentr itself is on screen. Main thread only.
 */
@SuppressLint("StaticFieldLeak")
object AgentOverlay {
    const val WINDOW_TITLE_PREFIX = "Agentr overlay"
    internal const val BUBBLE_DP = 56
    internal const val WINDOW_PADDING_DP = 8
    private const val EDGE_MARGIN_DP = 4
    private const val DISMISS_RADIUS_DP = 72
    internal const val TARGET_DP = 64
    internal const val TARGET_GAP_DP = 56
    private const val TARGET_BOTTOM_DP = 40
    private const val REST_Y_FRACTION = 0.32f
    private const val TOUCH_SLOP_DP = 8
    private const val HOST_SETTLE_MS = 300L
    private const val RETRY_MS = 1_000L
    private const val MAX_ATTACH_RETRIES = 5

    private lateinit var graph: AppGraph
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val hostChanges = MutableStateFlow(0)

    internal val ui = mutableStateOf<BubbleUi?>(null)
    internal val dockRight = mutableStateOf(true)
    internal val dragging = mutableStateOf(false)
    internal val overDismiss = mutableStateOf(false)
    internal val overInfo = mutableStateOf(false)
    /** Mirrors AppSettings.overlayMessages. */
    internal val showMessages = mutableStateOf(false)
    /** Bumped to show the callout again (run finished, re-shown after a drag…). */
    internal val calloutRequest = mutableIntStateOf(0)

    private var conversationId: String? = null
    private var dismissed = false
    private var running = emptySet<String>()
    private var outcome: Outcome? = null
    private var message: BubbleMessage? = null
    private var step: String? = null

    private class Host(val context: Context, val type: Int) {
        val windowManager: WindowManager = context.getSystemService(WindowManager::class.java)
        fun sameAs(other: Host?) = other != null && other.context === context && other.type == type
    }

    private var host: Host? = null
    private var owner: OverlayLifecycleOwner? = null
    private var bubble: View? = null
    private var callout: View? = null
    private var target: View? = null
    private val bubbleParams = layoutParams("bubble")
    private val calloutParams = layoutParams("callout").apply {
        // It grows towards the screen centre, which moves its corner: without this the system slides it there.
        if (android.os.Build.VERSION.SDK_INT >= 34) setCanPlayMoveAnimation(false)
    }
    private var snapBack: android.animation.ValueAnimator? = null
    private val targetParams = layoutParams("dismiss").apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
    }
    private var captureDepth = 0
    private var passThroughDepth = 0

    private var touchLocalX = 0f
    private var touchLocalY = 0f
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var moved = false

    val isShowing: Boolean get() = bubble != null

    private data class Inputs(
        val runs: Map<String, LiveRun>,
        val queued: Map<String, List<String>>,
        val enabled: Boolean,
        val appInForeground: Boolean,
    )

    fun start(graph: AppGraph) {
        this.graph = graph
        dockRight.value = prefs().getBoolean(KEY_RIGHT, true)
        scope.launch {
            graph.settings.settings.map { it.overlayMessages }.distinctUntilChanged().collect { showMessages.value = it }
        }
        scope.launch {
            combine(
                graph.agent.runs,
                graph.agent.queued,
                graph.settings.settings.map { it.overlayEnabled }.distinctUntilChanged(),
                AppVisibility.foreground,
                hostChanges,
            ) { runs, queued, enabled, fg, _ -> Inputs(runs, queued, enabled, fg) }
                .collect(::update)
        }
    }

    /** The accessibility service connected or disconnected: re-host the bubble once it has settled. */
    fun onHostChanged() {
        scope.launch {
            delay(HOST_SETTLE_MS)
            hostChanges.update { it + 1 }
        }
    }

    private fun update(s: Inputs) {
        val started = s.runs.keys - running
        val ended = running - s.runs.keys
        running = s.runs.keys
        if (started.isNotEmpty()) {
            conversationId = started.maxBy { s.runs.getValue(it).startedAt }
            dismissed = false
            outcome = null
        }
        val id = conversationId
        if (id != null && id in ended) {
            outcome = outcomeOf(id)
            calloutRequest.intValue++
        }
        val run = id?.let { s.runs[it] }
        if (run != null) outcome = null
        val latest = id?.let(::latestMessage)
        if (latest?.id != message?.id || run == null) step = null
        message = latest
        if (run != null && (run.phase == RunPhase.TOOL || run.phase == RunPhase.COMPACTING)) step = run.status
        val visible = s.enabled && !dismissed && id != null && !s.appInForeground
        if (!visible) {
            detach()
            return
        }
        if (!attach()) {
            detach()
            scheduleRetry()
            return
        }
        attachFailures = 0
        ui.value = BubbleUi(
            id!!, run?.copy(draftText = "", draftReasoning = ""), message, step,
            s.runs.size - if (run != null) 1 else 0, outcome, s.queued[id].orEmpty(),
        )
    }

    /** Prepared once per message: this runs with every piece of text that is streamed. */
    private fun latestMessage(id: String): BubbleMessage? {
        val m = BubbleMessage.latest(graph.conversations.get(id)?.messages.orEmpty()) ?: return null
        message?.takeIf { it.id == m.id }?.let { return it }
        val text = SafePolicy.renderSlots(m.text, marked = true, escapeMarkdown = false) { graph.safety.boxes.content(id, it) }
        return BubbleMessage(m.id, text.stripMarkdown().take(BubbleMessage.MAX_CHARS))
    }

    private fun outcomeOf(id: String): Outcome {
        val last = graph.conversations.get(id)?.messages?.lastOrNull { it.role == Role.ASSISTANT }
        val error = last?.error
        return when {
            error == null -> Outcome.Done
            error == "Detenido" -> Outcome.Stopped
            else -> Outcome.Failed(error)
        }
    }

    // ---- Windows -------------------------------------------------------------------------------

    /** Window hosts in order of preference: the accessibility service, then a plain app overlay. */
    private fun hosts(): List<Host> = buildList {
        AgentAccessibilityService.instance?.let { add(Host(it, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)) }
        if (Settings.canDrawOverlays(graph.app)) add(Host(graph.app, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY))
    }

    private fun attach(): Boolean {
        val candidates = hosts()
        if (bubble != null && candidates.firstOrNull()?.sameAs(host) == true) return true
        detach()
        return candidates.any(::attachTo)
    }

    private fun attachTo(desired: Host): Boolean {
        val lifecycle = OverlayLifecycleOwner().also { it.resume() }
        val view = composeView(desired, lifecycle) { BubbleWindow() }
        val calloutView = composeView(desired, lifecycle) { CalloutWindow() }
        for (p in listOf(bubbleParams, calloutParams)) {
            p.type = desired.type
            // The window manager stamps its host's token into the params; a reconnected service has a new one.
            p.token = null
            if (passThroughDepth > 0) p.flags = p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        placeAtRest(desired)
        return try {
            // The callout goes first so the bubble is drawn above it where they meet.
            desired.windowManager.addView(calloutView, calloutParams)
            try {
                desired.windowManager.addView(view, bubbleParams)
            } catch (e: Exception) {
                runCatching { desired.windowManager.removeViewImmediate(calloutView) }
                throw e
            }
            host = desired
            owner = lifecycle
            bubble = view
            callout = calloutView
            val visibility = if (captureDepth > 0) View.INVISIBLE else View.VISIBLE
            view.visibility = visibility
            calloutView.visibility = visibility
            true
        } catch (_: Exception) {
            // e.g. the accessibility service is reconnecting and its window token is stale.
            lifecycle.destroy()
            false
        }
    }

    private var attachFailures = 0

    private fun scheduleRetry() {
        if (attachFailures++ >= MAX_ATTACH_RETRIES || hosts().isEmpty()) return
        scope.launch {
            delay(RETRY_MS)
            hostChanges.update { it + 1 }
        }
    }

    private fun detach() {
        hideTarget()
        snapBack?.cancel()
        snapBack = null
        val h = host
        bubble?.let { v -> runCatching { h?.windowManager?.removeViewImmediate(v) } }
        callout?.let { v -> runCatching { h?.windowManager?.removeViewImmediate(v) } }
        bubble = null
        callout = null
        owner?.destroy()
        owner = null
        host = null
        dragging.value = false
        overDismiss.value = false
        overInfo.value = false
    }

    private fun composeView(host: Host, lifecycle: OverlayLifecycleOwner, content: @androidx.compose.runtime.Composable () -> Unit) =
        ComposeView(ContextThemeWrapper(host.context, R.style.Theme_Agentr)).apply {
            setViewTreeLifecycleOwner(lifecycle)
            setViewTreeSavedStateRegistryOwner(lifecycle)
            setViewTreeViewModelStoreOwner(lifecycle)
            setContent { AgentrTheme { content() } }
        }

    private fun showTarget() {
        val h = host ?: return
        val lifecycle = owner ?: return
        if (target != null) return
        val view = composeView(h, lifecycle) { DropTargets() }
        targetParams.type = h.type
        targetParams.token = null
        targetParams.y = bottomInset(h) + dp(TARGET_BOTTOM_DP) - dp(WINDOW_PADDING_DP)
        runCatching { h.windowManager.addView(view, targetParams) }.onSuccess { target = view }
    }

    private fun hideTarget() {
        target?.let { v -> runCatching { host?.windowManager?.removeViewImmediate(v) } }
        target = null
    }

    // ---- Position & drag -----------------------------------------------------------------------

    /** Width (= height) of the bubble window: the bubble plus its padding. */
    private fun bubbleWindowPx() = dp(AgentOverlay.BUBBLE_DP) + 2 * dp(WINDOW_PADDING_DP)

    /** Resting place of the bubble (saved side and height), in TOP|START coordinates. */
    private fun restX(h: Host, right: Boolean) =
        if (right) h.windowManager.currentWindowMetrics.bounds.width() - dp(EDGE_MARGIN_DP) - bubbleWindowPx() else dp(EDGE_MARGIN_DP)
    private fun restY(h: Host) =
        prefs().getInt(KEY_Y, (h.windowManager.currentWindowMetrics.bounds.height() * REST_Y_FRACTION).roundToInt())
            .coerceIn(minY(h), maxY(h))

    /** Puts the bubble at its resting place and the callout beside it, towards the centre. */
    private fun placeAtRest(h: Host) {
        val right = prefs().getBoolean(KEY_RIGHT, true)
        bubbleParams.gravity = Gravity.TOP or Gravity.START
        bubbleParams.x = restX(h, right)
        bubbleParams.y = restY(h)
        placeCallout(right, bubbleParams.y)
    }

    /** The callout window hangs off the side of the bubble facing the screen centre, top-aligned with it. */
    private fun placeCallout(right: Boolean, y: Int) {
        dockRight.value = right
        calloutParams.gravity = Gravity.TOP or if (right) Gravity.END else Gravity.START
        calloutParams.x = dp(EDGE_MARGIN_DP) + bubbleWindowPx() - dp(WINDOW_PADDING_DP)
        calloutParams.y = y
        callout?.let { v -> runCatching { host?.windowManager?.updateViewLayout(v, calloutParams) } }
    }

    internal fun onTouchDown(rawX: Float, rawY: Float, localX: Float, localY: Float) {
        snapBack?.cancel()
        touchStartX = rawX
        touchStartY = rawY
        touchLocalX = localX
        touchLocalY = localY
        moved = false
    }

    internal fun onTouchMove(rawX: Float, rawY: Float) {
        val h = host ?: return
        val view = bubble ?: return
        if (!moved) {
            if (hypot(rawX - touchStartX, rawY - touchStartY) < dp(TOUCH_SLOP_DP)) return
            moved = true
            dragging.value = true
            showTarget()
        }
        bubbleParams.gravity = Gravity.TOP or Gravity.START
        bubbleParams.x = (rawX - touchLocalX).roundToInt() - dp(WINDOW_PADDING_DP)
        bubbleParams.y = (rawY - touchLocalY).roundToInt() - dp(WINDOW_PADDING_DP)
        runCatching { h.windowManager.updateViewLayout(view, bubbleParams) }
        val dismiss = distanceToTarget(h, rawX, rawY, TargetKind.DISMISS)
        val info = distanceToTarget(h, rawX, rawY, TargetKind.INFO)
        overDismiss.value = dismiss < dp(DISMISS_RADIUS_DP) && dismiss <= info
        overInfo.value = info < dp(DISMISS_RADIUS_DP) && info < dismiss
    }

    /** Returns true when the gesture was a tap. */
    internal fun onTouchUp(rawX: Float, rawY: Float): Boolean {
        if (!moved) return true
        val h = host ?: return false
        val view = bubble ?: return false
        hideTarget()
        if (overDismiss.value) {
            overDismiss.value = false
            dragging.value = false
            dismissed = true
            detach()
            return false
        }
        if (overInfo.value) {
            overInfo.value = false
            val show = !showMessages.value
            showMessages.value = show
            graph.scope.launch { graph.settings.update { it.copy(overlayMessages = show) } }
        }
        // Dock to the nearest side edge where it was dropped, and remember the spot.
        val screen = h.windowManager.currentWindowMetrics.bounds
        val right = bubbleParams.x + bubbleWindowPx() / 2f > screen.width() / 2f
        val fromX = bubbleParams.x
        val fromY = bubbleParams.y
        val toX = restX(h, right)
        val toY = bubbleParams.y.coerceIn(minY(h), maxY(h))
        prefs().edit().putBoolean(KEY_RIGHT, right).putInt(KEY_Y, toY).apply()
        placeCallout(right, toY)
        snapBack?.cancel()
        snapBack = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { a ->
                val f = a.animatedValue as Float
                bubbleParams.x = (fromX + (toX - fromX) * f).roundToInt()
                bubbleParams.y = (fromY + (toY - fromY) * f).roundToInt()
                runCatching { h.windowManager.updateViewLayout(view, bubbleParams) }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) {
                    dragging.value = false
                    calloutRequest.intValue++
                }
            })
            start()
        }
        return false
    }

    private enum class TargetKind { INFO, DISMISS }

    /** The two targets sit side by side, centred: ⓘ on the left, ✕ on the right. */
    private fun distanceToTarget(h: Host, rawX: Float, rawY: Float, kind: TargetKind): Float {
        val screen = h.windowManager.currentWindowMetrics.bounds
        val bubbleCenterX = rawX - touchLocalX + dp(BUBBLE_DP) / 2f
        val bubbleCenterY = rawY - touchLocalY + dp(BUBBLE_DP) / 2f
        val targetCenterY = screen.height() - bottomInset(h) - dp(TARGET_BOTTOM_DP) - dp(TARGET_DP) / 2f
        val offset = (dp(TARGET_DP) + dp(TARGET_GAP_DP)) / 2f
        val targetCenterX = screen.width() / 2f + if (kind == TargetKind.INFO) -offset else offset
        return hypot(bubbleCenterX - targetCenterX, bubbleCenterY - targetCenterY)
    }

    private fun insets(h: Host) = h.windowManager.currentWindowMetrics.windowInsets
        .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())

    private fun bottomInset(h: Host) = insets(h).bottom
    private fun minY(h: Host) = insets(h).top
    private fun maxY(h: Host) =
        h.windowManager.currentWindowMetrics.bounds.height() - insets(h).bottom - dp(BUBBLE_DP) - 2 * dp(WINDOW_PADDING_DP)

    // ---- Actions -------------------------------------------------------------------------------

    /** The agent waits for an answer that is not shown beside the bubble: it is given in the app. */
    internal fun answersInApp(): Boolean = !showMessages.value && ui.value?.run?.let {
        it.pendingApproval != null || it.pendingQuestion != null || it.pendingSecret != null
    } == true

    /** Tap on the bubble: talk hands-free (full-screen assistant) in its conversation, or answer in the app. */
    internal fun onBubbleTap() {
        if (answersInApp()) return openConversation()
        val id = ui.value?.conversationId ?: return
        val context = host?.context ?: graph.app
        runCatching { context.startActivity(AssistantActivity.intent(graph.app, id)) }
    }

    internal fun openConversation() {
        val id = ui.value?.conversationId ?: return
        val context = host?.context ?: graph.app
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("agentr://conversation/$id"))
                    .setPackage(graph.app.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    internal fun stop() {
        ui.value?.conversationId?.let(graph.agent::stop)
    }

    internal fun answerApproval(approved: Boolean) {
        ui.value?.conversationId?.let { graph.agent.respondApproval(it, approved) }
    }

    internal fun answerQuestion(answer: String) {
        ui.value?.conversationId?.let { graph.agent.answerQuestion(it, answer) }
    }

    // ---- Screen capture / injected input -------------------------------------------------------

    /** Hides the bubble for a screen capture; returns true if it was visible (wait a frame before capturing). */
    fun beginCapture(): Boolean {
        val wasVisible = bubble?.visibility == View.VISIBLE
        captureDepth++
        bubble?.visibility = View.INVISIBLE
        callout?.visibility = View.INVISIBLE
        return wasVisible
    }

    fun endCapture() {
        captureDepth = (captureDepth - 1).coerceAtLeast(0)
        if (captureDepth == 0) {
            bubble?.visibility = View.VISIBLE
            callout?.visibility = View.VISIBLE
        }
    }

    /** Lets injected taps/swipes fall through the bubble; returns true if the window flags changed. */
    fun beginPassThrough(): Boolean {
        passThroughDepth++
        return passThroughDepth == 1 && setTouchable(false)
    }

    fun endPassThrough() {
        passThroughDepth = (passThroughDepth - 1).coerceAtLeast(0)
        if (passThroughDepth == 0) setTouchable(true)
    }

    private fun setTouchable(touchable: Boolean): Boolean {
        val view = bubble ?: return false
        for ((v, p) in listOf(view to bubbleParams, callout to calloutParams)) {
            p.flags = if (touchable) {
                p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            } else {
                p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            }
            if (v != null) runCatching { host?.windowManager?.updateViewLayout(v, p) }
        }
        return true
    }

    // ---- Helpers -------------------------------------------------------------------------------

    private fun layoutParams(name: String) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        fitInsetsTypes = 0
        title = "$WINDOW_TITLE_PREFIX $name"
    }

    private fun dp(value: Int): Int = (value * graph.app.resources.displayMetrics.density).roundToInt()

    private fun prefs() = graph.app.getSharedPreferences("agent_overlay", Context.MODE_PRIVATE)
    private const val KEY_RIGHT = "dock_right"
    private const val KEY_Y = "y"
}
