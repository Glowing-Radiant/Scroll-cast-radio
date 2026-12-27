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

    /**
     * HLS and DASH go to the device already decoded. Many TVs and speakers can't play them, or
     * refuse stations whose servers don't allow web pages. And a Google Cast device that is told
     * to move on while it is still opening one can stop responding for minutes.
     *
     * So do live receivers, which devices can't connect to; see [DecodedStream] for what else
     * they need.
     */
    fun needsDecoding(stream: RemoteStream): Boolean =
        isManifest(stream.mimeType) || SocketStreams.isSocketStream(stream.url)

    /** Many DLNA devices can't open https, but play such a station when the phone passes it on. */
    fun dlnaNeedsRelay(stream: RemoteStream): Boolean = stream.url.startsWith("https://", ignoreCase = true)
}
