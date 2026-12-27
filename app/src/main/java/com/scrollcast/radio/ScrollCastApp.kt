package com.scrollcast.radio

import android.app.Application
import android.content.Context
import com.scrollcast.radio.data.Catalog
import com.scrollcast.radio.data.FavoritesStore
import com.scrollcast.radio.data.FeedRepository
import com.scrollcast.radio.data.RegionDetector
import com.scrollcast.radio.data.SettingsStore
import com.scrollcast.radio.data.providers.FmDxProvider
import com.scrollcast.radio.data.providers.KiwiSdrProvider
import com.scrollcast.radio.data.providers.LautFmProvider
import com.scrollcast.radio.data.providers.Providers
import com.scrollcast.radio.data.providers.RadioBrowserClient
import com.scrollcast.radio.data.providers.RadioBrowserProvider
import com.scrollcast.radio.data.providers.RadioParadiseProvider
import com.scrollcast.radio.data.providers.SomaFmProvider
import com.scrollcast.radio.data.providers.UserSources
import com.scrollcast.radio.playback.AudioEffects
import com.scrollcast.radio.playback.QueueState
import com.scrollcast.radio.playback.RoutingDataSource
import com.scrollcast.radio.cast.CastDevices
import com.scrollcast.radio.cast.StreamRelay
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import com.scrollcast.radio.update.AppUpdater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class ScrollCastApp : Application() {
    val graph: AppGraph by lazy { AppGraph(this) }
}

val Context.appGraph: AppGraph get() = (applicationContext as ScrollCastApp).graph

/** Process-wide singletons shared by the UI and the playback service. */
class AppGraph(context: Context) {
    private val scope = CoroutineScope(SupervisorJob())

    val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        explicitNulls = false
    }

    /** Shared HTTP client; the player also opens receivers' WebSockets with it. */
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(chain.request().newBuilder().header("User-Agent", USER_AGENT).build())
        }
        .build()

    /** Playlists the user added by link; each is a provider of its own. */
    val userSources = UserSources(context, http, json)

    /** Station directories, in the order Settings lists them. The first is the default. */
    val providers = Providers(
        builtIn = listOf(
            RadioBrowserProvider(RadioBrowserClient(http, json)),
            SomaFmProvider(http, json),
            RadioParadiseProvider(),
            LautFmProvider(http, json),
            KiwiSdrProvider(http, json),
            FmDxProvider(http, json),
        ),
        user = userSources::providers,
    )
    val settings = SettingsStore(context)
    val region = RegionDetector(context)
    val catalog = Catalog(providers)
    val feed = FeedRepository(providers, catalog, settings, region)
    val favorites = FavoritesStore(context, json, scope)
    val updater = AppUpdater(context, http, json)
    val queue = QueueState()
    val audioEffects = AudioEffects(settings, scope)

    /** Opens station streams, for the player and for the relay to cast devices. */
    val streams: DataSource.Factory = RoutingDataSource.Factory(
        DefaultDataSource.Factory(
            context,
            DefaultHttpDataSource.Factory()
                .setUserAgent(USER_AGENT)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(15_000),
        ),
        http,
    )

    /** Playing on TVs and speakers on the local network. */
    val cast = CastDevices(context, http, StreamRelay.create(context, streams))

    companion object {
        val USER_AGENT = "ScrollCastRadio/${BuildConfig.VERSION_NAME}"
    }
}
