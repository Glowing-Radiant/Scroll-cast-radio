package com.scrollcast.radio.cast

import android.content.Context
import android.net.wifi.WifiManager
import com.google.android.gms.cast.framework.CastSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** A device on the local network that can play stations. [kind] is its model or type. */
data class CastDevice(val id: String, val name: String, val kind: String)

/** Where the sound comes out. */
sealed interface CastState {
    data object Phone : CastState
    data class Connecting(val device: CastDevice) : CastState
    data class Connected(val device: CastDevice) : CastState
}

/** What the playback service should play through: a device's [output], or the phone when null. */
class CastRoute(val output: RemoteOutput?, /** Keep playing after the change. */ val carryOn: Boolean)

/** Finds the devices on the local network and connects to one at a time. Main thread only. */
class CastDevices(private val context: Context, http: OkHttpClient, private val relay: StreamRelay) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _devices = MutableStateFlow<List<CastDevice>>(emptyList())
    val devices: StateFlow<List<CastDevice>> = _devices.asStateFlow()

    private val _state = MutableStateFlow<CastState>(CastState.Phone)
    val state: StateFlow<CastState> = _state.asStateFlow()

    private val _route = MutableStateFlow(CastRoute(null, carryOn = true))
    val route: StateFlow<CastRoute> = _route.asStateFlow()

    /** Things to tell the user, already worded. */
    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val dlna = DlnaClient(http)
    private val seen = SeenAddresses(context.getSharedPreferences("cast_devices", Context.MODE_PRIVATE))
    private val finder = CastFinder(http, seen)
    private val renderers = MutableStateFlow<Map<String, DlnaRenderer>>(emptyMap())
    private var scan: Job? = null
    private var connectTimeout: Job? = null

    private val google: GoogleCast by lazy {
        GoogleCast(context, object : GoogleCast.Events {
            override fun onRoutesChanged() = refresh()
            override fun onStarted(session: CastSession) = googleStarted(session)
            override fun onStartFailed() = connectFailed()
            override fun onLost() = lost()
        })
    }

    fun startScan() {
        if (scan?.isActive == true) return
        renderers.value = emptyMap()
        google.startScan()
        refresh()
        scan = scope.launch {
            // Wi-Fi chips drop multicast to save power unless asked not to.
            val multicast = context.getSystemService(WifiManager::class.java)?.createMulticastLock("ScrollCast:search")
            multicast?.setReferenceCounted(false)
            runCatching { multicast?.acquire() }
            try {
                launch { finder.run() }
                dlna.search { found ->
                    withContext(Dispatchers.Main) {
                        renderers.value += (DLNA + found.id) to found
                        refresh()
                    }
                }
            } finally {
                runCatching { multicast?.release() }
            }
        }
    }

    fun stopScan() {
        scan?.cancel()
        scan = null
        google.stopScan()
    }

    private fun refresh() {
        val found = google.devices() +
            renderers.value.map { (id, r) -> CastDevice(id, r.name, r.model.ifBlank { "DLNA" }) }
        // Never drop the device in use from the list, even if a new search hasn't found it yet.
        val inUse = when (val s = _state.value) {
            is CastState.Connected -> s.device
            is CastState.Connecting -> s.device
            CastState.Phone -> null
        }
        _devices.value = (found + listOfNotNull(inUse)).distinctBy { it.id }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, CastDevice::name))
    }

    fun connect(device: CastDevice) {
        val now = _state.value
        if ((now as? CastState.Connected)?.device?.id == device.id) return
        if ((now as? CastState.Connecting)?.device?.id == device.id) return
        if (now != CastState.Phone) toPhone(carryOn = true)

        if (GoogleCast.owns(device)) {
            _state.value = CastState.Connecting(device)
            _messages.tryEmit("Connecting to ${device.name}.")
            if (!google.connect(device)) return connectFailed()
            connectTimeout = scope.launch {
                delay(CONNECT_TIMEOUT_MS)
                google.disconnect()
                connectFailed()
            }
        } else {
            val renderer = renderers.value[device.id] ?: return connectFailed()
            connected(device, DlnaOutput(renderer, dlna, relay, scope, onLost = ::lost))
        }
    }

    private fun googleStarted(session: CastSession) {
        val device = (_state.value as? CastState.Connecting)?.device
        // Given up on in the meantime.
        if (device == null || !GoogleCast.owns(device)) return google.disconnect()
        seen.add(session.castDevice?.inetAddress)
        connected(device, GoogleCastOutput(session, relay, scope, onRelease = { google.disconnect(session) }))
    }

    private fun connected(device: CastDevice, output: RemoteOutput) {
        connectTimeout?.cancel()
        _state.value = CastState.Connected(device)
        _route.value = CastRoute(output, carryOn = true)
        _messages.tryEmit("Playing on ${device.name}.")
    }

    private fun connectFailed() {
        connectTimeout?.cancel()
        val device = (_state.value as? CastState.Connecting)?.device ?: return
        _state.value = CastState.Phone
        _messages.tryEmit("Couldn't connect to ${device.name}.")
    }

    /** The device went away by itself. Pause: the phone suddenly playing out loud isn't welcome. */
    private fun lost() {
        val device = (_state.value as? CastState.Connected)?.device ?: return
        toPhone(carryOn = false)
        _messages.tryEmit("Lost ${device.name}. Paused on this phone.")
    }

    /** Back to the phone's own sound. */
    fun disconnect() {
        if (_state.value == CastState.Phone) return
        toPhone(carryOn = true)
        _messages.tryEmit("Playing on this phone.")
    }

    /** The playback service is going away, and the feed with it. */
    fun shutDown() {
        if (_state.value != CastState.Phone) toPhone(carryOn = false)
    }

    private fun toPhone(carryOn: Boolean) {
        connectTimeout?.cancel()
        val device = when (val s = _state.value) {
            is CastState.Connecting -> s.device
            is CastState.Connected -> s.device
            CastState.Phone -> null
        }
        _state.value = CastState.Phone
        if (device != null && GoogleCast.owns(device)) google.disconnect()
        // The service releases the output it was using.
        if (_route.value.output != null) _route.value = CastRoute(null, carryOn)
    }

    private companion object {
        const val DLNA = "dlna:"
        const val CONNECT_TIMEOUT_MS = 25_000L
    }
}
