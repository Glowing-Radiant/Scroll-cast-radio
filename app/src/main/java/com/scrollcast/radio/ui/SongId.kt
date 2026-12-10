package com.scrollcast.radio.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.media.AudioAttributes as PlatformAudioAttributes

/**
 * "Identify song": hands off to a song recognition app, Shazam first. Recognizers listen
 * through the microphone, so they hear the station from the phone's speaker while it keeps
 * playing in the background.
 */
object SongId {
    private const val SHAZAM = "com.shazam.android"

    /** Shazam's "start listening" action. Undocumented, so the app's main screen is the fallback. */
    private const val SHAZAM_TAG = "com.shazam.android.intent.actions.START_TAGGING"

    /** Song search in the Google app, and any other recognizer that answers it. */
    private const val MUSIC_SEARCH = "com.google.android.googlequicksearchbox.MUSIC_SEARCH"

    /** Opens a song recognizer. Returns false when the phone has none. */
    fun open(context: Context): Boolean {
        val candidates = listOf(
            Intent(SHAZAM_TAG).setPackage(SHAZAM),
            context.packageManager.getLaunchIntentForPackage(SHAZAM),
            Intent(MUSIC_SEARCH),
        )
        return candidates.filterNotNull().any { start(context, it) }
    }

    /** Opens Shazam's store page, in the Play Store if there is one. */
    fun getShazam(context: Context) {
        start(context, Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$SHAZAM"))) ||
            start(context, Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$SHAZAM")))
    }

    /**
     * True when the station plays through headphones or another device the phone's microphone
     * probably can't hear, so a recognizer would only hear silence.
     */
    fun playsToHeadphones(context: Context): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        val devices = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Where media actually goes right now.
            val media = PlatformAudioAttributes.Builder()
                .setUsage(PlatformAudioAttributes.USAGE_MEDIA)
                .setContentType(PlatformAudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            audio.getAudioDevicesForAttributes(media).map { it.type }
        } else {
            // Older phones: any connected headphones take the sound.
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }
        }
        return devices.any { it in HEADPHONES }
    }

    private val HEADPHONES = setOf(
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
    )

    private fun start(context: Context, intent: Intent): Boolean = try {
        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        // The activity exists but isn't open to other apps.
        false
    }
}
