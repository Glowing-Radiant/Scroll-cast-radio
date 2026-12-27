package com.scrollcast.radio.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import com.scrollcast.radio.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/** One version's changelog, as written in CHANGELOG.md and published with the release. */
data class ReleaseNotes(val version: String, val notes: String)

/** A newer release published on GitHub. */
data class UpdateInfo(
    val version: String,
    val apkUrl: String,
    /** Changes in every version newer than the installed one, newest first. */
    val changes: List<ReleaseNotes>,
)

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val percent: Int) : UpdateState
    /** The APK is handed to Android; the system installer asks the user to confirm. */
    data object Installing : UpdateState
    /** [info] is set when a download or install of that release failed (not a failed check). */
    data class Failed(val message: String, val info: UpdateInfo? = null) : UpdateState
}

/**
 * Self-update from GitHub Releases: the release workflow attaches a signed APK to each
 * `vX.Y.Z` tag, and this finds the newest one, gathers the changelog of every version since the
 * installed one, and installs it through [PackageInstaller].
 */
class AppUpdater(
    private val context: Context,
    private val http: OkHttpClient,
    private val releases: Releases = Releases(http, BuildConfig.UPDATE_REPO),
) {
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** Debug builds have their own package and are updated from the computer, not GitHub. */
    val isEnabled: Boolean get() = !BuildConfig.DEBUG

    suspend fun check() {
        val current = _state.value
        if (current is UpdateState.Checking || current is UpdateState.Downloading || current is UpdateState.Installing) return
        _state.value = UpdateState.Checking
        _state.value = try {
            val info = withContext(Dispatchers.IO) { releases.newerThan(BuildConfig.VERSION_NAME) }
            if (info == null) UpdateState.UpToDate else UpdateState.Available(info)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            UpdateState.Failed(
                if (e is UnexpectedAnswer) "GitHub couldn't be asked for updates right now. Try again later."
                else "Couldn't check for updates. Check your connection.",
            )
        }
    }

    /** The release being downloaded or installed, so a failed install can offer a retry. */
    @Volatile private var pending: UpdateInfo? = null

    /** Streams the APK straight into an install session, then asks Android to install it. */
    suspend fun downloadAndInstall(info: UpdateInfo) {
        pending = info
        _state.value = UpdateState.Downloading(info, 0)
        val installer = context.packageManager.packageInstaller
        var sessionId = -1
        try {
            withContext(Dispatchers.IO) {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                    .apply { setAppPackageName(context.packageName) }
                sessionId = installer.createSession(params)
                installer.openSession(sessionId).use { session ->
                    val request = Request.Builder().url(info.apkUrl).build()
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw IOException("Download failed (${response.code})")
                        val total = response.body.contentLength()
                        session.openWrite("base.apk", 0, total).use { out ->
                            response.body.byteStream().use { input ->
                                val buffer = ByteArray(64 * 1024)
                                var written = 0L
                                var lastPercent = -1
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    out.write(buffer, 0, read)
                                    written += read
                                    val percent = if (total > 0) (written * 100 / total).toInt() else 0
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        _state.value = UpdateState.Downloading(info, percent)
                                    }
                                }
                            }
                            session.fsync(out)
                        }
                    }
                    val callback = PendingIntent.getBroadcast(
                        context,
                        sessionId,
                        Intent(context, UpdateResultReceiver::class.java),
                        // Mutable: the installer adds the result extras to this intent.
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                    )
                    session.commit(callback.intentSender)
                }
            }
            _state.value = UpdateState.Installing
        } catch (e: Exception) {
            if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
            if (e is kotlinx.coroutines.CancellationException) throw e
            _state.value = UpdateState.Failed("The update couldn't be downloaded. Please try again.", info)
        }
    }

    internal fun onInstallFailed(message: String) {
        _state.value = UpdateState.Failed(message, pending)
    }
}

object Versions {
    /** True if [candidate] (e.g. "0.3.0") is a higher version than [current] (e.g. "0.2.1"). */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = parts(candidate)
        val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    private fun parts(version: String): List<Int> =
        version.trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
}
