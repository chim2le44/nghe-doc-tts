package com.local.ttsreader.tts

import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.prefs.PauseDurations

data class VoiceInfo(
    val id: String,
    val displayName: String,
    val description: String,
    val engine: EngineId
)

data class SpeakParams(
    val voiceId: String?,
    val speed: Float,
    val leadingGap: GapType? = null,
    val pauseDurations: PauseDurations = PauseDurations.DEFAULT
)

interface TtsEngine {
    val engineId: EngineId
    fun isReady(): Boolean
    suspend fun listVoices(): List<VoiceInfo>
    suspend fun speak(text: String, params: SpeakParams, onAudioStart: () -> Unit)
    fun prefetch(nextTexts: List<String>, params: SpeakParams)
    fun stop()
    fun release()
}
