package com.ahao.clicker.core

import java.net.URI

enum class TimeFormat { HTTP_DATE, JSON_MILLIS, JSON_SECONDS, JD_REQUEST_ID }

enum class BuiltinTimeSource(val host: String, val url: String = "", val field: String = "timestamp", val minimumIntervalMillis: Long = 60_000) {
    ALIYUN("ntp.aliyun.com"), TENCENT("ntp.tencent.com"), CLOUDFLARE("time.cloudflare.com"),
    JD("api.m.jd.com", "https://api.m.jd.com", "X-API-Request-Id", 1_000),
    TAOBAO("acs.m.taobao.com", "https://acs.m.taobao.com/gw/mtop.common.getTimestamp/1.0/", "data.t", 1_000),
    LOCAL(""),
    ;
    val format: TimeFormat get() = when {
        this == JD -> TimeFormat.JD_REQUEST_ID
        url.isEmpty() -> TimeFormat.HTTP_DATE
        else -> TimeFormat.JSON_MILLIS
    }
}

data class TimeSourceConfig(
    val url: String = "",
    val format: TimeFormat = TimeFormat.HTTP_DATE,
    val field: String = "timestamp",
    val intervalMillis: Long = 60_000,
    val builtin: BuiltinTimeSource? = null,
) {
    init {
        if (builtin == null) {
            val uri = URI(url)
            require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null && uri.fragment == null)
        } else {
            require(url == builtin.url)
            if (url.isNotEmpty()) require(format == builtin.format && field == builtin.field)
        }
        require(validInterval(intervalMillis))
        require(format == TimeFormat.HTTP_DATE || field.isNotBlank())
    }
    companion object {
        fun validInterval(value: Long): Boolean = value in 1_000..86_400_000
        fun builtin(source: BuiltinTimeSource, intervalMillis: Long = 60_000) =
            TimeSourceConfig(url = source.url, format = source.format,
                field = source.field, intervalMillis = intervalMillis, builtin = source)
    }
}

/** synced means an explicitly usable reference, including a deliberately selected device clock. */
data class TimeReference(val epochMillis: Long, val elapsedMillis: Long, val synced: Boolean) {
    fun now(elapsed: Long): Long = epochMillis + (elapsed - elapsedMillis)
}

/** RTT midpoint estimate with spike filtering and drift-bounded anchor selection. */
class SyncedTime {
    @Volatile private var reference: TimeReference? = null
    private var activeRtt = 0L
    private val recentRtts = LongArray(RTT_WINDOW_SIZE)
    private var rttCount = 0
    private var rttCursor = 0

    @Synchronized fun reset() {
        reference = null
        activeRtt = 0L
        rttCount = 0
        rttCursor = 0
    }

    @Synchronized fun accept(serverEpochMillis: Long, sentElapsed: Long, receivedElapsed: Long): Boolean {
        val rtt = receivedElapsed - sentElapsed
        if (sentElapsed < 0 || rtt !in 0..MAX_RTT_MILLIS) return false
        return acceptAtAnchor(serverEpochMillis, sentElapsed + rtt / 2, receivedElapsed, rtt)
    }

    /** NTP already interpolates network delay onto receipt time; keep its true network RTT for filtering. */
    @Synchronized fun acceptAtReceipt(serverEpochMillis: Long, networkRttMillis: Long, receivedElapsed: Long): Boolean {
        if (receivedElapsed < 0 || networkRttMillis !in 0..MAX_RTT_MILLIS) return false
        return acceptAtAnchor(serverEpochMillis, receivedElapsed, receivedElapsed, networkRttMillis)
    }

    private fun acceptAtAnchor(serverEpochMillis: Long, anchorElapsed: Long, receivedElapsed: Long, rtt: Long): Boolean {
        if (serverEpochMillis !in 1..253_402_300_799_999) return false
        recentRtts[rttCursor] = rtt
        rttCursor = (rttCursor + 1) % recentRtts.size
        if (rttCount < recentRtts.size) rttCount++
        var minRtt = rtt
        for (i in 0 until rttCount) if (recentRtts[i] < minRtt) minRtt = recentRtts[i]

        val current = reference
        val candidate = TimeReference(serverEpochMillis, anchorElapsed, true)
        if (current == null) {
            reference = candidate
            activeRtt = rtt
            return true
        }
        val age = (receivedElapsed - current.elapsedMillis).coerceAtLeast(0L)
        val activeBound = activeRtt / 2 + age * MAX_DRIFT_PPM / 1_000_000L
        val newHalf = rtt / 2
        val outlierThreshold = maxOf(minRtt * 2, minRtt + SPIKE_MARGIN_MILLIS, MIN_OUTLIER_RTT_MILLIS)
        val isOutlier = rtt > outlierThreshold
        if (isOutlier && activeBound <= newHalf) return true
        val stepMillis = kotlin.math.abs(candidate.now(receivedElapsed) - current.now(receivedElapsed))
        if (rtt <= activeRtt || newHalf <= activeBound ||
            (!isOutlier && stepMillis > newHalf + activeRtt / 2 + STEP_GUARD_MILLIS)
        ) {
            reference = candidate
            activeRtt = rtt
        }
        return true
    }

    fun snapshot(elapsed: Long, deviceEpoch: Long): TimeReference =
        reference ?: TimeReference(deviceEpoch, elapsed, false)

    private companion object {
        const val RTT_WINDOW_SIZE = 8
        const val MAX_RTT_MILLIS = 2_000L
        const val MAX_DRIFT_PPM = 200L
        const val SPIKE_MARGIN_MILLIS = 80L
        const val MIN_OUTLIER_RTT_MILLIS = 100L
        const val STEP_GUARD_MILLIS = 50L
    }
}
