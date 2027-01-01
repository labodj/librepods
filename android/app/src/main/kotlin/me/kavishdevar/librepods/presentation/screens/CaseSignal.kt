package me.kavishdevar.librepods.presentation.screens

// A change in signal strength indicates proximity, not ownership.
internal class CaseSignal<T : Any> {
    private val baseline = mutableListOf<Int>()
    private val recent = ArrayDeque<Pair<Long, Int>>()
    private var last = -1L
    private var connectable = false
    private var peer: T? = null
    var ambiguous = false
        private set

    fun add(device: T, time: Long, now: Long, rssi: Int, canConnect: Boolean) {
        if (time < 0 || now - time !in 0L..1500 || rssi !in -127..-1) return
        if (peer != null && peer != device) ambiguous = true
        if (ambiguous || time <= last) return
        peer = device
        last = time
        connectable = canConnect
        if (time < 6000) baseline.add(rssi) else recent.addLast(time to rssi)
    }

    private fun List<Int>.median() = sorted()[size / 2]

    fun level(now: Long): Int? {
        while (recent.isNotEmpty() && now - recent.first().first > 2500) recent.removeFirst()
        if (ambiguous || now - last !in 0L..1500 || recent.size < 4) return null
        return recent.map { it.second }.median()
    }

    val hasBaseline get() = baseline.size >= 4

    fun candidate(now: Long): T? {
        if (!connectable || !hasBaseline || now >= 90_000) return null
        val current = level(now) ?: return null
        return peer?.takeIf { current >= -50 && current - baseline.median() >= 12 }
    }
}

internal object CaseDult {
    fun batteryLevel(frame: ByteArray): Int? {
        if (frame.size != 3 || frame[0] != 0x0c.toByte() || frame[1] != 0x08.toByte()) return null
        return frame[2].toInt().takeIf { it in 0..3 }
    }
}
