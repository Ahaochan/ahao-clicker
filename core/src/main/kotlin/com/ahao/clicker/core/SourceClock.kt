package com.ahao.clicker.core

import java.time.Instant
import java.time.ZoneId

/** A failed/absent source must never be presented as the device's clock. */
object SourceClock {
    fun text(reference: TimeReference, elapsed: Long, deviceEpoch: Long, zone: ZoneId): String? {
        if (!reference.synced) return null
        val epoch = reference.now(elapsed)
        val offsetMillis = zone.rules.getOffset(Instant.ofEpochMilli(epoch)).totalSeconds * 1_000
        val out = CharArray(40)
        val count = write(reference, elapsed, deviceEpoch, offsetMillis, out)
        return String(out, 0, count)
    }

    fun write(reference: TimeReference, elapsed: Long, deviceEpoch: Long, offsetMillis: Int, out: CharArray): Int {
        if (!reference.synced) return 0
        return writeEpoch(reference.now(elapsed), deviceEpoch, offsetMillis, out)
    }

    fun writeEpoch(epoch: Long, deviceEpoch: Long, offsetMillis: Int, out: CharArray): Int {
        var pos = ClockDigits.writeTime(epoch, offsetMillis, out, 0)
        var v = epoch - deviceEpoch
        out[pos++] = '('
        out[pos++] = if (v >= 0) '+' else '-'
        if (v > 0) v = -v
        var digits = 1
        var probe = v / 10
        while (probe < 0) {
            digits++
            probe /= 10
        }
        for (i in digits - 1 downTo 0) {
            out[pos + i] = ('0'.code - (v % 10).toInt()).toChar()
            v /= 10
        }
        pos += digits
        out[pos++] = ')'
        return pos
    }
}
