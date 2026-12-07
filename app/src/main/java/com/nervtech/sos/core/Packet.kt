package com.nervtech.sos.core

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Spec §12 emergency packet, plus the sender position (added in v2). */
data class Packet(
    val v: Int = VERSION,
    val id: String,
    val type: String,          // SOS, VOICE, ACK, CALL (signalling), AUDIO (live call), BEACON or REPLY
    val sender: String,        // "username@deviceId"
    val createdAt: Long,
    val expiresAt: Long,
    val hops: Int,             // remaining hop budget, decremented by each relay
    val msg: String,
    val ackFor: String? = null,
    val path: List<String>,    // device ids: origin first, then each app relay
    val mac: String = "",
    val loc: String = "",      // Loc.encode() of the sender, or empty
    val to: String = "",       // routing target: device id, Router.ANY_ADMIN, or empty for beacons
) {
    val key get() = "$type:$id"

    // hops/path change at every relay, so they are not signed
    private fun signingString() = listOf(v, id, type, sender, createdAt, expiresAt, msg, ackFor ?: "", loc, to).joinToString("|")

    fun signed(k: ByteArray) = copy(mac = hmac(k, signingString()))
    fun macValid(k: ByteArray) =
        mac.isNotEmpty() && MessageDigest.isEqual(mac.toByteArray(), hmac(k, signingString()).toByteArray())

    fun toJson(): String = JSONObject()
        .put("v", v).put("id", id).put("type", type).put("sender", sender)
        .put("createdAt", createdAt).put("expiresAt", expiresAt).put("hops", hops)
        .put("msg", msg).put("ackFor", ackFor ?: JSONObject.NULL)
        .put("path", JSONArray(path)).put("mac", mac).put("loc", loc).put("to", to)
        .toString()

    companion object {
        const val VERSION = 3
        const val SOS = "SOS"
        const val ACK = "ACK"
        const val VOICE = "VOICE"
        const val CALL = "CALL"
        const val AUDIO = "AUDIO"
        const val BEACON = "BEACON"
        const val REPLY = "REPLY"
        private val TYPES = setOf(SOS, ACK, VOICE, CALL, AUDIO, BEACON, REPLY)

        /** Untrusted input from the radio: anything malformed returns null. */
        fun fromJson(s: String): Packet? = runCatching {
            val o = JSONObject(s)
            val p = o.getJSONArray("path")
            Packet(
                v = o.getInt("v"), id = o.getString("id"), type = o.getString("type"),
                sender = o.getString("sender"), createdAt = o.getLong("createdAt"),
                expiresAt = o.getLong("expiresAt"), hops = o.getInt("hops"),
                msg = o.getString("msg").take(4000), // fits a sealed 200-char message
                ackFor = if (o.isNull("ackFor")) null else o.getString("ackFor"),
                path = List(p.length()) { p.getString(it) }, mac = o.getString("mac"), loc = o.optString("loc").take(80), to = o.optString("to").take(40),
            ).takeIf { it.v == VERSION && (it.type in TYPES) }
        }.getOrNull()

        private fun hmac(k: ByteArray, s: String): String {
            val m = Mac.getInstance("HmacSHA256")
            m.init(SecretKeySpec(k, "HmacSHA256"))
            return Base64.getEncoder().encodeToString(m.doFinal(s.toByteArray()))
        }
    }
}
