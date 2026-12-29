package com.nervtech.sos.core

import java.util.Base64
import java.util.UUID

/**
 * Transport-independent relay logic: validate, dedup, expire, route, forward, ACK.
 * A "link" is whatever a transport calls one neighbour ("n:<endpoint>", "lan"); "" means created here.
 * Not thread-safe: call from one thread.
 */
class Router(private val myDevice: String, private val isAdmin: Boolean, private val key: ByteArray,
    private val publicKey: String = "", // an admin's, sent in its beacons
    /** Admin device id -> public key, heard latest last. Voice messages are encrypted to one of these. */
    val adminKeys: MutableMap<String, String> = LinkedHashMap(),
) {

    sealed interface Event {
        data class Drop(val reason: String) : Event
        /** Send [ack] on [link], the one the SOS came in on. */
        data class SosForAdmin(val sos: Packet, val ack: Packet, val link: String) : Event
        data class AckForMe(val ack: Packet) : Event
        /** Send [packet] on link [to]; null = every link except the one it came in on. */
        data class Relayed(val packet: Packet, val to: String? = null) : Event
        /** All chunks arrived. [first] is chunk 0; [callId] is set when the clip belongs to a call. */
        class VoiceForMe(val first: Packet, val audio: ByteArray, val ack: Packet, val link: String, val callId: String) : Event
        /** A text for this phone. */
        data class ReplyForMe(val reply: Packet, val ack: Packet, val link: String) : Event
        /**
         * A ring, accept, hang-up, "taken" or switch to push-to-talk for this phone. [from] is the originating device id.
         * [ack] (ring for an admin) goes back on [link]; [relay] must also be passed on; [chosen] is set for "taken".
         */
        data class CallSignal(
            val callId: String, val action: String, val from: String, val sender: String,
            val link: String = "", val ack: Packet? = null, val relay: Relayed? = null, val chosen: String = "",
            val publicKey: String = "", val voice: Int = 0, // live voice protocol offered or chosen; 0 = none
        ) : Event
        /** [prev] is the audio of packet seq - 1 again, in case that one was lost. */
        class CallAudio(val callId: String, val from: String, val seq: Int, val data: ByteArray, val prev: ByteArray) : Event
        /** Consumed, nothing to do: a voice chunk waiting for the rest, or the ACK of our own ring. */
        data object Partial : Event
    }

    /** A stored packet awaiting ACK: [from] is the link it came in on, [next] when to send it again. */
    class Pending(val packet: Packet, val from: String, var next: Long, var resends: Int = 0)

    data class Due(val packet: Packet, val except: String)

    private class Route(val link: String, val hops: Int, val at: Long)

    /** Passes live voice on for calls that are not this phone's. */
    val voice = VoiceRelay()

    /** Set while this phone is in a call, so a ring for "any admin" passes it by to another one. */
    var busy = false

    private val seen = HashMap<String, Long>()          // packet key -> expiresAt
    private val pending = HashSet<String>()             // my own SOS, voice and reply ids still awaiting ACK
    private val ackCache = HashMap<String, Packet>()    // ackFor -> ACK, ready to be sent again
    private val routes = HashMap<String, Route>()       // device id -> next link
    private val admins = HashMap<String, Long>()        // device id -> beacon valid until
    private val ended = HashSet<Pair<String, String>>() // callId to the device that hung up
    private val taken = HashSet<String>()               // callIds answered by one admin
    private var clock = 0L                              // last time seen, for route()
    /** Packets re-sent with backoff until acknowledged or expired. Never holds ACKs, beacons or audio. */
    val outbox = LinkedHashMap<String, Pending>()

    // --- routes

    private fun live(r: Route) = clock - r.at <= ROUTE_MS

    /** Link towards [dest], or null: flood. */
    fun route(dest: String): String? = routes[dest]?.takeIf(::live)?.link

    /** Device id and hop count of the closest admin heard by beacon. */
    fun nearestAdmin(): Pair<String, Int>? = admins.filterValues { it >= clock }.keys
        .mapNotNull { id -> routes[id]?.takeIf(::live)?.let { id to it.hops } }
        .minWithOrNull(compareBy({ it.second }, { it.first }))

    fun linkDown(link: String) {
        routes.values.removeAll { it.link == link }
        voice.linkDown(link)
    }

    /** Forget the way to [dest] so the next packets flood. */
    fun dropRoute(dest: String) {
        routes.remove(dest)
    }

    private fun learn(p: Packet, from: String) {
        val origin = p.path.firstOrNull() ?: return
        if (origin == myDevice || from.isEmpty()) return
        val old = routes[origin]?.takeIf(::live)
        // Fewer hops wins while a route is live. Audio arrives constantly, so a route silent for a while
        // during a call is broken and may be replaced by a longer one.
        if (old == null || old.link == from || p.path.size < old.hops ||
            (p.type == Packet.AUDIO && clock - old.at > AUDIO_ROUTE_STALE_MS)
        ) routes[origin] = Route(from, p.path.size, clock)
    }

    private fun adminHint() = nearestAdmin()?.first ?: ANY_ADMIN

    /** The admin to encrypt a voice message to: the closest one, else the last one whose key was heard. */
    fun voiceAdmin(): Pair<String, String>? =
        (nearestAdmin()?.first?.takeIf { it in adminKeys } ?: adminKeys.keys.lastOrNull())
            ?.let { it to adminKeys.getValue(it) }

    // --- creating

    private fun packet(
        type: String, id: String, sender: String, msg: String, to: String, now: Long, ttl: Long = TTL_MS,
        ackFor: String? = null, loc: String = "",
    ) = Packet(
        id = id, type = type, sender = sender, createdAt = now, expiresAt = now + ttl,
        msg = msg, ackFor = ackFor, path = listOf(myDevice), loc = loc, to = to,
    ).signed(key).also { clock = now; seen[it.key] = it.expiresAt }

    private fun store(p: Packet, from: String) {
        outbox[p.key] = Pending(p, from, clock + FIRST_RESEND_MS)
    }

    fun newSos(sender: String, msg: String, now: Long, id: String = UUID.randomUUID().toString(), loc: String = ""): Packet {
        clock = now
        val p = packet(Packet.SOS, id, sender, msg, adminHint(), now, SOS_TTL_MS, loc = loc)
        pending += id
        store(p, "")
        return p
    }

    fun isPending(id: String) = id in pending

    /** My text [id] was acknowledged over an IoT relay: stop re-sending it on the mesh. */
    fun settle(id: String) {
        pending.remove(id)
        outbox.remove("${Packet.REPLY}:$id")
    }

    /** This phone's own hang-ups that are still being re-sent. */
    fun hangUps(): List<Packet> =
        outbox.values.map { it.packet }.filter { it.type == Packet.CALL && it.id.endsWith(".$END.$myDevice") }

    /**
     * Chunk ids are "<voiceId>.<index>"; the ACK and [isPending] use the voiceId.
     * For any admin, unless [target] and [callId] name the other end of a call.
     */
    fun newVoice(
        sender: String, audio: ByteArray, now: Long, voiceId: String = UUID.randomUUID().toString(), loc: String = "",
        target: String = "", callId: String = "",
    ): List<Packet> {
        clock = now
        val to = target.ifEmpty { adminHint() } // one admin for the whole clip
        pending += voiceId
        return Voice.split(audio, callId).mapIndexed { i, body ->
            packet(Packet.VOICE, "$voiceId.$i", sender, body, to, now, loc = if (i == 0) loc else "").also { store(it, "") }
        }
    }

    /** A text to the phone [to] (a device id or [ANY_ADMIN]). */
    fun newReply(sender: String, to: String, text: String, now: Long, id: String = UUID.randomUUID().toString()): Packet {
        val p = packet(Packet.REPLY, id, sender, text, to, now)
        pending += id
        store(p, "")
        return p
    }

    /**
     * Signals are re-sent from the outbox for [CALL_TTL_MS], so a lost ring or hang-up still arrives.
     * [target] is a device id or [ANY_ADMIN]. "taken" names the [chosen] admin.
     */
    fun newSignal(
        sender: String, action: String, target: String, callId: String, now: Long, chosen: String = "",
        publicKey: String = "", // ring and accept carry the caller's and the callee's
        voice: Int = 0, // ring: protocol the caller can speak; accept: the one the callee chose. Only with a key
    ): Packet {
        clock = now
        val to = if (action == RING && target == ANY_ADMIN) adminHint() else target
        val arg = if (action == TAKEN) chosen else target
        // An app that does not know the last field ignores it.
        val msg = "$action:$arg" + (if (publicKey.isEmpty()) "" else ":$publicKey" + if (voice > 0) ":$voice" else "")
        val p = packet(Packet.CALL, "$callId.$action.$myDevice", sender, msg, to, now, CALL_TTL_MS)
        settle(callId, action, myDevice)
        store(p, "")
        return p
    }

    /** Live audio is sent and forwarded once, never stored: late audio is worthless. */
    fun newAudio(
        sender: String, target: String, callId: String, seq: Int, data: ByteArray, now: Long, prev: ByteArray = ByteArray(0),
    ): Packet {
        val b64 = Base64.getEncoder()
        val msg = "$target:${b64.encodeToString(data)}.${b64.encodeToString(prev)}"
        return packet(Packet.AUDIO, "$callId.$myDevice.$seq", sender, msg, target, now, AUDIO_TTL_MS)
    }

    /** Admins only, every [BEACON_MS]: lets others find the closest admin. Sent once, never stored. */
    fun newBeacon(now: Long): Packet? =
        if (!isAdmin) null
        else packet(Packet.BEACON, UUID.randomUUID().toString(), "admin@$myDevice", publicKey, "", now, CALL_TTL_MS)

    private fun newAck(forId: String, to: String, now: Long): Packet {
        val who = if (isAdmin) "admin" else "user"
        val ack = packet(Packet.ACK, UUID.randomUUID().toString(), "$who@$myDevice", "received", to, now, ackFor = forId)
        ackCache[forId] = ack
        return ack
    }

    /** The admin could not keep what it acknowledged: forget the ACK so a re-send is handled again. */
    fun discardAck(forId: String) {
        ackCache.remove(forId)
        seen.keys.removeAll { it == "${Packet.SOS}:$forId" || it.startsWith("${Packet.VOICE}:$forId.") }
    }

    // --- sending again

    /** On a slow link an SOS must not wait behind a voice clip of up to 64 packets. */
    private fun rank(e: Pending) = when (e.packet.type) { Packet.SOS -> 0; Packet.VOICE -> 2; else -> 1 }

    /** Stored packets whose re-send time has come; send each by flooding, but not on [Due.except]. */
    fun due(now: Long): List<Due> {
        clock = now
        return outbox.values.filter { now >= it.next && now <= it.packet.expiresAt }.sortedBy(::rank).map {
            it.next = now + BACKOFF_MS.getOrElse(it.resends++) { MAX_BACKOFF_MS }
            Due(it.packet, it.from)
        }
    }

    /** Everything a newly connected link should get at once. */
    fun pendingFor(link: String): List<Packet> = outbox.values.filter { it.from != link }.sortedBy(::rank).map { it.packet }

    // --- receiving

    // An answer stops the ring repeating; a hang-up stops what concerns the phone that hung up, not the whole
    // call: another admin declining must not cut the call that was accepted.
    private fun settle(callId: String, action: String, by: String) {
        val prefix = "${Packet.CALL}:$callId."
        when (action) {
            END -> {
                ended += callId to by
                outbox.entries.removeAll { (k, e) ->
                    k.startsWith(prefix) && !k.startsWith("$prefix$END.") && !k.startsWith("$prefix$TAKEN.") &&
                        (e.packet.path.first() == by || e.packet.to == by)
                }
            }
            ACCEPT, TAKEN -> {
                if (action == TAKEN) taken += callId
                outbox.keys.removeAll { it.startsWith("$prefix$RING.") || it.startsWith("$prefix$PROBE.") }
            }
        }
    }

    private fun forMe(to: String) = to == myDevice || (to == ANY_ADMIN && isAdmin)

    private fun onward(p: Packet) = p.copy(path = p.path + myDevice)

    private fun forward(p: Packet, from: String, keep: Boolean): Event {
        val fwd = onward(p)
        if (keep) store(fwd, from)
        return Event.Relayed(fwd, route(p.to)?.takeIf { it != from })
    }

    private fun receiveCall(p: Packet, from: String, now: Long): Event {
        val callId = p.id.substringBefore('.')
        val origin = p.path.first()
        if (p.type == Packet.AUDIO) {
            if (callId to origin in ended || callId to p.to in ended) return Event.Drop("call ended")
            if (!forMe(p.to)) return forward(p, from, keep = false)
            val seq = p.id.substringAfterLast('.').toIntOrNull() ?: return Event.Drop("bad call packet")
            val (data, prev) = runCatching { p.msg.substringAfter(':').split('.').map { Base64.getDecoder().decode(it) } }
                .getOrNull()?.takeIf { it.size == 2 } ?: return Event.Drop("bad call packet")
            return Event.CallAudio(callId, origin, seq, data, prev)
        }
        val parts = p.msg.split(':')
        val action = parts[0]
        val arg = parts.getOrElse(1) { "" }
        val mine = when (action) {
            // msg says what the caller wants, "to" only says which way to go: any admin that gets the ring takes it.
            RING -> if (arg == ANY_ADMIN) isAdmin && !busy else p.to == myDevice
            ACCEPT, END, PTT, PROBE -> forMe(p.to)
            TAKEN -> isAdmin
            else -> return Event.Drop("bad call packet")
        }
        if (action == RING && callId to origin in ended) return Event.Drop("call ended")
        if (action == RING && callId in taken) return Event.Drop("call answered")
        settle(callId, action, origin)
        if (!mine) return forward(p, from, keep = true)
        return Event.CallSignal(
            callId, action, origin, p.sender, from,
            // The ACK stops the ring being flooded on to other admins.
            ack = if (action == RING && arg == ANY_ADMIN) newAck(p.id, origin, now) else null,
            relay = if (p.to == ANY_ADMIN && (action == END || action == TAKEN)) forward(p, from, keep = true) as? Event.Relayed else null,
            chosen = if (action == TAKEN) arg else "",
            publicKey = parts.getOrElse(2) { "" }, voice = parts.getOrNull(3)?.toIntOrNull() ?: 0,
        )
    }

    fun receive(p: Packet, from: String, now: Long): Event {
        if (!p.macValid(key)) return Event.Drop("bad signature")
        if (now > p.expiresAt + CLOCK_SKEW_MS) return Event.Drop("expired")
        val origin = p.path.firstOrNull() ?: return Event.Drop("no path")
        clock = now
        // Before the duplicate check: the first copy may have come over Wi-Fi, which carries no live voice.
        if (p.type == Packet.CALL && from.isNotEmpty() && from != LAN_LINK && myDevice !in p.path && p.msg.startsWith("$RING:")) {
            voice.ring(p.id.substringBefore('.'), from)
        }
        // Already acknowledged: whoever is still sending it missed the ACK, so hand it back that way.
        if (p.type != Packet.ACK) {
            val ackId = if (p.type == Packet.VOICE) p.id.substringBefore('.') else p.id
            ackCache[ackId]?.let { seen[p.key] = p.expiresAt; return Event.Relayed(it, from) }
        }
        if (p.key in seen) return Event.Drop("duplicate")
        seen[p.key] = p.expiresAt
        learn(p, from)

        return when (p.type) {
            Packet.CALL, Packet.AUDIO -> receiveCall(p, from, now)
            Packet.ACK -> receiveAck(p, from)
            Packet.BEACON -> {
                val id = p.sender.substringAfterLast('@')
                // An admin that just appeared (a phone joining the Wi-Fi has no connect event) gets waiting SOS now.
                if ((admins[id] ?: 0) < now) outbox.values
                    .filter { it.packet.type == Packet.SOS || it.packet.type == Packet.VOICE }.forEach { it.next = now }
                admins[id] = now + ROUTE_MS
                if (p.msg.isNotEmpty()) { adminKeys.remove(id); adminKeys[id] = p.msg }
                forward(p, from, keep = false)
            }
            Packet.SOS ->
                if (isAdmin) Event.SosForAdmin(p, newAck(p.id, origin, now), from) else forward(p, from, keep = true)
            Packet.REPLY ->
                if (forMe(p.to)) Event.ReplyForMe(p, newAck(p.id, origin, now), from) else forward(p, from, keep = true)
            Packet.VOICE -> receiveVoice(p, from, now)
            else -> Event.Drop("unknown type")
        }
    }

    private fun receiveAck(p: Packet, from: String): Event {
        val id = p.ackFor ?: return Event.Drop("bad ack")
        ackCache[id] = onward(p)
        // This SOS, clip, reply or ring no longer needs re-sending.
        outbox.keys.removeAll {
            it == "${Packet.SOS}:$id" || it == "${Packet.REPLY}:$id" || it == "${Packet.CALL}:$id" ||
                it.startsWith("${Packet.VOICE}:$id.")
        }
        if (p.to != myDevice) return forward(p, from, keep = false)
        return when {
            pending.remove(id) -> Event.AckForMe(p)
            id.endsWith(".$RING.$myDevice") -> Event.Partial
            else -> Event.Drop("already acknowledged")
        }
    }

    private val partial = HashMap<String, Array<Pair<Packet, ByteArray>?>>() // clips for this phone: voiceId -> chunks

    private fun receiveVoice(p: Packet, from: String, now: Long): Event {
        val c = Voice.parse(p) ?: return Event.Drop("bad voice chunk")
        // A message is encrypted for one admin, so another admin passes it on.
        val mine = if (c.callId.isEmpty()) isAdmin && (p.to == myDevice || p.to == ANY_ADMIN) else p.to == myDevice
        if (!mine) return forward(p, from, keep = true)
        val parts = partial.getOrPut(c.voiceId) { arrayOfNulls(c.total) }
        if (parts.size != c.total) return Event.Drop("bad voice chunk")
        parts[c.index] = p to c.data
        val all = parts.filterNotNull()
        if (all.size < c.total) return Event.Partial
        partial.remove(c.voiceId)
        val audio = ByteArray(all.sumOf { it.second.size })
        all.fold(0) { at, (_, d) -> d.copyInto(audio, at); at + d.size }
        val first = all[0].first
        return Event.VoiceForMe(first, audio, newAck(c.voiceId, first.path.first(), now), from, c.callId)
    }

    fun prune(now: Long) {
        clock = now
        seen.values.removeAll { now > it + CLOCK_SKEW_MS }
        outbox.values.removeAll { now > it.packet.expiresAt }
        ackCache.values.removeAll { now > it.expiresAt }
        routes.values.removeAll { !live(it) }
        admins.values.removeAll { now > it }
        partial.values.removeAll { parts -> parts.filterNotNull().all { now > it.first.expiresAt } }
    }

    companion object {
        const val RING = "ring"
        const val ACCEPT = "accept"
        const val END = "end"
        const val TAKEN = "taken"
        /** The link is too weak for live audio: both ends go on with recorded clips. */
        const val PTT = "ptt"
        /** The callee's key, sent before it answers, to check that live voice gets through the relays. */
        const val PROBE = "probe"
        const val LAN_LINK = "lan"
        const val ANY_ADMIN = "admin"
        const val CALL_TTL_MS = 30_000L
        const val AUDIO_TTL_MS = 5_000L
        const val TTL_MS = 15 * 60_000L
        /** An SOS is worth delivering late, so it is re-sent longer than anything else. */
        const val SOS_TTL_MS = 60 * 60_000L
        const val BEACON_MS = 10_000L
        const val ROUTE_MS = 35_000L
        const val AUDIO_ROUTE_STALE_MS = 3_000L
        /** No ACK after this long: send again, flooding. */
        const val FIRST_RESEND_MS = 5_000L
        private val BACKOFF_MS = listOf(3_000L, 6_000L, 12_000L, 24_000L) // gaps after the first re-send
        const val MAX_BACKOFF_MS = 60_000L
        // shortcut: offline phones' clocks can drift; a fixed leeway is enough for a demo, use relative TTLs for deployment
        const val CLOCK_SKEW_MS = 2 * 60_000L
        // shortcut: one shared HMAC key baked into the APK proves integrity only against outsiders without the APK;
        // replace with per-officer key pairs (spec §25) before any real deployment
        val SHARED_KEY = "nervtech-prototype-shared-key-v1".toByteArray()
    }
}
