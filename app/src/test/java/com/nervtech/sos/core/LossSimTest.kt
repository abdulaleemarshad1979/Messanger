package com.nervtech.sos.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The app's own router and call code over U-R1-R2-A where every hop loses frames at random. */
class LossSimTest {
    private val key = Router.SHARED_KEY
    private class Heard(val share: Double, val withoutRepair: Double, val switchedAt: Int?)

    /** 60 s of call audio, 160 ms per packet, no radio-level retries. */
    private fun call(loss: Double, seed: Int): Heard {
        val rnd = Random(seed)
        val nodes = listOf("U", "R1", "R2").map { Router(it, false, key) } + Router("A", true, key)
        val rx = AudioIn(0)
        val n = 375
        var heard = 0
        var switched: Int? = null
        for (seq in 0 until n) {
            val now = seq * 160L
            var p = nodes[0].newAudio("u@U", "A", "c1", seq, byteArrayOf(1), now, if (seq == 0) ByteArray(0) else byteArrayOf(2))
            for (i in 1..3) {
                if (rnd.nextDouble() < loss) break
                when (val e = nodes[i].receive(Packet.fromJson(p.toJson())!!, "l", now)) {
                    is Router.Event.Relayed -> p = e.packet
                    is Router.Event.CallAudio -> heard += rx.accept(e.seq, e.data, e.prev).size
                    else -> error("$e")
                }
            }
            if (switched == null && rx.weak(now, 0)) switched = (now / 1000).toInt()
        }
        return Heard(heard / n.toDouble(), rx.got / n.toDouble(), switched)
    }

    @Test fun `call audio over three lossy hops`() {
        for (percent in listOf(0, 1, 2, 5, 10, 20)) {
            val runs = (1..20).map { call(percent / 100.0, it) }
            println("LOSS hop=$percent%% heard=%.1f%% without_repair=%.1f%% switched=${runs.count { it.switchedAt != null }}/20"
                .format(runs.map { it.share }.average() * 100, runs.map { it.withoutRepair }.average() * 100))
            if (percent <= 5) assertTrue(runs.map { it.share }.average() > 0.97)
            if (percent <= 2) assertEquals("a good link stays live", 0, runs.count { it.switchedAt != null })
            if (percent == 20) assertEquals("a bad link always switches", 20, runs.count { it.switchedAt != null })
        }
    }
}
