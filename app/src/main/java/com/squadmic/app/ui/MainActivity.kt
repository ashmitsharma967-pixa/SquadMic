package com.squadmic.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.squadmic.app.R
import com.squadmic.app.databinding.ActivityMainBinding
import com.squadmic.app.model.ConnectionMode
import com.squadmic.app.model.ConnectionStatus
import com.squadmic.app.model.DiscoveredLanParty
import com.squadmic.app.model.PartyUiState
import com.squadmic.app.model.PeerMember
import com.squadmic.app.service.PartyStore
import com.squadmic.app.service.VoiceChatService
import com.squadmic.app.util.AppPrefs
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var selectedMode: ConnectionMode = ConnectionMode.LAN

    // Persisted across Activity recreation during runtime permission dialogs
    private var pendingCommandType: String? = null
    private var pendingMode: String? = null
    private var pendingName: String? = null
    private var pendingUrl: String? = null
    private var pendingCode: String? = null
    private var pendingHostIp: String? = null

    private val rowViewsByPeer = mutableMapOf<String, View>()
    private val trackingVolumePeers = mutableSetOf<String>()
    private var lastLanKey = ""

    private val avatarColors = intArrayOf(
        R.color.avatar_bg_1,
        R.color.avatar_bg_2,
        R.color.avatar_bg_3,
        R.color.avatar_bg_4,
        R.color.avatar_bg_5,
        R.color.avatar_bg_6
    )

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO]
            ?: (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        if (micGranted) {
            dispatchPendingCommand()
        } else {
            clearPendingCommand()
            Toast.makeText(this, "Microphone permission is required for voice chat.", Toast.LENGTH_LONG).show()
        }
    }

    private val overlaySettingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        updateOverlayPermissionChip()
        if (canDrawOverlay() && PartyStore.state.value.isInParty) {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_SHOW_OVERLAY)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        if (savedInstanceState != null) {
            pendingCommandType = savedInstanceState.getString(STATE_PENDING_CMD)
            pendingMode = savedInstanceState.getString(STATE_PENDING_MODE)
            pendingName = savedInstanceState.getString(STATE_PENDING_NAME)
            pendingUrl = savedInstanceState.getString(STATE_PENDING_URL)
            pendingCode = savedInstanceState.getString(STATE_PENDING_CODE)
            pendingHostIp = savedInstanceState.getString(STATE_PENDING_HOST_IP)
        }

        // Android 15 edge-to-edge WindowInsets support
        val basePad = (18 * resources.displayMetrics.density).toInt()
        val contentChild = binding.root.getChildAt(0)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            contentChild?.setPadding(
                basePad + bars.left,
                basePad + bars.top,
                basePad + bars.right,
                basePad + bars.bottom
            )
            insets
        }

        binding.etDisplayName.setText(AppPrefs.getDisplayName(this))
        binding.etServerUrl.setText(AppPrefs.getServerUrl(this))
        selectedMode = runCatching {
            ConnectionMode.valueOf(AppPrefs.getLastMode(this))
        }.getOrDefault(ConnectionMode.LAN)

        setupClicks()
        applyModeSelection()
        updateOverlayPermissionChip()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PartyStore.state.collectLatest { state -> renderState(state) }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_PENDING_CMD, pendingCommandType)
        outState.putString(STATE_PENDING_MODE, pendingMode)
        outState.putString(STATE_PENDING_NAME, pendingName)
        outState.putString(STATE_PENDING_URL, pendingUrl)
        outState.putString(STATE_PENDING_CODE, pendingCode)
        outState.putString(STATE_PENDING_HOST_IP, pendingHostIp)
    }

    override fun onResume() {
        super.onResume()
        updateOverlayPermissionChip()
        val status = PartyStore.state.value.status
        val canScan = status == ConnectionStatus.IDLE || status == ConnectionStatus.ERROR
        if (selectedMode == ConnectionMode.LAN && canScan) {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_START_LAN_SCAN)
        }
    }

    override fun onPause() {
        super.onPause()
        val status = PartyStore.state.value.status
        if (status == ConnectionStatus.IDLE || status == ConnectionStatus.ERROR) {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_STOP_LAN_SCAN)
        }
    }

    private fun setupClicks() {
        binding.btnOverlayPerm.setOnClickListener {
            if (!canDrawOverlay()) {
                requestOverlayPermission()
            } else if (PartyStore.state.value.isInParty) {
                VoiceChatService.sendAction(this, VoiceChatService.ACTION_TOGGLE_OVERLAY)
            } else {
                Toast.makeText(this, "HUD ready. It appears automatically when you join a party.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnModeLan.setOnClickListener {
            if (PartyStore.state.value.status == ConnectionStatus.CONNECTING) return@setOnClickListener
            selectedMode = ConnectionMode.LAN
            AppPrefs.setLastMode(this, selectedMode.name)
            applyModeSelection()
            val status = PartyStore.state.value.status
            if (status == ConnectionStatus.IDLE || status == ConnectionStatus.ERROR) {
                VoiceChatService.sendAction(this, VoiceChatService.ACTION_START_LAN_SCAN)
            }
        }

        binding.btnModeInternet.setOnClickListener {
            if (PartyStore.state.value.status == ConnectionStatus.CONNECTING) return@setOnClickListener
            selectedMode = ConnectionMode.INTERNET
            AppPrefs.setLastMode(this, selectedMode.name)
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_STOP_LAN_SCAN)
            applyModeSelection()
        }

        binding.btnHostParty.setOnClickListener {
            if (PartyStore.state.value.status == ConnectionStatus.CONNECTING) return@setOnClickListener
            val name = saveAndGetDisplayName()
            val url = saveAndGetServerUrl()
            if (selectedMode == ConnectionMode.INTERNET && url.isBlank()) {
                binding.etServerUrl.requestFocus()
                Toast.makeText(this, "Enter a wss:// server URL, or switch to Offline LAN.", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            scheduleCommand(
                type = VoiceChatService.ACTION_CREATE_PARTY,
                mode = selectedMode,
                name = name,
                url = url,
                code = null,
                hostIp = null
            )
        }

        binding.btnJoinParty.setOnClickListener { triggerJoinFromInput() }

        binding.etPartyCode.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                triggerJoinFromInput()
                true
            } else {
                false
            }
        }

        binding.cardPartyCode.setOnClickListener {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_COPY_CODE)
        }

        binding.btnMute.setOnClickListener {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_TOGGLE_MUTE)
        }

        binding.btnDeafen.setOnClickListener {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_TOGGLE_DEAFEN)
        }

        binding.btnToggleOverlay.setOnClickListener {
            if (!canDrawOverlay()) {
                requestOverlayPermission()
            } else {
                VoiceChatService.sendAction(this, VoiceChatService.ACTION_TOGGLE_OVERLAY)
            }
        }

        binding.btnLockParty.setOnClickListener {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_TOGGLE_LOCK)
        }

        binding.btnLeaveParty.setOnClickListener {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_LEAVE_PARTY)
        }
    }

    private fun triggerJoinFromInput() {
        if (PartyStore.state.value.status == ConnectionStatus.CONNECTING) return
        val code = AppPrefs.normalizeCode(binding.etPartyCode.text.toString())
        if (code.length < 4) {
            binding.etPartyCode.requestFocus()
            Toast.makeText(this, "Enter the party code first.", Toast.LENGTH_SHORT).show()
            return
        }
        joinParty(code, preferredHostIp = null)
    }

    private fun joinParty(code: String, preferredHostIp: String?) {
        val name = saveAndGetDisplayName()
        val url = saveAndGetServerUrl()
        if (selectedMode == ConnectionMode.INTERNET && url.isBlank()) {
            binding.etServerUrl.requestFocus()
            Toast.makeText(this, "Enter a wss:// server URL, or switch to Offline LAN.", Toast.LENGTH_LONG).show()
            return
        }
        scheduleCommand(
            type = VoiceChatService.ACTION_JOIN_PARTY,
            mode = selectedMode,
            name = name,
            url = url,
            code = code,
            hostIp = preferredHostIp
        )
    }

    private fun scheduleCommand(
        type: String,
        mode: ConnectionMode,
        name: String,
        url: String,
        code: String?,
        hostIp: String?
    ) {
        pendingCommandType = type
        pendingMode = mode.name
        pendingName = name
        pendingUrl = url
        pendingCode = code
        pendingHostIp = hostIp

        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT)
        }

        if (needed.isEmpty()) {
            dispatchPendingCommand()
        } else {
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun dispatchPendingCommand() {
        val action = pendingCommandType ?: return
        val mode = pendingMode ?: selectedMode.name
        val name = pendingName ?: AppPrefs.getDisplayName(this)
        val url = pendingUrl ?: AppPrefs.getServerUrl(this)
        val code = pendingCode
        val hostIp = pendingHostIp
        clearPendingCommand()

        VoiceChatService.sendAction(this, action) {
            putExtra(VoiceChatService.EXTRA_MODE, mode)
            putExtra(VoiceChatService.EXTRA_DISPLAY_NAME, name)
            putExtra(VoiceChatService.EXTRA_SERVER_URL, url)
            if (code != null) putExtra(VoiceChatService.EXTRA_PARTY_CODE, code)
            if (hostIp != null) putExtra(VoiceChatService.EXTRA_LAN_HOST_IP, hostIp)
        }
    }

    private fun clearPendingCommand() {
        pendingCommandType = null
        pendingMode = null
        pendingName = null
        pendingUrl = null
        pendingCode = null
        pendingHostIp = null
    }

    private fun saveAndGetDisplayName(): String {
        val name = binding.etDisplayName.text.toString().trim().ifEmpty { AppPrefs.getDisplayName(this) }
        AppPrefs.setDisplayName(this, name)
        binding.etDisplayName.setText(name)
        return name
    }

    private fun saveAndGetServerUrl(): String {
        val url = binding.etServerUrl.text.toString().trim()
        AppPrefs.setServerUrl(this, url)
        return url
    }

    private fun applyModeSelection() {
        val isLan = selectedMode == ConnectionMode.LAN
        val activeColor = ContextCompat.getColor(this, R.color.accent_green)
        val mutedColor = ContextCompat.getColor(this, R.color.text_secondary)

        binding.btnModeLan.setBackgroundResource(if (isLan) R.drawable.bg_pill_active else android.R.color.transparent)
        binding.tvModeLanLabel.setTextColor(if (isLan) activeColor else mutedColor)
        tintIcon(binding.ivModeLanIcon, if (isLan) activeColor else mutedColor)

        binding.btnModeInternet.setBackgroundResource(if (isLan) android.R.color.transparent else R.drawable.bg_pill_active)
        binding.tvModeInternetLabel.setTextColor(if (isLan) mutedColor else activeColor)
        tintIcon(binding.ivModeInternetIcon, if (isLan) mutedColor else activeColor)

        binding.tvModeHint.text = if (isLan) {
            "No server needed • Share same Wi-Fi or Hotspot"
        } else {
            "Internet WebRTC mode • Requires your wss:// server"
        }

        binding.layoutServerUrl.visibility = if (isLan) View.GONE else View.VISIBLE
        binding.layoutLanDiscovery.visibility = if (isLan) View.VISIBLE else View.GONE
    }

    private fun renderState(state: PartyUiState) {
        val showParty = state.isInParty
        val isConnecting = state.status == ConnectionStatus.CONNECTING
        binding.layoutLobby.visibility = if (showParty) View.GONE else View.VISIBLE
        binding.layoutParty.visibility = if (showParty) View.VISIBLE else View.GONE

        if (!state.statusMessage.isNullOrBlank()) {
            binding.tvStatusBanner.visibility = View.VISIBLE
            binding.tvStatusBanner.text = state.statusMessage
            binding.tvStatusBanner.setBackgroundResource(
                if (state.isErrorStatus) R.drawable.bg_banner_error else R.drawable.bg_banner_warn
            )
            binding.tvStatusBanner.setTextColor(
                ContextCompat.getColor(this, if (state.isErrorStatus) R.color.danger_red else R.color.warn_amber)
            )
        } else {
            binding.tvStatusBanner.visibility = View.GONE
        }

        if (showParty && !state.voiceWarning.isNullOrBlank()) {
            binding.tvVoiceWarning.visibility = View.VISIBLE
            binding.tvVoiceWarning.text = state.voiceWarning
        } else {
            binding.tvVoiceWarning.visibility = View.GONE
        }

        if (!showParty) {
            renderDiscoveredLanParties(state.discoveredLanParties, isConnecting)
            binding.btnHostParty.isEnabled = !isConnecting
            binding.btnJoinParty.isEnabled = !isConnecting
            binding.btnHostParty.alpha = if (isConnecting) 0.65f else 1.0f
            binding.btnJoinParty.alpha = if (isConnecting) 0.65f else 1.0f
            binding.btnHostParty.text = if (isConnecting) "Starting Party…" else "Host New Party"
            return
        }

        val green = ContextCompat.getColor(this, R.color.accent_green)
        val red = ContextCompat.getColor(this, R.color.danger_red)
        val primary = ContextCompat.getColor(this, R.color.text_primary)

        binding.tvActiveMode.text = if (state.mode == ConnectionMode.LAN) "OFFLINE LAN" else "INTERNET"
        binding.tvActiveCount.text = "${state.members.size} / ${state.maxPeers}"
        binding.tvPartyCode.text = state.partyCode
        binding.tvHostBadge.visibility = if (state.isSelfHost) View.VISIBLE else View.GONE

        // Mute tile
        binding.tvMuteLabel.text = if (state.isMuted) "Unmute" else "Mute"
        binding.btnMute.setBackgroundResource(if (state.isMuted) R.drawable.bg_pill_danger else R.drawable.bg_pill_neutral)
        binding.tvMuteLabel.setTextColor(if (state.isMuted) red else primary)
        binding.ivMuteIcon.setImageResource(if (state.isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic)
        tintIcon(binding.ivMuteIcon, if (state.isMuted) red else primary)

        // Deafen tile
        binding.tvDeafenLabel.text = if (state.isDeafened) "Undeafen" else "Deafen"
        binding.btnDeafen.setBackgroundResource(if (state.isDeafened) R.drawable.bg_pill_danger else R.drawable.bg_pill_neutral)
        binding.tvDeafenLabel.setTextColor(if (state.isDeafened) red else primary)
        binding.ivDeafenIcon.setImageResource(if (state.isDeafened) R.drawable.ic_headset_off else R.drawable.ic_headset)
        tintIcon(binding.ivDeafenIcon, if (state.isDeafened) red else primary)

        // Overlay HUD tile
        binding.tvOverlayLabel.text = if (state.overlayVisible) "Hide HUD" else "Show HUD"
        binding.btnToggleOverlay.setBackgroundResource(
            if (state.overlayVisible) R.drawable.bg_pill_active else R.drawable.bg_pill_neutral
        )
        binding.tvOverlayLabel.setTextColor(if (state.overlayVisible) green else primary)
        tintIcon(binding.ivOverlayIcon, if (state.overlayVisible) green else primary)

        // Host lock control
        binding.btnLockParty.visibility = if (state.isSelfHost) View.VISIBLE else View.GONE
        binding.tvLockLabel.text = if (state.isLocked) "Unlock" else "Lock Party"
        binding.ivLockIcon.setImageResource(if (state.isLocked) R.drawable.ic_lock else R.drawable.ic_unlock)

        syncMemberRowsInPlace(state)
    }

    private fun renderDiscoveredLanParties(parties: List<DiscoveredLanParty>, isConnecting: Boolean) {
        val key = parties.joinToString("|") { "${it.code}:${it.hostName}:${it.memberCount}:${it.locked}:${it.epoch}" } + "#$isConnecting"
        if (key == lastLanKey) return
        lastLanKey = key

        val container = binding.lanPartyList
        container.removeAllViews()
        binding.tvLanEmpty.visibility = if (parties.isEmpty()) View.VISIBLE else View.GONE

        val inflater = LayoutInflater.from(this)
        val green = ContextCompat.getColor(this, R.color.accent_green)
        val red = ContextCompat.getColor(this, R.color.danger_red)

        for (party in parties) {
            val row = inflater.inflate(R.layout.item_lan_party, container, false)
            val icon = row.findViewById<ImageView>(R.id.lan_item_icon)
            val codeTv = row.findViewById<TextView>(R.id.lan_item_code)
            val subtitleTv = row.findViewById<TextView>(R.id.lan_item_subtitle)
            val actionTv = row.findViewById<TextView>(R.id.lan_item_action)

            codeTv.text = party.code
            subtitleTv.text = "${party.hostName} • ${party.memberCount}/${party.maxPeers} players"
            if (party.locked) {
                icon.setImageResource(R.drawable.ic_lock)
                tintIcon(icon, red)
                actionTv.text = "LOCKED"
                actionTv.setBackgroundResource(R.drawable.bg_pill_danger)
                actionTv.setTextColor(red)
                row.isEnabled = false
                row.alpha = 0.72f
            } else {
                icon.setImageResource(R.drawable.ic_wifi)
                tintIcon(icon, green)
                actionTv.text = "JOIN"
                actionTv.setBackgroundResource(R.drawable.bg_pill_active)
                actionTv.setTextColor(green)
                row.isEnabled = !isConnecting
                row.alpha = if (isConnecting) 0.65f else 1.0f
                if (!isConnecting) {
                    row.setOnClickListener {
                        selectedMode = ConnectionMode.LAN
                        joinParty(party.code, preferredHostIp = party.hostIp)
                    }
                }
            }
            container.addView(row)
        }
    }

    private fun syncMemberRowsInPlace(state: PartyUiState) {
        val container = binding.memberListContainer
        val activeIds = state.members.map { it.peerId }.toSet()
        val staleIds = rowViewsByPeer.keys.filter { it !in activeIds }
        for (id in staleIds) {
            rowViewsByPeer.remove(id)?.let { container.removeView(it) }
            trackingVolumePeers.remove(id)
        }

        val inflater = LayoutInflater.from(this)
        state.members.forEachIndexed { index, member ->
            val row = rowViewsByPeer[member.peerId] ?: inflater.inflate(
                R.layout.item_member_row,
                container,
                false
            ).also {
                rowViewsByPeer[member.peerId] = it
                container.addView(it, index.coerceAtMost(container.childCount))
            }
            if (container.indexOfChild(row) != index) {
                container.removeView(row)
                container.addView(row, index.coerceAtMost(container.childCount))
            }
            bindMemberRow(row, member, state)
        }
    }

    private fun bindMemberRow(row: View, member: PeerMember, state: PartyUiState) {
        val isSelf = member.peerId == state.selfPeerId
        val cardRoot = row.findViewById<View>(R.id.member_card_root)
        val avatarTv = row.findViewById<TextView>(R.id.member_avatar)
        val dot = row.findViewById<View>(R.id.member_dot)
        val crown = row.findViewById<ImageView>(R.id.member_crown)
        val nameTv = row.findViewById<TextView>(R.id.member_name)
        val statusTv = row.findViewById<TextView>(R.id.member_status)
        val kickBtn = row.findViewById<TextView>(R.id.member_kick)
        val volRow = row.findViewById<View>(R.id.member_volume_row)
        val volBar = row.findViewById<SeekBar>(R.id.member_volume_bar)
        val volLabel = row.findViewById<TextView>(R.id.member_volume_label)

        cardRoot.setBackgroundResource(
            if (member.isSpeaking) R.drawable.bg_card_speaking else R.drawable.bg_member_card
        )

        val colorRes = avatarColors[(member.peerId.hashCode() and 0x7fffffff) % avatarColors.size]
        avatarTv.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, colorRes))
        avatarTv.text = member.displayName
            .trim()
            .take(2)
            .uppercase()
            .ifEmpty { "P" }

        dot.setBackgroundResource(
            when {
                member.isSpeaking -> R.drawable.dot_speaking
                member.isMuted || member.isDeafened -> R.drawable.dot_muted
                else -> R.drawable.dot_idle
            }
        )
        crown.visibility = if (member.isHost) View.VISIBLE else View.GONE
        nameTv.text = if (isSelf) "${member.displayName} (You)" else member.displayName

        val statusPair = when {
            member.isDeafened -> "Deafened" to R.color.danger_red
            member.isMuted -> "Muted" to R.color.danger_red
            member.isSpeaking -> "Speaking" to R.color.accent_green
            member.isHost -> "Party host" to R.color.warn_amber
            else -> "Connected" to R.color.text_muted
        }
        statusTv.text = statusPair.first
        statusTv.setTextColor(ContextCompat.getColor(this, statusPair.second))

        if (state.isSelfHost && !isSelf) {
            kickBtn.visibility = View.VISIBLE
            kickBtn.setOnClickListener {
                VoiceChatService.sendAction(this, VoiceChatService.ACTION_KICK_PEER) {
                    putExtra(VoiceChatService.EXTRA_TARGET_PEER_ID, member.peerId)
                }
            }
        } else {
            kickBtn.visibility = View.GONE
            kickBtn.setOnClickListener(null)
        }

        if (!isSelf) {
            volRow.visibility = View.VISIBLE
            val pct = (member.volume * 100).toInt().coerceIn(0, 200)
            if (!trackingVolumePeers.contains(member.peerId)) {
                if (volBar.progress != pct) volBar.progress = pct
                volLabel.text = "$pct%"
            }
            if (volBar.tag != member.peerId) {
                volBar.tag = member.peerId
                volBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        volLabel.text = "$progress%"
                        if (fromUser) {
                            VoiceChatService.setPeerVolumeDirect(member.peerId, progress / 100f)
                        }
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) {
                        trackingVolumePeers.add(member.peerId)
                    }
                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        trackingVolumePeers.remove(member.peerId)
                    }
                })
            }
        } else {
            volRow.visibility = View.GONE
        }
    }

    private fun tintIcon(view: ImageView, color: Int) {
        ImageViewCompat.setImageTintList(view, ColorStateList.valueOf(color))
    }

    private fun canDrawOverlay(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun requestOverlayPermission() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        try {
            overlaySettingsLauncher.launch(intent)
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, "Enable 'Display over other apps' in system settings.", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateOverlayPermissionChip() {
        val ok = canDrawOverlay()
        val color = ContextCompat.getColor(this, if (ok) R.color.accent_green else R.color.warn_amber)
        binding.tvOverlayPermLabel.text = if (ok) "HUD Ready" else "Enable HUD"
        binding.tvOverlayPermLabel.setTextColor(color)
        tintIcon(binding.ivOverlayPermIcon, color)
        binding.btnOverlayPerm.setBackgroundResource(
            if (ok) R.drawable.bg_pill_active else R.drawable.bg_pill_neutral
        )
    }

    companion object {
        private const val STATE_PENDING_CMD = "pending_cmd"
        private const val STATE_PENDING_MODE = "pending_mode"
        private const val STATE_PENDING_NAME = "pending_name"
        private const val STATE_PENDING_URL = "pending_url"
        private const val STATE_PENDING_CODE = "pending_code"
        private const val STATE_PENDING_HOST_IP = "pending_host_ip"
    }
}
