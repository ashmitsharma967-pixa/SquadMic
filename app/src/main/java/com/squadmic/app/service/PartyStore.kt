package com.squadmic.app.service

import com.squadmic.app.model.PartyUiState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single in-memory reactive state hub shared between VoiceChatService,
 * OverlayController, and MainActivity (zero Binder boilerplate, ultra light).
 */
object PartyStore {
    private val _state = MutableStateFlow(PartyUiState())
    val state: StateFlow<PartyUiState> = _state.asStateFlow()

    fun update(transform: (PartyUiState) -> PartyUiState) {
        _state.update(transform)
    }

    fun reset() {
        _state.value = PartyUiState()
    }
}
