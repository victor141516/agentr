package com.agentr.auth

import android.os.Build
import com.agentr.AppGraph
import com.agentr.core.AppJson
import com.agentr.core.settings.AuthMethod
import com.agentr.llm.Endpoints
import com.agentr.llm.LlmException
import com.agentr.llm.await
import com.agentr.llm.httpError
import com.agentr.llm.toBody
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.FormBody
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.net.URLEncoder

data class AccountInfo(val email: String?, val plan: String?, val expiresAt: Long)

/** Subscription usage windows reported by the Codex backend (percent used, 0..100). */
data class RateLimits(
    val primaryUsedPercent: Double? = null,
    val primaryWindowMinutes: Int? = null,
    val primaryResetAt: Long? = null,
    val secondaryUsedPercent: Double? = null,
    val secondaryWindowMinutes: Int? = null,
    val secondaryResetAt: Long? = null,
    val updatedAt: Long = System.currentTimeMillis(),
)

data class AuthState(
    val codex: AccountInfo? = null,
    val claude: AccountInfo? = null,
    /** Masked key, e.g. "sk-…a1b2", or null when not set. */
    val openAiKeyHint: String? = null,
    val anthropicKeyHint: String? = null,
    val codexRateLimits: RateLimits? = null,
) {
    fun isConfigured(method: AuthMethod): Boolean = when (method) {
        AuthMethod.CODEX_OAUTH -> codex != null
        AuthMethod.OPENAI_API_KEY -> openAiKeyHint != null
        AuthMethod.CLAUDE_OAUTH -> claude != null
        AuthMethod.ANTHROPIC_API_KEY -> anthropicKeyHint != null
    }
}

/** Codex device-login code: the user opens [verificationUrl] and types [userCode]. */
data class DeviceCode(val userCode: String, val verificationUrl: String, val deviceAuthId: String, val intervalSeconds: Int)

class AuthManager(private val graph: AppGraph) {
    private val store get() = graph.credentials
    private val endpoints get() = Endpoints(graph.settings.current)
    private val rateLimits = MutableStateFlow<RateLimits?>(null)
    private val refreshLock = Mutex()

    val state: StateFlow<AuthState> = combine(store.credentials, rateLimits, ::toState)
        .stateIn(graph.scope, SharingStarted.Eagerly, toState(store.current, null))

    private fun toState(c: Credentials, limits: RateLimits?) = AuthState(
        codex = c.codex?.let { AccountInfo(it.email, it.plan, it.expiresAt) },
        claude = c.claude?.let { AccountInfo(it.email, it.plan, it.expiresAt) },
        openAiKeyHint = c.openAiApiKey?.let(::mask),
        anthropicKeyHint = c.anthropicApiKey?.let(::mask),
        codexRateLimits = limits,
    )

    private fun mask(key: String) = if (key.length <= 10) "••••" else "${key.take(6)}…${key.takeLast(4)}"

    // ---- Codex: browser (PKCE + loopback) -----------------------------------------------------

    private class CodexPending(val verifier: String, val state: String, val redirectUri: String, val server: LoopbackServer?)

    @Volatile private var codexPending: CodexPending? = null

    /** Starts the localhost:1455 callback server and returns the URL to open in a browser/Custom Tab. */
    fun beginCodexBrowserLogin(): String {
        cancelCodexBrowserLogin()
        val server = runBlocking(Dispatchers.IO) { LoopbackServer.open(listOf(1455, 1457)) }
        val verifier = Pkce.randomToken(48)
        val state = Pkce.randomToken()
        val redirect = "http://localhost:${server.port}/auth/callback"
        codexPending = CodexPending(verifier, state, redirect, server)
        val q = linkedMapOf(
            "response_type" to "code",
            "client_id" to CODEX_CLIENT_ID,
            "redirect_uri" to redirect,
            "scope" to CODEX_SCOPES,
            "code_challenge" to Pkce.challenge(verifier),
            "code_challenge_method" to "S256",
            "id_token_add_organizations" to "true",
            "codex_cli_simplified_flow" to "true",
            "state" to state,
            "originator" to CODEX_ORIGINATOR,
        )
        return "${endpoints.openAiAuth}/oauth/authorize?" + q.entries.joinToString("&") { (k, v) -> "$k=${enc(v)}" }
    }

    /** Suspends until the browser redirect reaches the callback server and tokens are stored. */
    suspend fun awaitCodexBrowserLogin(): Result<Unit> = runCatching {
        val pending = codexPending ?: error("No hay ningún inicio de sesión en curso")
        val params = pending.server!!.await()
        completeCodex(pending, params)
    }

    fun cancelCodexBrowserLogin() {
        codexPending?.server?.close()
        codexPending = null
    }

    /** Fallback: the user pastes the full `http://localhost:1455/auth/callback?code=…` URL. */
    suspend fun completeCodexFromRedirect(url: String): Result<Unit> = runCatching {
        val pending = codexPending ?: error("Inicia primero el inicio de sesión con ChatGPT")
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: error("URL no válida")
        completeCodex(pending, parseQuery(uri.rawQuery))
    }

    private suspend fun completeCodex(pending: CodexPending, params: Map<String, String>) {
        params["error"]?.let { error(params["error_description"] ?: it) }
        val code = params["code"] ?: error("La URL no contiene el código de autorización")
        if (params["state"] != pending.state) error("El estado OAuth no coincide; vuelve a intentarlo")
        try {
            // The redirect arrives while the browser is in front; Android may block network for
            // background apps until the user returns, so retry network failures for a while.
            var attempt = 0
            while (true) {
                try {
                    exchangeCodex(code, pending.verifier, pending.redirectUri)
                    break
                } catch (e: LlmException) {
                    if (e.status != null || ++attempt > 30) throw e
                    delay(2000)
                }
            }
        } finally {
            pending.server?.close()
            if (codexPending === pending) codexPending = null
        }
    }

    // ---- Codex: device code -------------------------------------------------------------------

    suspend fun beginCodexDeviceLogin(): Result<DeviceCode> = runCatching {
        val body = buildJsonObject { put("client_id", CODEX_CLIENT_ID) }
        val json = postJson("${endpoints.openAiAuth}/api/accounts/deviceauth/usercode", body, codexUserAgent())
        DeviceCode(
            userCode = json.s("user_code") ?: json.s("usercode") ?: error("Respuesta sin código"),
            verificationUrl = endpoints.codexDeviceVerification,
            deviceAuthId = json.s("device_auth_id") ?: error("Respuesta sin device_auth_id"),
            intervalSeconds = json.s("interval")?.toDoubleOrNull()?.toInt()?.coerceIn(2, 30) ?: 5,
        )
    }

    /** Polls until the user approves the device code (or the coroutine is cancelled). */
    suspend fun awaitCodexDeviceLogin(code: DeviceCode): Result<Unit> = runCatching {
        withTimeout(15 * 60_000L) {
            while (true) {
                delay(code.intervalSeconds * 1000L)
                val req = Request.Builder().url("${endpoints.openAiAuth}/api/accounts/deviceauth/token")
                    .header("User-Agent", codexUserAgent())
                    .post(buildJsonObject { put("device_auth_id", code.deviceAuthId); put("user_code", code.userCode) }.toBody())
                    .build()
                // Network is often blocked while the browser is in front; keep polling.
                val (status, text) = try {
                    graph.http.await(req).use { it.code to it.body.string() }
                } catch (_: LlmException) {
                    continue
                }
                if (status == 403 || status == 404) continue
                if (status !in 200..299) error("Error $status al comprobar el código: ${text.take(200)}")
                val json = AppJson.parseToJsonElement(text).jsonObject
                exchangeCodex(
                    json.s("authorization_code") ?: error("Respuesta sin authorization_code"),
                    json.s("code_verifier") ?: error("Respuesta sin code_verifier"),
                    "${endpoints.openAiAuth}/deviceauth/callback",
                )
                break
            }
        }
    }

    /** Imports the contents of `~/.codex/auth.json`. */
    suspend fun importCodexAuthJson(json: String): Result<Unit> = runCatching {
        val root = AppJson.parseToJsonElement(json.trim()).jsonObject
        val tokens = root["tokens"] as? JsonObject
        val apiKey = root.s("OPENAI_API_KEY")
        if (tokens == null) {
            require(!apiKey.isNullOrBlank()) { "El JSON no contiene 'tokens' ni 'OPENAI_API_KEY'" }
            store.update { it.copy(openAiApiKey = apiKey) }
            onLoggedIn(AuthMethod.OPENAI_API_KEY)
            return@runCatching
        }
        val access = tokens.s("access_token") ?: error("Falta access_token")
        storeCodex(access, tokens.s("refresh_token"), tokens.s("id_token"), null, tokens.s("account_id"))
    }

    private suspend fun exchangeCodex(code: String, verifier: String, redirectUri: String) {
        val form = FormBody.Builder()
            .add("grant_type", "authorization_code")
            .add("code", code)
            .add("redirect_uri", redirectUri)
            .add("client_id", CODEX_CLIENT_ID)
            .add("code_verifier", verifier)
            .build()
        val json = post(Request.Builder().url("${endpoints.openAiAuth}/oauth/token").header("User-Agent", codexUserAgent()).post(form).build())
        storeCodex(
            json.s("access_token") ?: error("Respuesta sin access_token"),
            json.s("refresh_token"), json.s("id_token"), json.s("expires_in")?.toDoubleOrNull()?.toLong(), null,
        )
    }

    private suspend fun storeCodex(access: String, refresh: String?, idToken: String?, expiresIn: Long?, accountId: String?) {
        val id = Jwt.claims(idToken)
        val acc = Jwt.claims(access)
        val authClaims = (id?.get(OPENAI_AUTH_CLAIM) ?: acc?.get(OPENAI_AUTH_CLAIM)) as? JsonObject
        val profile = acc?.get("https://api.openai.com/profile") as? JsonObject
        val previous = store.current.codex
        val tokens = OAuthTokens(
            accessToken = access,
            refreshToken = refresh ?: previous?.refreshToken,
            expiresAt = expiresIn?.let { System.currentTimeMillis() + it * 1000 }
                ?: acc?.l("exp")?.let { it * 1000 } ?: 0,
            idToken = idToken ?: previous?.idToken,
            accountId = accountId ?: authClaims?.s("chatgpt_account_id") ?: id?.s("chatgpt_account_id") ?: previous?.accountId,
            email = id?.s("email") ?: profile?.s("email") ?: previous?.email,
            plan = authClaims?.s("chatgpt_plan_type") ?: previous?.plan,
        )
        store.update { it.copy(codex = tokens) }
        onLoggedIn(AuthMethod.CODEX_OAUTH)
    }

    // ---- Claude ------------------------------------------------------------------------------

    private class ClaudePending(val verifier: String, val state: String)

    @Volatile private var claudePending: ClaudePending? = null

    /** Returns the claude.ai authorize URL; the page then shows a `code#state` string to paste. */
    fun beginClaudeLogin(): String {
        val verifier = Pkce.randomToken(48)
        val state = Pkce.randomToken()
        claudePending = ClaudePending(verifier, state)
        val q = linkedMapOf(
            "code" to "true",
            "client_id" to CLAUDE_CLIENT_ID,
            "response_type" to "code",
            "redirect_uri" to endpoints.claudeRedirect,
            "scope" to CLAUDE_SCOPES,
            "code_challenge" to Pkce.challenge(verifier),
            "code_challenge_method" to "S256",
            "state" to state,
        )
        return endpoints.claudeAuthorize + "?" + q.entries.joinToString("&") { (k, v) -> "$k=${enc(v)}" }
    }

    suspend fun completeClaudeLogin(pasted: String): Result<Unit> = runCatching {
        val pending = claudePending ?: error("Inicia primero el inicio de sesión con Claude")
        val input = pasted.trim()
        val (code, state) = if (input.startsWith("http")) {
            val uri = URI(input)
            val q = parseQuery(uri.rawQuery)
            (q["code"] ?: error("La URL no contiene el código")) to (q["state"] ?: uri.fragment)
        } else {
            input.substringBefore('#') to input.substringAfter('#', "").ifEmpty { null }
        }
        if (state != null && state != pending.state) error("El estado OAuth no coincide; vuelve a empezar el inicio de sesión")
        val body = buildJsonObject {
            put("grant_type", "authorization_code")
            put("code", code)
            put("redirect_uri", endpoints.claudeRedirect)
            put("client_id", CLAUDE_CLIENT_ID)
            put("code_verifier", pending.verifier)
            put("state", pending.state)
        }
        storeClaude(claudeTokenRequest(body))
        claudePending = null
    }

    /** Stores a token from `claude setup-token` (sk-ant-oat…). */
    suspend fun setClaudeToken(token: String): Result<Unit> = runCatching {
        val t = token.trim()
        require(t.isNotEmpty()) { "El token está vacío" }
        require(!t.startsWith("sk-ant-api")) { "Eso es una clave de API: añádela como «Clave de API de Anthropic»" }
        store.update { it.copy(claude = OAuthTokens(accessToken = t, email = null, plan = "Token de Claude Code")) }
        onLoggedIn(AuthMethod.CLAUDE_OAUTH)
    }

    private suspend fun claudeTokenRequest(body: JsonObject): JsonObject {
        var last: Exception? = null
        for (url in endpoints.claudeTokenUrls) {
            val req = Request.Builder().url(url).header("User-Agent", "axios/1.13.4").post(body.toBody()).build()
            try {
                return post(req)
            } catch (e: LlmException) {
                last = e
                if (e.status != 404) throw e
            }
        }
        throw last ?: IllegalStateException("Sin endpoint de token")
    }

    private suspend fun storeClaude(json: JsonObject) {
        val previous = store.current.claude
        val account = json["account"] as? JsonObject
        val org = json["organization"] as? JsonObject
        val tokens = OAuthTokens(
            accessToken = json.s("access_token") ?: error("Respuesta sin access_token"),
            refreshToken = json.s("refresh_token") ?: previous?.refreshToken,
            expiresAt = json.s("expires_in")?.toDoubleOrNull()?.let { System.currentTimeMillis() + (it * 1000).toLong() } ?: 0,
            email = account?.s("email_address") ?: previous?.email,
            plan = org?.s("name") ?: previous?.plan,
        )
        store.update { it.copy(claude = tokens) }
        onLoggedIn(AuthMethod.CLAUDE_OAUTH)
    }

    // ---- API keys / logout ---------------------------------------------------------------------

    suspend fun setApiKey(method: AuthMethod, key: String): Result<Unit> = runCatching {
        val k = key.trim()
        require(k.length >= 8) { "La clave parece incompleta" }
        when (method) {
            AuthMethod.OPENAI_API_KEY -> store.update { it.copy(openAiApiKey = k) }
            AuthMethod.ANTHROPIC_API_KEY -> {
                require(!k.startsWith("sk-ant-oat")) { "Eso es un token OAuth: añádelo en «Cuenta de Claude»" }
                store.update { it.copy(anthropicApiKey = k) }
            }
            else -> error("Este método no usa clave de API")
        }
        onLoggedIn(method)
    }

    suspend fun logout(method: AuthMethod) {
        when (method) {
            AuthMethod.CODEX_OAUTH -> store.update { it.copy(codex = null) }.also { rateLimits.value = null }
            AuthMethod.OPENAI_API_KEY -> store.update { it.copy(openAiApiKey = null) }
            AuthMethod.CLAUDE_OAUTH -> store.update { it.copy(claude = null) }
            AuthMethod.ANTHROPIC_API_KEY -> store.update { it.copy(anthropicApiKey = null) }
        }
        graph.settings.update { s ->
            if (s.authMethod != method) s
            else s.copy(authMethod = AuthMethod.entries.firstOrNull { it != method && isConfigured(it) })
        }
    }

    /** Makes a cheap authenticated request; returns a human readable success message. */
    suspend fun test(method: AuthMethod): Result<String> =
        graph.models.refresh(method).map { "Conexión correcta · ${it.size} modelos disponibles" }

    private fun isConfigured(m: AuthMethod) = toState(store.current, null).isConfigured(m)

    private suspend fun onLoggedIn(method: AuthMethod) {
        graph.settings.update { if (it.authMethod == null || !isConfigured(it.authMethod)) it.copy(authMethod = method) else it }
    }

    // ---- Tokens & headers for API calls -------------------------------------------------------

    /** Headers authenticating a request with [method]; refreshes OAuth tokens when close to expiry. */
    suspend fun headers(method: AuthMethod, sessionId: String? = null, forceRefresh: Boolean = false): Map<String, String> =
        when (method) {
            AuthMethod.OPENAI_API_KEY -> mapOf(
                "Authorization" to "Bearer ${store.current.openAiApiKey ?: throw notConfigured(method)}"
            )
            AuthMethod.ANTHROPIC_API_KEY -> mapOf(
                "x-api-key" to (store.current.anthropicApiKey ?: throw notConfigured(method))
            )
            AuthMethod.CODEX_OAUTH -> {
                val t = validTokens(method, forceRefresh)
                buildMap {
                    put("Authorization", "Bearer ${t.accessToken}")
                    t.accountId?.let { put("ChatGPT-Account-Id", it) }
                    put("originator", CODEX_ORIGINATOR)
                    put("User-Agent", codexUserAgent())
                    put("OpenAI-Beta", "responses=experimental")
                    sessionId?.let { put("session_id", it) }
                }
            }
            AuthMethod.CLAUDE_OAUTH -> {
                val t = validTokens(method, forceRefresh)
                mapOf(
                    "Authorization" to "Bearer ${t.accessToken}",
                    "User-Agent" to "claude-cli/${graph.claudeCode.current} (external, cli)",
                    "x-app" to "cli",
                    "anthropic-dangerous-direct-browser-access" to "true",
                )
            }
        }

    private fun notConfigured(m: AuthMethod) = LlmException("${m.label}: no configurado. Ve a Ajustes › Cuenta.", unauthorized = true)

    private suspend fun validTokens(method: AuthMethod, force: Boolean): OAuthTokens {
        fun read() = if (method == AuthMethod.CODEX_OAUTH) store.current.codex else store.current.claude
        val current = read() ?: throw notConfigured(method)
        if (!force && !current.nearExpiry()) return current
        return refreshLock.withLock {
            val latest = read() ?: throw notConfigured(method)
            // Another caller may have refreshed while we waited.
            if (latest.accessToken != current.accessToken && !latest.nearExpiry()) return@withLock latest
            if (latest.refreshToken == null) {
                if (force) throw LlmException("La sesión caducó; vuelve a iniciar sesión en Ajustes › Cuenta.", unauthorized = true)
                return@withLock latest
            }
            if (method == AuthMethod.CODEX_OAUTH) refreshCodex(latest) else refreshClaude(latest)
            read() ?: throw notConfigured(method)
        }
    }

    private fun OAuthTokens.nearExpiry() = expiresAt > 0 && expiresAt - System.currentTimeMillis() < 5 * 60_000

    private suspend fun refreshCodex(t: OAuthTokens) {
        val form = FormBody.Builder()
            .add("grant_type", "refresh_token")
            .add("refresh_token", t.refreshToken!!)
            .add("client_id", CODEX_CLIENT_ID)
            .add("scope", "openid profile email")
            .build()
        val json = try {
            post(Request.Builder().url("${endpoints.openAiAuth}/oauth/token").header("User-Agent", codexUserAgent()).post(form).build())
        } catch (e: LlmException) {
            throw if (e.status in 400..401) LlmException("La sesión de ChatGPT caducó; vuelve a iniciar sesión. (${e.message})", e.status, unauthorized = true) else e
        }
        storeCodex(
            json.s("access_token") ?: error("Respuesta sin access_token"),
            json.s("refresh_token"), json.s("id_token"), json.s("expires_in")?.toDoubleOrNull()?.toLong(), t.accountId,
        )
    }

    private suspend fun refreshClaude(t: OAuthTokens) {
        val body = buildJsonObject {
            put("grant_type", "refresh_token")
            put("refresh_token", t.refreshToken!!)
            put("client_id", CLAUDE_CLIENT_ID)
        }
        val json = try {
            claudeTokenRequest(body)
        } catch (e: LlmException) {
            throw if (e.status in 400..401) LlmException("La sesión de Claude caducó; vuelve a iniciar sesión. (${e.message})", e.status, unauthorized = true) else e
        }
        storeClaude(json)
    }

    /** Records Codex usage headers from an inference response. */
    fun onCodexResponse(response: Response) {
        val p = response.header("x-codex-primary-used-percent")?.toDoubleOrNull()
        val s = response.header("x-codex-secondary-used-percent")?.toDoubleOrNull()
        if (p == null && s == null) return
        rateLimits.value = RateLimits(
            primaryUsedPercent = p,
            primaryWindowMinutes = response.header("x-codex-primary-window-minutes")?.toIntOrNull(),
            primaryResetAt = response.header("x-codex-primary-reset-at")?.toLongOrNull()?.times(1000),
            secondaryUsedPercent = s,
            secondaryWindowMinutes = response.header("x-codex-secondary-window-minutes")?.toIntOrNull(),
            secondaryResetAt = response.header("x-codex-secondary-reset-at")?.toLongOrNull()?.times(1000),
        )
    }

    // ---- HTTP helpers ---------------------------------------------------------------------------

    private suspend fun post(req: Request): JsonObject {
        val (ok, text, response) = graph.http.await(req).use { Triple(it.isSuccessful, it.body.string(), it) }
        if (!ok) throw httpError(response, text)
        return AppJson.parseToJsonElement(text).jsonObject
    }

    private suspend fun postJson(url: String, body: JsonObject, userAgent: String) =
        post(Request.Builder().url(url).header("User-Agent", userAgent).post(body.toBody()).build())

    private fun enc(v: String) = URLEncoder.encode(v, "UTF-8").replace("+", "%20")

    private fun JsonObject.s(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
    private fun JsonObject.l(key: String) = (this[key] as? JsonPrimitive)?.longOrNull

    companion object {
        const val CODEX_CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        const val CODEX_ORIGINATOR = "codex_cli_rs"
        const val CODEX_VERSION = "0.155.0"
        private const val CODEX_SCOPES = "openid profile email offline_access api.connectors.read api.connectors.invoke"
        private const val OPENAI_AUTH_CLAIM = "https://api.openai.com/auth"
        const val CLAUDE_CLIENT_ID = "9d1c250a-e61b-44d9-88ed-5944d1962f5e"
        private const val CLAUDE_SCOPES = "org:create_api_key user:profile user:inference user:sessions:claude_code user:mcp_servers user:file_upload"

        fun codexUserAgent() = "$CODEX_ORIGINATOR/$CODEX_VERSION (Android ${Build.VERSION.RELEASE}; ${Build.SUPPORTED_ABIS.firstOrNull() ?: "arm64"})"
    }
}
