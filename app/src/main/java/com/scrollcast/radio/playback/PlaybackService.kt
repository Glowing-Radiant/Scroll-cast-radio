package com.scrollcast.radio.playback

import android.app.PendingIntent
import android.media.AudioManager
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.util.EventLogger
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.scrollcast.radio.AppGraph
import com.scrollcast.radio.BuildConfig
import com.scrollcast.radio.appGraph
import com.scrollcast.radio.cast.CastRoute
import com.scrollcast.radio.cast.RemotePlayer
import com.scrollcast.radio.cast.RemoteStream
import com.scrollcast.radio.cast.StreamFormats
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Owns the player. The player's playlist *is* the feed: swiping, headset buttons and the
 * lock screen all move through the same list, and the service keeps it topped up.
 *
 * While casting, a [RemotePlayer] takes over the list and the session; [player] is whichever of
 * the two is in charge.
 */
class PlaybackService : MediaSessionService() {

    private val scope = MainScope()
    private val graph: AppGraph get() = appGraph
    private var session: MediaSession? = null
    private lateinit var phonePlayer: ExoPlayer
    private lateinit var player: Player
    private var loadJob: Job? = null
    private var releaseJob: Job? = null
    private var consecutiveErrors = 0
    private val clicked = mutableSetOf<String>()

    override fun onCreate() {
        super.onCreate()
        val phonePlayer = ExoPlayer.Builder(this, AudioOnly.RenderersFactory(this))
            .setMediaSourceFactory(DefaultMediaSourceFactory(graph.streams))
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                /* handleAudioFocus = */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        // TV channels and other video streams play their sound only.
        AudioOnly(phonePlayer).attach()
        phonePlayer.addListener(PlayerEvents(phonePlayer))
        this.phonePlayer = phonePlayer
        player = phonePlayer
        // Dev builds log formats, loads and errors to logcat (tag EventLogger).
        if (BuildConfig.DEBUG) phonePlayer.addAnalyticsListener(EventLogger())

        // A fixed audio session lets the optional enhancements (Settings → Audio) attach to it.
        val audioSession = getSystemService(AudioManager::class.java).generateAudioSessionId()
        phonePlayer.audioSessionId = audioSession
        graph.audioEffects.attach(audioSession)

        val openApp = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        session = MediaSession.Builder(this, player)
            .setCallback(SessionCallback())
            .setBitmapLoader(ArtworkLoader(DataSourceBitmapLoader.Builder(this).setMaximumOutputDimension(MAX_PICTURE_PX).build()))
            .apply { openApp?.let(::setSessionActivity) }
            .build()

        scope.launch { graph.settings.feed.drop(1).collect { resetFeed() } }
        scope.launch { graph.feed.moreRequests.collect { ensureAhead(force = true) } }
        scope.launch { graph.cast.route.collect(::follow) }
        ensureAhead()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        scope.cancel()
        graph.audioEffects.release()
        graph.cast.shutDown()
        session?.release()
        session = null
        if (player !== phonePlayer) player.release()
        phonePlayer.release()
        super.onDestroy()
    }

    /** Hands the feed over to a cast device, or back to the phone. */
    private fun follow(route: CastRoute) {
        val from = player
        if (route.output == null && from === phonePlayer) return
        val to = route.output
            ?.let { output -> RemotePlayer(output, ::describe).also { it.addListener(PlayerEvents(it)) } }
            ?: phonePlayer
        val items = (0 until from.mediaItemCount).map(from::getMediaItemAt)
        val index = from.currentMediaItemIndex
        val playing = from.playWhenReady && route.carryOn && !graph.queue.hold.value

        // The new player gets the feed before it takes over, so the screen never sees an empty one.
        if (items.isEmpty()) to.clearMediaItems() else to.setMediaItems(items, index.coerceIn(items.indices), C.TIME_UNSET)
        player = to // from here on, [from] is no longer listened to
        session?.player = to
        releaseJob?.cancel()
        consecutiveErrors = 0
        // Never both at once: silence the old one before the new one starts.
        if (from === phonePlayer) {
            from.stop()
            from.clearMediaItems()
        } else {
            from.release()
        }
        to.playWhenReady = playing
        // Even paused, so the notification stays and its play button works. Not a live receiver on
        // the phone, though: that would hold one of its few listener places for nothing.
        val url = to.currentMediaItem?.localConfiguration?.uri?.toString()
        if (url != null && (playing || to !== phonePlayer || !SocketStreams.isSocketStream(url))) to.prepare()
        ensureAhead()
    }

    /** What a cast device is told about a station. */
    private fun describe(item: MediaItem): RemoteStream {
        val local = item.localConfiguration
        val url = (local?.uri ?: item.requestMetadata.mediaUri).toString()
        return RemoteStream(
            url = url,
            mimeType = StreamFormats.mimeType(local?.mimeType, url, graph.feed.cached(item.stationId)?.codec.orEmpty()),
            title = item.mediaMetadata.title?.toString().orEmpty(),
            subtitle = item.mediaMetadata.artist?.toString().orEmpty(),
            artworkUrl = item.mediaMetadata.artworkUri?.toString(),
        )
    }

    /** Appends a batch when fewer than [PREFETCH_AHEAD] stations are queued after the current one. */
    private fun ensureAhead(force: Boolean = false) {
        // The favorites feed is a fixed list; only the discovery feed grows.
        if (graph.queue.mode.value != QueueMode.Feed) return
        if (loadJob?.isActive == true) return
        val remaining = player.mediaItemCount - player.currentMediaItemIndex - 1
        if (!force && remaining >= PREFETCH_AHEAD) return
        loadJob = scope.launch {
            val batch = graph.feed.nextBatch()
            if (batch.isEmpty()) return@launch
            val player = player // casting may have started or ended meanwhile
            if (graph.queue.mode.value != QueueMode.Feed) {
                // Switched to favorites while loading: keep the batch for when the feed returns.
                graph.queue.parkedFeed = graph.queue.parkedFeed + batch.map { it.uuid }
                return@launch
            }
            val wasEmpty = player.mediaItemCount == 0
            player.addMediaItems(batch.map { it.toMediaItem() })
            if (wasEmpty) {
                player.prepare()
                if (!graph.queue.hold.value) player.play()
            }
        }
    }

    private fun resetFeed() {
        loadJob?.cancel()
        graph.feed.resetServed()
        if (graph.queue.mode.value == QueueMode.Favorites) {
            // Leave the favorites playing; the feed rebuilds when the user goes back to it.
            graph.queue.parkedFeed = emptyList()
            graph.queue.parkedIndex = 0
            return
        }
        player.clearMediaItems()
        ensureAhead()
    }

    /**
     * A live receiver (KiwiSDR, FM-DX) has only a few listener slots, and the player keeps its
     * connection open while paused. Give the slot back after a short pause; play reconnects.
     */
    private fun releasePausedReceiver() {
        releaseJob?.cancel()
        val player = player
        val item = player.currentMediaItem ?: return
        val url = item.localConfiguration?.uri?.toString() ?: return
        if (player.playWhenReady || !SocketStreams.isSocketStream(url) || player.playbackState == Player.STATE_IDLE) return
        releaseJob = scope.launch {
            delay(RELEASE_RECEIVER_AFTER_MS)
            if (!player.playWhenReady && player.currentMediaItem == item) player.stop()
        }
    }

    private inner class PlayerEvents(private val source: Player) : Player.Listener {
        /** The other player (phone or cast device) has nothing to say. */
        private val inCharge get() = source === player

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (!inCharge) return
            ensureAhead()
            releasePausedReceiver()
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (inCharge) releasePausedReceiver()
        }

        override fun onTimelineChanged(timeline: Timeline, reason: Int) {
            if (inCharge) ensureAhead()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (!inCharge) return
            if (playbackState != Player.STATE_READY) return
            consecutiveErrors = 0
            val id = player.currentMediaItem?.stationId ?: return
            if (clicked.add(id)) scope.launch { graph.feed.countClick(id) }
        }

        /** A dead stream is dropped from the feed and the next station starts. */
        override fun onPlayerError(error: PlaybackException) {
            if (!inCharge) return
            consecutiveErrors++
            if (consecutiveErrors > MAX_AUTO_SKIPS || player.mediaItemCount <= 1) return
            player.removeMediaItem(player.currentMediaItemIndex)
            player.prepare()
            player.play()
        }
    }

    /** Controllers can't send stream URIs across the session, so rebuild items from the cache. */
    private inner class SessionCallback : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = Futures.immediateFuture(
            mediaItems.map { item ->
                graph.feed.cached(item.stationId)?.toMediaItem(item.queue)
                    ?: item.buildUpon().setUri(item.requestMetadata.mediaUri).build()
            }.toMutableList()
        )
    }

    private companion object {
        const val PREFETCH_AHEAD = 5
        const val MAX_AUTO_SKIPS = 5
        const val RELEASE_RECEIVER_AFTER_MS = 30_000L
        const val MAX_PICTURE_PX = 1_024
    }
}
