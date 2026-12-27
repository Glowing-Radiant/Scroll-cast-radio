package com.scrollcast.radio.cast

import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlin.math.roundToInt

/**
 * The player while casting. It holds the feed, like the phone's own player does, and sends the
 * device one station at a time. So swiping, headset and lock screen buttons, and skipping dead
 * stations work the same as on the phone, and the feed can grow without limit.
 */
class RemotePlayer(
    private val output: RemoteOutput,
    private val describe: (MediaItem) -> RemoteStream,
) : SimpleBasePlayer(Looper.getMainLooper()), RemoteOutput.Listener {

    private class Entry(val item: MediaItem) {
        val data: MediaItemData = MediaItemData.Builder(/* uid = */ this).setMediaItem(item).build()
    }

    private var entries: List<Entry> = emptyList()
    private var index = 0
    private var playWhenReady = false
    private var playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
    private var prepared = false
    private var error: PlaybackException? = null

    /** The entry the device was last given, if it still has it. */
    private var loaded: Entry? = null
    /** The device has been told to pause [loaded]. */
    private var paused = false
    /** Sound has been heard from [loaded] since it was sent. */
    private var heard = false
    private var buffering = false
    private var volume: Float? = null

    init {
        output.listener = this
    }

    override fun getState(): State {
        val commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_PREPARE,
            Player.COMMAND_STOP,
            Player.COMMAND_RELEASE,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
            Player.COMMAND_SET_MEDIA_ITEM,
            Player.COMMAND_CHANGE_MEDIA_ITEMS,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA,
        )
        commands.addIf(Player.COMMAND_SEEK_TO_NEXT, index < entries.lastIndex)
        commands.addIf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, index < entries.lastIndex)
        commands.addIf(Player.COMMAND_SEEK_TO_PREVIOUS, entries.isNotEmpty() && index > 0)
        commands.addIf(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, entries.isNotEmpty() && index > 0)
        val level = volume
        if (level != null) {
            // The volume keys then control the device.
            commands.addAll(
                Player.COMMAND_GET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
            )
        }
        return State.Builder()
            .setAvailableCommands(commands.build())
            .setPlaylist(entries.map { it.data })
            .setCurrentMediaItemIndex(if (entries.isEmpty()) C.INDEX_UNSET else index)
            .setPlayWhenReady(playWhenReady, playWhenReadyReason)
            .setPlaybackState(
                when {
                    !prepared -> Player.STATE_IDLE
                    entries.isEmpty() -> Player.STATE_ENDED
                    playWhenReady && (buffering || !heard) -> Player.STATE_BUFFERING
                    else -> Player.STATE_READY
                },
            )
            .setPlayerError(error)
            .setContentPositionMs(0L)
            .setDeviceInfo(DEVICE_INFO)
            .setDeviceVolume(((level ?: 0f) * VOLUME_STEPS).roundToInt())
            .build()
    }

    /** Brings the device in line with the feed position and the play/pause state. */
    private fun update() {
        val current = entries.getOrNull(index)
        when {
            !prepared || current == null -> unload()
            !playWhenReady -> {
                if (loaded !== current) {
                    unload()
                } else if (!paused) {
                    paused = true
                    output.pause()
                }
            }
            loaded !== current -> {
                loaded = current
                paused = false
                heard = false
                buffering = true
                output.load(describe(current.item))
            }
            paused -> {
                paused = false
                buffering = true
                output.play()
            }
        }
    }

    private fun unload() {
        if (loaded != null) output.stop()
        loaded = null
        paused = false
        heard = false
        buffering = false
    }

    private fun done(): ListenableFuture<*> {
        update()
        return Futures.immediateVoidFuture()
    }

    // --- Commands ----------------------------------------------------------------------------

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        this.playWhenReady = playWhenReady
        playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST
        return done()
    }

    override fun handlePrepare(): ListenableFuture<*> {
        prepared = true
        error = null
        return done()
    }

    override fun handleStop(): ListenableFuture<*> {
        prepared = false
        error = null
        return done()
    }

    override fun handleRelease(): ListenableFuture<*> {
        output.listener = null
        output.release()
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(mediaItems: MutableList<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        entries = mediaItems.map(::Entry)
        index = (if (startIndex == C.INDEX_UNSET) 0 else startIndex).coerceIn(0, entries.lastIndex.coerceAtLeast(0))
        return done()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> {
        val at = index.coerceAtMost(entries.size)
        change(entries.take(at) + mediaItems.map(::Entry) + entries.drop(at), fallbackIndex = 0)
        return done()
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        // When the current station goes, the one after it takes its place.
        change(entries.take(fromIndex) + entries.drop(toIndex), fallbackIndex = fromIndex)
        return done()
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        val rest = entries.take(fromIndex) + entries.drop(toIndex)
        change(rest.take(newIndex) + entries.subList(fromIndex, toIndex) + rest.drop(newIndex), fallbackIndex = 0)
        return done()
    }

    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: MutableList<MediaItem>): ListenableFuture<*> {
        change(entries.take(fromIndex) + mediaItems.map(::Entry) + entries.drop(toIndex), fallbackIndex = fromIndex)
        return done()
    }

    /** Stays on the current station if [next] still has it. */
    private fun change(next: List<Entry>, fallbackIndex: Int) {
        val current = entries.getOrNull(index)
        entries = next
        index = next.indexOfFirst { it === current }.takeIf { it >= 0 }
            ?: fallbackIndex.coerceIn(0, next.lastIndex.coerceAtLeast(0))
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        if (mediaItemIndex in entries.indices) index = mediaItemIndex
        return done()
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> {
        val level = deviceVolume.coerceIn(0, VOLUME_STEPS) / VOLUME_STEPS.toFloat()
        volume = level
        output.setVolume(level)
        return Futures.immediateVoidFuture()
    }

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> = handleSetDeviceVolume(step() + 1, flags)

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> = handleSetDeviceVolume(step() - 1, flags)

    private fun step() = ((volume ?: 0f) * VOLUME_STEPS).roundToInt()

    // --- News from the device ----------------------------------------------------------------

    override fun onPlaying() {
        if (loaded == null) return
        heard = true
        buffering = false
        if (paused) {
            // Someone pressed play at the device.
            paused = false
            setPlaying(true)
        }
        invalidateState()
    }

    override fun onBuffering() {
        if (loaded == null || paused) return
        buffering = true
        invalidateState()
    }

    override fun onPausedRemotely() {
        // Devices may report "paused" while they get going, or because this app paused them.
        if (loaded == null || paused || !heard) return
        paused = true
        setPlaying(false)
        invalidateState()
    }

    private fun setPlaying(playing: Boolean) {
        playWhenReady = playing
        playWhenReadyReason = Player.PLAY_WHEN_READY_CHANGE_REASON_REMOTE
    }

    /** The station finished: carry on with the next one, as the phone's player does. */
    override fun onEnded() {
        if (loaded == null) return
        if (index < entries.lastIndex) {
            index++
            update()
            invalidateState()
        } else {
            onFailed("The station stopped.")
        }
    }

    override fun onFailed(message: String) {
        if (loaded == null) return
        loaded = null
        paused = false
        heard = false
        buffering = false
        prepared = false
        error = PlaybackException(message, null, PlaybackException.ERROR_CODE_REMOTE_ERROR)
        invalidateState()
    }

    override fun onVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
        invalidateState()
    }

    private companion object {
        const val VOLUME_STEPS = 20
        val DEVICE_INFO: DeviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE)
            .setMinVolume(0)
            .setMaxVolume(VOLUME_STEPS)
            .build()
    }
}
