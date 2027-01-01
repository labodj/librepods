/*
    LibrePods - AirPods liberated from Apple’s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.receivers

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.ParcelUuid
import android.util.Log
import me.kavishdevar.librepods.data.app.LibrePodsIntents
import me.kavishdevar.librepods.services.LibrePodsService
import me.kavishdevar.librepods.services.bluetoothReceiverRegistered

private val AACP_UUID = ParcelUuid.fromString("74ec2172-0bad-4d01-8f77-997b2be0722a")

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return

        val service = Intent(context, LibrePodsService::class.java)
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED -> Unit
            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                if (bluetoothReceiverRegistered) return
                if (intent.getIntExtra(BluetoothDevice.EXTRA_TRANSPORT, BluetoothDevice.TRANSPORT_AUTO) == BluetoothDevice.TRANSPORT_LE) return
                val device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java) ?: return
                if (device.bondState != BluetoothDevice.BOND_BONDED || device.uuids?.contains(AACP_UUID) != true) return
                service.action = BluetoothDevice.ACTION_ACL_CONNECTED
                service.putExtra(LibrePodsIntents.Extras.MAC_ADDRESS, device.address)
            }
            else -> return
        }

        try {
            context.startForegroundService(service)
        } catch (e: RuntimeException) {
            Log.w("BootReceiver", "Cannot start service for ${intent.action}", e)
        }
    }
}
