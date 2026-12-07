package com.agentr.llm

import com.agentr.core.settings.AppSettings

/** Resolves every remote endpoint, honoring base URL overrides and the developer mock server. */
class Endpoints(settings: AppSettings) {
    private val mock = settings.mockServerUrl.trim().trimEnd('/').ifBlank { null }

    val openAiApi = mock?.let { "$it/v1" } ?: settings.openaiBaseUrl.trim().trimEnd('/').ifBlank { "https://api.openai.com/v1" }
    val codexApi = mock?.let { "$it/backend-api/codex" } ?: "https://chatgpt.com/backend-api/codex"
    /** ChatGPT's dictation endpoint used by Codex (multipart audio → `{"text": …}`). */
    val codexTranscribe = mock?.let { "$it/backend-api/transcribe" } ?: "https://chatgpt.com/backend-api/transcribe"
    val openAiAuth = mock ?: "https://auth.openai.com"
    val codexDeviceVerification = "$openAiAuth/codex/device"
    val anthropicApi = mock ?: settings.anthropicBaseUrl.trim().trimEnd('/').ifBlank { "https://api.anthropic.com" }
    /** Claude Code's dictation WebSocket (PCM in, live transcript out). */
    val claudeVoiceStream = anthropicApi.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") +
        "/api/ws/speech_to_text/voice_stream"
    val claudeAuthorize = mock?.let { "$it/oauth/authorize" } ?: "https://claude.ai/oauth/authorize"
    val claudeRedirect = mock?.let { "$it/oauth/code/callback" } ?: "https://platform.claude.com/oauth/code/callback"
    val claudeTokenUrls = mock?.let { listOf("$it/v1/oauth/token") }
        ?: listOf("https://platform.claude.com/v1/oauth/token", "https://console.anthropic.com/v1/oauth/token")
}
