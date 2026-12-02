package com.egoist.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class Mode { DISARMED, STARTING, LISTENING, PLAYING, ERROR }

internal data class UiState(
    val mode: Mode = Mode.DISARMED,
    val armed: Boolean = false,
    val error: Int? = null,
    val speakerUnavailable: Boolean = false,
    internal val restartingAfterPlayback: Boolean = false,
) {
    val canStartEdit: Boolean get() = mode != Mode.STARTING || restartingAfterPlayback
}

internal object AppState {
    val machine = SessionMachine()
    val state = machine.state
    var mainVisible = false
}

// The foreground service is the single writer and handles commands and callbacks on main.
internal class SessionMachine {
    private val mutableState = MutableStateFlow(UiState())
    val state = mutableState.asStateFlow()
    private var nextSession = 0L
    var sessionId: Long? = null
        private set
    private var started = false

    fun arm(): Boolean {
        if (state.value.armed || sessionId != null) return false
        mutableState.value = UiState(Mode.STARTING, armed = true)
        return true
    }

    fun listening() {
        val current = state.value
        if (current.mode == Mode.STARTING && current.armed) {
            mutableState.value = current.copy(mode = Mode.LISTENING, restartingAfterPlayback = false)
        }
    }

    fun begin(automatic: Boolean): Long? {
        val current = state.value
        if (sessionId != null || !current.canStartEdit || (automatic && current.mode != Mode.LISTENING)) return null
        val id = ++nextSession
        sessionId = id
        started = false
        mutableState.value = UiState(Mode.PLAYING, armed = current.armed)
        return id
    }

    fun audioStarted(id: Long): Boolean {
        if (id != sessionId || started) return false
        started = true
        return true
    }

    fun speakerUnavailable(id: Long, unavailable: Boolean) {
        if (id == sessionId) mutableState.value = state.value.copy(speakerUnavailable = unavailable)
    }

    fun finish(id: Long, error: Int? = null): Boolean {
        if (id != sessionId) return false
        sessionId = null
        mutableState.value = when {
            state.value.armed -> UiState(Mode.STARTING, armed = true, error = error, restartingAfterPlayback = true)
            error != null -> UiState(Mode.ERROR, error = error)
            else -> UiState()
        }
        return true
    }

    fun disarm() {
        sessionId = null
        mutableState.value = UiState()
    }

    fun error(message: Int) {
        sessionId = null
        mutableState.value = UiState(Mode.ERROR, error = message)
    }
}

internal fun videoPosition(audioMs: Long, videoDurationMs: Long): Long =
    if (videoDurationMs > 0) audioMs.coerceAtLeast(0) % videoDurationMs else 0
