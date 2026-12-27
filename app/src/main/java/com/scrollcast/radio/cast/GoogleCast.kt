package com.scrollcast.radio.cast

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.mediarouter.media.MediaRouteSelector
import androidx.mediarouter.media.MediaRouter
import com.google.android.gms.cast.Cast
import com.google.android.gms.cast.CastMediaControlIntent
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.cast.MediaStatus
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastOptions
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.OptionsProvider
import com.google.android.gms.cast.framework.SessionManagerListener
import com.google.android.gms.cast.framework.SessionProvider
import com.google.android.gms.cast.framework.media.CastMediaOptions
import com.google.android.gms.cast.framework.media.RemoteMediaClient
import com.google.android.gms.common.images.WebImage
import java.util.concurrent.Executors
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val RECEIVER = CastMediaControlIntent.DEFAULT_MEDIA_RECEIVER_APPLICATION_ID

/** Read by the Cast framework (named in the manifest). */
class CastOptionsProvider : OptionsProvider {
    override fun getCastOptions(context: Context): CastOptions = CastOptions.Builder()
        .setReceiverApplicationId(RECEIVER)
        // The app's own media session already provides the notification and lock screen controls.
        .setCastMediaOptions(CastMediaOptions.Builder().setMediaSessionEnabled(false).setNotificationOptions(null).build())
        // Casting ends with the app: only it holds the feed.
        .setStopReceiverApplicationWhenEndingSession(true)
        .setResumeSavedSession(false)
        .setEnableReconnectionService(false)
        .build()

    override fun getAdditionalSessionProviders(context: Context): List<SessionProvider>? = null
}

/**
 * Chromecast, Google TV, Nest speakers and others with Google Cast built in. Needs Google Play
 * services; on phones without it this finds nothing. Main thread only.
 */
internal class GoogleCast(private val context: Context, private val events: Events) {
    interface Events {
        fun onRoutesChanged()
        fun onStarted(session: CastSession)
        fun onStartFailed()
        /** A session this app didn't end has ended. */
        fun onLost()
    }

    private val router = MediaRouter.getInstance(context)
    private val selector = MediaRouteSelector.Builder()
        .addControlCategory(CastMediaControlIntent.categoryForCast(RECEIVER))
        .build()
    private var cast: CastContext? = null
    private var starting = false
    private var scanning = false
    private var current: CastSession? = null
    /** A session we ended is still closing; [next] waits for that, or it would be closed too. */
    private var ending = false
    private var next: CastDevice? = null

    private val routes = object : MediaRouter.Callback() {
        override fun onRouteAdded(router: MediaRouter, route: MediaRouter.RouteInfo) = events.onRoutesChanged()
        override fun onRouteRemoved(router: MediaRouter, route: MediaRouter.RouteInfo) = events.onRoutesChanged()
        override fun onRouteChanged(router: MediaRouter, route: MediaRouter.RouteInfo) = events.onRoutesChanged()
    }

    private val sessions = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            current = session
            events.onStarted(session)
        }
        override fun onSessionStartFailed(session: CastSession, error: Int) = events.onStartFailed()
        override fun onSessionEnded(session: CastSession, error: Int) {
            ending = false
            if (session === current) {
                current = null
                events.onLost()
            }
            val waiting = next ?: return
            next = null
            if (!select(waiting)) events.onStartFailed()
        }
        // A short Wi-Fi drop: the framework reconnects by itself, or ends the session.
        override fun onSessionSuspended(session: CastSession, reason: Int) = Unit
        override fun onSessionResuming(session: CastSession, sessionId: String) = Unit
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = Unit
        override fun onSessionResumeFailed(session: CastSession, error: Int) = Unit
        override fun onSessionStarting(session: CastSession) = Unit
        override fun onSessionEnding(session: CastSession) = Unit
    }

    fun startScan() {
        scanning = true
        if (cast != null) listen() else initialize()
    }

    private fun initialize() {
        if (starting) return
        starting = true
        // Throws or fails without (up to date) Play services.
        runCatching {
            CastContext.getSharedInstance(context, Executors.newSingleThreadExecutor()).addOnCompleteListener { task ->
                starting = false
                val ready = if (task.isSuccessful) task.result else null
                if (ready != null && cast == null) {
                    cast = ready
                    ready.sessionManager.addSessionManagerListener(sessions, CastSession::class.java)
                    if (scanning) listen()
                } else if (ready == null) {
                    Log.w(TAG, "Google Cast isn't available", task.exception)
                }
            }
        }.onFailure {
            starting = false
            Log.w(TAG, "Google Cast isn't available", it)
        }
    }

    private fun listen() {
        router.addCallback(
            selector, routes,
            MediaRouter.CALLBACK_FLAG_REQUEST_DISCOVERY or MediaRouter.CALLBACK_FLAG_PERFORM_ACTIVE_SCAN,
        )
        events.onRoutesChanged()
    }

    fun stopScan() {
        scanning = false
        // Keep watching without searching; a connected route must stay known.
        if (cast != null) router.addCallback(selector, routes, 0)
    }

    fun devices(): List<CastDevice> = if (cast == null) emptyList() else router.routes
        .filter { !it.isDefault && it.isEnabled && it.matchesSelector(selector) }
        .map { CastDevice(GOOGLE + it.id, it.name, it.description?.takeIf(String::isNotBlank) ?: "Google Cast") }

    /** Starts connecting; false if the device is gone. */
    fun connect(device: CastDevice): Boolean {
        if (!ending) return select(device)
        next = device
        return true
    }

    private fun select(device: CastDevice): Boolean {
        val route = router.routes.firstOrNull { GOOGLE + it.id == device.id } ?: return false
        router.selectRoute(route)
        return true
    }

    /** Ends the connection, or only [session] if given and still current. */
    fun disconnect(session: CastSession? = null) {
        if (session != null && session !== current) return
        next = null
        ending = current != null
        current = null
        cast?.sessionManager?.endCurrentSession(true)
    }

    companion object {
        private const val TAG = "GoogleCast"
        private const val GOOGLE = "google:"
        fun owns(device: CastDevice) = device.id.startsWith(GOOGLE)
    }
}

/** Plays through a connected Google Cast device's standard media app. */
internal class GoogleCastOutput(
    private val session: CastSession,
    private val relay: StreamRelay,
    private val scope: CoroutineScope,
    private val onRelease: () -> Unit,
) : RemoteOutput {
    override var listener: RemoteOutput.Listener? = null
        set(value) {
            field = value
            if (value != null) scope.launch { reportVolume() }
        }

    private val client: RemoteMediaClient? get() = session.remoteMediaClient
    private var registeredWith: RemoteMediaClient? = null
    private var loading: Job? = null
    /** Gives up on a station that never starts; the device itself would wait forever. */
    private var startLimit: Job? = null
    /** Address of the stream the device should be playing; news about any other is old. */
    private var current: String? = null

    private val status = object : RemoteMediaClient.Callback() {
        override fun onStatusUpdated() {
            val s = client?.mediaStatus ?: return
            if (current == null || s.mediaInfo?.contentId != current) return
            when (s.playerState) {
                MediaStatus.PLAYER_STATE_PLAYING -> {
                    startLimit?.cancel()
                    listener?.onPlaying()
                }
                MediaStatus.PLAYER_STATE_BUFFERING, MediaStatus.PLAYER_STATE_LOADING -> listener?.onBuffering()
                MediaStatus.PLAYER_STATE_PAUSED -> listener?.onPausedRemotely()
                MediaStatus.PLAYER_STATE_IDLE -> when (s.idleReason) {
                    MediaStatus.IDLE_REASON_ERROR -> refused()
                    MediaStatus.IDLE_REASON_FINISHED -> { current = null; listener?.onEnded() }
                    MediaStatus.IDLE_REASON_CANCELED -> listener?.onPausedRemotely()
                }
            }
        }
    }

    private val volumeListener = object : Cast.Listener() {
        override fun onVolumeChanged() = reportVolume()
    }

    init {
        session.addCastListener(volumeListener)
    }

    private fun reportVolume() {
        if (session.isConnected) listener?.onVolume(session.volume.toFloat())
    }

    private fun fail() {
        startLimit?.cancel()
        current = null
        listener?.onFailed("The device couldn't play this station.")
    }

    /** The device can't play it. The phone may do better, so have it decode the station once. */
    private fun refused() {
        val stream = last
        if (stream == null || decoding) fail() else start(stream, decode = true)
    }

    private var last: RemoteStream? = null
    private var decoding = false

    override fun load(stream: RemoteStream) {
        last = stream
        start(stream, decode = StreamFormats.needsDecoding(stream))
    }

    private fun start(stream: RemoteStream, decode: Boolean) {
        decoding = decode
        loading?.cancel()
        startLimit?.cancel()
        current = null
        loading = scope.launch {
            val url = runCatching {
                stopRelay()
                if (decode) {
                    val device = session.castDevice?.inetAddress ?: throw IOException("No address")
                    withContext(Dispatchers.IO) { relay.serve(stream, device, decoded = true) }.also { relayed = it }
                } else {
                    stream.url
                }
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                return@launch fail()
            }
            send(if (decode) stream.copy(mimeType = StreamRelay.WAV) else stream, url)
        }
    }

    /** Address the relay serves the current station at, when it does. */
    private var relayed: String? = null

    private fun stopRelay() {
        val address = relayed ?: return
        relayed = null
        scope.launch(Dispatchers.IO) { relay.stop(address) }
    }

    private fun send(stream: RemoteStream, url: String) {
        val media = client ?: return fail()
        if (registeredWith !== media) {
            registeredWith?.unregisterCallback(status)
            media.registerCallback(status)
            registeredWith = media
        }
        current = url
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MUSIC_TRACK).apply {
            putString(MediaMetadata.KEY_TITLE, stream.title)
            putString(MediaMetadata.KEY_ARTIST, stream.subtitle)
            stream.artworkUrl?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val info = MediaInfo.Builder(url)
            .setStreamType(MediaInfo.STREAM_TYPE_LIVE)
            .setContentType(stream.mimeType)
            .setMetadata(metadata)
            .build()
        media.load(MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).build())
            .setResultCallback { result ->
                val code = result.status.statusCode
                if (current == url && !result.status.isSuccess && code != CastStatusCodes.REPLACED) refused()
            }
        startLimit = scope.launch {
            delay(if (decoding) START_TIMEOUT_MS else DIRECT_TIMEOUT_MS)
            if (current != url) return@launch
            client?.stop()
            refused()
        }
    }

    override fun play() {
        // Stopped at the TV: there's nothing left to resume, so start the station again.
        // A relayed one too: it is live, and the phone stopped sending it.
        val resumable = relayed == null && client?.mediaStatus?.playerState == MediaStatus.PLAYER_STATE_PAUSED
        if (resumable) client?.play() else last?.let(::load)
    }

    override fun pause() {
        startLimit?.cancel()
        when {
            current == null -> loading?.cancel()
            relayed == null -> client?.pause()
            else -> {
                current = null
                client?.stop()
                stopRelay()
            }
        }
    }

    override fun stop() {
        loading?.cancel()
        startLimit?.cancel()
        last = null
        if (current != null) client?.stop()
        current = null
        stopRelay()
    }

    override fun setVolume(volume: Float) {
        // Throws when the connection has just dropped; the session listener reports that.
        runCatching { session.volume = volume.toDouble() }
    }

    override fun release() {
        listener = null
        registeredWith?.unregisterCallback(status)
        registeredWith = null
        session.removeCastListener(volumeListener)
        stop()
        onRelease()
    }

    private companion object {
        /** The same as for DLNA. */
        const val START_TIMEOUT_MS = 20_000L
        /** Most stations start within 5 seconds; after this the phone tries. */
        const val DIRECT_TIMEOUT_MS = 12_000L
    }
}
