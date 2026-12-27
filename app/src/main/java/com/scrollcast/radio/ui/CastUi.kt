package com.scrollcast.radio.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.scrollcast.radio.cast.CastState
import kotlinx.coroutines.delay

/** Name of the device stations play on, or null for the phone itself. */
val CastState.deviceName: String?
    get() = (this as? CastState.Connected)?.device?.name

/** Chooses where stations play: this phone, or a TV or speaker on the same network. */
@Composable
fun CastDialog(vm: FeedViewModel, onDismiss: () -> Unit) {
    val devices by vm.castDevices.collectAsStateWithLifecycle()
    val state by vm.castState.collectAsStateWithLifecycle()
    val chosenId = when (val s = state) {
        is CastState.Connected -> s.device.id
        is CastState.Connecting -> s.device.id
        CastState.Phone -> null
    }
    var waitedLong by remember { mutableStateOf(false) }

    // Searching costs battery, so only while the dialog is on screen.
    LifecycleStartEffect(Unit) {
        vm.startCastScan()
        onStopOrDispose { vm.stopCastScan() }
    }
    LaunchedEffect(Unit) {
        delay(NOTHING_FOUND_MS)
        waitedLong = true
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Play on") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    when {
                        devices.size == 1 -> "1 device found."
                        devices.isNotEmpty() -> "${devices.size} devices found."
                        waitedLong -> "No devices found yet. Check that the TV or speaker is on and uses the same Wi-Fi as this phone."
                        else -> "Looking for TVs and speakers on your Wi-Fi…"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    // Spoken as devices turn up, without moving the screen reader's focus.
                    modifier = Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
                Column(Modifier.selectableGroup()) {
                    DeviceRow("This phone", detail = null, selected = chosenId == null) {
                        vm.playOnPhone()
                        onDismiss()
                    }
                    devices.forEach { device ->
                        DeviceRow(device.name, device.kind, selected = device.id == chosenId) {
                            vm.castTo(device)
                            onDismiss()
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}

private const val NOTHING_FOUND_MS = 10_000L

@Composable
private fun DeviceRow(name: String, detail: String?, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(16.dp))
        Column {
            Text(name, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) {
                Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
