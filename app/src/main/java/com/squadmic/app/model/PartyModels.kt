package com.squadmic.app.model

enum class ConnectionMode {
    INTERNET,
    LAN
}

enum class ConnectionStatus {
    IDLE,
    CONNECTING,
    CONNECTED,
    MIGRATING_HOST,
    RECONNECTING,
    ERROR
}

data class PeerMember(
    val peerId: String,
    val displayName: String,
    val joinSeq: Long,
    val isHost: Boolean = false,
    val isMuted: Boolean = false,
    val isDeafened: Boolean = false,
    val isSpeaking: Boolean = false,
    val hostAddress: String? = null, // used in LAN mode for deterministic host migration
    val volume: Float = 1.0f // local per-player gain: 0.0f .. 2.0f
)

data class DiscoveredLanParty(
    val code: String,
    val hostName: String,
    val hostIp: String,
    val tcpPort: Int,
    val memberCount: Int,
    val maxPeers: Int,
    val locked: Boolean,
    val epoch: Int,
    val lastSeenMs: Long = System.currentTimeMillis()
)

data class PartyUiState(
    val status: ConnectionStatus = ConnectionStatus.IDLE,
    val mode: ConnectionMode = ConnectionMode.LAN,
    val partyCode: String = "",
    val selfPeerId: String = "",
    val hostPeerId: String = "",
    val epoch: Int = 1,
    val maxPeers: Int = MAX_PEERS,
    val isLocked: Boolean = false,
    val isMuted: Boolean = false,
    val isDeafened: Boolean = false,
    val isSelfSpeaking: Boolean = false,
    val overlayVisible: Boolean = false,
    val statusMessage: String? = null,
    val isErrorStatus: Boolean = false,
    val voiceWarning: String? = null,
    val members: List<PeerMember> = emptyList(),
    val discoveredLanParties: List<DiscoveredLanParty> = emptyList()
) {
    val isInParty: Boolean
        get() = partyCode.isNotEmpty() &&
            (status == ConnectionStatus.CONNECTED ||
                status == ConnectionStatus.MIGRATING_HOST ||
                status == ConnectionStatus.RECONNECTING)

    val isSelfHost: Boolean
        get() = selfPeerId.isNotEmpty() && selfPeerId == hostPeerId

    companion object {
        const val MAX_PEERS = 8
    }
}
