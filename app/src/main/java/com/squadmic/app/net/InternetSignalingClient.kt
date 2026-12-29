package com.squadmic.app.net

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Lightweight WebSocket signaling client for Internet mode.
 * Relays WebRTC SDP/ICE and party membership/host-migration events.
 */
class InternetSignalingClient(
    private val serverUrl: String,
    private val listener: SignalingListener
) : SignalingTransport {

    @Volatile
    private var webSocket: WebSocket? = null

    @Volatile
    private var closedByUser = false

    private val pendingMessages = mutableListOf<String>()

    private fun ensureConnected(): Boolean {
        if (webSocket != null) return true
        closedByUser = false
        val normalized = normalizeWsUrl(serverUrl)
        if (!isTransportUrlSafe(normalized)) {
            listener.onError("INSECURE_URL", "Use wss:// for internet servers (ws:// is allowed on local networks only).")
            listener.onDisconnected("Insecure server URL blocked")
            return false
        }
        val request = try {
            Request.Builder().url(normalized).build()
        } catch (e: Exception) {
            listener.onError("INVALID_URL", "Invalid signaling server URL: $serverUrl")
            listener.onDisconnected("Invalid server URL")
            return false
        }
        webSocket = sharedClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (this@InternetSignalingClient.webSocket !== webSocket) {
                    webSocket.close(1000, "Superseded")
                    return
                }
                val toFlush = synchronized(pendingMessages) {
                    val copy = pendingMessages.toList()
                    pendingMessages.clear()
                    copy
                }
                toFlush.forEach { webSocket.send(it) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (this@InternetSignalingClient.webSocket !== webSocket) return
                handleMessage(text)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (this@InternetSignalingClient.webSocket === webSocket) {
                    this@InternetSignalingClient.webSocket = null
                }
                if (!closedByUser) {
                    listener.onDisconnected(reason.ifEmpty { "Disconnected from server" })
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@InternetSignalingClient.webSocket === webSocket) {
                    this@InternetSignalingClient.webSocket = null
                }
                if (!closedByUser) {
                    listener.onError(
                        "CONNECTION_FAILED",
                        t.message ?: "Could not reach signaling server"
                    )
                    listener.onDisconnected("Connection lost")
                }
            }
        })
        return true
    }

    private fun normalizeWsUrl(raw: String): String {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("ws://") || trimmed.startsWith("wss://") -> trimmed
            trimmed.startsWith("https://") -> "wss://" + trimmed.removePrefix("https://")
            trimmed.startsWith("http://") -> "ws://" + trimmed.removePrefix("http://")
            trimmed.startsWith("10.") || trimmed.startsWith("127.") ||
                trimmed.startsWith("192.168.") || trimmed.startsWith("localhost") -> "ws://$trimmed"
            else -> "wss://$trimmed"
        }
    }

    private fun isTransportUrlSafe(url: String): Boolean {
        if (url.startsWith("wss://")) return true
        if (!url.startsWith("ws://")) return false
        val host = url.removePrefix("ws://").substringBefore("/").substringBefore("?").substringBefore(":").lowercase()
        return host == "localhost" || host == "127.0.0.1" || host == "10.0.2.2" || ProtocolParser.isRfc1918Ipv4(host)
    }

    private fun enqueuePending(raw: String) {
        synchronized(pendingMessages) {
            if (pendingMessages.size < MAX_PENDING_MESSAGES) {
                pendingMessages.add(raw)
            }
        }
    }

    private fun sendJson(obj: JSONObject, connectIfClosed: Boolean = false) {
        val raw = obj.toString()
        val ws = webSocket
        if (ws != null) {
            if (!ws.send(raw)) {
                enqueuePending(raw)
            }
        } else if (connectIfClosed) {
            enqueuePending(raw)
            ensureConnected()
        }
    }

    private fun handleMessage(text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        when (msg.optString("type")) {
            "party_joined" -> {
                val partyObj = msg.optJSONObject("party") ?: return
                listener.onPartyJoined(
                    selfPeerId = msg.optString("selfPeerId"),
                    snapshot = ProtocolParser.parseParty(partyObj)
                )
            }

            "member_joined" -> {
                val memberObj = msg.optJSONObject("member") ?: return
                val partyObj = msg.optJSONObject("party") ?: return
                listener.onMemberJoined(
                    member = ProtocolParser.parseMember(memberObj),
                    snapshot = ProtocolParser.parseParty(partyObj)
                )
            }

            "member_left" -> {
                val partyObj = msg.optJSONObject("party") ?: return
                listener.onMemberLeft(
                    peerId = msg.optString("peerId"),
                    reason = msg.optString("reason", "left"),
                    snapshot = ProtocolParser.parseParty(partyObj)
                )
            }

            "member_updated" -> {
                val memberObj = msg.optJSONObject("member") ?: return
                listener.onMemberUpdated(ProtocolParser.parseMember(memberObj))
            }

            "host_changed" -> {
                listener.onHostChanged(
                    newHostPeerId = msg.optString("newHostPeerId"),
                    previousHostPeerId = msg.optString("previousHostPeerId"),
                    epoch = msg.optInt("epoch", 1)
                )
            }

            "party_lock_changed" -> {
                listener.onPartyLockChanged(msg.optBoolean("locked", false))
            }

            "signal" -> {
                val payload = msg.optJSONObject("payload") ?: JSONObject()
                listener.onSignal(
                    fromPeerId = msg.optString("fromPeerId"),
                    signalType = msg.optString("signalType"),
                    payload = payload
                )
            }

            "kicked" -> {
                closedByUser = true
                webSocket?.close(1000, "Kicked")
                webSocket = null
                listener.onKicked(msg.optString("reason", "Removed by host"))
            }

            "error" -> {
                listener.onError(
                    code = msg.optString("code", "SERVER_ERROR"),
                    message = msg.optString("message", "Unknown server error")
                )
            }
        }
    }

    override fun createParty(displayName: String) {
        if (!ensureConnected()) return
        sendJson(JSONObject().apply {
            put("type", "create_party")
            put("displayName", ProtocolParser.sanitizeName(displayName))
        }, connectIfClosed = true)
    }

    override fun joinParty(code: String, displayName: String, preferredHostIp: String?) {
        if (!ensureConnected()) return
        sendJson(JSONObject().apply {
            put("type", "join_party")
            put("code", code)
            put("displayName", ProtocolParser.sanitizeName(displayName))
        }, connectIfClosed = true)
    }

    override fun leaveParty() {
        closedByUser = true
        webSocket?.send(JSONObject().put("type", "leave_party").toString())
        close()
    }

    override fun updateState(isMuted: Boolean, isDeafened: Boolean, isSpeaking: Boolean) {
        sendJson(JSONObject().apply {
            put("type", "state_update")
            put("isMuted", isMuted)
            put("isDeafened", isDeafened)
            put("isSpeaking", isSpeaking)
        })
    }

    override fun sendSignal(targetPeerId: String, signalType: String, payload: JSONObject) {
        sendJson(JSONObject().apply {
            put("type", "signal")
            put("targetPeerId", targetPeerId)
            put("signalType", signalType)
            put("payload", payload)
        })
    }

    override fun kickPeer(targetPeerId: String) {
        sendJson(JSONObject().apply {
            put("type", "kick_peer")
            put("targetPeerId", targetPeerId)
        })
    }

    override fun setPartyLocked(locked: Boolean) {
        sendJson(JSONObject().apply {
            put("type", "set_lock")
            put("locked", locked)
        })
    }

    override fun close() {
        closedByUser = true
        val ws = webSocket
        webSocket = null
        ws?.close(1000, "Leaving")
        synchronized(pendingMessages) { pendingMessages.clear() }
    }

    companion object {
        private const val MAX_PENDING_MESSAGES = 64
        // Reuse one lightweight OkHttpClient instead of shutting down dispatcher threads on every party leave
        private val sharedClient: OkHttpClient = OkHttpClient.Builder()
            .pingInterval(15, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }
}
