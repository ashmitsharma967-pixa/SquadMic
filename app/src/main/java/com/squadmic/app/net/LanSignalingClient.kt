package com.squadmic.app.net

import android.content.Context
import android.net.wifi.WifiManager
import com.squadmic.app.crypto.LanCrypto
import com.squadmic.app.model.DiscoveredLanParty
import com.squadmic.app.model.PartyUiState
import com.squadmic.app.model.PeerMember
import com.squadmic.app.util.AppPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.InputStream
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyPair
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Zero-server Offline LAN / Hotspot signaling transport with deterministic host migration.
 *
 * Security & E2EE hardening:
 * - Host generates a random 256-bit `lanSessionKey` (strictly RAM, zeroed on close()).
 * - Joining peers deliver ephemeral ECDH P-256 public key; host returns AES-256-GCM wrapped key.
 * - Migration rejoins MUST supply a valid HMAC-SHA256 proof derived from `lanSessionKey`.
 * - Max 3 sockets per LAN IP, bounded thread pool (20), 64 KB bounded UTF-8 line reader,
 *   signalType allowlist (`offer`/`answer`/`ice`), and deterministic `(joinSeq, peerId)` election.
 */
class LanSignalingClient(
    private val context: Context,
    private val listener: SignalingListener
) : SignalingTransport {

    private val ioPool = Executors.newFixedThreadPool(MAX_IO_THREADS)
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor()
    private val running = AtomicBoolean(true)
    private val closedByUser = AtomicBoolean(false)

    // Discovery state
    private val discoveredParties = ConcurrentHashMap<String, DiscoveredLanParty>()
    @Volatile
    private var discoverySocket: DatagramSocket? = null
    @Volatile
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile
    private var beaconFuture: ScheduledFuture<*>? = null

    // RAM-only E2EE key material (NEVER logged, NEVER saved to disk, wiped on close())
    @Volatile
    private var lanSessionKey: ByteArray? = null
    @Volatile
    private var pendingClientEcKey: KeyPair? = null

    // Local session state
    @Volatile
    private var selfPeerId: String = ""
    @Volatile
    private var selfDisplayName: String = "Player"
    @Volatile
    private var selfJoinSeq: Long = 1L
    @Volatile
    private var selfMuted: Boolean = false
    @Volatile
    private var selfDeafened: Boolean = false
    @Volatile
    private var selfSpeaking: Boolean = false
    @Volatile
    private var partyCode: String = ""
    @Volatile
    private var hostPeerId: String = ""
    @Volatile
    private var activeTcpPort: Int = LAN_TCP_PORT
    @Volatile
    private var partyLocked: Boolean = false
    @Volatile
    private var epoch: Int = 1
    @Volatile
    private var isHostRole: Boolean = false
    @Volatile
    private var inParty: Boolean = false

    // Shared member table for deterministic election
    private val members = ConcurrentHashMap<String, PeerMember>()

    // Host-side hub
    @Volatile
    private var serverSocket: ServerSocket? = null
    private val clientHandlers = ConcurrentHashMap<String, ClientConnection>()
    private val connectionsPerIp = ConcurrentHashMap<String, Int>()
    private val nextSeq = AtomicLong(2L)

    // Client-side connection to current host
    @Volatile
    private var hostSocket: Socket? = null
    @Volatile
    private var hostWriter: BufferedWriter? = null
    @Volatile
    private var connectedHostPeerId: String = ""
    private val hostWriteLock = Any()

    private val migrating = AtomicBoolean(false)

    init {
        startDiscoveryListener()
        scheduler.scheduleAtFixedRate({ pruneDiscoveredParties() }, 2, 2, TimeUnit.SECONDS)
    }

    // -------------------------------------------------------------------------
    // Public SignalingTransport API
    // -------------------------------------------------------------------------

    override fun createParty(displayName: String) {
        closedByUser.set(false)
        migrating.set(false)
        selfDisplayName = ProtocolParser.sanitizeName(displayName)
        selfPeerId = AppPrefs.generatePeerId()
        selfJoinSeq = 1L
        nextSeq.set(2L)
        partyCode = AppPrefs.generatePartyCode()
        activeTcpPort = LAN_TCP_PORT
        partyLocked = false
        epoch = 1
        hostPeerId = selfPeerId
        isHostRole = true
        inParty = true

        // Generate 256-bit RAM-only E2EE key for all LAN voice traffic
        lanSessionKey?.fill(0)
        val newKey = LanCrypto.generateSessionKey()
        lanSessionKey = newKey
        listener.onLanSessionKeyReady(newKey)

        val localIp = getLocalIpv4Address() ?: "127.0.0.1"
        members.clear()
        members[selfPeerId] = PeerMember(
            peerId = selfPeerId,
            displayName = selfDisplayName,
            joinSeq = selfJoinSeq,
            isHost = true,
            isMuted = selfMuted,
            isDeafened = selfDeafened,
            isSpeaking = selfSpeaking,
            hostAddress = localIp
        )

        ioPool.execute {
            val snapshot = try {
                startHostServer()
                startHostBeacon()
                buildSnapshot()
            } catch (e: Exception) {
                isHostRole = false
                inParty = false
                beaconFuture?.cancel(true)
                beaconFuture = null
                runCatching { serverSocket?.close() }
                serverSocket = null
                listener.onError("SERVER_BIND_FAILED", "Could not start LAN party hub: ${e.message ?: e.javaClass.simpleName}")
                return@execute
            }
            listener.onPartyJoined(selfPeerId, snapshot)
        }
    }

    override fun joinParty(code: String, displayName: String, preferredHostIp: String?) {
        closedByUser.set(false)
        migrating.set(false)
        selfDisplayName = ProtocolParser.sanitizeName(displayName)
        selfPeerId = AppPrefs.generatePeerId()
        partyCode = AppPrefs.normalizeCode(code)
        isHostRole = false

        ioPool.execute {
            val targetHost = findHostForCode(partyCode, preferredHostIp)
            if (targetHost == null) {
                listener.onError(
                    "PARTY_NOT_FOUND",
                    "No LAN party found for code $partyCode. Ensure both phones share the same Wi-Fi or hotspot."
                )
                return@execute
            }
            activeTcpPort = targetHost.second
            connectToHost(
                hostIp = targetHost.first,
                tcpPort = targetHost.second,
                isRejoin = false
            )
        }
    }

    override fun leaveParty() {
        closedByUser.set(true)
        inParty = false
        if (isHostRole) {
            val nextHost = electNextHostExcluding(selfPeerId)
            if (nextHost != null) {
                members.remove(selfPeerId)
                hostPeerId = nextHost.peerId
                epoch += 1
                broadcastFromHost(JSONObject().apply {
                    put("type", "member_left")
                    put("peerId", selfPeerId)
                    put("reason", "host_left")
                    put("party", serializeSnapshot())
                })
                broadcastFromHost(JSONObject().apply {
                    put("type", "host_changed")
                    put("newHostPeerId", nextHost.peerId)
                    put("previousHostPeerId", selfPeerId)
                    put("epoch", epoch)
                })
            }
        } else {
            // Flush leave_party synchronously before tearing down sockets
            val w = hostWriter
            if (w != null) {
                synchronized(hostWriteLock) {
                    writeLine(w, JSONObject().put("type", "leave_party"))
                }
            }
        }
        close()
    }

    override fun updateState(isMuted: Boolean, isDeafened: Boolean, isSpeaking: Boolean) {
        selfMuted = isMuted
        selfDeafened = isDeafened
        selfSpeaking = isSpeaking
        if (!inParty) return

        if (isHostRole) {
            val updated = members[selfPeerId]?.copy(
                isMuted = isMuted,
                isDeafened = isDeafened,
                isSpeaking = isSpeaking
            ) ?: return
            members[selfPeerId] = updated
            broadcastFromHost(JSONObject().apply {
                put("type", "member_updated")
                put("member", ProtocolParser.serializeMember(updated, hostPeerId))
            })
            listener.onMemberUpdated(updated)
        } else {
            sendToHost(JSONObject().apply {
                put("type", "state_update")
                put("isMuted", isMuted)
                put("isDeafened", isDeafened)
                put("isSpeaking", isSpeaking)
            })
        }
    }

    override fun sendSignal(targetPeerId: String, signalType: String, payload: JSONObject) {
        if (!inParty || targetPeerId == selfPeerId) return
        if (isHostRole) {
            clientHandlers[targetPeerId]?.send(JSONObject().apply {
                put("type", "signal")
                put("fromPeerId", selfPeerId)
                put("signalType", signalType)
                put("payload", payload)
            })
        } else {
            sendToHost(JSONObject().apply {
                put("type", "signal")
                put("targetPeerId", targetPeerId)
                put("signalType", signalType)
                put("payload", payload)
            })
        }
    }

    override fun kickPeer(targetPeerId: String) {
        if (!isHostRole) {
            listener.onError("NOT_HOST", "Only the host can kick players.")
            return
        }
        if (targetPeerId == selfPeerId) return
        val handler = clientHandlers.remove(targetPeerId) ?: return
        handler.send(JSONObject().apply {
            put("type", "kicked")
            put("reason", "You were removed by the host.")
        })
        handler.close()
        removeMemberAsHost(targetPeerId, "kicked")
    }

    override fun setPartyLocked(locked: Boolean) {
        if (!isHostRole) {
            listener.onError("NOT_HOST", "Only the host can lock/unlock the party.")
            return
        }
        partyLocked = locked
        broadcastFromHost(JSONObject().apply {
            put("type", "party_lock_changed")
            put("locked", locked)
        })
        listener.onPartyLockChanged(locked)
    }

    override fun close() {
        closedByUser.set(true)
        running.set(false)
        inParty = false
        beaconFuture?.cancel(true)
        beaconFuture = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        clientHandlers.values.forEach { it.close() }
        clientHandlers.clear()
        runCatching { hostSocket?.close() }
        hostSocket = null
        hostWriter = null
        runCatching { discoverySocket?.close() }
        discoverySocket = null
        runCatching {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        }
        multicastLock = null
        lanSessionKey?.fill(0)
        lanSessionKey = null
        pendingClientEcKey = null
        connectionsPerIp.clear()
        scheduler.shutdownNow()
        ioPool.shutdownNow()
    }

    // -------------------------------------------------------------------------
    // Host Server Hub (TCP)
    // -------------------------------------------------------------------------

    private fun startHostServer() {
        runCatching { serverSocket?.close() }
        var bound: ServerSocket? = null
        var lastError: Exception? = null
        repeat(4) { attempt ->
            if (bound != null) return@repeat
            try {
                bound = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(activeTcpPort))
                }
            } catch (e: Exception) {
                lastError = e
                if (attempt < 3) runCatching { Thread.sleep(120) }
            }
        }
        val ss = bound ?: throw (lastError ?: IllegalStateException("Port $activeTcpPort busy"))
        serverSocket = ss

        ioPool.execute {
            while (running.get() && isHostRole && !ss.isClosed) {
                val socket = runCatching { ss.accept() }.getOrNull() ?: break
                val ip = ProtocolParser.stripIpv4MappedPrefix(socket.inetAddress?.hostAddress)
                val ipCount = connectionsPerIp[ip] ?: 0
                if (clientHandlers.size >= MAX_TCP_CONNECTIONS || ipCount >= MAX_CONNECTIONS_PER_IP) {
                    runCatching { socket.close() }
                    continue
                }
                connectionsPerIp[ip] = ipCount + 1
                ioPool.execute { handleIncomingClient(socket, ip) }
            }
        }
    }

    private fun handleIncomingClient(socket: Socket, remoteIp: String) {
        socket.tcpNoDelay = true
        socket.keepAlive = true
        socket.soTimeout = SOCKET_READ_TIMEOUT_MS
        val input = socket.getInputStream()
        val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        var attachedPeerId: String? = null
        var handler: ClientConnection? = null

        try {
            while (running.get() && isHostRole && !socket.isClosed) {
                val line = readLineBounded(input, MAX_LINE_BYTES) ?: break
                val msg = runCatching { JSONObject(line) }.getOrNull() ?: continue
                when (msg.optString("type")) {
                    "join_party" -> {
                        if (attachedPeerId != null) {
                            writeLine(writer, errorJson("ALREADY_JOINED", "Already joined on this connection."))
                            continue
                        }
                        val reqCode = AppPrefs.normalizeCode(msg.optString("code"))
                        if (reqCode != partyCode) {
                            writeLine(writer, errorJson("PARTY_NOT_FOUND", "Wrong LAN party code."))
                            break
                        }
                        if (partyLocked) {
                            writeLine(writer, errorJson("PARTY_LOCKED", "Party is locked by host."))
                            break
                        }
                        if (members.size >= PartyUiState.MAX_PEERS) {
                            writeLine(writer, errorJson("PARTY_FULL", "Party is full (max 8 players)."))
                            break
                        }

                        var peerId = msg.optString("peerId").trim()
                        if (peerId.isEmpty() || peerId == selfPeerId || members.containsKey(peerId) || peerId.length > 32) {
                            peerId = AppPrefs.generatePeerId()
                        }

                        // Perform ephemeral ECDH P-256 key wrap for LAN E2EE session key delivery
                        val clientPubHex = msg.optString("clientPubKey", "")
                        val sessionKey = lanSessionKey
                        var serverPubHex: String? = null
                        var wrappedKey: LanCrypto.WrappedKey? = null
                        if (sessionKey != null && clientPubHex.isNotEmpty()) {
                            runCatching {
                                val hostEc = LanCrypto.generateEphemeralEcKeyPair()
                                val wrapKey = LanCrypto.deriveWrapKey(hostEc, clientPubHex, partyCode)
                                try {
                                    serverPubHex = LanCrypto.encodePublicKey(hostEc)
                                    wrappedKey = LanCrypto.wrapSessionKey(sessionKey, wrapKey, partyCode)
                                } finally {
                                    wrapKey.fill(0)
                                }
                            }
                        }

                        val member = PeerMember(
                            peerId = peerId,
                            displayName = ProtocolParser.sanitizeName(msg.optString("displayName", "Player")),
                            joinSeq = nextSeq.getAndIncrement(),
                            isHost = false,
                            isMuted = msg.optBoolean("isMuted", false),
                            isDeafened = msg.optBoolean("isDeafened", false),
                            isSpeaking = false,
                            hostAddress = remoteIp
                        )
                        val conn = ClientConnection(peerId, socket, writer)
                        attachedPeerId = peerId
                        handler = conn
                        members[peerId] = member
                        clientHandlers[peerId] = conn

                        val snapshot = buildSnapshot()
                        conn.send(JSONObject().apply {
                            put("type", "party_joined")
                            put("selfPeerId", peerId)
                            put("party", serializeSnapshot())
                            if (serverPubHex != null && wrappedKey != null) {
                                put("serverPubKey", serverPubHex)
                                put("wrappedKey", wrappedKey!!.ciphertextHex)
                                put("wrapNonce", wrappedKey!!.nonceHex)
                            }
                        })
                        broadcastFromHost(JSONObject().apply {
                            put("type", "member_joined")
                            put("member", ProtocolParser.serializeMember(member, hostPeerId))
                            put("party", serializeSnapshot())
                        }, excludePeerId = peerId)
                        listener.onMemberJoined(member, snapshot)
                    }

                    "rejoin_after_migration" -> {
                        if (attachedPeerId != null) continue
                        val reqCode = AppPrefs.normalizeCode(msg.optString("code"))
                        if (reqCode != partyCode) {
                            writeLine(writer, errorJson("PARTY_NOT_FOUND", "Party code mismatch."))
                            break
                        }
                        val peerId = msg.optString("peerId").trim()
                        if (peerId.isEmpty() || peerId == selfPeerId || peerId.length > 32) break
                        if (!members.containsKey(peerId) && members.size >= PartyUiState.MAX_PEERS) {
                            writeLine(writer, errorJson("PARTY_FULL", "Party is full (max 8 players)."))
                            break
                        }
                        val existing = members[peerId]
                        val reqSeq = msg.optLong("joinSeq", 0L)
                        val safeSeq = when {
                            existing != null -> existing.joinSeq
                            reqSeq in 2L..(Long.MAX_VALUE - 1000L) -> reqSeq
                            else -> nextSeq.getAndIncrement()
                        }

                        // Authenticate migration rejoin via HMAC-SHA256 bound to the E2EE session key!
                        val activeKey = lanSessionKey
                        val proof = msg.optString("migrationProof", "")
                        if (activeKey != null && !LanCrypto.verifyMigrationProof(activeKey, partyCode, peerId, reqSeq, proof)) {
                            writeLine(writer, errorJson("UNAUTHORIZED", "Invalid migration proof."))
                            break
                        }
                        if (safeSeq in nextSeq.get()..(Long.MAX_VALUE - 1000L)) {
                            nextSeq.set(safeSeq + 1L)
                        }

                        // Detach any stale previous socket for the same peerId cleanly
                        val conn = ClientConnection(peerId, socket, writer)
                        clientHandlers.put(peerId, conn)?.close()
                        attachedPeerId = peerId
                        handler = conn

                        val member = PeerMember(
                            peerId = peerId,
                            displayName = ProtocolParser.sanitizeName(msg.optString("displayName", "Player")),
                            joinSeq = safeSeq,
                            isHost = false,
                            isMuted = msg.optBoolean("isMuted", false),
                            isDeafened = msg.optBoolean("isDeafened", false),
                            isSpeaking = false,
                            hostAddress = remoteIp
                        )
                        members[peerId] = member

                        val snapshot = buildSnapshot()
                        conn.send(JSONObject().apply {
                            put("type", "party_joined")
                            put("selfPeerId", peerId)
                            put("party", serializeSnapshot())
                        })
                        broadcastFromHost(JSONObject().apply {
                            put("type", "member_joined")
                            put("member", ProtocolParser.serializeMember(member, hostPeerId))
                            put("party", serializeSnapshot())
                        }, excludePeerId = peerId)
                        listener.onMemberJoined(member, snapshot)
                    }

                    "leave_party" -> {
                        val id = attachedPeerId
                        val conn = handler
                        if (id != null && conn != null && clientHandlers.remove(id, conn)) {
                            removeMemberAsHost(id, "left")
                        }
                        break
                    }

                    "state_update" -> {
                        val id = attachedPeerId ?: continue
                        val existing = members[id] ?: continue
                        val updated = existing.copy(
                            isMuted = msg.optBoolean("isMuted", existing.isMuted),
                            isDeafened = msg.optBoolean("isDeafened", existing.isDeafened),
                            isSpeaking = msg.optBoolean("isSpeaking", existing.isSpeaking)
                        )
                        members[id] = updated
                        broadcastFromHost(JSONObject().apply {
                            put("type", "member_updated")
                            put("member", ProtocolParser.serializeMember(updated, hostPeerId))
                        })
                        listener.onMemberUpdated(updated)
                    }

                    "signal" -> {
                        val fromId = attachedPeerId ?: continue
                        val targetId = msg.optString("targetPeerId")
                        if (targetId.isEmpty() || targetId == fromId) continue
                        val sigType = msg.optString("signalType")
                        if (sigType !in ALLOWED_SIGNAL_TYPES) continue
                        val payload = msg.optJSONObject("payload") ?: continue
                        if (targetId == selfPeerId) {
                            listener.onSignal(fromId, sigType, payload)
                        } else {
                            clientHandlers[targetId]?.send(JSONObject().apply {
                                put("type", "signal")
                                put("fromPeerId", fromId)
                                put("signalType", sigType)
                                put("payload", payload)
                            })
                        }
                    }

                    "ping" -> {
                        handler?.send(JSONObject().put("type", "pong"))
                    }
                }
            }
        } catch (_: Exception) {
            // Disconnected / timeout
        } finally {
            val prevCount = connectionsPerIp[remoteIp] ?: 1
            if (prevCount <= 1) connectionsPerIp.remove(remoteIp)
            else connectionsPerIp[remoteIp] = prevCount - 1
            val id = attachedPeerId
            val conn = handler
            if (id != null && conn != null && clientHandlers.remove(id, conn)) {
                removeMemberAsHost(id, "disconnected")
            }
            runCatching { socket.close() }
        }
    }

    private fun removeMemberAsHost(peerId: String, reason: String) {
        if (members.remove(peerId) == null) return
        val snapshot = buildSnapshot()
        broadcastFromHost(JSONObject().apply {
            put("type", "member_left")
            put("peerId", peerId)
            put("reason", reason)
            put("party", serializeSnapshot())
        })
        listener.onMemberLeft(peerId, reason, snapshot)
    }

    private fun broadcastFromHost(payload: JSONObject, excludePeerId: String? = null) {
        for ((id, handler) in clientHandlers) {
            if (id == excludePeerId) continue
            handler.send(payload)
        }
    }

    // -------------------------------------------------------------------------
    // Client Connection & Deterministic Host Migration
    // -------------------------------------------------------------------------

    private fun connectToHost(hostIp: String, tcpPort: Int, isRejoin: Boolean): Boolean {
        var socket: Socket? = null
        var joinedOk = false
        try {
            val s = Socket()
            s.connect(InetSocketAddress(hostIp, tcpPort), 3500)
            s.tcpNoDelay = true
            s.keepAlive = true
            s.soTimeout = SOCKET_READ_TIMEOUT_MS
            socket = s
            val input = s.getInputStream()
            val writer = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))

            hostSocket = s
            hostWriter = writer

            val joinReq = JSONObject().apply {
                put("type", if (isRejoin) "rejoin_after_migration" else "join_party")
                put("code", partyCode)
                put("peerId", selfPeerId)
                put("displayName", selfDisplayName)
                put("joinSeq", selfJoinSeq)
                put("isMuted", selfMuted)
                put("isDeafened", selfDeafened)
                if (isRejoin) {
                    val key = lanSessionKey
                    if (key != null) {
                        put("migrationProof", LanCrypto.computeMigrationProof(key, partyCode, selfPeerId, selfJoinSeq))
                    }
                } else {
                    runCatching {
                        val kp = LanCrypto.generateEphemeralEcKeyPair()
                        pendingClientEcKey = kp
                        put("clientPubKey", LanCrypto.encodePublicKey(kp))
                    }
                }
            }
            synchronized(hostWriteLock) {
                writeLine(writer, joinReq)
            }

            while (running.get() && !isHostRole && !s.isClosed && hostSocket === s) {
                val line = readLineBounded(input, MAX_LINE_BYTES) ?: break
                val wasJoined = handleHostMessage(line, s)
                if (wasJoined) joinedOk = true
            }

            // Only trigger dead-host migration if this socket is still the active host socket
            if (hostSocket === s && !closedByUser.get() && inParty && !isHostRole) {
                initiateHostMigration(connectedHostPeerId.ifEmpty { hostPeerId })
            }
        } catch (_: Exception) {
            if (!isRejoin && !closedByUser.get() && !inParty) {
                listener.onError("CONNECTION_FAILED", "Could not connect to LAN host at $hostIp:$tcpPort")
            } else if (isRejoin && !joinedOk) {
                return false
            } else if (hostSocket === socket && !closedByUser.get() && inParty && !isHostRole) {
                initiateHostMigration(connectedHostPeerId.ifEmpty { hostPeerId })
            }
        } finally {
            if (socket != null) {
                runCatching { socket.close() }
                if (hostSocket === socket) {
                    hostSocket = null
                    hostWriter = null
                }
            }
        }
        return joinedOk
    }

    private fun handleHostMessage(raw: String, sourceSocket: Socket): Boolean {
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return false
        when (msg.optString("type")) {
            "party_joined" -> {
                val partyObj = msg.optJSONObject("party") ?: return false
                val snapshot = ProtocolParser.parseParty(partyObj)
                selfPeerId = msg.optString("selfPeerId", selfPeerId)
                applySnapshot(snapshot)
                connectedHostPeerId = snapshot.hostPeerId
                inParty = true
                migrating.set(false)
                members[selfPeerId]?.let { selfJoinSeq = it.joinSeq }

                val serverPub = msg.optString("serverPubKey", "")
                val wrapped = msg.optString("wrappedKey", "")
                val wrapNonce = msg.optString("wrapNonce", "")
                val clientKp = pendingClientEcKey
                pendingClientEcKey = null
                if (clientKp != null && serverPub.isNotEmpty() && wrapped.isNotEmpty() && wrapNonce.isNotEmpty()) {
                    val unwrapped = runCatching {
                        val wrapKey = LanCrypto.deriveWrapKey(clientKp, serverPub, partyCode)
                        try {
                            LanCrypto.unwrapSessionKey(wrapped, wrapNonce, wrapKey, partyCode)
                        } finally {
                            wrapKey.fill(0)
                        }
                    }.getOrNull()
                    if (unwrapped != null) {
                        lanSessionKey?.fill(0)
                        lanSessionKey = unwrapped
                        listener.onLanSessionKeyReady(unwrapped)
                    }
                }

                listener.onPartyJoined(selfPeerId, snapshot)
                return true
            }

            "member_joined" -> {
                val memberObj = msg.optJSONObject("member") ?: return false
                val partyObj = msg.optJSONObject("party") ?: return false
                val snapshot = ProtocolParser.parseParty(partyObj)
                applySnapshot(snapshot)
                listener.onMemberJoined(ProtocolParser.parseMember(memberObj), snapshot)
            }

            "member_left" -> {
                val partyObj = msg.optJSONObject("party") ?: return false
                val snapshot = ProtocolParser.parseParty(partyObj)
                applySnapshot(snapshot)
                listener.onMemberLeft(
                    peerId = msg.optString("peerId"),
                    reason = msg.optString("reason", "left"),
                    snapshot = snapshot
                )
            }

            "member_updated" -> {
                val memberObj = msg.optJSONObject("member") ?: return false
                val member = ProtocolParser.parseMember(memberObj)
                members[member.peerId] = member
                listener.onMemberUpdated(member)
            }

            "host_changed" -> {
                val newHost = msg.optString("newHostPeerId")
                val prevHost = msg.optString("previousHostPeerId")
                val newEpoch = msg.optInt("epoch", epoch + 1)
                if (newHost == selfPeerId) {
                    promoteSelfToHost(prevHost, newEpoch)
                } else {
                    // Detach old host socket explicitly so its EOF cannot trigger a false split-brain election!
                    val target = members[newHost]
                    hostPeerId = newHost
                    epoch = newEpoch
                    if (hostSocket === sourceSocket) {
                        hostSocket = null
                        hostWriter = null
                        runCatching { sourceSocket.close() }
                    }
                    listener.onHostChanged(newHost, prevHost, newEpoch)
                    if (target != null && running.get() && !closedByUser.get()) {
                        ioPool.execute { reconnectToElectedHost(target, prevHost, newEpoch) }
                    }
                }
            }

            "party_lock_changed" -> {
                partyLocked = msg.optBoolean("locked", false)
                listener.onPartyLockChanged(partyLocked)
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
                closedByUser.set(true)
                inParty = false
                runCatching { sourceSocket.close() }
                listener.onKicked(msg.optString("reason", "Removed by host"))
            }

            "error" -> {
                listener.onError(
                    code = msg.optString("code", "LAN_ERROR"),
                    message = msg.optString("message", "LAN party error")
                )
            }
        }
        return false
    }

    private fun initiateHostMigration(deadHostId: String) {
        if (!migrating.compareAndSet(false, true)) return
        if (!running.get() || closedByUser.get()) {
            migrating.set(false)
            return
        }

        members.remove(deadHostId)
        val candidate = electNextHostExcluding(deadHostId)
        if (candidate == null) {
            migrating.set(false)
            inParty = false
            listener.onDisconnected("Host left and no peers remain.")
            return
        }

        listener.onHostMigrating(candidate.displayName)
        val nextEpoch = epoch + 1

        if (candidate.peerId == selfPeerId) {
            try {
                promoteSelfToHost(deadHostId, nextEpoch)
            } finally {
                migrating.set(false)
            }
        } else {
            ioPool.execute { reconnectToElectedHost(candidate, deadHostId, nextEpoch) }
        }
    }

    private fun reconnectToElectedHost(candidate: PeerMember, previousHostId: String, nextEpoch: Int) {
        try {
            val port = activeTcpPort
            // Wait + retry with backoff so the newly elected peer finishes binding port 45890
            val delaysMs = longArrayOf(300, 400, 600, 800, 1000)
            for (delay in delaysMs) {
                if (!running.get() || closedByUser.get() || isHostRole) return
                runCatching { Thread.sleep(delay) }
                val hostAddr = candidate.hostAddress
                    ?: discoveredParties[partyCode]?.hostIp
                    ?: continue
                hostPeerId = candidate.peerId
                epoch = nextEpoch
                if (connectToHost(hostAddr, port, isRejoin = true)) {
                    listener.onHostChanged(candidate.peerId, previousHostId, nextEpoch)
                    return
                }
            }
            if (!closedByUser.get() && running.get()) {
                inParty = false
                listener.onDisconnected("Could not reconnect to new host ${candidate.displayName}.")
            }
        } finally {
            migrating.set(false)
        }
    }

    private fun promoteSelfToHost(previousHostId: String, newEpoch: Int) {
        synchronized(this) {
            if (isHostRole) return
            isHostRole = true
        }
        hostPeerId = selfPeerId
        connectedHostPeerId = selfPeerId
        epoch = newEpoch
        val localIp = getLocalIpv4Address() ?: "127.0.0.1"
        members[selfPeerId]?.let {
            members[selfPeerId] = it.copy(isHost = true, hostAddress = localIp)
        }
        val maxSeq = members.values.maxOfOrNull { it.joinSeq } ?: selfJoinSeq
        nextSeq.set((maxSeq + 1L).coerceAtLeast(2L))

        val oldSock = hostSocket
        hostSocket = null
        hostWriter = null
        runCatching { oldSock?.close() }

        try {
            startHostServer()
            startHostBeacon()
            listener.onHostChanged(selfPeerId, previousHostId, newEpoch)
        } catch (e: Exception) {
            listener.onError("SERVER_BIND_FAILED", "Failed to take over as LAN host: ${e.message}")
        }
    }

    private fun electNextHostExcluding(excludedId: String): PeerMember? {
        return members.values
            .filter { it.peerId != excludedId }
            .minWithOrNull(compareBy<PeerMember> { it.joinSeq }.thenBy { it.peerId })
    }

    // -------------------------------------------------------------------------
    // UDP Discovery Beacon & Listener
    // -------------------------------------------------------------------------

    private fun startHostBeacon() {
        beaconFuture?.cancel(false)
        beaconFuture = scheduler.scheduleWithFixedDelay({
            if (!running.get() || !isHostRole || !inParty) return@scheduleWithFixedDelay
            runCatching {
                val localIp = getLocalIpv4Address() ?: return@runCatching
                val packetJson = JSONObject().apply {
                    put("magic", BEACON_MAGIC)
                    put("code", partyCode)
                    put("hostName", selfDisplayName)
                    put("hostIp", localIp)
                    put("tcpPort", activeTcpPort)
                    put("memberCount", members.size)
                    put("maxPeers", PartyUiState.MAX_PEERS)
                    put("locked", partyLocked)
                    put("epoch", epoch)
                }.toString().toByteArray(Charsets.UTF_8)

                DatagramSocket().use { sock ->
                    sock.broadcast = true
                    val targets = getBroadcastAddresses()
                    for (addr in targets) {
                        runCatching {
                            sock.send(DatagramPacket(packetJson, packetJson.size, addr, LAN_DISCOVERY_PORT))
                        }
                    }
                }
            }
        }, 0, 1200, TimeUnit.MILLISECONDS)
    }

    private fun startDiscoveryListener() {
        ioPool.execute {
            if (!running.get()) return@execute
            runCatching {
                val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val lock = wifi?.createMulticastLock("squadmic_lan")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
                if (!running.get()) {
                    runCatching { if (lock?.isHeld == true) lock.release() }
                    return@execute
                }
                multicastLock = lock
            }
            if (!running.get()) return@execute
            var boundSock: DatagramSocket? = null
            repeat(3) { attempt ->
                if (boundSock != null || !running.get()) return@repeat
                boundSock = runCatching {
                    DatagramSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(LAN_DISCOVERY_PORT))
                    }
                }.getOrNull()
                if (boundSock == null && attempt < 2 && running.get()) {
                    runCatching { Thread.sleep(100) }
                }
            }
            val sock = boundSock ?: return@execute
            if (!running.get()) {
                runCatching { sock.close() }
                return@execute
            }
            discoverySocket = sock

            val buf = ByteArray(1024)
            while (running.get() && !sock.isClosed) {
                val pkt = DatagramPacket(buf, buf.size)
                runCatching { sock.receive(pkt) }.getOrNull() ?: break
                val raw = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                val obj = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                if (obj.optString("magic") != BEACON_MAGIC) continue

                val code = AppPrefs.normalizeCode(obj.optString("code"))
                if (code.isEmpty()) continue
                if (!discoveredParties.containsKey(code) && discoveredParties.size >= MAX_DISCOVERED_PARTIES) continue

                // Prefer actual UDP packet source IP over untrusted beacon field
                val senderIp = ProtocolParser.stripIpv4MappedPrefix(pkt.address?.hostAddress)
                val advertisedIp = ProtocolParser.stripIpv4MappedPrefix(obj.optString("hostIp"))
                val safeIp = when {
                    ProtocolParser.isRfc1918Ipv4(senderIp) -> senderIp
                    ProtocolParser.isRfc1918Ipv4(advertisedIp) -> advertisedIp
                    else -> senderIp
                }
                if (safeIp.isEmpty()) continue

                val port = obj.optInt("tcpPort", LAN_TCP_PORT).takeIf { it in 1024..65535 } ?: LAN_TCP_PORT
                val party = DiscoveredLanParty(
                    code = code,
                    hostName = ProtocolParser.sanitizeName(obj.optString("hostName", "Host")),
                    hostIp = safeIp,
                    tcpPort = port,
                    memberCount = obj.optInt("memberCount", 1).coerceIn(1, PartyUiState.MAX_PEERS),
                    maxPeers = PartyUiState.MAX_PEERS,
                    locked = obj.optBoolean("locked", false),
                    epoch = obj.optInt("epoch", 1).coerceAtLeast(1),
                    lastSeenMs = System.currentTimeMillis()
                )
                val existing = discoveredParties[code]
                if (existing == null || party.epoch >= existing.epoch) {
                    discoveredParties[code] = party
                    listener.onLanPartiesDiscovered(discoveredParties.values.sortedBy { it.code })
                }
            }
        }
    }

    private fun pruneDiscoveredParties() {
        val now = System.currentTimeMillis()
        var changed = false
        val it = discoveredParties.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value.lastSeenMs > 5000L) {
                it.remove()
                changed = true
            }
        }
        if (changed) {
            listener.onLanPartiesDiscovered(discoveredParties.values.sortedBy { it.code })
        }
    }

    private fun findHostForCode(
        code: String,
        preferredIp: String?,
        attempts: Int = 8
    ): Pair<String, Int>? {
        if (!preferredIp.isNullOrBlank()) {
            val port = discoveredParties[code]?.tcpPort ?: LAN_TCP_PORT
            return preferredIp to port
        }
        repeat(attempts) {
            discoveredParties[code]?.let { return it.hostIp to it.tcpPort }
            runCatching { Thread.sleep(400) }
        }
        return null
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun readLineBounded(input: InputStream, maxBytes: Int): String? {
        val out = java.io.ByteArrayOutputStream(256)
        while (true) {
            val b = input.read()
            if (b == -1) return if (out.size() == 0) null else out.toString(Charsets.UTF_8.name())
            if (b == '\n'.code) return out.toString(Charsets.UTF_8.name())
            if (b == '\r'.code) continue
            if (out.size() >= maxBytes) throw IllegalStateException("Line exceeded $maxBytes bytes")
            out.write(b)
        }
    }

    private fun sendToHost(obj: JSONObject) {
        val writer = hostWriter ?: return
        ioPool.execute {
            synchronized(hostWriteLock) { writeLine(writer, obj) }
        }
    }

    private fun writeLine(writer: BufferedWriter, obj: JSONObject) {
        runCatching {
            writer.write(obj.toString())
            writer.newLine()
            writer.flush()
        }
    }

    private fun errorJson(code: String, message: String) = JSONObject().apply {
        put("type", "error")
        put("code", code)
        put("message", message)
    }

    private fun applySnapshot(snapshot: PartySnapshot) {
        partyCode = snapshot.code
        partyLocked = snapshot.locked
        hostPeerId = snapshot.hostPeerId
        epoch = snapshot.epoch
        members.clear()
        snapshot.members.forEach { members[it.peerId] = it }
    }

    private fun buildSnapshot(): PartySnapshot {
        val list = members.values
            .sortedWith(compareBy<PeerMember> { it.joinSeq }.thenBy { it.peerId })
            .map { it.copy(isHost = it.peerId == hostPeerId) }
        return PartySnapshot(
            code = partyCode,
            locked = partyLocked,
            hostPeerId = hostPeerId,
            epoch = epoch,
            maxPeers = PartyUiState.MAX_PEERS,
            members = list
        )
    }

    private fun serializeSnapshot(): JSONObject {
        val arr = JSONArray()
        members.values
            .sortedWith(compareBy<PeerMember> { it.joinSeq }.thenBy { it.peerId })
            .forEach { arr.put(ProtocolParser.serializeMember(it, hostPeerId)) }
        return JSONObject().apply {
            put("code", partyCode)
            put("locked", partyLocked)
            put("hostPeerId", hostPeerId)
            put("epoch", epoch)
            put("maxPeers", PartyUiState.MAX_PEERS)
            put("members", arr)
        }
    }

    private fun getBroadcastAddresses(): List<InetAddress> {
        val targets = linkedSetOf<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address) targets.add(bcast)
                }
            }
        }
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        return targets.toList()
    }

    private fun getLocalIpv4Address(): String? {
        return runCatching {
            var fallback: String? = null
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (name.startsWith("rmnet") || name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("dummy")) {
                    continue
                }
                val isWifiOrAp = name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap")
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ProtocolParser.isRfc1918Ipv4(ip)) continue
                        if (isWifiOrAp) return ip
                        if (fallback == null) fallback = ip
                    }
                }
            }
            fallback
        }.getOrNull()
    }

    private class ClientConnection(
        val peerId: String,
        private val socket: Socket,
        private val writer: BufferedWriter
    ) {
        @Synchronized
        fun send(obj: JSONObject) {
            runCatching {
                writer.write(obj.toString())
                writer.newLine()
                writer.flush()
            }
        }

        fun close() {
            runCatching { socket.close() }
        }
    }

    companion object {
        const val LAN_TCP_PORT = 45890
        const val LAN_DISCOVERY_PORT = 45891
        const val LAN_AUDIO_PORT = 45892
        private const val BEACON_MAGIC = "SQUADMIC_LAN_V1"
        private const val MAX_IO_THREADS = 20
        private const val MAX_TCP_CONNECTIONS = 16
        private const val MAX_CONNECTIONS_PER_IP = 3
        private const val MAX_DISCOVERED_PARTIES = 32
        private const val MAX_LINE_BYTES = 64 * 1024
        private const val SOCKET_READ_TIMEOUT_MS = 30000
        private val ALLOWED_SIGNAL_TYPES = setOf("offer", "answer", "ice")
    }
}
