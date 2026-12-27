package com.scrollcast.radio.playback

import android.graphics.Bitmap
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture

/**
 * Loads station pictures for the lock screen and notification.
 *
 * When a station without a picture follows one whose picture is still loading, Media3 (1.11.1)
 * goes on waiting for that picture and then shows it, along with the previous station's name.
 * An answer for every station, even if it is "no picture", makes it stop waiting.
 */
internal class ArtworkLoader(private val loader: BitmapLoader) : BitmapLoader by loader {
    override fun loadBitmapFromMetadata(metadata: MediaMetadata): ListenableFuture<Bitmap> =
        loader.loadBitmapFromMetadata(metadata)
            ?: Futures.immediateFailedFuture(NoSuchElementException("The station has no picture"))
}
