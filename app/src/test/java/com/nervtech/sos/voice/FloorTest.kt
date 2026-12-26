package com.nervtech.sos.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FloorTest {
    private val low = 1
    private val high = -1 // unsigned: the highest there is

    @Test fun aPeerWhoIsTalkingCannotBeCutOffByEitherSide() {
        for ((me, peer) in listOf(low to high, high to low)) {
            val f = Floor(me)
            assertFalse(f.heard(peer, 0, false, 1000))
            assertFalse(f.press(1100, queued = false))
            assertFalse(f.talking)
            f.heard(peer, 1, true, 1200)
            assertFalse("their audio is still playing", f.press(1200, queued = true))
            assertTrue(f.press(1500, queued = false))
        }
    }

    @Test fun pressingAtOnceLeavesExactlyOneTalker() {
        val a = Floor(low)
        val b = Floor(high)
        assertTrue(a.press(0, false) && b.press(0, false))
        assertTrue(b.heard(low, 0, false, 50))
        assertFalse(a.heard(high, 0, false, 50))
        assertEquals(true to false, a.talking to b.talking)
    }

    @Test fun aLostEndFreesTheFloorAfterSilence() {
        val f = Floor(high)
        f.heard(low, 0, false, 1000)
        assertFalse(f.press(1000 + Floor.SILENCE_MS - 1, false))
        assertTrue(f.press(1000 + Floor.SILENCE_MS, false))
    }

    @Test fun lastPacketsAndReplaysDoNotTakeTheFloor() {
        val f = Floor(high)
        f.heard(low, 5, false, 0)
        assertTrue(f.press(1000, false))
        assertFalse("replayed", f.heard(low, 5, false, 1010))
        assertFalse("older", f.heard(low, 3, false, 1020))
        assertFalse("their burst's last packet, late", f.heard(low, 6, true, 1030))
        assertTrue(f.talking)
    }
}
