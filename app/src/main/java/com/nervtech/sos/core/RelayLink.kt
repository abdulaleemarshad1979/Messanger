package com.nervtech.sos.core

/**
 * What to advertise to the relays and when (docs/RELAY_BLE.md): one frame at a time, ACKs before texts, retry until
 * the frame confirm, then wait for the end-to-end ACK. The 20-byte SOS is not queued here: the caller calls
 * [interrupt] instead of [current] while one is on air. Not thread-safe.
 */
class RelayLink(private val now: () -> Long, private val jitter: () -> Double = { Math.random() }) {
    private class Item(
        val textId: String?, val ackedId: String?, val frameId: String, val expiresAt: Long, val make: (Int) -> ByteArray,
    ) {
        var attempt = 0
        var bytes = make(0)
        var nextAt = 0L
        var pause = FIRST_PAUSE_MS
        var taken = false // a relay has it: waiting for the end-to-end ACK
    }

    private val queue = LinkedHashMap<String, Item>()
    private var onAir: Item? = null
    private var airUntil = 0L
    private val ackedAt = LinkedHashMap<String, Long>() // id -> when a relay took our last ACK of it
    private val seen = LinkedHashSet<String>()          // ids received

    val idle get() = queue.isEmpty()

    /** A TEXT whose frame id is [id]. [frame] builds it for an attempt number. */
    fun sendText(id: String, expiresAt: Long, frame: (Int) -> ByteArray) {
        queue[id] = Item(id, null, id, expiresAt, frame)
    }

    /**
     * An end-to-end ACK of [ackedId] in a frame with a new [frameId]. Dropped while one is still queued, or just after
     * a relay took one: a relay shows the same message many times.
     */
    fun sendAck(ackedId: String, frameId: String, expiresAt: Long, frame: (Int) -> ByteArray) {
        val key = "ack$ackedId"
        if (key in queue || now() - (ackedAt[ackedId] ?: -ACK_GAP_MS) < ACK_GAP_MS) return
        queue[key] = Item(null, ackedId, frameId, expiresAt, frame)
    }

    /** A relay's frame confirm. Returns the id of the TEXT it took, the first time only per try. */
    fun confirmed(frameId: String): String? {
        val (key, item) = queue.entries.firstOrNull { it.value.frameId == frameId && !it.value.taken }?.toPair() ?: return null
        if (onAir === item) onAir = null
        if (item.textId == null) {
            queue.remove(key)
            ackedAt[item.ackedId!!] = now()
            if (ackedAt.size > MEMORY) ackedAt.remove(ackedAt.keys.first())
            return null
        }
        item.taken = true
        item.nextAt = now() + E2E_WAIT_MS
        item.pause = FIRST_PAUSE_MS
        return item.textId
    }

    /** The end-to-end ACK of the TEXT [id] arrived, by either route. False if it was not waiting. */
    fun acked(id: String): Boolean {
        val item = queue.remove(id) ?: return false
        if (onAir === item) onAir = null
        return true
    }

    /** True the first time [id] is received. */
    fun firstSight(id: String): Boolean {
        if (!seen.add(id)) return false
        if (seen.size > MEMORY) seen.remove(seen.first())
        return true
    }

    /** Drops what has outlived its time and returns the ids of the texts among it. */
    fun expire(): List<String> {
        val gone = queue.filterValues { now() >= it.expiresAt }
        gone.keys.forEach { queue.remove(it) }
        if (onAir in gone.values) onAir = null
        return gone.values.mapNotNull { it.textId }
    }

    /** Something more urgent has the radio: the frame on air stays due. */
    fun interrupt() {
        onAir = null
    }

    /** The frame to be advertising now, or null. */
    fun current(): ByteArray? {
        val t = now()
        onAir?.let {
            if (t < airUntil && t < it.expiresAt) return it.bytes
            it.nextAt = t + it.pause + (jitter() * it.pause / 4).toLong() // no confirm: pause, doubling
            it.pause = minOf(it.pause * 2, MAX_PAUSE_MS)
            onAir = null
        }
        val next = queue.values.filter { t >= it.nextAt && t < it.expiresAt }.minByOrNull { if (it.textId == null) 0 else 1 }
            ?: return null
        if (next.taken) { // no end-to-end ACK: a new attempt, or the relay would only absorb the repeat
            next.taken = false
            next.attempt = minOf(next.attempt + 1, 15)
            next.bytes = next.make(next.attempt)
        }
        onAir = next
        airUntil = t + BURST_MS
        return next.bytes
    }

    fun clear() {
        queue.clear(); seen.clear(); ackedAt.clear(); onAir = null
    }

    companion object {
        const val BURST_MS = 5_000L
        const val FIRST_PAUSE_MS = 10_000L
        const val MAX_PAUSE_MS = 60_000L
        const val E2E_WAIT_MS = 60_000L
        const val ACK_GAP_MS = 3_000L
        private const val MEMORY = 200
    }
}
