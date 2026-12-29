package com.squadmic.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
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
    private var selectedMode: ConnectionMode = ConnectionMode.INTERNET
    private var pendingAction: (() -> Unit)? = null
    private val rowViewsByPeer = mutableMapOf<String, View>()
    private val trackingVolumePeers = mutableSetOf<String>()
    private var lastLanKey = ""

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val micGranted = results[Manifest.permission.RECORD_AUDIO]
            ?: (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        if (micGranted) {
            pendingAction?.invoke()
        } else {
            Toast.makeText(this, "Microphone permission is required for voice chat.", Toast.LENGTH_LONG).show()
        }
        pendingAction = null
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
        }.getOrDefault(ConnectionMode.INTERNET)

        setupClicks()
        applyModeSelection()
        updateOverlayPermissionChip()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                PartyStore.state.collectLatest { state -> renderState(state) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateOverlayPermissionChip()
        if (selectedMode == ConnectionMode.LAN && !PartyStore.state.value.isInParty) {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_START_LAN_SCAN)
        }
    }

    override fun onPause() {
        super.onPause()
        if (!PartyStore.state.value.isInParty) {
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
                Toast.makeText(this, "Overlay ready! It will appear automatically in-party.", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnModeInternet.setOnClickListener {
            if (PartyStore.state.value.status == ConnectionStatus.CONNECTING) return@setOnClickListener
            selectedMode = ConnectionMode.INTERNET
            AppPrefs.setLastMode(this, selectedMode.name)
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_STOP_LAN_SCAN)
            applyModeSelection()
        }

        binding.btnModeLan.setOnClickListener {
            if (PartyStore.state.value.status == ConnectionStatus.CONNECTING) return@setOnClickListener
            selectedMode = ConnectionMode.LAN
            AppPrefs.setLastMode(this, selectedMode.name)
            applyModeSelection()
            if (!PartyStore.state.value.isInParty) {
                VoiceChatService.sendAction(this, VoiceChatService.ACTION_START_LAN_SCAN)
            }
        }

        binding.btnHostParty.setOnClickListener {
            if (PartyStore.state.value.status == ConnectionStatus.CONNECTING) return@setOnClickListener
            val name = saveAndGetDisplayName()
            val url = saveAndGetServerUrl()
            ensurePermissionsAndRun {
                VoiceChatService.sendAction(this, VoiceChatService.ACTION_CREATE_PARTY) {
                    putExtra(VoiceChatService.EXTRA_MODE, selectedMode.name)
                    putExtra(VoiceChatService.EXTRA_DISPLAY_NAME, name)
                    putExtra(VoiceChatService.EXTRA_SERVER_URL, url)
                }
            }
        }

        binding.btnJoinParty.setOnClickListener {
            if (PartyStore.state.value.status == ConnectionStatus.CONNECTING) return@setOnClickListener
            val code = AppPrefs.normalizeCode(binding.etPartyCode.text.toString())
            if (code.length < 4) {
                Toast.makeText(this, "Enter the party code first.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            joinParty(code, preferredHostIp = null)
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

    private fun joinParty(code: String, preferredHostIp: String?) {
        val name = saveAndGetDisplayName()
        val url = saveAndGetServerUrl()
        ensurePermissionsAndRun {
            VoiceChatService.sendAction(this, VoiceChatService.ACTION_JOIN_PARTY) {
                putExtra(VoiceChatService.EXTRA_MODE, selectedMode.name)
                putExtra(VoiceChatService.EXTRA_DISPLAY_NAME, name)
                putExtra(VoiceChatService.EXTRA_SERVER_URL, url)
                putExtra(VoiceChatService.EXTRA_PARTY_CODE, code)
                if (preferredHostIp != null) {
                    putExtra(VoiceChatService.EXTRA_LAN_HOST_IP, preferredHostIp)
                }
            }
        }
    }

    private fun saveAndGetDisplayName(): String {
        val name = binding.etDisplayName.text.toString().trim().ifEmpty { AppPrefs.getDisplayName(this) }
        AppPrefs.setDisplayName(this, name)
        binding.etDisplayName.setText(name)
        return name
    }

    private fun saveAndGetServerUrl(): String {
        val url = binding.etServerUrl.text.toString().trim().ifEmpty { AppPrefs.getServerUrl(this) }
        AppPrefs.setServerUrl(this, url)
        binding.etServerUrl.setText(url)
        return url
    }

    private fun applyModeSelection() {
        val isLan = selectedMode == ConnectionMode.LAN
        binding.btnModeInternet.setBackgroundResource(if (isLan) R.drawable.bg_pill_neutral else R.drawable.bg_pill_active)
        binding.btnModeInternet.setTextColor(ContextCompat.getColor(this, if (isLan) R.color.text_secondary else R.color.accent_green))

        binding.btnModeLan.setBackgroundResource(if (isLan) R.drawable.bg_pill_active else R.drawable.bg_pill_neutral)
        binding.btnModeLan.setTextColor(ContextCompat.getColor(this, if (isLan) R.color.accent_green else R.color.text_secondary))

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
        } else {
            binding.tvStatusBanner.visibility = View.GONE
        }

        if (!showParty) {
            renderDiscoveredLanParties(state.discoveredLanParties, isConnecting)
            binding.btnHostParty.isEnabled = !isConnecting
            binding.btnJoinParty.isEnabled = !isConnecting
            binding.btnHostParty.alpha = if (isConnecting) 0.6f else 1.0f
            binding.btnHostParty.text = if (isConnecting) "Connecting…" else "Host New Party"
            return
        }

        binding.tvActiveMode.text = if (state.mode == ConnectionMode.LAN) "OFFLINE LAN" else "INTERNET"
        binding.tvActiveCount.text = "${state.members.size} / ${state.maxPeers}"
        binding.tvPartyCode.text = state.partyCode
        binding.tvHostBadge.visibility = if (state.isSelfHost) View.VISIBLE else View.GONE

        binding.btnMute.text = if (state.isMuted) "Unmute" else "Mute"
        binding.btnMute.setBackgroundResource(if (state.isMuted) R.drawable.bg_pill_danger else R.drawable.bg_pill_neutral)
        binding.btnMute.setTextColor(ContextCompat.getColor(this, if (state.isMuted) R.color.danger_red else R.color.text_primary))

        binding.btnDeafen.text = if (state.isDeafened) "Undeafen" else "Deafen"
        binding.btnDeafen.setBackgroundResource(if (state.isDeafened) R.drawable.bg_pill_danger else R.drawable.bg_pill_neutral)
        binding.btnDeafen.setTextColor(ContextCompat.getColor(this, if (state.isDeafened) R.color.danger_red else R.color.text_primary))

        binding.btnToggleOverlay.text = if (state.overlayVisible) "Hide HUD" else "Show HUD"
        binding.btnToggleOverlay.setBackgroundResource(
            if (state.overlayVisible) R.drawable.bg_pill_active else R.drawable.bg_pill_neutral
        )

        binding.btnLockParty.visibility = if (state.isSelfHost) View.VISIBLE else View.GONE
        binding.btnLockParty.text = if (state.isLocked) "🔒 Unlock Party" else "🔓 Lock Party"

        syncMemberRowsInPlace(state)
    }

    private fun renderDiscoveredLanParties(parties: List<DiscoveredLanParty>, isConnecting: Boolean) {
        val key = parties.joinToString("|") { "${it.code}:${it.memberCount}:${it.locked}:${it.epoch}" } + "#$isConnecting"
        if (key == lastLanKey) return
        lastLanKey = key

        val container = binding.lanPartyList
        container.removeAllViews()
        binding.tvLanEmpty.visibility = if (parties.isEmpty()) View.VISIBLE else View.GONE

        for (party in parties) {
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundResource(R.drawable.bg_input)
                setPadding(28, 22, 28, 22)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 14 }
            }
            val label = TextView(this).apply {
                text = "${party.code}  •  ${party.hostName} (${party.memberCount}/${party.maxPeers})" +
                    if (party.locked) " 🔒" else ""
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val joinTag = TextView(this).apply {
                text = if (party.locked) "LOCKED" else "JOIN"
                setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (party.locked) R.color.danger_red else R.color.accent_green
                    )
                )
                textSize = 12f
                paint.isFakeBoldText = true
            }
            card.addView(label)
            card.addView(joinTag)
            if (!party.locked && !isConnecting) {
                card.setOnClickListener {
                    selectedMode = ConnectionMode.LAN
                    joinParty(party.code, preferredHostIp = party.hostIp)
                }
            }
            container.addView(card)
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
        val dot = row.findViewById<View>(R.id.member_dot)
        val crown = row.findViewById<TextView>(R.id.member_crown)
        val nameTv = row.findViewById<TextView>(R.id.member_name)
        val statusTv = row.findViewById<TextView>(R.id.member_status)
        val kickBtn = row.findViewById<TextView>(R.id.member_kick)
        val volRow = row.findViewById<View>(R.id.member_volume_row)
        val volBar = row.findViewById<SeekBar>(R.id.member_volume_bar)
        val volLabel = row.findViewById<TextView>(R.id.member_volume_label)

        dot.setBackgroundResource(
            when {
                member.isSpeaking -> R.drawable.dot_speaking
                member.isMuted || member.isDeafened -> R.drawable.dot_muted
                else -> R.drawable.dot_idle
            }
        )
        crown.visibility = if (member.isHost) View.VISIBLE else View.GONE
        nameTv.text = if (isSelf) "${member.displayName} (You)" else member.displayName
        statusTv.text = when {
            member.isDeafened -> "Deafened"
            member.isMuted -> "Muted"
            member.isSpeaking -> "Speaking"
            else -> ""
        }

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

    private fun ensurePermissionsAndRun(action: () -> Unit) {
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
            action()
        } else {
            pendingAction = action
            permissionLauncher.launch(needed.toTypedArray())
        }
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
        binding.btnOverlayPerm.text = if (ok) "Overlay: ON" else "Enable Overlay"
        binding.btnOverlayPerm.setTextColor(
            ContextCompat.getColor(this, if (ok) R.color.accent_green else R.color.warn_amber)
        )
        binding.btnOverlayPerm.setBackgroundResource(
            if (ok) R.drawable.bg_pill_active else R.drawable.bg_pill_neutral
        )
    }
}
