package com.ahao.clicker.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

object MillisecondDigits {
    fun value(hundreds: Int, tens: Int, units: Int): Int {
        require(hundreds in 0..9 && tens in 0..9 && units in 0..9)
        return hundreds * 100 + tens * 10 + units
    }
}

object ClockDigits {
    private val formatter = DateTimeFormatter.ofPattern("HH:mm:ss:SSS")
    fun format(epoch: Long, zone: ZoneId): String = formatter.format(Instant.ofEpochMilli(epoch).atZone(zone))

    fun writeTime(epoch: Long, offsetMillis: Int, out: CharArray, start: Int = 0): Int {
        var ms = Math.floorMod(epoch + offsetMillis.toLong(), 86_400_000L).toInt()
        fun pair(at: Int, value: Int) {
            out[start + at] = ('0'.code + value / 10).toChar()
            out[start + at + 1] = ('0'.code + value % 10).toChar()
        }
        pair(0, ms / 3_600_000); ms %= 3_600_000
        pair(3, ms / 60_000); ms %= 60_000
        pair(6, ms / 1_000); ms %= 1_000
        out[start + 2] = ':'
        out[start + 5] = ':'
        out[start + 8] = ':'
        out[start + 9] = ('0'.code + ms / 100).toChar()
        pair(10, ms % 100)
        return 12
    }
}
