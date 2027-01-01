package me.kavishdevar.librepods.presentation.screens

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

@SuppressLint("MissingPermission")
internal class CaseSession : BluetoothGattCallback() {
    private val ready = CompletableDeferred<BluetoothGattCharacteristic?>()
    private val written = CompletableDeferred<Boolean>()
    private val battery = CompletableDeferred<Int?>()
    private var control: BluetoothGattCharacteristic? = null
    private var connection: BluetoothGatt? = null

    private fun finish() {
        ready.complete(null)
        written.complete(false)
        battery.complete(null)
    }

    override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        if (status != 0 || newState == BluetoothProfile.STATE_DISCONNECTED) finish()
        else if (newState == BluetoothProfile.STATE_CONNECTED && !ready.isCompleted &&
            !runCatching { gatt.discoverServices() }.getOrDefault(false)) finish()
    }

    override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        if (status != 0 || ready.isCompleted) return finish()
        val channel = gatt.getService(dult)?.getCharacteristic(caseControl) ?: return finish()
        val descriptor = channel.getDescriptor(caseIndications) ?: return finish()
        val flags = BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_INDICATE
        if (channel.properties and flags != flags) return finish()
        control = channel
        val subscribed = runCatching {
            gatt.setCharacteristicNotification(channel, true) &&
                gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE) == 0
        }.getOrDefault(false)
        if (!subscribed) finish()
    }

    override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        if (descriptor.characteristic == control && descriptor.uuid == caseIndications) {
            ready.complete(if (status == 0) control else null)
        }
    }

    override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        if (characteristic == control) written.complete(status == BluetoothGatt.GATT_SUCCESS)
    }

    override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        if (characteristic == control) CaseDult.batteryLevel(value)?.let { battery.complete(it) }
    }

    @Suppress("DEPRECATION")
    suspend fun open(context: Context, peer: BluetoothDevice): Boolean {
        connection = peer.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE) ?: return false
        return withTimeoutOrNull(10_000) { ready.await() } != null
    }

    suspend fun readBattery(): Int? = withTimeoutOrNull(4000) {
        val channel = control ?: return@withTimeoutOrNull null
        // DULT Get_Battery_Level. The indication can arrive before the write callback.
        val status = connection?.writeCharacteristic(channel, byteArrayOf(0x0c, 0x00),
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        if (status == 0 && written.await()) battery.await() else null
    }

    fun close() {
        finish()
        runCatching { connection?.close() }
        connection = null
    }
}
