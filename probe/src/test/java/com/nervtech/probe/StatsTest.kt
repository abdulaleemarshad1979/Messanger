package com.nervtech.probe

import org.junit.Assert.assertEquals
import org.junit.Test

class StatsTest {
    private fun ms(vararg v: Long) = LongArray(v.size) { v[it] * 1_000_000 }

    @Test fun lossPercentilesAndStall() {
        // 4 sent every 60 ms; #2 lost, #3 arrives late after a stall.
        assertEquals(
            "sent=4 back=3 loss=25.0% rtt_ms p50=20 p95=300 p99=300 max=300 longest_gap_ms=400",
            summarize(ms(1000, 1060, 1120, 1180), ms(1010, 1080, 0, 1480)),
        )
    }

    @Test fun phyWindowCountsNumbersOnceAndKeepsASilence() {
        val w = PhyWindow()
        assertEquals("got=0/25 loss=100% longest_gap_ms=- rssi_median=-", w.report(5000, 25))
        w.add(1, -60, 6000); w.add(1, -70, 6100); w.add(2, -80, 6200)
        assertEquals("got=2/25 loss=92% longest_gap_ms=3800 rssi_median=-70", w.report(10000, 25))
        assertEquals("got=0/25 loss=100% longest_gap_ms=8800 rssi_median=-", w.report(15000, 25))
    }

    @Test fun nothingBack() {
        assertEquals(
            "sent=2 back=0 loss=100.0% rtt_ms p50=- p95=- p99=- max=- longest_gap_ms=0",
            summarize(ms(1, 2), LongArray(2)),
        )
    }
}
