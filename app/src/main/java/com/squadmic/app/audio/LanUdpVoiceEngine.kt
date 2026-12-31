package com.squadmic.app.audio

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import com.squadmic.app.crypto.LanCrypto
import com.squadmic.app.model.PeerMember
import com.squadmic.app.net.LanSignalingClient
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * End-to-end encrypted (AES-256-GCM) ultra-low-latency UDP voice engine for offline LAN / hotspot mode.
 *
 * Security & Privacy guarantees:
 * - Strictly RAM-only: EVERY audio buffer and session key byte array is explicitly zero-filled
 *   on consume/evict/mute/deafen/release. Zero files saved to disk.
 * - Mandatory AES-256-GCM encryption (`SQME`) + 64-packet sliding anti-replay window per peer.
 * - Refuses to send or accept plaintext audio packets if no session key is installed.
 * - Accepts packets ONLY from signaling-verified member peerIds matching their known LAN IP.
 */
class LanUdpVoiceEngine(
    private val listener: VoiceEngineListener
) : VoiceEngine {

    private class PeerFrame(val samples: ShortArray, val timestampMs: Long)

    @Volatile
    private var pool: ExecutorService? = null
    private val running = AtomicBoolean(false)

    @Volatile
    private var selfPeerId: String = ""
    @Volatile
    private var muted: Boolean = false
    @Volatile
    private var deafened: Boolean = false
    @Volatile
    private var selfSpeaking: Boolean = false

    @Volatile
    private var sessionKey: ByteArray? = null
    private val txSeq = AtomicLong(1L)
    private val replayTracker = LanCrypto.PeerReplayTracker()

    private val peerAddresses = ConcurrentHashMap<String, InetAddress>()
    private val peerVolumes = ConcurrentHashMap<String, Float>()
    private val peerFrames = ConcurrentHashMap<String, PeerFrame>()
    private val peerSpeakingState = ConcurrentHashMap<String, Boolean>()

    @Volatile
    private var udpSocket: DatagramSocket? = null
    @Volatile
    private var audioRecord: AudioRecord? = null
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var aec: AcousticEchoCanceler? = null
    @Volatile
    private var ns: NoiseSuppressor? = null
    @Volatile
    private var agc: AutomaticGainControl? = null

    fun setSessionKey(key: ByteArray) {
        if (key.size != LanCrypto.KEY_BYTES) return
        val copy = key.copyOf()
        val prev = sessionKey
        sessionKey = copy
        prev?.fill(0)
        txSeq.set(1L)
        replayTracker.clear()
    }

    @SuppressLint("MissingPermission")
    override fun start(selfPeerId: String) {
        this.selfPeerId = selfPeerId
        if (!running.compareAndSet(false, true)) return

        try {
            var boundSocket: DatagramSocket? = null
            var lastBindError: Throwable? = null
            repeat(3) { attempt ->
                if (boundSocket != null) return@repeat
                try {
                    boundSocket = DatagramSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(LanSignalingClient.LAN_AUDIO_PORT))
                        runCatching { trafficClass = 0xB8 } // DSCP EF (best-effort QoS)
                    }
                } catch (e: Throwable) {
                    lastBindError = e
                    if (attempt < 2) runCatching { Thread.sleep(120) }
                }
            }
            val sock = boundSocket ?: throw (lastBindError ?: IllegalStateException("UDP audio port busy"))
            udpSocket = sock

            val minRecBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minRecBuf <= 0) {
                throw IllegalStateException("Microphone buffer unavailable ($minRecBuf)")
            }
            val recordBufSize = max(minRecBuf, FRAME_BYTES * 2)
            val record = createAudioRecordWithFallback(recordBufSize)
                ?: throw IllegalStateException("Microphone failed to initialize (check if another app is using it)")
            audioRecord = record

            val sessionId = record.audioSessionId
            runCatching {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                }
            }
            runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
                }
            }
            runCatching {
                if (AutomaticGainControl.isAvailable()) {
                    agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
                }
            }

            val minPlayBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minPlayBuf <= 0) {
                throw IllegalStateException("Speaker buffer unavailable ($minPlayBuf)")
            }
            val playBufSize = max(minPlayBuf, FRAME_BYTES * 3)
            val track = createAudioTrackWithFallback(playBufSize)
                ?: throw IllegalStateException("Audio output failed to initialize")
            audioTrack = track

            val exec = Executors.newFixedThreadPool(3)
            pool = exec
            exec.execute { captureAndSendLoop(record, sock) }
            exec.execute { receiveLoop(sock) }
            exec.execute { mixAndPlayLoop(track) }
        } catch (t: Throwable) {
            release()
            throw t
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecordWithFallback(bufferSize: Int): AudioRecord? {
        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC
        )
        for (source in sources) {
            val rec = runCatching {
                AudioRecord(
                    source,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }.getOrNull() ?: continue
            if (rec.state == AudioRecord.STATE_INITIALIZED) return rec
            runCatching { rec.release() }
        }
        return null
    }

    private fun createAudioTrackWithFallback(bufferSize: Int): AudioTrack? {
        val configs = arrayOf(
            AudioAttributes.USAGE_VOICE_COMMUNICATION to AudioAttributes.CONTENT_TYPE_SPEECH,
            AudioAttributes.USAGE_MEDIA to AudioAttributes.CONTENT_TYPE_SPEECH
        )
        for ((usage, content) in configs) {
            val track = runCatching {
                AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(usage)
                            .setContentType(content)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferSize)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
            }.getOrNull() ?: continue
            if (track.state == AudioTrack.STATE_INITIALIZED) return track
            runCatching { track.release() }
        }
        return null
    }

    override fun syncMembers(members: List<PeerMember>, selfPeerId: String) {
        this.selfPeerId = selfPeerId
        val activeIds = members.map { it.peerId }.filter { it != selfPeerId }.toSet()

        peerAddresses.keys.retainAll(activeIds)
        peerVolumes.keys.retainAll(activeIds)
        replayTracker.retainOnly(activeIds)

        val frameIt = peerFrames.entries.iterator()
        while (frameIt.hasNext()) {
            val entry = frameIt.next()
            if (entry.key !in activeIds) {
                frameIt.remove()
                entry.value.samples.fill(0)
            }
        }
        val speakIt = peerSpeakingState.entries.iterator()
        while (speakIt.hasNext()) {
            val entry = speakIt.next()
            if (entry.key !in activeIds) {
                speakIt.remove()
                if (entry.value) listener.onPeerSpeakingChanged(entry.key, false)
            }
        }

        for (member in members) {
            if (member.peerId == selfPeerId) continue
            peerVolumes.putIfAbsent(member.peerId, member.volume.takeIf { it.isFinite() }?.coerceIn(0f, 2f) ?: 1.0f)
            member.hostAddress?.let { ip ->
                runCatching { peerAddresses[member.peerId] = InetAddress.getByName(ip) }
            }
        }
    }

    override fun onMemberJoined(member: PeerMember, selfPeerId: String) {
        if (member.peerId == selfPeerId) return
        peerVolumes.putIfAbsent(member.peerId, member.volume.takeIf { it.isFinite() }?.coerceIn(0f, 2f) ?: 1.0f)
        member.hostAddress?.let { ip ->
            runCatching { peerAddresses[member.peerId] = InetAddress.getByName(ip) }
        }
    }

    override fun onMemberLeft(peerId: String) {
        peerAddresses.remove(peerId)
        peerVolumes.remove(peerId)
        replayTracker.remove(peerId)
        peerFrames.remove(peerId)?.samples?.fill(0)
        if (peerSpeakingState.remove(peerId) == true) {
            listener.onPeerSpeakingChanged(peerId, false)
        }
    }

    override fun onSignal(fromPeerId: String, signalType: String, payload: JSONObject) {
        // LAN UDP voice engine exchanges encrypted audio directly without SDP/ICE
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        if (muted && selfSpeaking) {
            selfSpeaking = false
            listener.onSelfSpeakingChanged(false)
        }
    }

    override fun setDeafened(deafened: Boolean) {
        this.deafened = deafened
        if (deafened) {
            if (selfSpeaking) {
                selfSpeaking = false
                listener.onSelfSpeakingChanged(false)
            }
            clearAllPeerFrames()
            for (peerId in peerSpeakingState.keys.toList()) {
                if (peerSpeakingState.put(peerId, false) == true) {
                    listener.onPeerSpeakingChanged(peerId, false)
                }
            }
        }
    }

    override fun setPeerVolume(peerId: String, volume: Float) {
        if (!volume.isFinite()) return
        peerVolumes[peerId] = volume.coerceIn(0f, 2f)
    }

    override fun release() {
        if (!running.compareAndSet(true, false)) {
            sessionKey?.fill(0)
            sessionKey = null
            replayTracker.clear()
            return
        }

        // 1) Stop active I/O first so worker loops unblock immediately
        runCatching { udpSocket?.close() }
        runCatching { audioRecord?.stop() }
        runCatching { audioTrack?.stop() }

        // 2) Wait briefly for worker threads to exit BEFORE releasing native audio handles
        pool?.let { exec ->
            exec.shutdownNow()
            runCatching { exec.awaitTermination(400, TimeUnit.MILLISECONDS) }
        }
        pool = null

        // 3) Release native audio handles
        runCatching { audioRecord?.release() }
        runCatching { audioTrack?.release() }
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { agc?.release() }
        audioRecord = null
        audioTrack = null
        aec = null
        ns = null
        agc = null
        udpSocket = null

        sessionKey?.fill(0)
        sessionKey = null
        replayTracker.clear()
        peerAddresses.clear()
        peerVolumes.clear()
        clearAllPeerFrames()
        peerSpeakingState.clear()
    }

    private fun clearAllPeerFrames() {
        val it = peerFrames.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            it.remove()
            e.value.samples.fill(0)
        }
    }

    private fun captureAndSendLoop(record: AudioRecord, sock: DatagramSocket) {
        val pcm = ShortArray(FRAME_SAMPLES)
        var silenceFrames = 0

        try {
            runCatching { record.startRecording() }
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) return

            while (running.get() && !Thread.currentThread().isInterrupted) {
                val read = runCatching { record.read(pcm, 0, FRAME_SAMPLES) }.getOrDefault(AudioRecord.ERROR_DEAD_OBJECT)
                if (read == AudioRecord.ERROR_DEAD_OBJECT) break
                if (read <= 0) {
                    pcm.fill(0)
                    runCatching { Thread.sleep(10) }
                    continue
                }

                if (muted || deafened) {
                    pcm.fill(0)
                    if (selfSpeaking) {
                        selfSpeaking = false
                        listener.onSelfSpeakingChanged(false)
                    }
                    continue
                }

                val rms = computeRms(pcm, read)
                val voiceActive = rms > SPEAKING_THRESHOLD_RMS
                if (voiceActive) {
                    silenceFrames = 0
                    if (!selfSpeaking) {
                        selfSpeaking = true
                        listener.onSelfSpeakingChanged(true)
                    }
                } else {
                    silenceFrames++
                    if (silenceFrames > HANGOVER_FRAMES && selfSpeaking) {
                        selfSpeaking = false
                        listener.onSelfSpeakingChanged(false)
                    }
                    if (silenceFrames > HANGOVER_FRAMES) {
                        pcm.fill(0)
                        continue
                    }
                }

                val key = sessionKey
                if (key == null) {
                    pcm.fill(0)
                    continue
                }
                val idBytes = selfPeerId.toByteArray(Charsets.UTF_8)
                if (idBytes.isEmpty() || idBytes.size > 32) {
                    pcm.fill(0)
                    continue
                }

                val encoded = ImaAdpcm.encode(pcm, read)
                pcm.fill(0)
                val data = runCatching {
                    LanCrypto.encryptAudioPacket(key, selfPeerId, txSeq.getAndIncrement(), encoded)
                }.getOrNull()
                encoded.fill(0)
                if (data == null) continue

                for ((_, addr) in peerAddresses) {
                    if (!running.get()) break
                    runCatching {
                        sock.send(DatagramPacket(data, data.size, addr, LanSignalingClient.LAN_AUDIO_PORT))
                    }
                }
                data.fill(0)
            }
        } finally {
            pcm.fill(0)
        }
    }

    private fun receiveLoop(sock: DatagramSocket) {
        val buf = ByteArray(1024)
        try {
            while (running.get() && !sock.isClosed && !Thread.currentThread().isInterrupted) {
                val pkt = DatagramPacket(buf, buf.size)
                val received = try {
                    sock.receive(pkt)
                    true
                } catch (_: Exception) {
                    if (!running.get() || sock.isClosed) break
                    false
                }
                if (!received) continue

                try {
                    val key = sessionKey ?: continue
                    if (deafened) continue

                    // Mandatory AES-256-GCM decryption & authentication (drops any plaintext/forged packet)
                    val decrypted = LanCrypto.decryptAudioPacket(key, buf, pkt.length) ?: continue
                    try {
                        val fromPeerId = decrypted.peerId
                        if (fromPeerId == selfPeerId) continue

                        // Only accept packets from signaling-known party members matching their IP
                        val knownAddr = peerAddresses[fromPeerId] ?: continue
                        if (knownAddr != pkt.address) continue

                        // Anti-replay check (64-packet sliding window per peer)
                        if (!replayTracker.accept(fromPeerId, decrypted.seq)) continue

                        val decoded = ShortArray(FRAME_SAMPLES)
                        val count = ImaAdpcm.decode(decrypted.payload, 0, decrypted.payload.size, decoded)
                        if (count > 0) {
                            val speakingNow = computeRms(decoded, count) > SPEAKING_THRESHOLD_RMS * 0.8
                            val prevFrame = peerFrames.put(fromPeerId, PeerFrame(decoded, System.currentTimeMillis()))
                            prevFrame?.samples?.fill(0)
                            val prevSpeak = peerSpeakingState.put(fromPeerId, speakingNow) ?: false
                            if (speakingNow != prevSpeak) {
                                listener.onPeerSpeakingChanged(fromPeerId, speakingNow)
                            }
                        } else {
                            decoded.fill(0)
                        }
                    } finally {
                        decrypted.payload.fill(0)
                    }
                } finally {
                    buf.fill(0)
                }
            }
        } finally {
            buf.fill(0)
        }
    }

    private fun mixAndPlayLoop(track: AudioTrack) {
        val mixed = IntArray(FRAME_SAMPLES)
        val outPcm = ShortArray(FRAME_SAMPLES)
        try {
            runCatching { track.play() }
            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) return

            while (running.get() && !Thread.currentThread().isInterrupted) {
                val startNs = System.nanoTime()
                mixed.fill(0)
                val now = System.currentTimeMillis()
                var hasAudio = false

                if (!deafened) {
                    // Consume each frame at most once so DTX pauses never buzz/replay stale audio
                    for (peerId in peerFrames.keys.toList()) {
                        val entry = peerFrames.remove(peerId) ?: continue
                        if (now - entry.timestampMs > 250L) {
                            entry.samples.fill(0)
                            if (peerSpeakingState.put(peerId, false) == true) {
                                listener.onPeerSpeakingChanged(peerId, false)
                            }
                            continue
                        }
                        val vol = peerVolumes[peerId] ?: 1.0f
                        if (vol > 0.01f) {
                            hasAudio = true
                            for (i in 0 until FRAME_SAMPLES) {
                                mixed[i] += (entry.samples[i] * vol).toInt()
                            }
                        }
                        entry.samples.fill(0)
                    }
                    // Clear speaking dot cleanly after silence timeout
                    for ((peerId, speaking) in peerSpeakingState) {
                        if (speaking && !peerFrames.containsKey(peerId)) {
                            if (peerSpeakingState.put(peerId, false) == true) {
                                listener.onPeerSpeakingChanged(peerId, false)
                            }
                        }
                    }
                }

                if (hasAudio) {
                    for (i in 0 until FRAME_SAMPLES) {
                        outPcm[i] = max(-32768, min(32767, mixed[i])).toShort()
                    }
                    runCatching { track.write(outPcm, 0, FRAME_SAMPLES) }
                    outPcm.fill(0)
                }

                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                val sleepMs = (FRAME_MS - elapsedMs).coerceAtLeast(1L)
                runCatching { Thread.sleep(sleepMs) }
            }
        } finally {
            mixed.fill(0)
            outPcm.fill(0)
        }
    }

    private fun computeRms(samples: ShortArray, count: Int): Double {
        if (count <= 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            val v = samples[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / count)
    }

    companion object {
        private const val SAMPLE_RATE = 16000
        private const val FRAME_MS = 20L
        private const val FRAME_SAMPLES = 320 // 16000 * 0.020
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val SPEAKING_THRESHOLD_RMS = 420.0
        private const val HANGOVER_FRAMES = 12 // ~240ms trailing voice gate
        private val MAGIC = byteArrayOf('S'.code.toByte(), 'Q'.code.toByte(), 'M'.code.toByte(), 'V'.code.toByte())
    }
}
