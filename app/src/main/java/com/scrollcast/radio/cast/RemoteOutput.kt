package com.scrollcast.radio.cast

import androidx.media3.common.MimeTypes
import com.scrollcast.radio.playback.SocketStreams

/** What a cast device needs to know to play a station. */
data class RemoteStream(
    val url: String,
    val mimeType: String,
    val title: String,
    val subtitle: String = "",
    val artworkUrl: String? = null,
)

/**
 * One connected device that plays a single stream at a time. The feed itself stays on the phone,
 * in [RemotePlayer]. Everything here is called, and calls back, on the main thread; callbacks
 * never happen inside a call.
 */
interface RemoteOutput {
    var listener: Listener?

    /** Replaces whatever is playing with [stream] and starts it. */
    fun load(stream: RemoteStream)
    fun play()
    fun pause()

    /** Silences the device but stays connected to it. */
    fun stop()

    /** Sets the device's volume, 0 to 1. */
    fun setVolume(volume: Float)

    /** Stops playing and forgets the device. */
    fun release()

    interface Listener {
        fun onPlaying()
        fun onBuffering()

        /** Paused or stopped at the device, e.g. with the TV's own remote. */
        fun onPausedRemotely()
        fun onEnded()
        fun onFailed(message: String)
        fun onVolume(volume: Float)
    }
}

/** Which streams a cast device can fetch itself, and what to tell it they are. */
object StreamFormats {
    private const val HLS = MimeTypes.APPLICATION_M3U8
    private const val DASH = MimeTypes.APPLICATION_MPD

    /** The type to announce; devices often refuse a stream without one. */
    fun mimeType(declared: String?, url: String, codec: String): String {
        if (declared != null) return declared
        val path = url.substringBefore('#').substringBefore('?').lowercase()
        if (path.endsWith(".m3u8")) return HLS
        if (path.endsWith(".mpd")) return DASH
        return fromName(codec.lowercase()) ?: fromName(path.substringAfterLast('/')) ?: MimeTypes.AUDIO_MPEG
    }

    private fun fromName(name: String): String? = when {
        "mp3" in name -> MimeTypes.AUDIO_MPEG
        "aac" in name -> "audio/aac"
        "flac" in name -> MimeTypes.AUDIO_FLAC
        "ogg" in name || "opus" in name || "vorbis" in name -> MimeTypes.AUDIO_OGG
        else -> null
    }

    /** HLS and DASH are lists of further addresses, so they can't be passed on as one stream. */
    private fun isManifest(mimeType: String) = mimeType == HLS || mimeType == DASH

    /** Google Cast devices fetch everything themselves except receivers' WebSocket streams. */
    fun castNeedsRelay(url: String): Boolean = SocketStreams.isSocketStream(url)

    /** Many DLNA devices can't open https either. */
    fun dlnaNeedsRelay(stream: RemoteStream): Boolean =
        SocketStreams.isSocketStream(stream.url) ||
            (stream.url.startsWith("https://", ignoreCase = true) && !isManifest(stream.mimeType))
}
