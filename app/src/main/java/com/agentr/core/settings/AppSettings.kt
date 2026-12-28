package com.agentr.core.settings

import kotlinx.serialization.Serializable

@Serializable
enum class Provider { OPENAI, ANTHROPIC, GOOGLE }

@Serializable
enum class AuthMethod(val provider: Provider, val label: String, val subscription: Boolean) {
    CODEX_OAUTH(Provider.OPENAI, "Cuenta de ChatGPT (Codex)", true),
    OPENAI_API_KEY(Provider.OPENAI, "Clave de API de OpenAI", false),
    CLAUDE_OAUTH(Provider.ANTHROPIC, "Cuenta de Claude (Claude Code)", true),
    ANTHROPIC_API_KEY(Provider.ANTHROPIC, "Clave de API de Anthropic", false),
    GOOGLE_OAUTH(Provider.GOOGLE, "Cuenta de Google (Gemini · Google One)", true),
    GEMINI_API_KEY(Provider.GOOGLE, "Clave de API de Gemini", false),
}

@Serializable
enum class ReasoningLevel(val label: String) {
    OFF("Desactivado"),
    MINIMAL("Mínimo"),
    LOW("Bajo"),
    MEDIUM("Medio"),
    HIGH("Alto"),
    XHIGH("Máximo"),
}

@Serializable
enum class ThemeMode { SYSTEM, LIGHT, DARK }

/** Which mechanism screen tools prefer for reading and driving the UI. */
@Serializable
enum class ControlMode(val label: String) {
    AUTO("Automático"),
    ACCESSIBILITY("Accesibilidad"),
    SHIZUKU("Shizuku / ADB"),
}

/** How the saved PIN is typed on the lock screen (ScreenGuard). */
@Serializable
enum class UnlockMethod(val label: String, val description: String) {
    STANDARD("Standard Android", "Quita el bloqueo con dismiss-keyguard y escribe el PIN de una vez, con Intro."),
    COLOROS_SLIDE("ColorOS 17 Compatible (slide)", "Desliza hacia arriba para sacar el teclado y pulsa los dígitos uno a uno. Para OnePlus/OPPO, donde dismiss-keyguard no muestra el PIN."),
}

/** Who reads aloud: the Android engine, or Claude's voice with the Claude account. */
@Serializable
enum class TtsProvider(val label: String) {
    ANDROID("Android"),
    CLAUDE("Claude"),
}

/** Who turns dictated speech into text. The cloud engines reuse the signed-in subscription. */
@Serializable
enum class VoiceEngine(val label: String) {
    SYSTEM("Android"),
    CLAUDE("Claude"),
    CODEX("ChatGPT (Codex)"),
    GEMINI("Gemini (Google)"),
}

@Serializable
data class AppSettings(
    val authMethod: AuthMethod? = null,
    /** Model id per auth method; the effective one is [modelFor]. */
    val models: Map<AuthMethod, String> = emptyMap(),
    val reasoning: ReasoningLevel = ReasoningLevel.MEDIUM,
    /** Tool names the user switched off. */
    val disabledTools: Set<String> = emptySet(),
    /** Ask before running tools marked sensitive (calls, SMS, deletes, shell…). */
    val confirmSensitive: Boolean = true,
    /** Sensitive tools the user allowed permanently. */
    val alwaysAllowedTools: Set<String> = emptySet(),
    /** YOLO mode: never ask for approval, whatever the tool (overrides [confirmSensitive] and the prompt's "ask first" rules). */
    val yoloMode: Boolean = false,
    /** Maximum model round-trips per user message. */
    val maxSteps: Int = 50,
    val maxOutputTokens: Int = 16000,
    /** Compact the context automatically when it grows past [compactThresholdPercent] of the model's window. */
    val autoCompact: Boolean = true,
    val compactThresholdPercent: Int = 75,
    val customInstructions: String = "",
    val userName: String = "",
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val pureBlack: Boolean = false,
    val showReasoning: Boolean = true,
    val expandToolCalls: Boolean = false,
    /** Attach screenshots to the model (vision). When off, screen tools return text only. */
    val visionEnabled: Boolean = true,
    /** Draw numbered element boxes on screenshots (set-of-marks). */
    val annotateScreenshots: Boolean = true,
    val controlMode: ControlMode = ControlMode.AUTO,
    /** Floating bubble over other apps while the agent works. */
    val overlayEnabled: Boolean = true,
    /** The bubble shows the agent's messages, steps and questions beside it; otherwise tapping it opens the app to answer. */
    val overlayMessages: Boolean = false,
    val haptics: Boolean = true,
    val autoTitle: Boolean = true,
    val memoryEnabled: Boolean = true,
    /** Speech-to-text used for dictation (chat microphone and the floating bubble). */
    val voiceEngine: VoiceEngine = VoiceEngine.SYSTEM,
    /**
     * Microphone chosen for dictation and the conversation mode, as "type|name" (AudioDeviceInfo type and product
     * name, stable across reconnections). Empty = the phone's own. When it is not connected the phone's is used.
     */
    val microphone: String = "",
    /**
     * Safe mode (docs/safe-mode.md): the agent with the tools never reads untrusted content (web, messages, other
     * people's files, the screen); a tool-less quarantined model reads it; outputs are checked in code and confirmed.
     */
    val safeMode: Boolean = false,
    /** 0 actions only, 1 + yes/no questions, 2 boxes + quarantine (default), 3 open with confirmations. */
    /** Safe mode: the agent proposes a plan (outputs and destinations) that the user approves before it acts. */
    val safeModePlan: Boolean = false,
    /** Safe mode: destinations that never ask (phone numbers, e-mail addresses, domains, packages). */
    val safeTrustedDestinations: List<String> = emptyList(),
    /** Safe mode: sources treated as internal (path prefixes, domains): their content reaches the agent directly. */
    val safeTrustedSources: List<String> = emptyList(),
    /** Safe mode: quarantined model; empty = the conversation's model. */
    val safeQuarantineModel: String = "",
    /** How ScreenGuard types the saved PIN on the lock screen. */
    val unlockMethod: UnlockMethod = UnlockMethod.STANDARD,
    /** Read-aloud voice name from the system TTS engine (empty = the engine's default Spanish voice). */
    val ttsVoice: String = "",
    /** Who reads aloud: the Android engine or Claude's voice (needs the Claude account; Android is the fallback). */
    val ttsProvider: TtsProvider = TtsProvider.ANDROID,
    /** Claude voice: airy, buttery, glassy, mellow or rounded. */
    val claudeVoice: String = "buttery",
    /** Language Claude's voice reads in ("es"); empty = the service guesses it from each text, and gets short ones wrong. */
    val claudeVoiceLanguage: String = "es",
    /** Speech rate in percent (100 = normal). */
    val ttsRatePercent: Int = 100,
    /** Quiet background music for as long as the conversation mode is on. */
    val ambientMusic: Boolean = false,
    /** Its volume, 5-100 (100 is still under the agent's voice). */
    val ambientMusicPercent: Int = 30,
    /** Read every new answer aloud when the agent finishes (only while the chat is on screen). */
    val ttsAutoRead: Boolean = false,
    /** Interface style: the classic Material look (default) or Liquid Glass (Android 13+). */
    val uiStyle: UiStyle = UiStyle.CLASSIC,
    /** Parameters of the Liquid Glass style. */
    val glass: GlassSettings = GlassSettings(),
    /** Base URL overrides (empty = official endpoint). Used for proxies and the mock server. */
    val openaiBaseUrl: String = "",
    val anthropicBaseUrl: String = "",
    /** Developer: route every endpoint (APIs + OAuth) to this server, e.g. http://10.0.2.2:8787 */
    val mockServerUrl: String = "",
    val onboardingDone: Boolean = false,
    val sendWithEnter: Boolean = false,
) {
    fun modelFor(method: AuthMethod): String = models[method] ?: DefaultModels.default(method)
    val model: String get() = authMethod?.let(::modelFor) ?: ""
    fun isToolEnabled(name: String) = name !in disabledTools
}

object DefaultModels {
    fun default(method: AuthMethod): String = when (method.provider) {
        Provider.OPENAI -> "gpt-5.2"
        Provider.ANTHROPIC -> "claude-sonnet-4-5"
        Provider.GOOGLE -> if (method == AuthMethod.GOOGLE_OAUTH) "gemini-2.5-pro" else "gemini-2.5-flash"
    }
}
