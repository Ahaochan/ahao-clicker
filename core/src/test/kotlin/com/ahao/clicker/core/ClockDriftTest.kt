package com.ahao.clicker.core

import org.junit.Assert.*
import org.junit.Test

class ClockDriftTest {
    private val epoch = 1_790_000_000_000L
    private fun oscillator(realMillis: Long, ppm: Long) = realMillis + realMillis * ppm / 1_000_000

    @Test fun `periodic samples bound oscillator drift over seven virtual days`() {
        for (ppm in listOf(-200L, 200L)) {
            val time = SyncedTime()
            for (minute in 0L..7 * 24 * 60) {
                val real = minute * 60_000
                val elapsed = oscillator(real, ppm)
                assertTrue(time.accept(epoch + real, elapsed, elapsed))
                for (delay in listOf(0L, 871L, 32_917L, 59_999L)) {
                    val observed = time.snapshot(oscillator(real + delay, ppm), -99)
                        .now(oscillator(real + delay, ppm))
                    assertTrue(kotlin.math.abs(observed - (epoch + real + delay)) <= 12)
                }
            }
        }
    }

    @Test fun `no synchronization cannot guarantee accuracy and recovery replaces accumulated error`() {
        val time = SyncedTime()
        time.accept(epoch, 0, 0)
        val real = 24 * 60 * 60_000L
        val drifted = oscillator(real, 200)
        assertEquals(17_280, time.snapshot(drifted, 0).now(drifted) - (epoch + real))
        assertTrue(time.accept(epoch + real, drifted, drifted))
        assertEquals(epoch + real, time.snapshot(drifted, 0).now(drifted))
        // An invalid network response must not overwrite the last accepted reference.
        assertFalse(time.accept(0, drifted, drifted + 1))
        assertEquals(epoch + real + 123, time.snapshot(drifted + 123, Long.MAX_VALUE).now(drifted + 123))
    }

    @Test fun `suspended refresh catches up from elapsed anchor without tick accumulation`() {
        val time = SyncedTime()
        time.accept(epoch, 100, 100)
        // No update for eight hours, as with a stalled UI; elapsedRealtime includes that duration.
        val elapsed = 100 + 8 * 60 * 60_000L + 871
        assertEquals(epoch + elapsed - 100, time.snapshot(elapsed, -86_400_000).now(elapsed))
    }

    @Test fun `high RTT spike does not overwrite clean anchor while lower RTT and clock steps recover`() {
        val time = SyncedTime()
        // Normal ~116ms baseline sample.
        assertTrue(time.accept(epoch + 1_000, 1_000, 1_116))
        // Asymmetric 465ms RTT spike carrying +168ms apparent advance must be filtered without marking invalid.
        assertTrue(time.accept(epoch + 61_000 + 168, 60_800, 61_265))
        assertEquals(epoch + 60_942, time.snapshot(61_000, 0).now(61_000))
        val cleanBefore = epoch + 1_000 + (62_000 - 1_058)
        assertEquals(cleanBefore, time.snapshot(62_000, 0).now(62_000))

        // Normal 110ms sample replaces the baseline cleanly.
        assertTrue(time.accept(epoch + 121_000, 120_945, 121_055))
        assertEquals(epoch + 121_000, time.snapshot(121_000, 0).now(121_000))

        // Real +4000ms source step at normal 130ms RTT updates immediately despite 110ms anchor.
        assertTrue(time.accept(epoch + 126_000, 121_935, 122_065))
        assertEquals(epoch + 126_000, time.snapshot(122_000, 0).now(122_000))
    }

    @Test fun `cold start spike recovers immediately on first normal sample and burst keeps min RTT`() {
        val time = SyncedTime()
        assertTrue(time.accept(epoch + 500, 100, 565)) // 465ms initial spike
        assertTrue(time.accept(epoch + 1_000, 945, 1_055)) // 110ms normal sample recovers immediately
        assertEquals(epoch + 1_000, time.snapshot(1_000, 0).now(1_000))

        // Burst within 2 seconds: slightly noisier 150ms sample must not overwrite 110ms anchor, 80ms replaces it.
        assertTrue(time.accept(epoch + 2_030, 1_925, 2_075))
        assertEquals(epoch + 2_000, time.snapshot(2_000, 0).now(2_000))
        assertTrue(time.accept(epoch + 3_000, 2_960, 3_040))
        assertEquals(epoch + 3_000, time.snapshot(3_000, 0).now(3_000))
    }

    @Test fun `sustained higher RTT network replaces aging anchor once drift bound crosses`() {
        val time = SyncedTime()
        assertTrue(time.accept(epoch, 100, 200)) // 100ms RTT -> 50ms bound
        // Window rolls over with 8 samples at 140ms RTT; after 300s (60ms drift -> 110ms > 70ms), 140ms takes over.
        var at = 10_000L
        repeat(8) {
            assertTrue(time.accept(epoch + at + 20, at, at + 140))
            at += 10_000L
        }
        assertEquals(epoch + 80_000, time.snapshot(80_150, 0).now(80_150))
        val agedAt = 310_000L
        assertTrue(time.accept(epoch + agedAt + 20, agedAt, agedAt + 140))
        assertEquals(epoch + agedAt + 20, time.snapshot(agedAt + 70, 0).now(agedAt + 70))
    }

    @Test fun `ntp receipt path filters network RTT spikes while preserving receipt epoch`() {
        val time = SyncedTime()
        assertTrue(time.acceptAtReceipt(epoch + 1_000, 30, 1_000))
        assertTrue(time.acceptAtReceipt(epoch + 61_200, 450, 61_000))
        assertEquals(epoch + 61_000, time.snapshot(61_000, 0).now(61_000))
    }
}
