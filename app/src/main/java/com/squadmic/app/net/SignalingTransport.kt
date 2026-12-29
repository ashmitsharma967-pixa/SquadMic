package com.squadmic.app.net

import com.squadmic.app.model.DiscoveredLanParty
import com.squadmic.app.model.PeerMember
import org.json.JSONObject

data class PartySnapshot(
    val code: String,
    val locked: Boolean,
    val hostPeerId: String,
    val epoch: Int,
    val maxPeers: Int,
    val members: List<PeerMember>
)

interface SignalingListener {
    fun onPartyJoined(selfPeerId: String, snapshot: PartySnapshot)
    fun onMemberJoined(member: PeerMember, snapshot: PartySnapshot)
    fun onMemberLeft(peerId: String, reason: String, snapshot: PartySnapshot)
    fun onMemberUpdated(member: PeerMember)
    fun onHostChanged(newHostPeerId: String, previousHostPeerId: String, epoch: Int)
    fun onHostMigrating(newHostName: String)
    fun onPartyLockChanged(locked: Boolean)
    fun onSignal(fromPeerId: String, signalType: String, payload: JSONObject)
    fun onKicked(reason: String)
    fun onError(code: String, message: String)
    fun onDisconnected(reason: String)
    fun onLanPartiesDiscovered(parties: List<DiscoveredLanParty>) {}
    fun onLanSessionKeyReady(key: ByteArray) {}
}

interface SignalingTransport {
    fun createParty(displayName: String)
    fun joinParty(code: String, displayName: String, preferredHostIp: String? = null)
    fun leaveParty()
    fun updateState(isMuted: Boolean, isDeafened: Boolean, isSpeaking: Boolean)
    fun sendSignal(targetPeerId: String, signalType: String, payload: JSONObject)
    fun kickPeer(targetPeerId: String)
    fun setPartyLocked(locked: Boolean)
    fun close()
}

object ProtocolParser {
    private val CONTROL_AND_BIDI_REGEX =
        Regex("[\\u0000-\\u001F\\u007F-\\u009F\\u200B-\\u200F\\u202A-\\u202E\\u2066-\\u2069]+")

    fun sanitizeName(raw: String?): String {
        val cleaned = (raw ?: "")
            .replace(CONTROL_AND_BIDI_REGEX, " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (cleaned.isEmpty()) return "Player"
        // Truncate safely by Unicode code points so emoji surrogate pairs are never split
        val sb = StringBuilder()
        var count = 0
        var i = 0
        while (i < cleaned.length && count < 20) {
            val cp = cleaned.codePointAt(i)
            sb.appendCodePoint(cp)
            i += Character.charCount(cp)
            count++
        }
        return sb.toString().ifEmpty { "Player" }
    }

    fun isRfc1918Ipv4(ip: String): Boolean {
        val parts = ip.split(".")
        if (parts.size != 4) return false
        val o0 = parts[0].toIntOrNull() ?: return false
        val o1 = parts[1].toIntOrNull() ?: return false
        val o2 = parts[2].toIntOrNull() ?: return false
        val o3 = parts[3].toIntOrNull() ?: return false
        if (o0 !in 0..255 || o1 !in 0..255 || o2 !in 0..255 || o3 !in 0..255) return false
        return o0 == 10 ||
            (o0 == 192 && o1 == 168) ||
            (o0 == 172 && o1 in 16..31)
    }

    fun stripIpv4MappedPrefix(ip: String?): String {
        val raw = (ip ?: "").trim()
        return if (raw.startsWith("::ffff:", ignoreCase = true)) raw.substring(7) else raw
    }

    fun parseMember(obj: JSONObject): PeerMember {
        val hostAddress = if (obj.isNull("hostAddress")) {
            null
        } else {
            stripIpv4MappedPrefix(obj.optString("hostAddress", "")).ifEmpty { null }
        }
        return PeerMember(
            peerId = obj.optString("peerId", ""),
            displayName = sanitizeName(obj.optString("displayName", "Player")),
            joinSeq = obj.optLong("joinSeq", 0L),
            isHost = obj.optBoolean("isHost", false),
            isMuted = obj.optBoolean("isMuted", false),
            isDeafened = obj.optBoolean("isDeafened", false),
            isSpeaking = obj.optBoolean("isSpeaking", false),
            hostAddress = hostAddress
        )
    }

    fun parseParty(obj: JSONObject): PartySnapshot {
        val arr = obj.optJSONArray("members")
        val members = mutableListOf<PeerMember>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { members.add(parseMember(it)) }
            }
        }
        return PartySnapshot(
            code = obj.optString("code", ""),
            locked = obj.optBoolean("locked", false),
            hostPeerId = obj.optString("hostPeerId", ""),
            epoch = obj.optInt("epoch", 1),
            maxPeers = obj.optInt("maxPeers", 8),
            members = members.sortedWith(compareBy<PeerMember> { it.joinSeq }.thenBy { it.peerId })
        )
    }

    fun serializeMember(member: PeerMember, hostPeerId: String): JSONObject {
        return JSONObject().apply {
            put("peerId", member.peerId)
            put("displayName", member.displayName)
            put("joinSeq", member.joinSeq)
            put("isHost", member.peerId == hostPeerId)
            put("isMuted", member.isMuted)
            put("isDeafened", member.isDeafened)
            put("isSpeaking", member.isSpeaking)
            member.hostAddress?.let { put("hostAddress", it) }
        }
    }
}
