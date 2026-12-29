package com.agentr.car

import android.content.Intent
import android.os.Bundle
import android.support.v4.media.MediaBrowserCompat
import android.support.v4.media.MediaDescriptionCompat
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.MediaBrowserServiceCompat
import com.agentr.graph
import com.agentr.voice.ConversationMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Agentr in Android Auto, shown as a media app (the only kind of app Android Auto loads when sideloaded).
 * "Hablar con Agentr" or Play starts the hands-free conversation mode on the phone; Pause/Stop ends it. The
 * "now playing" screen mirrors the assistant: the orb artwork, the phase as title and the text as subtitle.
 * Nothing on the car screen needs touching beyond starting and stopping.
 */
class CarAssistantService : MediaBrowserServiceCompat() {
    private lateinit var session: MediaSessionCompat
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onCreate() {
        super.onCreate()
        session = MediaSessionCompat(this, "AgentrCar").apply {
            setCallback(callback)
            isActive = true
        }
        sessionToken = session.sessionToken
        render(ConversationMode.state.value)
        scope.launch { ConversationMode.state.collectLatest { render(it) } }
    }

    override fun onDestroy() {
        scope.cancel()
        session.release()
        super.onDestroy()
    }

    private val callback = object : MediaSessionCompat.Callback() {
        override fun onPlay() = start()
        override fun onPlayFromMediaId(mediaId: String?, extras: Bundle?) = start()
        override fun onPlayFromSearch(query: String?, extras: Bundle?) = start()
        override fun onPause() = stop()
        override fun onStop() = stop()
        override fun onSkipToNext() = ConversationMode.interrupt()
    }

    /** New conversation for every car session, like the phone's assistant button. */
    private fun start() {
        if (ConversationMode.state.value != null) { ConversationMode.interrupt(); return }
        val graph = applicationContext.graph
        val id = graph.conversations.create(title = "En el coche").id
        graph.audioDevices.startedInCar()
        CarMode.active = true
        ConversationMode.start(applicationContext, graph, id)
    }

    private fun stop() {
        ConversationMode.stop(null)
        CarMode.active = false
    }

    private fun render(s: ConversationMode.State?) {
        val (title, subtitle) = when (s?.phase) {
            null -> "Agentr" to "Pulsa reproducir para hablar"
            ConversationMode.Phase.LISTENING -> "Te escucho" to s.saying.ifBlank { s.hold?.let { "Di «${it.phrases.first()}» al terminar" } ?: "Habla con normalidad" }
            ConversationMode.Phase.THINKING -> "Pensando…" to s.heard.ifBlank { s.said }
            ConversationMode.Phase.SPEAKING -> "Agentr" to s.reply.ifBlank { "Respondiendo…" }
        }
        val art = CarArtwork.forPhase(s?.phase)
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_MEDIA_ID, ITEM_TALK)
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, title)
                // Android Auto shows little text while driving: keep the end of what is being said.
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, subtitle.takeLast(140))
                .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, subtitle.takeLast(140))
                .putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art)
                .putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, art)
                .build(),
        )
        val active = s != null
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setState(if (active) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED, 0, 1f)
                .setActions(
                    PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or PlaybackStateCompat.ACTION_STOP or
                        PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_PLAY_FROM_MEDIA_ID or
                        PlaybackStateCompat.ACTION_PLAY_FROM_SEARCH or
                        (if (s?.phase == ConversationMode.Phase.SPEAKING) PlaybackStateCompat.ACTION_SKIP_TO_NEXT else 0L),
                )
                .build(),
        )
        if (!active) CarMode.active = false
    }

    override fun onGetRoot(clientPackageName: String, clientUid: Int, rootHints: Bundle?) =
        BrowserRoot(ROOT, Bundle().apply {
            // Show the single item as a large tile.
            putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 2)
        })

    override fun onLoadChildren(parentId: String, result: Result<MutableList<MediaBrowserCompat.MediaItem>>) {
        if (parentId != ROOT) return result.sendResult(mutableListOf())
        val talk = MediaDescriptionCompat.Builder()
            .setMediaId(ITEM_TALK)
            .setTitle("Hablar con Agentr")
            .setSubtitle("Modo conversación manos libres")
            .setIconBitmap(CarArtwork.forPhase(ConversationMode.Phase.LISTENING))
            .build()
        result.sendResult(mutableListOf(MediaBrowserCompat.MediaItem(talk, MediaBrowserCompat.MediaItem.FLAG_PLAYABLE)))
    }

    companion object {
        private const val ROOT = "agentr_root"
        private const val ITEM_TALK = "talk"
    }
}

/** Whether the current conversation was started from the car (used for the driving instructions). */
object CarMode {
    @Volatile var active = false
}
