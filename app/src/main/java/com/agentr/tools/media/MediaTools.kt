package com.agentr.tools.media

import android.Manifest
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.KeyEvent
import com.agentr.device.AgentNotificationListener
import com.agentr.device.DeviceCapabilities
import com.agentr.tools.AgentTool
import com.agentr.tools.ToolCategory
import com.agentr.tools.ToolContext
import com.agentr.tools.ToolImages
import com.agentr.tools.ToolOutput
import com.agentr.tools.ellipsize
import com.agentr.tools.fail
import com.agentr.tools.formatBytes
import com.agentr.tools.formatTime
import com.agentr.tools.has
import com.agentr.tools.int
import com.agentr.tools.io
import com.agentr.tools.ok
import com.agentr.tools.permissionHint
import com.agentr.tools.reqStr
import com.agentr.tools.resolvePath
import com.agentr.tools.schema
import com.agentr.tools.str
import com.agentr.tools.tool
import com.agentr.tools.withNote
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID

fun mediaTools(): List<AgentTool> = listOf(mediaControl, nowPlaying, speak, recentPhotos, viewImage)

private val MEDIA = ToolCategory.MEDIA

// ---- Playback ---------------------------------------------------------------------------------

/** Active media sessions (needs notification access); null when access is off. */
private fun ToolContext.mediaSessions(): List<MediaController>? {
    if (!DeviceCapabilities.isNotificationListenerEnabled(context)) return null
    return context.getSystemService(MediaSessionManager::class.java)
        .getActiveSessions(AgentNotificationListener.componentName(context))
}

private fun stateName(state: Int?) = when (state) {
    PlaybackState.STATE_PLAYING -> "playing"
    PlaybackState.STATE_PAUSED -> "paused"
    PlaybackState.STATE_STOPPED -> "stopped"
    PlaybackState.STATE_BUFFERING, PlaybackState.STATE_CONNECTING -> "buffering"
    PlaybackState.STATE_ERROR -> "error"
    PlaybackState.STATE_NONE, null -> "idle"
    else -> "other"
}

private fun clock(ms: Long): String = "%d:%02d".format(ms / 60_000, ms / 1000 % 60)

private val mediaKeys = mapOf(
    "play" to KeyEvent.KEYCODE_MEDIA_PLAY,
    "pause" to KeyEvent.KEYCODE_MEDIA_PAUSE,
    "play_pause" to KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
    "next" to KeyEvent.KEYCODE_MEDIA_NEXT,
    "previous" to KeyEvent.KEYCODE_MEDIA_PREVIOUS,
    "stop" to KeyEvent.KEYCODE_MEDIA_STOP,
)

private val mediaControl = tool(
    name = "media_control",
    title = "Control multimedia",
    category = MEDIA,
    description = "Control the media that is playing (music, podcasts, videos): play, pause, toggle, next, previous or stop.",
    parameters = schema { string("action", "Playback command", required = true, enum = mediaKeys.keys.toList()) },
    summary = { a -> "Multimedia: ${a.str("action")}" },
) { args ->
    val action = args.reqStr("action")
    val keyCode = mediaKeys[action] ?: fail("Unknown action '$action'.")
    val controller = mediaSessions()?.firstOrNull()
    if (controller != null) {
        val controls = controller.transportControls
        when (action) {
            "play" -> controls.play()
            "pause" -> controls.pause()
            "play_pause" -> if (controller.playbackState?.state == PlaybackState.STATE_PLAYING) controls.pause() else controls.play()
            "next" -> controls.skipToNext()
            "previous" -> controls.skipToPrevious()
            "stop" -> controls.stop()
        }
        return@tool ok("Sent '$action' to ${appLabel(context, controller.packageName)}.")
    }
    val audio = context.getSystemService(AudioManager::class.java)
    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
    audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
    ok("Sent the '$action' media key to the active player.")
}

private fun appLabel(context: Context, pkg: String): String = runCatching {
    @Suppress("DEPRECATION")
    context.packageManager.getApplicationLabel(context.packageManager.getApplicationInfo(pkg, 0)).toString()
}.getOrDefault(pkg)

private val nowPlaying = tool(
    name = "now_playing",
    title = "Qué suena",
    category = MEDIA,
    description = "Get what is playing in each active media session: app, title, artist, album, position and state.",
    summary = { "Consultar qué se está reproduciendo" },
) {
    val sessions = mediaSessions() ?: fail("Reading media sessions needs notification access. Ask the user to enable it in Agentr › Ajustes › Permisos (Acceso a notificaciones).")
    if (sessions.isEmpty()) return@tool ok("Nothing is playing (no active media sessions).")
    ok(sessions.joinToString("\n") { c ->
        val meta = c.metadata
        val state = c.playbackState
        buildString {
            append("${appLabel(context, c.packageName)} (${c.packageName}): ${stateName(state?.state)}")
            meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.let { append(" — $it") }
            meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.let { append(" by $it") }
            meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.let { append(" [$it]") }
            val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0
            if (state != null && state.position >= 0 && duration > 0) append(" (${clock(state.position)}/${clock(duration)})")
        }
    })
}

// ---- Text to speech ---------------------------------------------------------------------------

private val speak = tool(
    name = "speak",
    title = "Hablar",
    category = MEDIA,
    description = "Say a text out loud with the phone's text-to-speech voice and wait until it finishes. Use it when the user asks you to speak or read something aloud.",
    parameters = schema {
        string("text", "Text to say", required = true)
        string("language", "BCP-47 language tag, e.g. es-ES or en-US (default: device language)")
    },
    summary = { a -> "Decir en voz alta: ${a.str("text").orEmpty().ellipsize(60)}" },
) { args ->
    val text = args.reqStr("text").take(TextToSpeech.getMaxSpeechInputLength())
    val language = args.str("language")?.takeIf { it.isNotBlank() }?.let(Locale::forLanguageTag)
    withContext(Dispatchers.Main) {
        val initialized = CompletableDeferred<Boolean>()
        val tts = TextToSpeech(context) { status -> initialized.complete(status == TextToSpeech.SUCCESS) }
        try {
            if (withTimeoutOrNull(10_000) { initialized.await() } != true) fail("Text-to-speech is not available on this device.")
            if (language != null && tts.setLanguage(language) < TextToSpeech.LANG_AVAILABLE) {
                fail("The text-to-speech voice does not support '${language.toLanguageTag()}'.")
            }
            val done = CompletableDeferred<Boolean>()
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) = Unit
                override fun onDone(utteranceId: String?) { done.complete(true) }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { done.complete(false) }
                override fun onError(utteranceId: String?, errorCode: Int) { done.complete(false) }
            })
            if (tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), UUID.randomUUID().toString()) != TextToSpeech.SUCCESS) {
                fail("Text-to-speech rejected the text.")
            }
            val finished = withTimeoutOrNull(30_000L + text.length * 150L) { done.await() }
            when (finished) {
                true -> ok("Finished speaking.")
                false -> fail("Text-to-speech failed while speaking.")
                null -> ok("Speech is still running after the timeout; stopped it.")
            }
        } finally {
            tts.stop()
            tts.shutdown()
        }
    }
}

// ---- Photos -----------------------------------------------------------------------------------

private val recentPhotos = tool(
    name = "recent_photos",
    title = "Fotos recientes",
    category = MEDIA,
    description = "List the most recent photos and screenshots in the gallery (newest first) with their file paths, dates, sizes and dimensions. Use view_image with a path to look at one.",
    parameters = schema {
        integer("limit", "Maximum photos (default 10, max 100)")
        string("album", "Only this album/folder name, e.g. Camera or Screenshots")
    },
    summary = { "Ver fotos recientes" },
) { args ->
    if (!has(Manifest.permission.READ_MEDIA_IMAGES) && !has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)) {
        fail(permissionHint("The Photos and videos permission (READ_MEDIA_IMAGES)"))
    }
    val limit = (args.int("limit") ?: 10).coerceIn(1, 100)
    val album = args.str("album")?.takeIf { it.isNotBlank() }
    io {
        val query = Bundle().apply {
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.Images.Media.DATE_ADDED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            if (album != null) {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, "${MediaStore.Images.Media.BUCKET_DISPLAY_NAME} LIKE ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf(album))
            }
        }
        @Suppress("DEPRECATION")
        val projection = arrayOf(
            MediaStore.Images.Media._ID, MediaStore.Images.Media.DATA, MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.WIDTH, MediaStore.Images.Media.HEIGHT, MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        )
        val lines = mutableListOf<String>()
        context.contentResolver.query(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, projection, query, null)?.use { c ->
            while (c.moveToNext()) {
                val path = c.getString(1) ?: ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)).toString()
                val taken = c.getLong(3).takeIf { it > 0 } ?: (c.getLong(4) * 1000)
                lines += "$path — ${formatTime(taken)}, ${formatBytes(c.getLong(5))}, ${c.getInt(6)}x${c.getInt(7)}, album ${c.getString(8).orEmpty()}"
            }
        }
        ok(if (lines.isEmpty()) "No photos found${album?.let { " in album '$it'" }.orEmpty()}." else lines.joinToString("\n"))
    }
}

private val viewImage = tool(
    name = "view_image",
    title = "Ver imagen",
    category = MEDIA,
    description = "Look at an image file (photo, screenshot, downloaded picture): it is attached to your next input so you can see it. Accepts a file path or a content:// URI.",
    parameters = schema { string("path", "Absolute file path, path relative to /storage/emulated/0, or content:// URI", required = true) },
    summary = { a -> "Ver imagen ${a.str("path")}" },
) { args ->
    if (!settings.visionEnabled) fail("Vision is disabled in Agentr's settings, so images cannot be shown to the model.")
    val path = args.reqStr("path")
    if (path.startsWith("content://")) {
        val image = ToolImages.prepare(context, Uri.parse(path))
        return@tool ToolOutput("Image $path (${image.originalWidth}x${image.originalHeight}).", images = listOf(image.file))
    }
    val (file, note) = resolvePath(path)
    if (!file.isFile) fail("'${file.path}' is not a file." + (note?.let { " $it" }.orEmpty()))
    val image = ToolImages.prepare(context, file)
    ToolOutput("Image ${file.path} (${image.originalWidth}x${image.originalHeight}, ${formatBytes(file.length())}).", images = listOf(image.file))
        .withNote(note)
}
