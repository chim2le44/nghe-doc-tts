package com.local.ttsreader.playback

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Manages monotonic countdown and end-of-chapter sleep timers for playback. */
class SleepTimerManager(
    private val scope: CoroutineScope,
    private val elapsedClockMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val onExpire: () -> Unit
) {
    private val _mode = MutableStateFlow<SleepTimerMode>(SleepTimerMode.Off)
    val mode: StateFlow<SleepTimerMode> = _mode.asStateFlow()

    private var countdownJob: Job? = null
    private var deadlineMs: Long = 0L

    fun setMode(mode: SleepTimerMode) {
        countdownJob?.cancel()
        countdownJob = null
        deadlineMs = 0L

        when (mode) {
            SleepTimerMode.Off -> _mode.value = SleepTimerMode.Off
            SleepTimerMode.EndOfChapter -> _mode.value = SleepTimerMode.EndOfChapter
            is SleepTimerMode.Duration -> {
                if (mode.remainingMs <= 0L) {
                    _mode.value = SleepTimerMode.Off
                    onExpire()
                    return
                }
                startCountdown(mode.remainingMs)
            }
        }
    }

    fun extendBy(extraMs: Long) {
        if (extraMs <= 0L) return
        val currentRemaining = when (val current = _mode.value) {
            is SleepTimerMode.Duration -> (deadlineMs - elapsedClockMs()).coerceAtLeast(0L)
                .takeIf { deadlineMs > 0L } ?: current.remainingMs
            else -> 0L
        }
        countdownJob?.cancel()
        countdownJob = null
        startCountdown(currentRemaining + extraMs)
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
        deadlineMs = 0L
        _mode.value = SleepTimerMode.Off
    }

    private fun startCountdown(durationMs: Long) {
        deadlineMs = elapsedClockMs() + durationMs
        _mode.value = SleepTimerMode.Duration(durationMs)
        countdownJob = scope.launch {
            while (isActive) {
                val remaining = deadlineMs - elapsedClockMs()
                if (remaining <= 0L) break
                _mode.value = SleepTimerMode.Duration(remaining)
                delay(minOf(TICK_MS, remaining))
            }
            if (isActive) {
                deadlineMs = 0L
                _mode.value = SleepTimerMode.Off
                onExpire()
            }
        }
    }

    private companion object {
        const val TICK_MS = 1_000L
    }
}
