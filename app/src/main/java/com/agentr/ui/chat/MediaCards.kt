package com.agentr.ui.chat

import com.agentr.ui.glass.AppSlider
import android.media.MediaPlayer
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Fullscreen
import androidx.compose.material.icons.rounded.IosShare
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.agentr.tools.formatBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

private val CARD = RoundedCornerShape(16.dp)

/** Name, size and share button under a media preview. */
@Composable
private fun MediaFooter(file: File) {
    val context = LocalContext.current
    Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(file.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(formatBytes(file.length()), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton(onClick = { shareFile(context, file) }) {
            Icon(Icons.Rounded.IosShare, contentDescription = "Compartir ${file.name}")
        }
    }
}

/** Image shown large in the chat; tap opens the full-screen viewer (zoom). */
@Composable
internal fun ImageCard(file: File, onOpen: (String) -> Unit) {
    Surface(shape = CARD, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Column {
            AsyncImage(
                model = file,
                contentDescription = file.name,
                contentScale = ContentScale.FillWidth,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                    .clickable(onClickLabel = "Ver a pantalla completa") { onOpen(file.absolutePath) },
            )
            MediaFooter(file)
        }
    }
}

/** First frame (or a frame at 1 s) of a video, decoded off the main thread. */
@Composable
private fun rememberVideoFrame(file: File) = produceState<android.graphics.Bitmap?>(null, file) {
    value = withContext(Dispatchers.IO) {
        runCatching {
            android.media.MediaMetadataRetriever().use { r ->
                r.setDataSource(file.absolutePath)
                r.getFrameAtTime(1_000_000, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }
        }.getOrNull()
    }
}

/**
 * Video played inline in the message: the preview frame with a play button; once started it plays in place with
 * the system controls, and the full-screen button opens it in a dialog continuing from the same position.
 */
@Composable
internal fun VideoCard(file: File) {
    val frame by rememberVideoFrame(file)
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableIntStateOf(0) }
    var fullscreen by remember { mutableStateOf(false) }
    val ratio = frame?.let { it.width.toFloat() / it.height }?.coerceIn(0.5f, 2.4f) ?: (16f / 9f)
    Surface(shape = CARD, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Column {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .aspectRatio(ratio, matchHeightConstraintsFirst = ratio < 1f)
                    .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
                    .background(Color.Black),
            ) {
                if (playing && !fullscreen) {
                    InlineVideo(file, startAt = position, onPosition = { position = it }, onEnd = { playing = false; position = 0 })
                } else {
                    frame?.let {
                        androidx.compose.foundation.Image(it.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                    FilledIconButton(
                        onClick = { playing = true },
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = Color.Black.copy(alpha = 0.55f), contentColor = Color.White),
                        modifier = Modifier.size(56.dp),
                    ) { Icon(Icons.Rounded.PlayArrow, contentDescription = "Reproducir ${file.name}", modifier = Modifier.size(32.dp)) }
                }
                IconButton(
                    onClick = { fullscreen = true },
                    modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.45f)),
                ) { Icon(Icons.Rounded.Fullscreen, contentDescription = "Pantalla completa", tint = Color.White) }
            }
            MediaFooter(file)
        }
    }
    if (fullscreen) {
        Dialog(onDismissRequest = { fullscreen = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                InlineVideo(file, startAt = position, onPosition = { position = it }, onEnd = { position = 0 }, controls = true)
                IconButton(onClick = { fullscreen = false }, modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)) {
                    Icon(Icons.Rounded.Close, contentDescription = "Cerrar", tint = Color.White)
                }
            }
        }
    }
}

/** Platform VideoView (no extra library) with system controls; reports the position so playback can move around. */
@Composable
private fun InlineVideo(file: File, startAt: Int, onPosition: (Int) -> Unit, onEnd: () -> Unit, controls: Boolean = true) {
    var view by remember { mutableStateOf<VideoView?>(null) }
    AndroidView(
        factory = { ctx ->
            VideoView(ctx).apply {
                if (controls) setMediaController(MediaController(ctx).also { it.setAnchorView(this) })
                setOnPreparedListener { mp -> mp.isLooping = false; seekTo(startAt); start() }
                setOnCompletionListener { onEnd() }
                setVideoPath(file.absolutePath)
                view = this
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
    LaunchedEffect(view) {
        while (true) {
            view?.let { if (it.isPlaying) onPosition(it.currentPosition) }
            delay(500)
        }
    }
    DisposableEffect(Unit) {
        onDispose { view?.let { onPosition(it.currentPosition); it.stopPlayback() } }
    }
}

/** Compact audio player: play/pause, seek bar and times. */
@Composable
internal fun AudioCard(file: File) {
    var player by remember { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember { mutableStateOf(false) }
    var duration by remember { mutableIntStateOf(0) }
    var progress by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(file) {
        duration = withContext(Dispatchers.IO) {
            runCatching {
                android.media.MediaMetadataRetriever().use { r ->
                    r.setDataSource(file.absolutePath)
                    r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull() ?: 0
                }
            }.getOrDefault(0)
        }
    }
    LaunchedEffect(playing) {
        while (playing) {
            player?.let { if (it.duration > 0) progress = it.currentPosition.toFloat() / it.duration }
            delay(200)
        }
    }
    DisposableEffect(Unit) { onDispose { player?.release(); player = null } }
    fun toggle() {
        val p = player ?: MediaPlayer().apply {
            setDataSource(file.absolutePath)
            prepare()
            setOnCompletionListener { playing = false; progress = 0f; seekTo(0) }
        }.also { player = it; duration = it.duration }
        if (p.isPlaying) { p.pause(); playing = false } else { p.start(); playing = true }
    }
    Surface(shape = CARD, color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(top = 6.dp)) {
            Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(onClick = ::toggle) {
                    Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, contentDescription = if (playing) "Pausar" else "Reproducir")
                }
                AppSlider(
                    value = progress,
                    onValueChange = { v ->
                        progress = v
                        player?.let { it.seekTo((v * it.duration).toInt()) }
                    },
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                Text(
                    "${clock((progress * duration).toInt())} / ${clock(duration)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(end = 6.dp),
                )
            }
            MediaFooter(file)
        }
    }
}

private fun clock(ms: Int): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return "%d:%02d".format(s / 60, s % 60)
}
