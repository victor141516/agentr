package com.agentr.auth

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.agentr.core.AppJson
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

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
    private val file = File(context.noBackupFilesDir, "credentials.bin")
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

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build()
            )
        }.generateKey()
    }

    private fun read(): Credentials = runCatching {
        val raw = Base64.decode(file.readText(), Base64.NO_WRAP)
        val iv = raw.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv)) }
        AppJson.decodeFromString(Credentials.serializer(), String(cipher.doFinal(raw, 12, raw.size - 12)))
    }.getOrDefault(Credentials())

    private fun write(c: Credentials) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val body = cipher.doFinal(AppJson.encodeToString(Credentials.serializer(), c).toByteArray())
        val tmp = File(file.path + ".tmp")
        tmp.writeText(Base64.encodeToString(cipher.iv + body, Base64.NO_WRAP))
        tmp.renameTo(file)
    }

    private companion object {
        const val ALIAS = "agentr_credentials"
    }
}
