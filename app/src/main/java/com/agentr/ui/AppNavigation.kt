package com.agentr.ui

import android.net.Uri
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.agentr.graph
import com.agentr.ui.chat.ChatDraft
import com.agentr.ui.chat.ChatDrafts
import com.agentr.ui.chat.ChatScreen
import com.agentr.ui.home.HomeScreen
import com.agentr.ui.onboarding.OnboardingScreen
import com.agentr.ui.settings.settingsGraph
import kotlinx.coroutines.flow.Flow

/** Requests coming from outside the UI (intents, deep links, tiles). */
sealed interface LaunchRequest {
    data class OpenConversation(val id: String) : LaunchRequest

    /** New chat, optionally prefilled (not sent) with [text] and [images]; [voice] starts dictation right away. */
    data class NewConversation(
        val text: String = "",
        val images: List<Uri> = emptyList(),
        val voice: Boolean = false,
    ) : LaunchRequest
}

object Routes {
    const val ONBOARDING = "onboarding"
    const val HOME = "home"
    const val CHAT = "chat/{id}?voice={voice}"
    fun chat(id: String, voice: Boolean = false) = if (voice) "chat/$id?voice=true" else "chat/$id"
}

private val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
private val EmphasizedDecelerate = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f)
private val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

// Material shared-axis X: a short horizontal slide with a staggered fade.
private fun AnimatedContentTransitionScope<NavBackStackEntry>.sharedAxisEnter(forward: Boolean): EnterTransition =
    slideInHorizontally(tween(400, easing = Emphasized)) { w -> (if (forward) w else -w) / 8 } +
        fadeIn(tween(250, delayMillis = 100, easing = EmphasizedDecelerate))

private fun AnimatedContentTransitionScope<NavBackStackEntry>.sharedAxisExit(forward: Boolean): ExitTransition =
    slideOutHorizontally(tween(400, easing = Emphasized)) { w -> (if (forward) -w else w) / 8 } +
        fadeOut(tween(100, easing = EmphasizedAccelerate))

@Composable
fun AppNavigation(launches: Flow<LaunchRequest>) {
    val graph = LocalContext.current.graph
    val settings by graph.settings.settings.collectAsStateWithLifecycle()
    val nav = rememberNavController()
    val start = remember { if (graph.settings.current.onboardingDone) Routes.HOME else Routes.ONBOARDING }

    fun newConversation(request: LaunchRequest.NewConversation) {
        val conversation = graph.conversations.create()
        if (request.text.isNotEmpty() || request.images.isNotEmpty()) {
            ChatDrafts.put(conversation.id, ChatDraft(request.text, request.images))
        }
        nav.openChat(conversation.id, request.voice)
    }

    // Onboarding gate: whenever onboarding is not done, it owns the whole back stack.
    LaunchedEffect(settings.onboardingDone) {
        if (!settings.onboardingDone && nav.currentDestination?.route != Routes.ONBOARDING) {
            nav.navigate(Routes.ONBOARDING) {
                popUpTo(nav.graph.id) { inclusive = true }
            }
        }
    }

    // External requests are handled only once the user is past onboarding; until then they stay queued.
    LaunchedEffect(settings.onboardingDone) {
        if (!settings.onboardingDone) return@LaunchedEffect
        launches.collect { request ->
            when (request) {
                is LaunchRequest.OpenConversation ->
                    if (graph.conversations.get(request.id) != null) nav.openChat(request.id, voice = false)
                is LaunchRequest.NewConversation -> newConversation(request)
            }
        }
    }

    NavHost(
        navController = nav,
        startDestination = start,
        modifier = Modifier.background(MaterialTheme.colorScheme.surface),
        enterTransition = { sharedAxisEnter(forward = true) },
        exitTransition = { sharedAxisExit(forward = true) },
        popEnterTransition = { sharedAxisEnter(forward = false) },
        popExitTransition = { sharedAxisExit(forward = false) },
    ) {
        composable(Routes.ONBOARDING) {
            OnboardingScreen(onDone = {
                nav.navigate(Routes.HOME) {
                    popUpTo(Routes.ONBOARDING) { inclusive = true }
                }
            })
        }
        composable(Routes.HOME) {
            HomeScreen(
                onOpenConversation = { nav.openChat(it, voice = false) },
                onNewConversation = { draft -> newConversation(LaunchRequest.NewConversation(text = draft)) },
                onNavigate = { nav.navigate(it) },
            )
        }
        composable(
            route = Routes.CHAT,
            arguments = listOf(
                navArgument("id") { type = NavType.StringType },
                navArgument("voice") { type = NavType.BoolType; defaultValue = false },
            ),
        ) { entry ->
            val args = entry.arguments
            ChatScreen(
                conversationId = args?.getString("id").orEmpty(),
                startVoice = args?.getBoolean("voice") ?: false,
                onBack = { if (!nav.popBackStack(Routes.HOME, inclusive = false)) nav.navigate(Routes.HOME) },
                onNavigate = { nav.navigate(it) },
                onOpenConversation = { nav.openChat(it, voice = false) },
            )
        }
        settingsGraph(nav)
    }
}

/** Opens a chat on top of home, replacing any chat already open. */
private fun NavHostController.openChat(id: String, voice: Boolean) {
    navigate(Routes.chat(id, voice)) {
        popUpTo(Routes.HOME)
        launchSingleTop = true
    }
}
