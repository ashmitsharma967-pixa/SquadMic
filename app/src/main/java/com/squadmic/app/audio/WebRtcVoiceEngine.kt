package com.squadmic.app.audio

import android.content.Context
import com.squadmic.app.model.PeerMember
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-mesh WebRTC voice engine for Internet mode (max 8 peers -> max 7 peer connections each).
 *
 * Hardened for:
 * - Safe teardown: AtomicBoolean guard + lifecycleLock prevents use-after-dispose JNI crashes
 * - Synchronized ICE buffering: no lost or ConcurrentModificationException candidates
 * - Clean Opus SDP fmtp deduplication (24 kbps mono, DTX, FEC)
 * - Polite-peer glare rollback on simultaneous offers
 * - Zero audio recording/tracing/logging (setEnableInternalTracer(false), no RtcEventLog)
 */
class WebRtcVoiceEngine(
    private val context: Context,
    private val listener: VoiceEngineListener
) : VoiceEngine {

    private val lifecycleLock = Any()
    private val released = AtomicBoolean(false)

    @Volatile
    private var factory: PeerConnectionFactory? = null
    @Volatile
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    @Volatile
    private var localAudioSource: AudioSource? = null
    @Volatile
    private var localAudioTrack: AudioTrack? = null

    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val remoteAudioTracks = ConcurrentHashMap<String, AudioTrack>()
    private val peerVolumes = ConcurrentHashMap<String, Float>()
    private val peerSpeakingState = ConcurrentHashMap<String, Boolean>()
    private val pendingIce = mutableMapOf<String, MutableList<IceCandidate>>()

    @Volatile
    private var statsScheduler: ScheduledExecutorService? = null

    @Volatile
    private var selfPeerId: String = ""
    @Volatile
    private var muted: Boolean = false
    @Volatile
    private var deafened: Boolean = false
    @Volatile
    private var selfSpeaking: Boolean = false

    private val iceServers = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
        PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer()
    )

    override fun start(selfPeerId: String) {
        synchronized(lifecycleLock) {
            this.selfPeerId = selfPeerId
            if (factory != null) return
            released.set(false)

            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .setFieldTrials("WebRTC-Audio-NetEqDelayManagerConfig/enabled:true/")
                    .createInitializationOptions()
            )

            val adm = JavaAudioDeviceModule.builder(context.applicationContext)
                .setUseHardwareAcousticEchoCanceler(true)
                .setUseHardwareNoiseSuppressor(true)
                .createAudioDeviceModule()
            audioDeviceModule = adm

            val pcf = PeerConnectionFactory.builder()
                .setAudioDeviceModule(adm)
                .createPeerConnectionFactory()
            factory = pcf

            val constraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
            }

            val source = pcf.createAudioSource(constraints)
            localAudioSource = source
            localAudioTrack = pcf.createAudioTrack("squadmic_audio_$selfPeerId", source).apply {
                setEnabled(!muted && !deafened)
            }

            statsScheduler = Executors.newSingleThreadScheduledExecutor().also { exec ->
                exec.scheduleAtFixedRate({ pollAudioLevels() }, 500, 350, TimeUnit.MILLISECONDS)
            }
        }
    }

    override fun syncMembers(members: List<PeerMember>, selfPeerId: String) {
        if (released.get()) return
        this.selfPeerId = selfPeerId
        val activeIds = members.map { it.peerId }.filter { it != selfPeerId }.toSet()

        peerConnections.keys.filter { it !in activeIds }.forEach { removePeer(it) }

        for (member in members) {
            if (member.peerId == selfPeerId) continue
            val vol = member.volume.takeIf { it.isFinite() }?.coerceIn(0f, 2f) ?: 1.0f
            peerVolumes.putIfAbsent(member.peerId, vol)
            val shouldOffer = selfPeerId < member.peerId
            getOrCreatePeerConnection(member.peerId, shouldOffer)
        }
    }

    override fun onMemberJoined(member: PeerMember, selfPeerId: String) {
        if (released.get() || member.peerId == selfPeerId) return
        val vol = member.volume.takeIf { it.isFinite() }?.coerceIn(0f, 2f) ?: 1.0f
        peerVolumes.putIfAbsent(member.peerId, vol)
        val shouldOffer = selfPeerId < member.peerId
        getOrCreatePeerConnection(member.peerId, shouldOffer)
    }

    override fun onMemberLeft(peerId: String) {
        removePeer(peerId)
    }

    override fun onSignal(fromPeerId: String, signalType: String, payload: JSONObject) {
        if (released.get()) return
        when (signalType) {
            "offer" -> {
                val sdp = payload.optString("sdp")
                if (sdp.isEmpty()) return
                val pc = getOrCreatePeerConnection(fromPeerId, createOffer = false) ?: return
                val polite = selfPeerId > fromPeerId

                val applyOffer = {
                    if (!released.get()) {
                        pc.setRemoteDescription(NoOpSdpObserver {
                            flushPendingIce(fromPeerId, pc)
                            if (released.get()) return@NoOpSdpObserver
                            pc.createAnswer(object : SimpleSdpObserver() {
                                override fun onCreateSuccess(desc: SessionDescription) {
                                    if (released.get()) return
                                    val tuned = SessionDescription(desc.type, tuneOpusSdp(desc.description))
                                    pc.setLocalDescription(NoOpSdpObserver {
                                        if (!released.get()) {
                                            listener.onSendSignal(
                                                targetPeerId = fromPeerId,
                                                signalType = "answer",
                                                payload = JSONObject().put("sdp", tuned.description)
                                            )
                                        }
                                    }, tuned)
                                }
                            }, MediaConstraints())
                        }, SessionDescription(SessionDescription.Type.OFFER, sdp))
                    }
                }

                // Glare resolution: polite peer rolls back local offer before applying remote offer
                if (pc.signalingState() == PeerConnection.SignalingState.HAVE_LOCAL_OFFER) {
                    if (!polite) return
                    pc.setLocalDescription(NoOpSdpObserver { applyOffer() }, SessionDescription(SessionDescription.Type.ROLLBACK, ""))
                } else {
                    applyOffer()
                }
            }

            "answer" -> {
                val pc = peerConnections[fromPeerId] ?: return
                val sdp = payload.optString("sdp")
                if (sdp.isEmpty()) return
                synchronized(lifecycleLock) {
                    if (released.get()) return
                    pc.setRemoteDescription(NoOpSdpObserver {
                        flushPendingIce(fromPeerId, pc)
                    }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
                }
            }

            "ice" -> {
                val candidateStr = payload.optString("candidate")
                val sdpMid = payload.optString("sdpMid")
                val sdpMLineIndex = payload.optInt("sdpMLineIndex", 0)
                if (candidateStr.isEmpty()) return
                val candidate = IceCandidate(sdpMid, sdpMLineIndex, candidateStr)
                synchronized(pendingIce) {
                    val pc = peerConnections[fromPeerId]
                    if (pc?.remoteDescription != null) {
                        runCatching { pc.addIceCandidate(candidate) }
                    } else {
                        val queue = pendingIce.getOrPut(fromPeerId) { mutableListOf() }
                        if (queue.size < 64) {
                            queue.add(candidate)
                        }
                    }
                    Unit
                }
            }
        }
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        synchronized(lifecycleLock) {
            if (!released.get()) localAudioTrack?.setEnabled(!muted && !deafened)
        }
        if ((muted || deafened) && selfSpeaking) {
            selfSpeaking = false
            listener.onSelfSpeakingChanged(false)
        }
    }

    override fun setDeafened(deafened: Boolean) {
        this.deafened = deafened
        synchronized(lifecycleLock) {
            if (!released.get()) {
                localAudioTrack?.setEnabled(!muted && !deafened)
                for ((peerId, track) in remoteAudioTracks) {
                    track.setEnabled(!deafened)
                    if (!deafened) {
                        track.setVolume((peerVolumes[peerId] ?: 1.0f).toDouble())
                    }
                }
            }
        }
        if (deafened) {
            if (selfSpeaking) {
                selfSpeaking = false
                listener.onSelfSpeakingChanged(false)
            }
            for (peerId in peerSpeakingState.keys.toList()) {
                if (peerSpeakingState.put(peerId, false) == true) {
                    listener.onPeerSpeakingChanged(peerId, false)
                }
            }
        }
    }

    override fun setPeerVolume(peerId: String, volume: Float) {
        if (!volume.isFinite()) return
        val clamped = volume.coerceIn(0f, 2f)
        peerVolumes[peerId] = clamped
        synchronized(lifecycleLock) {
            if (!released.get()) remoteAudioTracks[peerId]?.setVolume(clamped.toDouble())
        }
    }

    override fun release() {
        if (!released.compareAndSet(false, true)) return

        statsScheduler?.let { exec ->
            exec.shutdownNow()
            runCatching { exec.awaitTermination(300, TimeUnit.MILLISECONDS) }
        }
        statsScheduler = null

        synchronized(lifecycleLock) {
            peerConnections.keys.toList().forEach { removePeerLocked(it) }
            synchronized(pendingIce) { pendingIce.clear() }
            peerVolumes.clear()
            peerSpeakingState.clear()
            runCatching { localAudioTrack?.dispose() }
            runCatching { localAudioSource?.dispose() }
            runCatching { audioDeviceModule?.release() }
            runCatching { factory?.dispose() }
            localAudioTrack = null
            localAudioSource = null
            audioDeviceModule = null
            factory = null
        }
    }

    private fun getOrCreatePeerConnection(remotePeerId: String, createOffer: Boolean): PeerConnection? {
        synchronized(lifecycleLock) {
            if (released.get()) return null
            peerConnections[remotePeerId]?.let { return it }
            val pcf = factory ?: return null
            val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            }

            val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate) {
                    if (released.get()) return
                    listener.onSendSignal(
                        targetPeerId = remotePeerId,
                        signalType = "ice",
                        payload = JSONObject().apply {
                            put("sdpMid", candidate.sdpMid)
                            put("sdpMLineIndex", candidate.sdpMLineIndex)
                            put("candidate", candidate.sdp)
                        }
                    )
                }

                override fun onAddTrack(receiver: RtpReceiver, mediaStreams: Array<out MediaStream>) {
                    if (released.get()) return
                    val track = receiver.track()
                    if (track is AudioTrack) {
                        remoteAudioTracks[remotePeerId] = track
                        track.setEnabled(!deafened)
                        track.setVolume((peerVolumes[remotePeerId] ?: 1.0f).toDouble())
                    }
                }

                override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {}
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                override fun onAddStream(stream: MediaStream?) {}
                override fun onRemoveStream(stream: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
            }) ?: return null

            localAudioTrack?.let { pc.addTrack(it, listOf("squadmic_stream_$selfPeerId")) }
            peerConnections[remotePeerId] = pc

            if (createOffer) {
                val offerConstraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
                }
                pc.createOffer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(desc: SessionDescription) {
                        if (released.get()) return
                        val tuned = SessionDescription(desc.type, tuneOpusSdp(desc.description))
                        pc.setLocalDescription(NoOpSdpObserver {
                            if (!released.get()) {
                                listener.onSendSignal(
                                    targetPeerId = remotePeerId,
                                    signalType = "offer",
                                    payload = JSONObject().put("sdp", tuned.description)
                                )
                            }
                        }, tuned)
                    }
                }, offerConstraints)
            }
            return pc
        }
    }

    private fun removePeer(peerId: String) {
        synchronized(lifecycleLock) { removePeerLocked(peerId) }
    }

    private fun removePeerLocked(peerId: String) {
        remoteAudioTracks.remove(peerId)
        peerVolumes.remove(peerId)
        if (peerSpeakingState.remove(peerId) == true) {
            listener.onPeerSpeakingChanged(peerId, false)
        }
        synchronized(pendingIce) { pendingIce.remove(peerId) }
        peerConnections.remove(peerId)?.let { pc ->
            runCatching { pc.close(); pc.dispose() }
        }
    }

    private fun flushPendingIce(peerId: String, pc: PeerConnection) {
        val list = synchronized(pendingIce) { pendingIce.remove(peerId) } ?: return
        for (candidate in list) {
            if (released.get()) break
            runCatching { pc.addIceCandidate(candidate) }
        }
    }

    /**
     * Tune Opus codec parameters cleanly without duplicating existing keys in a=fmtp:
     * mono, 24 kbps maxaveragebitrate, DTX enabled, in-band FEC enabled.
     */
    private fun tuneOpusSdp(sdp: String): String {
        val lines = sdp.split("\r\n").toMutableList()
        val opusPayload = lines.firstOrNull {
            it.startsWith("a=rtpmap:") && it.contains("opus/48000", ignoreCase = true)
        }?.substringAfter("a=rtpmap:")?.substringBefore(" ") ?: return sdp

        val fmtpPrefix = "a=fmtp:$opusPayload "
        val idx = lines.indexOfFirst { it.startsWith(fmtpPrefix) }
        val params = LinkedHashMap<String, String>()
        if (idx >= 0) {
            val raw = lines[idx].removePrefix(fmtpPrefix)
            for (token in raw.split(";")) {
                val part = token.trim()
                if (part.isEmpty()) continue
                val eq = part.indexOf('=')
                if (eq > 0) params[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
                else params[part] = ""
            }
        }
        params.putIfAbsent("minptime", "10")
        params["useinbandfec"] = "1"
        params["usedtx"] = "1"
        params["stereo"] = "0"
        params["maxaveragebitrate"] = "24000"

        val serialized = params.entries.joinToString(";") { (k, v) ->
            if (v.isEmpty()) k else "$k=$v"
        }
        if (idx >= 0) {
            lines[idx] = fmtpPrefix + serialized
        } else {
            val rtpmapIdx = lines.indexOfFirst { it.startsWith("a=rtpmap:$opusPayload ") }
            if (rtpmapIdx >= 0) lines.add(rtpmapIdx + 1, fmtpPrefix + serialized)
        }
        return lines.joinToString("\r\n")
    }

    private fun pollAudioLevels() {
        if (released.get()) return
        val snapshot = synchronized(lifecycleLock) {
            if (released.get()) return
            peerConnections.entries.sortedBy { it.key }.map { it.key to it.value }
        }
        val localSourceKey = snapshot.firstOrNull()?.first

        for ((peerId, pc) in snapshot) {
            if (released.get()) return
            runCatching {
                pc.getStats { report ->
                    if (released.get() || !peerConnections.containsKey(peerId)) return@getStats
                    var remoteSpeaking = false
                    var localLevel = 0.0
                    for (stat in report.statsMap.values) {
                        when (stat.type) {
                            "inbound-rtp" -> {
                                val kind = stat.members["kind"]?.toString() ?: stat.members["mediaType"]?.toString()
                                if (kind == "audio") {
                                    val level = (stat.members["audioLevel"] as? Number)?.toDouble() ?: 0.0
                                    if (level > 0.025) remoteSpeaking = true
                                }
                            }
                            "media-source" -> {
                                if (peerId == localSourceKey) {
                                    val kind = stat.members["kind"]?.toString()
                                    if (kind == "audio") {
                                        localLevel = (stat.members["audioLevel"] as? Number)?.toDouble() ?: 0.0
                                    }
                                }
                            }
                        }
                    }
                    if (!deafened) {
                        val prevRemote = peerSpeakingState.put(peerId, remoteSpeaking) ?: false
                        if (remoteSpeaking != prevRemote) {
                            listener.onPeerSpeakingChanged(peerId, remoteSpeaking)
                        }
                    }
                    if (peerId == localSourceKey && !muted && !deafened) {
                        val speakingLocal = localLevel > 0.025
                        if (speakingLocal != selfSpeaking) {
                            selfSpeaking = speakingLocal
                            listener.onSelfSpeakingChanged(speakingLocal)
                        }
                    }
                }
            }
        }
    }

    private abstract class SimpleSdpObserver : SdpObserver {
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }

    private class NoOpSdpObserver(private val onSet: () -> Unit) : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() = onSet()
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
