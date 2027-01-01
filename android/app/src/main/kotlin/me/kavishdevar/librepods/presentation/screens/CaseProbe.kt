package me.kavishdevar.librepods.presentation.screens

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleDevice
import java.util.UUID

internal val dult = UUID.fromString("15190001-12f4-c226-88ed-2ac5579f2a85")
internal val caseControl = UUID.fromString("8e0c0001-1d68-fb92-bf61-48377421680e")
internal val caseIndications = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
private val fira = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")
private val nearbyInteraction = UUID.fromString("48fe3e40-0817-4bb2-8633-3073689c2dba")
private val findMy = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")

// Discovery only. No pairing, characteristic reads, notifications or writes.
@SuppressLint("MissingPermission")
private suspend fun inspect(context: Context, peer: BluetoothDevice): String? {
    val result = CompletableDeferred<String?>()
    val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (result.isCompleted) return
            if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                result.complete(null)
            } else if (newState == BluetoothProfile.STATE_CONNECTED &&
                !runCatching { gatt.discoverServices() }.getOrDefault(false)) result.complete(null)
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS || gatt.services.isEmpty()) {
                result.complete(null)
                return
            }
            val service = gatt.getService(dult)
            val channel = service?.getCharacteristic(caseControl)
            val flags = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE
            fun flag(value: Boolean) = if (value) "✓" else "–"
            val supportsControl = channel != null && channel.properties and flags == flags &&
                channel.getDescriptor(caseIndications) != null
            result.complete("DULT ${flag(service != null)} · GATT W/I ${flag(supportsControl)}\n" +
                "FD44 ${flag(gatt.getService(findMy) != null)} · NI ${flag(gatt.getService(nearbyInteraction) != null)} · FiRa ${flag(gatt.getService(fira) != null)}")
        }
    }
    @Suppress("DEPRECATION") // Same overload on Android 13 through 17.
    val gatt = peer.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE) ?: return null
    return try {
        withTimeoutOrNull(10_000) { result.await() }
    } finally {
        result.cancel()
        runCatching { gatt.close() }
    }
}

@Composable
internal fun CaseProbe(device: AppleDevice) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var report by remember(device) { mutableStateOf<CaseReport<BluetoothDevice>?>(null) }
    var request by remember(device) { mutableStateOf<CaseReport<BluetoothDevice>?>(null) }
    var summary by remember(device) { mutableStateOf<String?>(null) }
    val failed = stringResource(R.string.case_failed)
    LaunchedEffect(device, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            try {
                device.caseAdvertisements.collectLatest { scan ->
                    val now = SystemClock.elapsedRealtimeNanos()
                    val sample = CaseReport.next(report, scan.device, scan.timestampNanos, now, scan.isConnectable)
                        ?: return@collectLatest
                    if (sample.peer != report?.peer) {
                        request = null
                        summary = null
                    }
                    report = sample
                    delay(((sample.time + CaseReport.MAX_AGE - now) / 1_000_000L + 1).coerceAtLeast(0))
                    report = null
                }
            } finally {
                request = null
                report = null
            }
        }
    }
    LaunchedEffect(request) {
        val sample = request ?: return@LaunchedEffect
        summary = try {
            if (sample.ready(SystemClock.elapsedRealtimeNanos())) inspect(context, sample.peer) ?: failed else failed
        } catch (_: SecurityException) {
            failed
        } catch (_: IllegalStateException) {
            failed
        }
        request = null
    }
    val sample = report
    if (sample == null && request == null && summary == null) {
        androidx.compose.runtime.key(device) { NearbyCase() }
        return
    }
    Text(stringResource(when {
        sample == null -> R.string.case_wait
        !sample.connectable -> R.string.case_passive
        !sample.repeated -> R.string.case_confirm
        else -> R.string.case_ready
    }))
    TextButton(enabled = request == null && sample?.ready(SystemClock.elapsedRealtimeNanos()) == true,
        onClick = { summary = null; request = sample }) {
        Text(stringResource(R.string.case_inspect))
    }
    if (request != null) Text("…") else summary?.let { Text(it) }
}
