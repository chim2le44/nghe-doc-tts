package com.local.ttsreader.playback

import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.prefs.PauseDurations

sealed interface SleepTimerMode {
    data object Off : SleepTimerMode
    data class Duration(val remainingMs: Long) : SleepTimerMode
    data object EndOfChapter : SleepTimerMode
}

data class PlaybackUiState(
    val documentId: Long? = null,
    val documentTitle: String = "",
    val chapterIndex: Int = 0,
    val chapterTitle: String = "",
    val totalChapters: Int = 0,
    val sentenceIndex: Int = 0,
    val totalSentencesInChapter: Int = 0,
    val globalSentenceIndex: Int = 0,
    val totalSentencesInDocument: Int = 0,
    val totalChars: Int = 0,
    val currentSentenceText: String = "",
    val isPlaying: Boolean = false,
    val isQuickReadSession: Boolean = false,
    val activeEngine: EngineId = EngineId.ANDROID_TTS,
    val activeVoiceId: String? = null,
    val speed: Float = 1.0f,
    val pauseDurations: PauseDurations = PauseDurations.DEFAULT,
    val sleepTimer: SleepTimerMode = SleepTimerMode.Off,
    val errorMessage: String? = null
)
