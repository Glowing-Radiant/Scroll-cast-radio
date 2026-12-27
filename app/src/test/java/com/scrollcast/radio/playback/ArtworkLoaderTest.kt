package com.scrollcast.radio.playback

import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.BitmapLoader
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkLoaderTest {
    private var picture: ListenableFuture<Bitmap>? = null
    private val loader = ArtworkLoader(object : BitmapLoader {
        override fun supportsMimeType(mimeType: String) = true
        override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = SettableFuture.create()
        override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = SettableFuture.create()
        override fun loadBitmapFromMetadata(metadata: MediaMetadata) = picture
    })

    @Test fun `answers at once for a station without a picture`() {
        assertTrue(loader.loadBitmapFromMetadata(MediaMetadata.EMPTY).isDone)
    }

    @Test fun `passes a picture on`() {
        picture = SettableFuture.create()
        assertSame(picture, loader.loadBitmapFromMetadata(MediaMetadata.EMPTY))
    }
}
