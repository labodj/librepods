package me.kavishdevar.librepods.presentation.screens.apple

import me.kavishdevar.librepods.privileged.PlaybackBuffer
import android.bluetooth.BluetoothHeadset
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.compose.runtime.DisposableEffect
import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.Dispatchers
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.privileged.ListeningSlice
import me.kavishdevar.librepods.privileged.PrivilegedClient
import me.kavishdevar.librepods.utils.MediaController

@Composable
internal fun BluetoothDetails(
    address: String,
    hasModes: Boolean,
    buffer: Int?,
    sendBuffer: ((Int) -> Boolean)?,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var controls by remember(address) { mutableStateOf<Int?>(null) }
    var status by remember(address) { mutableStateOf("…") }
    var routed by remember(address) { mutableStateOf(false) }
    var canRequestAac by remember(address) { mutableStateOf(false) }
    var selected by remember(address) { mutableStateOf(PlaybackBuffer.selected(context, address)) }
    var sending by remember(address) { mutableStateOf(false) }
    var refresh by remember(address) { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                refresh++
            }
        }
        context.registerReceiver(receiver, IntentFilter(BluetoothHeadset.ACTION_AUDIO_STATE_CHANGED), Context.RECEIVER_EXPORTED)
        onDispose { context.unregisterReceiver(receiver) }
    }
    LaunchedEffect(address, refresh) {
        if (hasModes) controls = withContext(Dispatchers.IO) {
            PrivilegedClient.request { it.getControls(address) } ?: -1
        }
        // The profile proxies bind asynchronously. Refresh once after the first snapshot.
        repeat(2) {
            val result = withContext(Dispatchers.IO) {
                PrivilegedClient.request { it.audioStatus(address) } to MediaController.isMediaRoutedTo(MacAddress(address))
            }
            status = result.first ?: "—"
            routed = result.second
            Log.d("LabAudio", "$status routed=$routed controls=$controls")
            if (!status.contains('?')) {
                canRequestAac = routed && withContext(Dispatchers.IO) {
                    PrivilegedClient.request { it.requestAac(address, false) } == true
                }
                return@LaunchedEffect
            }
            delay(700)
        }
    }
    // Keep a single scrim on the settings screen while the dialog window updates.
    Spacer(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            val window = (LocalView.current.parent as? DialogWindowProvider)?.window
            DisposableEffect(window) {
                val dim = window?.attributes?.dimAmount
                window?.setDimAmount(0f)
                onDispose { if (dim != null) window.setDimAmount(dim) }
            }
            Text(stringResource(R.string.audio_details))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(status)
                if (buffer != null) Text("AACP 0x0B · $buffer")
                if (sendBuffer != null) {
                    Text(stringResource(R.string.buffer_hint))
                    for (ms in listOf(150, 60, 30)) {
                        val label = when (ms) {
                            150 -> R.string.buffer_normal
                            60 -> R.string.buffer_balanced
                            else -> R.string.buffer_gaming
                        }
                        TextButton(enabled = !sending && routed, onClick = {
                            sending = true
                            scope.launch {
                                try {
                                    val sent = withContext(Dispatchers.IO) {
                                        PlaybackBuffer.request(context, address, ms, send = sendBuffer)
                                    }
                                    if (sent) selected = ms
                                    else Toast.makeText(context, R.string.buffer_failed, Toast.LENGTH_LONG).show()
                                } finally {
                                    sending = false
                                }
                            }
                        }) { Text((if (ms == selected) "✓ " else "") + stringResource(label)) }
                    }
                }
                if (canRequestAac) TextButton(onClick = {
                    canRequestAac = false
                    scope.launch {
                        val sent = withContext(Dispatchers.IO) {
                            PrivilegedClient.request { it.requestAac(address, true) } == true
                        }
                        if (sent) delay(1500)
                        else Toast.makeText(context, R.string.aac_unavailable, Toast.LENGTH_SHORT).show()
                        refresh++
                    }
                }) { Text(stringResource(R.string.request_aac)) }
                Text(stringResource(if (routed) R.string.audio_here else R.string.audio_elsewhere))
                if (hasModes) StyledToggle(
                    label = stringResource(R.string.settings_listening_modes),
                    description = stringResource(if (controls == -1) R.string.settings_modes_unavailable else R.string.settings_modes_hint),
                    checked = controls == 1,
                    enabled = controls == 0 || controls == 1,
                    onCheckedChange = { enabled ->
                        controls = null
                        scope.launch {
                            val changed = withContext(Dispatchers.IO) {
                                try {
                                    ListeningSlice.setEnabled(context, address, enabled)
                                } catch (_: RuntimeException) {
                                    false
                                }
                            }
                            controls = if (changed) (if (enabled) 1 else 0) else -1
                            if (!changed) Toast.makeText(context, R.string.bluetooth_control_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                )
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) } }
    )
}
