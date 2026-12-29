package com.squadmic.app.audio

import com.squadmic.app.model.PeerMember
import org.json.JSONObject

interface VoiceEngineListener {
    fun onSendSignal(targetPeerId: String, signalType: String, payload: JSONObject)
    fun onSelfSpeakingChanged(isSpeaking: Boolean)
    fun onPeerSpeakingChanged(peerId: String, isSpeaking: Boolean)
}

interface VoiceEngine {
    fun start(selfPeerId: String)
    fun syncMembers(members: List<PeerMember>, selfPeerId: String)
    fun onMemberJoined(member: PeerMember, selfPeerId: String)
    fun onMemberLeft(peerId: String)
    fun onSignal(fromPeerId: String, signalType: String, payload: JSONObject)
    fun setMuted(muted: Boolean)
    fun setDeafened(deafened: Boolean)
    fun setPeerVolume(peerId: String, volume: Float)
    fun release()
}
