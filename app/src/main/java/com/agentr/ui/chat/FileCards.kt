package com.agentr.ui.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Archive
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.agentr.tools.formatBytes
import java.io.File
import java.util.Locale

internal fun mimeFor(file: File): String {
    val ext = file.extension.lowercase(Locale.ROOT)
    return when (ext) {
        "apk" -> "application/vnd.android.package-archive"
        "md", "kt", "kts", "java", "py", "sh", "log", "json", "yaml", "yml", "toml", "gradle", "csv" -> "text/plain"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    }
}

private fun iconFor(mime: String, file: File): ImageVector = when {
    mime.startsWith("image/") -> Icons.Outlined.Image
    mime.startsWith("video/") -> Icons.Outlined.VideoFile
    mime.startsWith("audio/") -> Icons.Outlined.AudioFile
    mime == "application/pdf" -> Icons.Outlined.PictureAsPdf
    mime == "application/vnd.android.package-archive" -> Icons.Outlined.Android
    file.extension.lowercase(Locale.ROOT) in setOf("zip", "tar", "gz", "tgz", "7z", "rar", "xz") -> Icons.Outlined.Archive
    mime.startsWith("text/") -> Icons.Outlined.Description
    else -> Icons.Outlined.InsertDriveFile
}

private fun uriFor(context: Context, file: File) = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

private fun openFile(context: Context, file: File) {
    val uri = uriFor(context, file)
    val view = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mimeFor(file))
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        context.startActivity(view)
    } catch (e: ActivityNotFoundException) {
        Toast.makeText(context, "Ninguna app puede abrir este archivo", Toast.LENGTH_SHORT).show()
    }
}

internal fun shareFile(context: Context, file: File) {
    val uri = uriFor(context, file)
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mimeFor(file)
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri(file.name, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(send, "Compartir ${file.name}").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}

/** Cards for files delivered by the agent: tap opens with the right app, long press or the button shares. */
@Composable
fun FileCards(paths: List<String>, onOpenImage: (String) -> Unit = {}, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        paths.forEach { path ->
            val file = remember(path) { File(path) }
            val mime = remember(path) { mimeFor(file) }
            val exists = remember(path) { file.isFile }
            // Media is shown inline; everything else (and missing files) keeps the plain card.
            when {
                !exists -> FileCard(path)
                mime.startsWith("image/") -> ImageCard(file, onOpenImage)
                mime.startsWith("video/") -> VideoCard(file)
                mime.startsWith("audio/") -> AudioCard(file)
                else -> FileCard(path)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileCard(path: String) {
    val context = LocalContext.current
    val file = remember(path) { File(path) }
    val exists = remember(path) { file.isFile }
    val mime = remember(path) { mimeFor(file) }
    // Markdown and plain text open in Agentr's own viewer/editor; everything else with the system's apps.
    val markdown = remember(path) { com.agentr.ui.components.isTextFile(file) }
    var viewing by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(false) }
    if (viewing) com.agentr.ui.components.MarkdownFileViewer(file) { viewing = false }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().combinedClickable(
            enabled = exists,
            onClickLabel = "Abrir",
            onLongClickLabel = "Compartir",
            onLongClick = { shareFile(context, file) },
            onClick = { if (markdown) viewing = true else openFile(context, file) },
        ),
    ) {
        Row(Modifier.padding(start = 14.dp, top = 10.dp, bottom = 10.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(iconFor(mime, file), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(file.name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    if (exists) "${formatBytes(file.length())} · Toca para abrir" else "Archivo no disponible",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (exists) {
                IconButton(onClick = { shareFile(context, file) }) {
                    Icon(Icons.Rounded.IosShare, contentDescription = "Compartir ${file.name}")
                }
            }
        }
    }
}
