package com.agentr.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File
import java.util.UUID

/** Images owned by the app (attachments, screenshots) live in filesDir/media as JPEG. */
object MediaFiles {
    const val MAX_EDGE = 1600

    fun dir(context: Context) = File(context.filesDir, "media").apply { mkdirs() }

    fun newFile(context: Context, ext: String = "jpg") = File(dir(context), "${UUID.randomUUID()}.$ext")

    /** Decodes [uri], downscales to [MAX_EDGE] and stores it as JPEG. */
    fun importImage(context: Context, uri: Uri): File {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val w = info.size.width
            val h = info.size.height
            val scale = MAX_EDGE.toFloat() / maxOf(w, h)
            if (scale < 1f) decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
        }
        return saveJpeg(context, bitmap).also { bitmap.recycle() }
    }

    fun saveJpeg(context: Context, bitmap: Bitmap, quality: Int = 85): File {
        val file = newFile(context)
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        return file
    }
}

/** Tracks whether any Agentr activity is started (visible) and which chat is on screen. */
object AppVisibility {
    private val started = MutableStateFlow(0)
    private val visibleChat = MutableStateFlow<String?>(null)

    var startedActivities: Int
        get() = started.value
        internal set(value) { started.value = value }

    val isForeground: Boolean get() = started.value > 0

    /** Conversation currently open on screen, if any (set by the chat screen). */
    var visibleConversationId: String?
        get() = visibleChat.value
        set(value) { visibleChat.value = value }

    /** True while any Agentr activity is started. */
    val foreground: Flow<Boolean> = started.map { it > 0 }.distinctUntilChanged()
}
