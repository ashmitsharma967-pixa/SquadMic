package com.squadmic.app.service

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.squadmic.app.R
import com.squadmic.app.model.ConnectionMode
import com.squadmic.app.model.PartyUiState
import com.squadmic.app.model.PeerMember
import kotlin.math.abs

/**
 * Lightweight SYSTEM_ALERT_WINDOW floating bubble + expandable mini HUD.
 *
 * Hardened against all QA findings:
 * - Assigns `rootView` only AFTER `wm.addView` succeeds (`@Volatile` visibility).
 * - Updates member rows IN-PLACE by peerId so SeekBars are NEVER destroyed mid-drag when someone speaks.
 * - Uses real panel inner width for height measurement (no 1px wrapping bug) & caps dynamically for landscape games.
 * - Restores edge-snapped bubble position on collapse & handles configuration/orientation changes.
 * - Proper `actionMasked`, `ACTION_CANCEL`, and `pendingSingleTap` cancellation on drag/hide.
 */
class OverlayController(
    private val context: Context,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onToggleMute()
        fun onToggleDeafen()
        fun onToggleLock()
        fun onCopyCode()
        fun onLeaveParty()
        fun onPeerVolumeChanged(peerId: String, volume: Float)
        fun onKickPeer(peerId: String)
        fun onOpenApp()
        fun onOverlayVisibilityChanged(visible: Boolean)
    }

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val inflater = LayoutInflater.from(context)

    @Volatile
    private var rootView: View? = null
    private var bubbleView: View? = null
    private var panelView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var expanded = false
    private var savedBubbleX = 0
    private var savedBubbleY = 0
    private var latestState: PartyUiState = PartyUiState()
    private val rowViewsByPeer = mutableMapOf<String, View>()
    private val trackingVolumePeers = mutableSetOf<String>()

    fun canDrawOverlay(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    private fun screenSizePx(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val dm = context.resources.displayMetrics
            dm.widthPixels to dm.heightPixels
        }
    }

    @SuppressLint("InflateParams", "ClickableViewAccessibility")
    fun show() {
        mainHandler.post {
            if (rootView != null || !canDrawOverlay()) return@post

            val density = context.resources.displayMetrics.density
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = (12 * density).toInt()
                y = (120 * density).toInt()
            }
            savedBubbleX = params.x
            savedBubbleY = params.y

            val root = inflater.inflate(R.layout.overlay_squadmic, null)
            val bubble = root.findViewById<View>(R.id.overlay_bubble)
            val panel = root.findViewById<View>(R.id.overlay_panel)

            val secondaryTint = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(context, R.color.text_secondary)
            )
            val amberTint = android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(context, R.color.warn_amber)
            )
            androidx.core.widget.ImageViewCompat.setImageTintList(
                root.findViewById(R.id.overlay_btn_lock),
                amberTint
            )
            androidx.core.widget.ImageViewCompat.setImageTintList(
                root.findViewById(R.id.overlay_btn_open),
                secondaryTint
            )
            androidx.core.widget.ImageViewCompat.setImageTintList(
                root.findViewById(R.id.overlay_btn_collapse),
                secondaryTint
            )

            setupBubbleTouch(bubble, params)
            setupPanelActions(root)

            val added = runCatching { wm.addView(root, params) }.isSuccess
            if (!added) return@post

            rootView = root
            bubbleView = bubble
            panelView = panel
            layoutParams = params
            callbacks.onOverlayVisibilityChanged(true)
            render(latestState)
        }
    }

    fun hide() {
        mainHandler.post {
            mainHandler.removeCallbacksAndMessages(null)
            val view = rootView ?: return@post
            runCatching { wm.removeView(view) }
            rootView = null
            bubbleView = null
            panelView = null
            layoutParams = null
            expanded = false
            rowViewsByPeer.clear()
            trackingVolumePeers.clear()
            callbacks.onOverlayVisibilityChanged(false)
        }
    }

    fun onConfigurationChanged() {
        mainHandler.post {
            val root = rootView ?: return@post
            val params = layoutParams ?: return@post
            val density = context.resources.displayMetrics.density
            val (w, h) = screenSizePx()
            val margin = (8 * density).toInt()
            val safeY = (48 * density).toInt()
            if (expanded) {
                val maxX = (w - (292 * density)).toInt().coerceAtLeast(margin)
                val maxY = (h - (220 * density)).toInt().coerceAtLeast(safeY)
                params.x = params.x.coerceIn(margin, maxX)
                params.y = params.y.coerceIn(safeY, maxY)
                updateScrollMaxHeight(root.findViewById(R.id.overlay_member_list))
            } else {
                val bw = bubbleView?.width?.takeIf { it > 0 } ?: (56 * density).toInt()
                params.x = if (params.x + bw / 2 < w / 2) margin else (w - bw - margin).coerceAtLeast(margin)
                params.y = params.y.coerceIn(safeY, (h - bw - safeY).coerceAtLeast(safeY))
                savedBubbleX = params.x
                savedBubbleY = params.y
            }
            runCatching { wm.updateViewLayout(root, params) }
        }
    }

    fun isShowing(): Boolean = rootView != null

    fun render(state: PartyUiState) {
        latestState = state
        mainHandler.post {
            val root = rootView ?: return@post
            val anyoneSpeaking = state.isSelfSpeaking || state.members.any { it.isSpeaking }

            val bubbleBg = root.findViewById<View>(R.id.overlay_bubble_ring)
            val bubbleIcon = root.findViewById<android.widget.ImageView>(R.id.overlay_bubble_icon)
            val bubbleCount = root.findViewById<TextView>(R.id.overlay_bubble_count)

            val green = androidx.core.content.ContextCompat.getColor(context, R.color.accent_green)
            val red = androidx.core.content.ContextCompat.getColor(context, R.color.danger_red)
            val amber = androidx.core.content.ContextCompat.getColor(context, R.color.warn_amber)
            val primary = androidx.core.content.ContextCompat.getColor(context, R.color.text_primary)

            bubbleBg.setBackgroundResource(
                when {
                    state.isDeafened -> R.drawable.bg_bubble_deafen
                    state.isMuted -> R.drawable.bg_bubble_muted
                    anyoneSpeaking -> R.drawable.bg_bubble_speaking
                    else -> R.drawable.bg_bubble_idle
                }
            )
            when {
                state.isDeafened -> {
                    bubbleIcon.setImageResource(R.drawable.ic_headset_off)
                    androidx.core.widget.ImageViewCompat.setImageTintList(bubbleIcon, android.content.res.ColorStateList.valueOf(amber))
                }
                state.isMuted -> {
                    bubbleIcon.setImageResource(R.drawable.ic_mic_off)
                    androidx.core.widget.ImageViewCompat.setImageTintList(bubbleIcon, android.content.res.ColorStateList.valueOf(red))
                }
                else -> {
                    bubbleIcon.setImageResource(R.drawable.ic_headset)
                    androidx.core.widget.ImageViewCompat.setImageTintList(
                        bubbleIcon,
                        android.content.res.ColorStateList.valueOf(if (anyoneSpeaking) green else primary)
                    )
                }
            }
            bubbleCount.text = "${state.members.size}/${state.maxPeers}"

            val codeText = root.findViewById<TextView>(R.id.overlay_party_code)
            val modeBadge = root.findViewById<TextView>(R.id.overlay_mode_badge)
            val statusText = root.findViewById<TextView>(R.id.overlay_status_text)
            val lockBtn = root.findViewById<ImageButton>(R.id.overlay_btn_lock)
            val muteBtn = root.findViewById<TextView>(R.id.overlay_btn_mute)
            val deafenBtn = root.findViewById<TextView>(R.id.overlay_btn_deafen)

            codeText.text = state.partyCode.ifEmpty { "------" }
            modeBadge.text = if (state.mode == ConnectionMode.LAN) "LAN" else "NET"
            val statusDisplay = state.statusMessage ?: state.voiceWarning
            if (!statusDisplay.isNullOrBlank()) {
                statusText.visibility = View.VISIBLE
                statusText.text = statusDisplay
            } else {
                statusText.visibility = View.GONE
            }

            lockBtn.visibility = if (state.isSelfHost) View.VISIBLE else View.GONE
            lockBtn.alpha = if (state.isLocked) 1.0f else 0.72f
            lockBtn.setImageResource(
                if (state.isLocked) R.drawable.ic_lock
                else R.drawable.ic_unlock
            )

            muteBtn.text = if (state.isMuted) "Unmute" else "Mute"
            muteBtn.setBackgroundResource(
                if (state.isMuted) R.drawable.bg_pill_danger else R.drawable.bg_pill_neutral
            )
            muteBtn.setTextColor(if (state.isMuted) red else primary)

            deafenBtn.text = if (state.isDeafened) "Undeafen" else "Deafen"
            deafenBtn.setBackgroundResource(
                if (state.isDeafened) R.drawable.bg_pill_danger else R.drawable.bg_pill_neutral
            )
            deafenBtn.setTextColor(if (state.isDeafened) red else primary)

            val memberContainer = root.findViewById<LinearLayout>(R.id.overlay_member_list)
            syncMemberRowsInPlace(memberContainer, state)
        }
    }

    private fun syncMemberRowsInPlace(container: LinearLayout, state: PartyUiState) {
        val activeIds = state.members.map { it.peerId }.toSet()
        val staleIds = rowViewsByPeer.keys.filter { it !in activeIds }
        for (id in staleIds) {
            rowViewsByPeer.remove(id)?.let { container.removeView(it) }
            trackingVolumePeers.remove(id)
        }

        state.members.forEachIndexed { index, member ->
            val row = rowViewsByPeer[member.peerId] ?: inflater.inflate(
                R.layout.item_overlay_member,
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

        if (expanded || staleIds.isNotEmpty()) {
            updateScrollMaxHeight(container)
        }
    }

    private fun updateScrollMaxHeight(container: LinearLayout) {
        val scroll = rootView?.findViewById<View>(R.id.overlay_member_scroll) ?: return
        val density = context.resources.displayMetrics.density
        val (_, screenH) = screenSizePx()
        // Adapt dynamically for landscape phones so the panel never clips off-screen
        val maxHeightPx = minOf(
            (210 * density).toInt(),
            (screenH - (185 * density).toInt()).coerceAtLeast((84 * density).toInt())
        )
        val innerWidthPx = (258 * density).toInt()
        container.measure(
            View.MeasureSpec.makeMeasureSpec(innerWidthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val lp = scroll.layoutParams
        lp.height = if (container.measuredHeight > maxHeightPx) maxHeightPx else ViewGroup.LayoutParams.WRAP_CONTENT
        scroll.layoutParams = lp
    }

    private fun bindMemberRow(row: View, member: PeerMember, state: PartyUiState) {
        val isSelf = member.peerId == state.selfPeerId
        val speakingDot = row.findViewById<View>(R.id.overlay_member_dot)
        val nameTv = row.findViewById<TextView>(R.id.overlay_member_name)
        val crownIv = row.findViewById<android.widget.ImageView>(R.id.overlay_member_crown)
        val statusTv = row.findViewById<TextView>(R.id.overlay_member_state)
        val kickBtn = row.findViewById<TextView>(R.id.overlay_member_kick)
        val volumeBar = row.findViewById<SeekBar>(R.id.overlay_member_volume)

        speakingDot.setBackgroundResource(
            when {
                member.isSpeaking -> R.drawable.dot_speaking
                member.isMuted || member.isDeafened -> R.drawable.dot_muted
                else -> R.drawable.dot_idle
            }
        )

        nameTv.text = if (isSelf) "${member.displayName} (You)" else member.displayName
        crownIv.visibility = if (member.isHost) View.VISIBLE else View.GONE
        if (member.isHost) {
            androidx.core.widget.ImageViewCompat.setImageTintList(
                crownIv,
                android.content.res.ColorStateList.valueOf(
                    androidx.core.content.ContextCompat.getColor(context, R.color.warn_amber)
                )
            )
        }
        statusTv.text = when {
            member.isDeafened -> "Deaf"
            member.isMuted -> "Muted"
            member.isSpeaking -> "Talking"
            else -> ""
        }

        if (state.isSelfHost && !isSelf) {
            kickBtn.visibility = View.VISIBLE
            kickBtn.setOnClickListener { callbacks.onKickPeer(member.peerId) }
        } else {
            kickBtn.visibility = View.GONE
            kickBtn.setOnClickListener(null)
        }

        if (!isSelf) {
            volumeBar.visibility = View.VISIBLE
            if (!trackingVolumePeers.contains(member.peerId)) {
                val pct = (member.volume * 100).toInt().coerceIn(0, 200)
                if (volumeBar.progress != pct) volumeBar.progress = pct
            }
            if (volumeBar.tag != member.peerId) {
                volumeBar.tag = member.peerId
                volumeBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (fromUser) {
                            callbacks.onPeerVolumeChanged(member.peerId, progress / 100f)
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
            volumeBar.visibility = View.GONE
        }
    }

    private fun setupPanelActions(root: View) {
        root.findViewById<View>(R.id.overlay_btn_collapse).setOnClickListener { setExpanded(false) }
        root.findViewById<View>(R.id.overlay_party_code).setOnClickListener { callbacks.onCopyCode() }
        root.findViewById<View>(R.id.overlay_btn_open).setOnClickListener {
            setExpanded(false)
            callbacks.onOpenApp()
        }
        root.findViewById<View>(R.id.overlay_btn_lock).setOnClickListener { callbacks.onToggleLock() }
        root.findViewById<View>(R.id.overlay_btn_mute).setOnClickListener { callbacks.onToggleMute() }
        root.findViewById<View>(R.id.overlay_btn_deafen).setOnClickListener { callbacks.onToggleDeafen() }
        root.findViewById<View>(R.id.overlay_btn_leave).setOnClickListener { callbacks.onLeaveParty() }
    }

    private fun setExpanded(expand: Boolean) {
        val params = layoutParams ?: return
        val root = rootView ?: return
        val density = context.resources.displayMetrics.density
        val (w, h) = screenSizePx()
        val margin = (8 * density).toInt()
        val safeY = (44 * density).toInt()

        if (expand && !expanded) {
            savedBubbleX = params.x
            savedBubbleY = params.y
        }
        expanded = expand
        bubbleView?.visibility = if (expand) View.GONE else View.VISIBLE
        panelView?.visibility = if (expand) View.VISIBLE else View.GONE

        if (expand) {
            val maxX = (w - (292 * density)).toInt().coerceAtLeast(margin)
            val maxY = (h - (220 * density)).toInt().coerceAtLeast(safeY)
            params.x = params.x.coerceIn(margin, maxX)
            params.y = params.y.coerceIn(safeY, maxY)
            updateScrollMaxHeight(root.findViewById(R.id.overlay_member_list))
        } else {
            params.x = savedBubbleX
            params.y = savedBubbleY
        }
        runCatching { wm.updateViewLayout(root, params) }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupBubbleTouch(bubble: View, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var downRawX = 0f
        var downRawY = 0f
        var lastTapMs = 0L
        var moved = false
        var pendingSingleTap: Runnable? = null

        val density = context.resources.displayMetrics.density
        val touchSlop = 10 * density

        val snapToEdge = {
            val root = rootView
            if (root != null) {
                val (w, h) = screenSizePx()
                val margin = (8 * density).toInt()
                val safeY = (44 * density).toInt()
                val bw = bubble.width.takeIf { it > 0 } ?: (56 * density).toInt()
                val bh = bubble.height.takeIf { it > 0 } ?: (56 * density).toInt()
                params.x = if (params.x + bw / 2 < w / 2) margin else (w - bw - margin).coerceAtLeast(margin)
                params.y = params.y.coerceIn(safeY, (h - bh - safeY).coerceAtLeast(safeY))
                savedBubbleX = params.x
                savedBubbleY = params.y
                runCatching { wm.updateViewLayout(root, params) }
            }
        }

        bubble.setOnTouchListener { _, event ->
            val root = rootView ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    moved = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
                        pendingSingleTap = null
                    }
                    if (moved) {
                        params.x = initialX + dx.toInt()
                        params.y = initialY + dy.toInt()
                        runCatching { wm.updateViewLayout(root, params) }
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapMs < 260L) {
                            pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
                            pendingSingleTap = null
                            callbacks.onToggleMute()
                            lastTapMs = 0L
                        } else {
                            lastTapMs = now
                            val runnable = Runnable {
                                if (rootView != null && !expanded) setExpanded(true)
                                pendingSingleTap = null
                            }
                            pendingSingleTap = runnable
                            mainHandler.postDelayed(runnable, 260L)
                        }
                    } else {
                        snapToEdge()
                    }
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    pendingSingleTap?.let { mainHandler.removeCallbacks(it) }
                    pendingSingleTap = null
                    if (moved) snapToEdge()
                    true
                }

                else -> false
            }
        }
    }
}
