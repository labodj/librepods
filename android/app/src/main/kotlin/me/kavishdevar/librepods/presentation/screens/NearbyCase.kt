package me.kavishdevar.librepods.presentation.screens

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.os.ParcelUuid
import android.os.SystemClock
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import me.kavishdevar.librepods.R

private val fd44 = ParcelUuid.fromString("0000fd44-0000-1000-8000-00805f9b34fb")

@SuppressLint("MissingPermission")
@Composable
internal fun NearbyCase() {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var active by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf(R.string.case_guide) }
    var direction by remember { mutableIntStateOf(0) }
    var level by remember { mutableStateOf<Int?>(null) }
    var battery by remember { mutableStateOf<Int?>(null) }
    var action by remember { mutableStateOf<(() -> Unit)?>(null) }

    LaunchedEffect(active, owner) {
        if (!active) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val session = CaseSession()
            try {
                message = R.string.case_far
                val scanner = context.getSystemService(BluetoothManager::class.java).adapter?.bluetoothLeScanner
                    ?: throw IllegalStateException()
                val trend = SignalTrend()
                val signal = CaseSignal<BluetoothDevice>()
                val start = SystemClock.elapsedRealtime()
                fun elapsed() = SystemClock.elapsedRealtime() - start
                val chosen = CompletableDeferred<BluetoothDevice?>()
                val callback = object : ScanCallback() {
                    override fun onScanFailed(errorCode: Int) { chosen.complete(null) }
                    override fun onScanResult(callbackType: Int, result: ScanResult) {
                        if (result.scanRecord?.getServiceData(fd44)?.size != 21) return
                        signal.add(result.device, result.timestampNanos / 1_000_000 - start,
                            elapsed(), result.rssi, result.isConnectable)
                        if (signal.ambiguous) chosen.complete(null)
                    }
                }
                val filter = ScanFilter.Builder().setServiceData(fd44, byteArrayOf()).build()
                val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
                val peer = try {
                    scanner.startScan(listOf(filter), settings, callback)
                    while (!chosen.isCompleted && elapsed() < 90_000) {
                        val now = elapsed()
                        if (now >= 6000 && !signal.hasBaseline) break
                        level = signal.level(now)
                        direction = level?.let { trend.update(it, now) } ?: 0
                        val ready = signal.candidate(now) != null
                        message = when {
                            now < 6000 -> R.string.case_far
                            ready -> R.string.case_unverified
                            else -> R.string.case_closer
                        }
                        action = if (!ready) null else ({
                            signal.candidate(elapsed())?.let { chosen.complete(it) }
                        })
                        delay(300)
                    }
                    if (chosen.isCompleted) chosen.await() else null
                } finally {
                    scanner.stopScan(callback)
                    action = null
                    level = null
                }
                if (peer == null || signal.ambiguous || signal.candidate(elapsed()) != peer) {
                    message = when {
                        signal.ambiguous -> R.string.case_multiple
                        !signal.hasBaseline || elapsed() >= 90_000 -> R.string.case_retry
                        else -> R.string.case_failed
                    }
                    return@repeatOnLifecycle
                }
                message = R.string.case_reading
                if (!session.open(context, peer)) throw IllegalStateException()
                battery = session.readBattery()
                message = if (battery == null) R.string.case_battery_failed else R.string.case_unverified_result
            } catch (cancelled: CancellationException) {
                message = R.string.case_guide
                throw cancelled
            } catch (_: IllegalStateException) {
                message = R.string.case_failed
            } catch (_: SecurityException) {
                message = R.string.case_failed
            } finally {
                session.close()
                action = null
                level = null
                active = false
                if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    battery = null
                    message = R.string.case_guide
                }
            }
        }
    }
    Text(stringResource(message))
    level?.let { Text(stringResource(R.string.case_strength, it)) }
    level?.let { SignalGauge(it, direction) }
    battery?.let { Text(androidx.compose.ui.res.stringArrayResource(R.array.case_levels)[it]) }
    action?.let { TextButton(onClick = it) { Text(stringResource(R.string.case_read)) } }
    TextButton(onClick = {
        battery = null
        message = R.string.case_guide
        active = !active
    }) { Text(stringResource(if (active) android.R.string.cancel else R.string.case_scan)) }
}
