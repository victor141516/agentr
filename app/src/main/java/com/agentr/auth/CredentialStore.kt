package com.agentr.auth

import android.content.Context
import com.agentr.core.AppJson
import com.agentr.core.store.KeystoreFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.io.File

@Serializable
data class OAuthTokens(
    val accessToken: String,
    val refreshToken: String? = null,
    /** Epoch millis; 0 when unknown (long-lived setup tokens). */
    val expiresAt: Long = 0,
    val idToken: String? = null,
    val accountId: String? = null,
    val email: String? = null,
    val plan: String? = null,
)

@Serializable
data class Credentials(
    val codex: OAuthTokens? = null,
    val claude: OAuthTokens? = null,
    /** Google account (Gemini CLI login); [OAuthTokens.accountId] holds the Code Assist project id, [OAuthTokens.plan] the tier. */
    val google: OAuthTokens? = null,
    val openAiApiKey: String? = null,
    val anthropicApiKey: String? = null,
    val geminiApiKey: String? = null,
    /** The phone's lock PIN/password, so the agent can unlock the screen by itself (opt-in, see ScreenGuard). */
    val screenPin: String? = null,
)

/** Credentials encrypted at rest with an Android Keystore AES-GCM key. */
class CredentialStore(context: Context) {
    private val file = KeystoreFile(File(context.noBackupFilesDir, "credentials.bin"), ALIAS)
    private val state = MutableStateFlow(read())
    val credentials: StateFlow<Credentials> = state.asStateFlow()
    val current: Credentials get() = state.value

    @Synchronized
    fun update(transform: (Credentials) -> Credentials): Credentials {
        val next = transform(state.value)
        state.value = next
        write(next)
        return next
    }

    private fun read(): Credentials =
        file.read()?.let { runCatching { AppJson.decodeFromString(Credentials.serializer(), it) }.getOrNull() } ?: Credentials()

    private fun write(c: Credentials) = file.write(AppJson.encodeToString(Credentials.serializer(), c))

    private companion object {
        const val ALIAS = "agentr_credentials"
    }
}
