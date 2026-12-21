package com.agentr

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.IntentCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.agentr.ui.AppNavigation
import com.agentr.ui.LaunchRequest
import com.agentr.ui.theme.AgentrTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class MainActivity : ComponentActivity() {
    private val launches: LaunchViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // A recreated activity (rotation, process restore) must not replay the intent that started it.
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            AgentrTheme {
                AppNavigation(launches.requests)
                com.agentr.update.UpdateHost(graph.updater)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = listOfNotNull(
                    intent.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf { it.isNotBlank() },
                    intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() },
                ).distinct().joinToString("\n")
                val images = if (intent.type?.startsWith("image/") == true) {
                    listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
                        .ifEmpty { clipUris(intent) }
                } else emptyList()
                launches.share(text, images)
            }

            Intent.ACTION_SEND_MULTIPLE -> {
                val images = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    .orEmpty()
                    .ifEmpty { clipUris(intent) }
                launches.share(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty(), images)
            }

            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                if (data.scheme != "agentr") return
                when (data.host) {
                    "new" -> launches.submit(LaunchRequest.NewConversation(voice = data.getQueryParameter("voice") == "1"))
                    "conversation" -> data.pathSegments.firstOrNull()?.let { launches.submit(LaunchRequest.OpenConversation(it)) }
                    // agentr://open (OAuth success page) and unknown links only bring the app to the front.
                    else -> Unit
                }
            }
        }
    }

    private fun clipUris(intent: Intent): List<Uri> {
        val clip = intent.clipData ?: return emptyList()
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
    }
}

/** Queues launch requests across configuration changes until the navigation host consumes them. */
class LaunchViewModel(app: Application) : AndroidViewModel(app) {
    private val channel = Channel<LaunchRequest>(Channel.UNLIMITED)
    val requests: Flow<LaunchRequest> = channel.receiveAsFlow()

    fun submit(request: LaunchRequest) {
        channel.trySend(request)
    }

    /**
     * Shared images arrive with a temporary read grant tied to this activity; they are copied into the cache
     * right away so the draft stays usable until the user sends it.
     */
    fun share(text: String, images: List<Uri>) {
        if (text.isBlank() && images.isEmpty()) return
        viewModelScope.launch {
            val local = withContext(Dispatchers.IO) { images.mapNotNull(::copyToCache) }
            submit(LaunchRequest.NewConversation(text = text.trim(), images = local))
        }
    }

    private fun copyToCache(uri: Uri): Uri? {
        val context = getApplication<Application>()
        val dir = File(context.cacheDir, "shared").apply { mkdirs() }
        val cutoff = System.currentTimeMillis() - STALE_MS
        dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        val ext = context.contentResolver.getType(uri)
            ?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            ?: "jpg"
        val file = File(dir, "${UUID.randomUUID()}.$ext")
        return runCatching {
            context.contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use(input::copyTo) }
            Uri.fromFile(file)
        }.onFailure { file.delete() }.getOrNull()
    }

    private companion object {
        const val STALE_MS = 24L * 60 * 60 * 1000
    }
}
