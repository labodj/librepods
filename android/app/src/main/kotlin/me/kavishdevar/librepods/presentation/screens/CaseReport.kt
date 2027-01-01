package me.kavishdevar.librepods.presentation.screens

// Never carry a candidate across a change of advertiser or a stale scan.
internal class CaseReport<T>(val peer: T, val time: Long, val connectable: Boolean, val repeated: Boolean) {
    fun ready(now: Long) = repeated && connectable && now - time in 0..MAX_AGE

    companion object {
        const val MAX_AGE = 6_000_000_000L

        fun <T> next(old: CaseReport<T>?, peer: T, time: Long, now: Long, connectable: Boolean): CaseReport<T>? {
            if (time <= (old?.time ?: 0L) || now - time !in 0..MAX_AGE) return old
            val repeated = old != null && old.peer == peer && old.connectable && time - old.time <= MAX_AGE
            return CaseReport(peer, time, connectable, repeated)
        }
    }
}
