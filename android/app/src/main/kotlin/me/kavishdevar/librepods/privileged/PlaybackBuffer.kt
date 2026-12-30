package me.kavishdevar.librepods.privileged

import android.content.Context
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.utils.MediaController

internal object PlaybackBuffer {
    fun supports(model: String?) = model == "A3063" || model == "A3064" || model == "A3065"

    private fun preferences(context: Context) =
        context.getSharedPreferences("playback_buffer", Context.MODE_PRIVATE)

    fun selected(context: Context, address: String) = preferences(context).getInt(address, 150)

    private var restored: Pair<String, Int>? = null

    @Synchronized
    fun disconnected(address: String) {
        if (restored?.first == address) restored = null
    }

    // Serialize a manual choice with a delayed reconnect. Never cache an unconfirmed device reading.
    @Synchronized
    fun request(context: Context, address: String, choice: Int?, connection: Int? = null, send: (Int) -> Boolean): Boolean {
        val ms = choice ?: selected(context, address)
        if (ms != 30 && ms != 60 && choice != 150) return false
        val session = connection?.let { address to it }
        if (session != null && restored == session) return false
        if (!MediaController.isMediaRoutedTo(MacAddress(address)) ||
            PrivilegedClient.request { it.idleAac(address) } != true || !send(ms)) return false
        if (session != null) restored = session
        if (choice != null) {
            val edit = preferences(context).edit()
            if (ms == 150) edit.remove(address) else edit.putInt(address, ms)
            edit.apply()
        }
        return true
    }
}
