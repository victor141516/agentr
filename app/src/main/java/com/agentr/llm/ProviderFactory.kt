package com.agentr.llm

import com.agentr.AppGraph
import com.agentr.core.settings.AuthMethod

class ProviderFactory(private val graph: AppGraph) {

    /**
     * Provider for [method]. [forceRefresh] makes the first request refresh OAuth tokens
     * (used after a 401).
     */
    fun create(method: AuthMethod, forceRefresh: Boolean = false): LlmProvider {
        val inner = direct(method, forceRefresh)
        return object : LlmProvider {
            override val tag = inner.tag
            // The one way out to the AI provider: none of the user's saved secrets goes with it.
            override fun stream(request: LlmRequest) = inner.stream(graph.secrets.hide(request))
        }
    }

    /** The provider itself, for calls other than [LlmProvider.stream]: hide the secrets of the request first (SecretStore.hide). */
    fun direct(method: AuthMethod, forceRefresh: Boolean = false): LlmProvider {
        val ep = Endpoints(graph.settings.current)
        val auth = graph.auth
        var refresh = forceRefresh
        val headers: suspend (LlmRequest) -> Map<String, String> = { r ->
            auth.headers(method, r.sessionId, refresh).also { refresh = false }
        }
        return when (method) {
            AuthMethod.CODEX_OAUTH -> OpenAiProvider(graph.http, "${ep.codexApi}/responses", codex = true, headers, auth::onCodexResponse)
            AuthMethod.OPENAI_API_KEY -> OpenAiProvider(graph.http, "${ep.openAiApi}/responses", codex = false, headers)
            AuthMethod.CLAUDE_OAUTH -> AnthropicProvider(graph.http, ep.anthropicApi, oauth = true, headers, graph.claudeCode)
            AuthMethod.ANTHROPIC_API_KEY -> AnthropicProvider(graph.http, ep.anthropicApi, oauth = false, headers)
            AuthMethod.GOOGLE_OAUTH -> GeminiProvider(
                graph.http, GeminiEndpoint(codeAssist = true, ep.codeAssistApi), headers, project = { auth.googleProjectId() },
            )
            AuthMethod.GEMINI_API_KEY -> GeminiProvider(graph.http, GeminiEndpoint(codeAssist = false, ep.geminiApi), headers)
        }
    }
}
