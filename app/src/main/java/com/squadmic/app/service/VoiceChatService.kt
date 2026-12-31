package com.squadmic.app.service

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.squadmic.app.SquadMicApp
import com.squadmic.app.audio.LanUdpVoiceEngine
import com.squadmic.app.audio.VoiceEngine
import com.squadmic.app.audio.VoiceEngineListener
import com.squadmic.app.audio.WebRtcVoiceEngine
import com.squadmic.app.model.ConnectionMode
import com.squadmic.app.model.ConnectionStatus
import com.squadmic.app.model.DiscoveredLanParty
import com.squadmic.app.model.PartyUiState
import com.squadmic.app.model.PeerMember
import com.squadmic.app.net.InternetSignalingClient
import com.squadmic.app.net.LanSignalingClient
import com.squadmic.app.net.PartySnapshot
import com.squadmic.app.net.SignalingListener
import com.squadmic.app.net.SignalingTransport
import com.squadmic.app.ui.MainActivity
import com.squadmic.app.util.AppPrefs
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class VoiceChatService : Service(), SignalingListener, VoiceEngineListener, OverlayController.Callbacks {

    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var transport: SignalingTransport? = null
    @Volatile
    private var lanScanner: LanSignalingClient? = null
    @Volatile
    private var voiceEngine: VoiceEngine? = null
    private lateinit var overlay: OverlayController
    private var wakeLock: PowerManager.WakeLock? = null
    private var audioManager: AudioManager? = null
    private var previousAudioMode: Int = AudioManager.MODE_NORMAL
    private var isForegroundActive = false

    // Thread-safe local per-player volumes preserved across snapshot refreshes
    private val localVolumes = ConcurrentHashMap<String, Float>()

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        overlay = OverlayController(this, this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::overlay.isInitialized) overlay.onConfigurationChanged()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CREATE_PARTY -> {
                val mode = parseMode(intent.getStringExtra(EXTRA_MODE))
                val name = intent.getStringExtra(EXTRA_DISPLAY_NAME) ?: AppPrefs.getDisplayName(this)
                val serverUrl = intent.getStringExtra(EXTRA_SERVER_URL) ?: AppPrefs.getServerUrl(this)
                startPartySession(mode, name, serverUrl, joinCode = null, preferredHostIp = null)
            }

            ACTION_JOIN_PARTY -> {
                val mode = parseMode(intent.getStringExtra(EXTRA_MODE))
                val name = intent.getStringExtra(EXTRA_DISPLAY_NAME) ?: AppPrefs.getDisplayName(this)
                val serverUrl = intent.getStringExtra(EXTRA_SERVER_URL) ?: AppPrefs.getServerUrl(this)
                val code = AppPrefs.normalizeCode(intent.getStringExtra(EXTRA_PARTY_CODE) ?: "")
                val hostIp = intent.getStringExtra(EXTRA_LAN_HOST_IP)
                startPartySession(mode, name, serverUrl, joinCode = code, preferredHostIp = hostIp)
            }

            ACTION_START_LAN_SCAN -> startLanDiscoveryOnly()
            ACTION_STOP_LAN_SCAN -> {
                stopLanDiscoveryOnly()
                if (transport == null && !isForegroundActive) stopSelf()
            }
            ACTION_TOGGLE_MUTE -> onToggleMute()
            ACTION_TOGGLE_DEAFEN -> onToggleDeafen()
            ACTION_TOGGLE_OVERLAY -> toggleOverlay()
            ACTION_SHOW_OVERLAY -> if (PartyStore.state.value.isInParty) overlay.show()
            ACTION_HIDE_OVERLAY -> overlay.hide()
            ACTION_TOGGLE_LOCK -> onToggleLock()
            ACTION_COPY_CODE -> onCopyCode()
            ACTION_KICK_PEER -> intent.getStringExtra(EXTRA_TARGET_PEER_ID)?.let { onKickPeer(it) }
            ACTION_PEER_VOLUME -> {
                val id = intent.getStringExtra(EXTRA_TARGET_PEER_ID) ?: return START_NOT_STICKY
                val vol = intent.getFloatExtra(EXTRA_VOLUME, 1.0f)
                if (vol.isFinite()) onPeerVolumeChanged(id, vol)
            }
            ACTION_LEAVE_PARTY -> onLeaveParty()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        mainHandler.removeCallbacksAndMessages(null)
        teardownSession(resetStatus = false)
        stopLanDiscoveryOnly()
        super.onDestroy()
    }

    private fun parseMode(raw: String?): ConnectionMode =
        runCatching { ConnectionMode.valueOf(raw ?: "LAN") }.getOrDefault(ConnectionMode.LAN)

    private fun hasRecordAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    // -------------------------------------------------------------------------
    // Session lifecycle
    // -------------------------------------------------------------------------

    private fun startPartySession(
        mode: ConnectionMode,
        displayName: String,
        serverUrl: String,
        joinCode: String?,
        preferredHostIp: String?
    ) {
        if (!hasRecordAudioPermission()) {
            PartyStore.update {
                it.copy(
                    status = ConnectionStatus.ERROR,
                    mode = mode,
                    isErrorStatus = true,
                    statusMessage = "Microphone permission is required to host or join a party."
                )
            }
            stopSelf()
            return
        }

        if (mode == ConnectionMode.INTERNET && serverUrl.isBlank()) {
            PartyStore.update {
                it.copy(
                    status = ConnectionStatus.ERROR,
                    mode = mode,
                    isErrorStatus = true,
                    statusMessage = "Enter a wss:// server URL, or switch to Offline LAN mode."
                )
            }
            stopSelf()
            return
        }

        // Start foreground IMMEDIATELY on Android 14/15 before teardown to avoid 5s FGS timeout
        PartyStore.update {
            it.copy(
                status = ConnectionStatus.CONNECTING,
                mode = mode,
                partyCode = joinCode ?: "",
                isMuted = false,
                isDeafened = false,
                isSelfSpeaking = false,
                isErrorStatus = false,
                voiceWarning = null,
                statusMessage = if (mode == ConnectionMode.LAN) {
                    if (joinCode == null) "Starting Offline LAN party…" else "Finding LAN party $joinCode…"
                } else {
                    if (joinCode == null) "Creating party…" else "Joining party $joinCode…"
                }
            )
        }
        val fgsError = startForegroundWithNotification(PartyStore.state.value)
        if (fgsError != null) {
            PartyStore.update {
                it.copy(
                    status = ConnectionStatus.ERROR,
                    mode = mode,
                    isErrorStatus = true,
                    statusMessage = "Could not start voice service ($fgsError). Try again while SquadMic is open."
                )
            }
            stopSelf()
            return
        }

        teardownSession(resetStatus = false)
        stopLanDiscoveryOnly()
        acquireVoiceEnvironment()

        val newTransport: SignalingTransport = when (mode) {
            ConnectionMode.INTERNET -> InternetSignalingClient(serverUrl, this)
            ConnectionMode.LAN -> LanSignalingClient(this, this)
        }
        transport = newTransport

        voiceEngine = when (mode) {
            ConnectionMode.INTERNET -> WebRtcVoiceEngine(this, this)
            ConnectionMode.LAN -> LanUdpVoiceEngine(this)
        }

        if (joinCode == null) {
            newTransport.createParty(displayName)
        } else {
            newTransport.joinParty(joinCode, displayName, preferredHostIp)
        }
    }

    private fun startLanDiscoveryOnly() {
        if (transport != null || lanScanner != null) return
        lanScanner = LanSignalingClient(this, object : SignalingListener {
            override fun onLanPartiesDiscovered(parties: List<DiscoveredLanParty>) {
                PartyStore.update { it.copy(discoveredLanParties = parties) }
            }
            override fun onPartyJoined(selfPeerId: String, snapshot: PartySnapshot) {}
            override fun onMemberJoined(member: PeerMember, snapshot: PartySnapshot) {}
            override fun onMemberLeft(peerId: String, reason: String, snapshot: PartySnapshot) {}
            override fun onMemberUpdated(member: PeerMember) {}
            override fun onHostChanged(newHostPeerId: String, previousHostPeerId: String, epoch: Int) {}
            override fun onHostMigrating(newHostName: String) {}
            override fun onPartyLockChanged(locked: Boolean) {}
            override fun onSignal(fromPeerId: String, signalType: String, payload: JSONObject) {}
            override fun onKicked(reason: String) {}
            override fun onError(code: String, message: String) {}
            override fun onDisconnected(reason: String) {}
        })
    }

    private fun stopLanDiscoveryOnly() {
        lanScanner?.close()
        lanScanner = null
    }

    private fun teardownSession(resetStatus: Boolean) {
        mainHandler.removeCallbacksAndMessages(null)
        overlay.hide()
        val eng = voiceEngine
        voiceEngine = null
        runCatching { eng?.release() }
        val tr = transport
        transport = null
        runCatching { tr?.close() }
        localVolumes.clear()
        releaseVoiceEnvironment()
        if (resetStatus) {
            PartyStore.reset()
        }
    }

    private fun acquireVoiceEnvironment() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SquadMic::VoiceWakeLock").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)
                }
            }
        }
        audioManager?.let { am ->
            runCatching { previousAudioMode = am.mode }
            runCatching { am.mode = AudioManager.MODE_IN_COMMUNICATION }
            runCatching { am.isMicrophoneMute = false }
        }
    }

    private fun releaseVoiceEnvironment() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        audioManager?.let { am -> runCatching { am.mode = previousAudioMode } }
    }

    private fun applyVolumes(members: List<PeerMember>): List<PeerMember> {
        return members.map { m -> m.copy(volume = localVolumes[m.peerId] ?: m.volume) }
    }

    private fun flashStatus(message: String, clearAfterMs: Long = 3000L) {
        PartyStore.update { it.copy(statusMessage = message, isErrorStatus = false) }
        mainHandler.postDelayed({
            PartyStore.update { state ->
                if (state.statusMessage == message) state.copy(statusMessage = null) else state
            }
            if (isForegroundActive) overlay.render(PartyStore.state.value)
        }, clearAfterMs)
    }

    private fun pushStateToUiAndNotification() {
        val state = PartyStore.state.value
        overlay.render(state)
        if (isForegroundActive) updateNotification(state)
    }

    // -------------------------------------------------------------------------
    // SignalingListener callbacks
    // -------------------------------------------------------------------------

    override fun onPartyJoined(selfPeerId: String, snapshot: PartySnapshot) {
        val enrichedMembers = applyVolumes(snapshot.members)
        val selfMember = enrichedMembers.firstOrNull { it.peerId == selfPeerId }
        val mode = PartyStore.state.value.mode
        val noLanNetwork = mode == ConnectionMode.LAN &&
            selfMember?.isHost == true &&
            (selfMember.hostAddress.isNullOrBlank() || selfMember.hostAddress == "127.0.0.1")

        // Transition to CONNECTED first so users always see their party & code immediately
        PartyStore.update {
            it.copy(
                status = ConnectionStatus.CONNECTED,
                partyCode = snapshot.code,
                selfPeerId = selfPeerId,
                hostPeerId = snapshot.hostPeerId,
                epoch = snapshot.epoch,
                maxPeers = snapshot.maxPeers,
                isLocked = snapshot.locked,
                members = enrichedMembers,
                statusMessage = null,
                isErrorStatus = false,
                voiceWarning = if (noLanNetwork) {
                    "No Wi-Fi or Hotspot detected. Connect friends to the same Wi-Fi or Hotspot to join."
                } else null
            )
        }

        // Start audio engine safely without tearing down the signaling party on OEM mic/audio quirks
        val engineError = runCatching {
            voiceEngine?.start(selfPeerId)
            voiceEngine?.syncMembers(enrichedMembers, selfPeerId)
        }.exceptionOrNull()

        if (engineError != null) {
            val detail = engineError.message?.takeIf { it.isNotBlank() } ?: engineError.javaClass.simpleName
            PartyStore.update {
                it.copy(
                    voiceWarning = "Party created, but audio could not start ($detail). Close other mic apps and retry."
                )
            }
        }

        pushStateToUiAndNotification()

        if (AppPrefs.isAutoOverlayEnabled(this) && overlay.canDrawOverlay()) {
            overlay.show()
        }
    }

    override fun onMemberJoined(member: PeerMember, snapshot: PartySnapshot) {
        val enrichedMembers = applyVolumes(snapshot.members)
        val selfId = PartyStore.state.value.selfPeerId
        runCatching { voiceEngine?.onMemberJoined(member, selfId) }
        PartyStore.update {
            it.copy(
                hostPeerId = snapshot.hostPeerId,
                isLocked = snapshot.locked,
                members = enrichedMembers
            )
        }
        flashStatus("${member.displayName} joined")
        pushStateToUiAndNotification()
    }

    override fun onMemberLeft(peerId: String, reason: String, snapshot: PartySnapshot) {
        val departedName = PartyStore.state.value.members.firstOrNull { it.peerId == peerId }?.displayName ?: "Player"
        localVolumes.remove(peerId)
        runCatching { voiceEngine?.onMemberLeft(peerId) }
        val enrichedMembers = applyVolumes(snapshot.members)
        PartyStore.update {
            it.copy(
                hostPeerId = snapshot.hostPeerId,
                isLocked = snapshot.locked,
                epoch = snapshot.epoch,
                members = enrichedMembers
            )
        }
        flashStatus(if (reason == "kicked") "$departedName was kicked" else "$departedName left")
        pushStateToUiAndNotification()
    }

    override fun onMemberUpdated(member: PeerMember) {
        PartyStore.update { state ->
            val updated = state.members.map { existing ->
                if (existing.peerId == member.peerId) {
                    member.copy(volume = localVolumes[member.peerId] ?: existing.volume)
                } else existing
            }
            state.copy(members = updated)
        }
        overlay.render(PartyStore.state.value)
    }

    override fun onHostChanged(newHostPeerId: String, previousHostPeerId: String, epoch: Int) {
        val currentEpoch = PartyStore.state.value.epoch
        if (epoch < currentEpoch) return
        val newHostName = PartyStore.state.value.members
            .firstOrNull { it.peerId == newHostPeerId }?.displayName ?: "Player"
        val isMe = newHostPeerId == PartyStore.state.value.selfPeerId
        PartyStore.update { state ->
            state.copy(
                status = ConnectionStatus.CONNECTED,
                hostPeerId = newHostPeerId,
                epoch = epoch,
                members = state.members.map { it.copy(isHost = it.peerId == newHostPeerId) }
            )
        }
        flashStatus(if (isMe) "You are now the host" else "$newHostName is now host", 4000L)
        pushStateToUiAndNotification()
    }

    override fun onHostMigrating(newHostName: String) {
        PartyStore.update {
            it.copy(
                status = ConnectionStatus.MIGRATING_HOST,
                isErrorStatus = false,
                statusMessage = "Host left • switching to $newHostName…"
            )
        }
        pushStateToUiAndNotification()
    }

    override fun onPartyLockChanged(locked: Boolean) {
        PartyStore.update { it.copy(isLocked = locked) }
        flashStatus(if (locked) "Party locked" else "Party unlocked")
        pushStateToUiAndNotification()
    }

    override fun onSignal(fromPeerId: String, signalType: String, payload: JSONObject) {
        runCatching { voiceEngine?.onSignal(fromPeerId, signalType, payload) }
    }

    override fun onKicked(reason: String) {
        mainHandler.post {
            val prevMode = PartyStore.state.value.mode
            val prevLan = PartyStore.state.value.discoveredLanParties
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show()
            teardownSession(resetStatus = false)
            PartyStore.update {
                PartyUiState(
                    status = ConnectionStatus.ERROR,
                    mode = prevMode,
                    isErrorStatus = true,
                    statusMessage = reason,
                    discoveredLanParties = prevLan
                )
            }
            stopForegroundSafely()
            stopSelf()
        }
    }

    override fun onError(code: String, message: String) {
        val inParty = PartyStore.state.value.isInParty
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            if (!inParty) {
                val prevMode = PartyStore.state.value.mode
                val prevLan = PartyStore.state.value.discoveredLanParties
                teardownSession(resetStatus = false)
                PartyStore.update {
                    PartyUiState(
                        status = ConnectionStatus.ERROR,
                        mode = prevMode,
                        isErrorStatus = true,
                        statusMessage = message,
                        discoveredLanParties = prevLan
                    )
                }
                stopForegroundSafely()
                stopSelf()
            } else {
                PartyStore.update { it.copy(statusMessage = message, isErrorStatus = true) }
                pushStateToUiAndNotification()
            }
        }
    }

    override fun onDisconnected(reason: String) {
        mainHandler.post {
            val wasInParty = PartyStore.state.value.isInParty
            val prevMode = PartyStore.state.value.mode
            val prevLan = PartyStore.state.value.discoveredLanParties
            teardownSession(resetStatus = false)
            PartyStore.update {
                if (wasInParty) {
                    PartyUiState(
                        status = ConnectionStatus.ERROR,
                        mode = prevMode,
                        isErrorStatus = true,
                        statusMessage = reason,
                        discoveredLanParties = prevLan
                    )
                } else {
                    PartyUiState(
                        mode = prevMode,
                        discoveredLanParties = prevLan
                    )
                }
            }
            stopForegroundSafely()
            stopSelf()
        }
    }

    override fun onLanPartiesDiscovered(parties: List<DiscoveredLanParty>) {
        PartyStore.update { it.copy(discoveredLanParties = parties) }
    }

    override fun onLanSessionKeyReady(key: ByteArray) {
        (voiceEngine as? LanUdpVoiceEngine)?.setSessionKey(key)
    }

    // -------------------------------------------------------------------------
    // VoiceEngineListener callbacks
    // -------------------------------------------------------------------------

    override fun onSendSignal(targetPeerId: String, signalType: String, payload: JSONObject) {
        transport?.sendSignal(targetPeerId, signalType, payload)
    }

    override fun onSelfSpeakingChanged(isSpeaking: Boolean) {
        var muted = false
        var deafened = false
        PartyStore.update { s ->
            muted = s.isMuted
            deafened = s.isDeafened
            s.copy(
                isSelfSpeaking = isSpeaking,
                members = s.members.map {
                    if (it.peerId == s.selfPeerId) it.copy(isSpeaking = isSpeaking) else it
                }
            )
        }
        transport?.updateState(muted, deafened, isSpeaking)
        overlay.render(PartyStore.state.value)
    }

    override fun onPeerSpeakingChanged(peerId: String, isSpeaking: Boolean) {
        PartyStore.update { s ->
            s.copy(members = s.members.map {
                if (it.peerId == peerId) it.copy(isSpeaking = isSpeaking) else it
            })
        }
        overlay.render(PartyStore.state.value)
    }

    // -------------------------------------------------------------------------
    // OverlayController.Callbacks
    // -------------------------------------------------------------------------

    override fun onToggleMute() {
        var nextMuted = false
        var deafened = false
        PartyStore.update { s ->
            nextMuted = !s.isMuted
            deafened = s.isDeafened
            s.copy(
                isMuted = nextMuted,
                isSelfSpeaking = if (nextMuted) false else s.isSelfSpeaking,
                members = s.members.map {
                    if (it.peerId == s.selfPeerId) {
                        it.copy(isMuted = nextMuted, isSpeaking = if (nextMuted) false else it.isSpeaking)
                    } else it
                }
            )
        }
        voiceEngine?.setMuted(nextMuted)
        transport?.updateState(nextMuted, deafened, false)
        pushStateToUiAndNotification()
    }

    override fun onToggleDeafen() {
        var muted = false
        var nextDeafened = false
        PartyStore.update { s ->
            muted = s.isMuted
            nextDeafened = !s.isDeafened
            s.copy(
                isDeafened = nextDeafened,
                isSelfSpeaking = if (nextDeafened) false else s.isSelfSpeaking,
                members = s.members.map {
                    if (it.peerId == s.selfPeerId) {
                        it.copy(isDeafened = nextDeafened, isSpeaking = if (nextDeafened) false else it.isSpeaking)
                    } else it
                }
            )
        }
        voiceEngine?.setDeafened(nextDeafened)
        transport?.updateState(muted, nextDeafened, false)
        pushStateToUiAndNotification()
    }

    override fun onToggleLock() {
        val cur = PartyStore.state.value
        if (!cur.isSelfHost) return
        transport?.setPartyLocked(!cur.isLocked)
    }

    override fun onCopyCode() {
        val code = PartyStore.state.value.partyCode
        if (code.isEmpty()) return
        mainHandler.post {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("Party Code", code)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                clip.description.extras = android.os.PersistableBundle().apply {
                    putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                }
            }
            cm.setPrimaryClip(clip)
            Toast.makeText(this, "Copied party code (hidden from preview)", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onLeaveParty() {
        transport?.leaveParty()
        teardownSession(resetStatus = true)
        stopForegroundSafely()
        stopSelf()
    }

    override fun onPeerVolumeChanged(peerId: String, volume: Float) {
        if (!volume.isFinite()) return
        val clamped = volume.coerceIn(0f, 2f)
        localVolumes[peerId] = clamped
        voiceEngine?.setPeerVolume(peerId, clamped)
        PartyStore.update { s ->
            s.copy(members = s.members.map {
                if (it.peerId == peerId) it.copy(volume = clamped) else it
            })
        }
        overlay.render(PartyStore.state.value)
    }

    override fun onKickPeer(peerId: String) {
        if (!PartyStore.state.value.isSelfHost) return
        transport?.kickPeer(peerId)
    }

    override fun onOpenApp() {
        runCatching {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
        }
    }

    override fun onOverlayVisibilityChanged(visible: Boolean) {
        PartyStore.update { it.copy(overlayVisible = visible) }
    }

    private fun toggleOverlay() {
        if (overlay.isShowing()) {
            overlay.hide()
        } else if (overlay.canDrawOverlay()) {
            overlay.show()
        } else {
            mainHandler.post {
                Toast.makeText(this, "Open SquadMic to grant 'Display over other apps'", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Foreground notification with quick controls
    // -------------------------------------------------------------------------

    private fun startForegroundWithNotification(state: PartyUiState): String? {
        val notification = buildNotification(state)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return try {
                startForeground(NOTIFICATION_ID, notification)
                isForegroundActive = true
                null
            } catch (t: Throwable) {
                isForegroundActive = false
                t.javaClass.simpleName
            }
        }
        val candidateTypes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            listOf(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            listOf(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        }
        var lastError: String? = null
        for (type in candidateTypes) {
            try {
                startForeground(NOTIFICATION_ID, notification, type)
                isForegroundActive = true
                return null
            } catch (t: Throwable) {
                lastError = t.javaClass.simpleName
            }
        }
        isForegroundActive = false
        return lastError ?: "FGS_ERROR"
    }

    private fun stopForegroundSafely() {
        isForegroundActive = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    private fun updateNotification(state: PartyUiState) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(state))
    }

    private fun buildNotification(state: PartyUiState): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val mutePi = actionPendingIntent(1, ACTION_TOGGLE_MUTE)
        val deafenPi = actionPendingIntent(2, ACTION_TOGGLE_DEAFEN)
        val overlayPi = actionPendingIntent(3, ACTION_TOGGLE_OVERLAY)
        val leavePi = actionPendingIntent(4, ACTION_LEAVE_PARTY)

        val modeLabel = if (state.mode == ConnectionMode.LAN) "LAN" else "Internet"
        val title = if (state.partyCode.isNotEmpty()) {
            "Party ${state.partyCode} • ${state.members.size}/${state.maxPeers} ($modeLabel)"
        } else {
            "SquadMic • Connecting…"
        }
        val subtitle = when {
            state.status == ConnectionStatus.MIGRATING_HOST -> state.statusMessage ?: "Switching host…"
            state.isDeafened -> "Deafened"
            state.isMuted -> "Mic muted"
            state.isSelfHost -> "Voice active • You are host"
            else -> "Voice active"
        }

        return NotificationCompat.Builder(this, SquadMicApp.CHANNEL_VOICE_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, if (state.isMuted) "Unmute" else "Mute", mutePi)
            .addAction(0, if (state.isDeafened) "Undeafen" else "Deafen", deafenPi)
            .addAction(0, if (state.overlayVisible) "Hide HUD" else "Overlay", overlayPi)
            .addAction(0, "Leave", leavePi)
            .build()
    }

    private fun actionPendingIntent(reqCode: Int, action: String): PendingIntent {
        val intent = Intent(this, VoiceChatService::class.java).apply { this.action = action }
        return PendingIntent.getService(
            this, reqCode, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }

    companion object {
        private const val NOTIFICATION_ID = 1001

        @Volatile
        private var activeInstance: VoiceChatService? = null

        const val ACTION_CREATE_PARTY = "com.squadmic.app.CREATE_PARTY"
        const val ACTION_JOIN_PARTY = "com.squadmic.app.JOIN_PARTY"
        const val ACTION_LEAVE_PARTY = "com.squadmic.app.LEAVE_PARTY"
        const val ACTION_TOGGLE_MUTE = "com.squadmic.app.TOGGLE_MUTE"
        const val ACTION_TOGGLE_DEAFEN = "com.squadmic.app.TOGGLE_DEAFEN"
        const val ACTION_TOGGLE_OVERLAY = "com.squadmic.app.TOGGLE_OVERLAY"
        const val ACTION_SHOW_OVERLAY = "com.squadmic.app.SHOW_OVERLAY"
        const val ACTION_HIDE_OVERLAY = "com.squadmic.app.HIDE_OVERLAY"
        const val ACTION_TOGGLE_LOCK = "com.squadmic.app.TOGGLE_LOCK"
        const val ACTION_COPY_CODE = "com.squadmic.app.COPY_CODE"
        const val ACTION_KICK_PEER = "com.squadmic.app.KICK_PEER"
        const val ACTION_PEER_VOLUME = "com.squadmic.app.PEER_VOLUME"
        const val ACTION_START_LAN_SCAN = "com.squadmic.app.START_LAN_SCAN"
        const val ACTION_STOP_LAN_SCAN = "com.squadmic.app.STOP_LAN_SCAN"

        const val EXTRA_MODE = "mode"
        const val EXTRA_DISPLAY_NAME = "display_name"
        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_PARTY_CODE = "party_code"
        const val EXTRA_LAN_HOST_IP = "lan_host_ip"
        const val EXTRA_TARGET_PEER_ID = "target_peer_id"
        const val EXTRA_VOLUME = "volume"

        /** Fast zero-overhead in-process volume update (avoids startService() on every SeekBar tick). */
        fun setPeerVolumeDirect(peerId: String, volume: Float) {
            activeInstance?.onPeerVolumeChanged(peerId, volume)
        }

        fun sendAction(context: Context, action: String, configure: (Intent.() -> Unit)? = null) {
            val intent = Intent(context, VoiceChatService::class.java).apply {
                this.action = action
                configure?.invoke(this)
            }
            runCatching {
                if (action == ACTION_CREATE_PARTY || action == ACTION_JOIN_PARTY) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(intent)
                    } else {
                        context.startService(intent)
                    }
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
