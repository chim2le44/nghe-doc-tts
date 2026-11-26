package com.local.ttsreader.playback

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Manages countdown and end-of-chapter sleep timers for playback. */
class SleepTimerManager(
    private val scope: CoroutineScope,
    private val onExpire: () -> Unit
) {
    private val _mode = MutableStateFlow<SleepTimerMode>(SleepTimerMode.Off)
    val mode: StateFlow<SleepTimerMode> = _mode.asStateFlow()

    private var countdownJob: Job? = null

    fun setMode(mode: SleepTimerMode) {
        countdownJob?.cancel()
        countdownJob = null

        when (mode) {
            SleepTimerMode.Off -> _mode.value = SleepTimerMode.Off
            SleepTimerMode.EndOfChapter -> _mode.value = SleepTimerMode.EndOfChapter
            is SleepTimerMode.Duration -> {
                if (mode.remainingMs <= 0L) {
                    _mode.value = SleepTimerMode.Off
                    onExpire()
                    return
                }
                _mode.value = mode
                countdownJob = scope.launch {
                    var remaining = mode.remainingMs
                    while (isActive && remaining > 0L) {
                        val step = minOf(TICK_MS, remaining)
                        delay(step)
                        if (!isActive) return@launch
                        remaining -= step
                        if (remaining > 0L) {
                            _mode.value = SleepTimerMode.Duration(remaining)
                        }
                    }
                    if (isActive) {
                        _mode.value = SleepTimerMode.Off
                        onExpire()
                    }
                }
            }
        }
    }

    fun onChapterCompleted(): Boolean {
        if (_mode.value !is SleepTimerMode.EndOfChapter) return false
        _mode.value = SleepTimerMode.Off
        onExpire()
        return true
    }

    fun cancel() {
        countdownJob?.cancel()
        countdownJob = null
        _mode.value = SleepTimerMode.Off
    }

    private companion object {
        const val TICK_MS = 1_000L
    }
}
