package com.local.ttsreader.data.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.tts.PiperVoiceCatalog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

enum class VieNeuQuality(val steps: Int, val sway: Float) {
    FAST_8(8, -1.0f),
    QUALITY_16(16, 0.0f)
}

data class CleanupOptions(
    val stripUrls: Boolean = true,
    val unwrapLines: Boolean = true,
    val stripPdfHeadersFooters: Boolean = true,
    val stripControlChars: Boolean = true
)

data class AppSettings(
    val defaultEngine: EngineId = EngineId.ANDROID_TTS,
    val defaultAndroidVoice: String? = null,
    val defaultVieNeuVoice: String = "Ái Hân",
    val defaultPiperVoice: String = PiperVoiceCatalog.DEFAULT_VOICE_ID,
    val speechSpeed: Float = 1.0f,
    val vieNeuQuality: VieNeuQuality = VieNeuQuality.FAST_8,
    val cleanup: CleanupOptions = CleanupOptions()
)

class SettingsRepository(private val dataStore: DataStore<Preferences>) {

    private object Keys {
        val DEFAULT_ENGINE = stringPreferencesKey("default_engine")
        val DEFAULT_ANDROID_VOICE = stringPreferencesKey("default_android_voice")
        val DEFAULT_VIENEU_VOICE = stringPreferencesKey("default_vieneu_voice")
        val DEFAULT_PIPER_VOICE = stringPreferencesKey("default_piper_voice")
        val SPEECH_SPEED = floatPreferencesKey("speech_speed")
        val VIENEU_QUALITY = stringPreferencesKey("vieneu_quality")
        val CLEANUP_STRIP_URLS = booleanPreferencesKey("cleanup_strip_urls")
        val CLEANUP_UNWRAP_LINES = booleanPreferencesKey("cleanup_unwrap_lines")
        val CLEANUP_STRIP_PDF_HEADERS_FOOTERS = booleanPreferencesKey("cleanup_strip_pdf_headers_footers")
        val CLEANUP_STRIP_CONTROL_CHARS = booleanPreferencesKey("cleanup_strip_control_chars")
    }

    val settings: Flow<AppSettings> = dataStore.data.map { prefs ->
        AppSettings(
            defaultEngine = prefs[Keys.DEFAULT_ENGINE]?.let {
                runCatching { EngineId.valueOf(it) }.getOrNull()
            } ?: EngineId.ANDROID_TTS,
            defaultAndroidVoice = prefs[Keys.DEFAULT_ANDROID_VOICE],
            defaultVieNeuVoice = prefs[Keys.DEFAULT_VIENEU_VOICE] ?: "Ái Hân",
            defaultPiperVoice = prefs[Keys.DEFAULT_PIPER_VOICE] ?: PiperVoiceCatalog.DEFAULT_VOICE_ID,
            speechSpeed = (prefs[Keys.SPEECH_SPEED] ?: 1.0f).let {
                if (it.isNaN()) 1.0f else it.coerceIn(0.5f, 3.0f)
            },
            vieNeuQuality = prefs[Keys.VIENEU_QUALITY]?.let {
                runCatching { VieNeuQuality.valueOf(it) }.getOrNull()
            } ?: VieNeuQuality.FAST_8,
            cleanup = CleanupOptions(
                stripUrls = prefs[Keys.CLEANUP_STRIP_URLS] ?: true,
                unwrapLines = prefs[Keys.CLEANUP_UNWRAP_LINES] ?: true,
                stripPdfHeadersFooters = prefs[Keys.CLEANUP_STRIP_PDF_HEADERS_FOOTERS] ?: true,
                stripControlChars = prefs[Keys.CLEANUP_STRIP_CONTROL_CHARS] ?: true
            )
        )
    }

    suspend fun setDefaultEngine(engine: EngineId) {
        dataStore.edit { it[Keys.DEFAULT_ENGINE] = engine.name }
    }

    suspend fun setDefaultAndroidVoice(voiceId: String?) {
        dataStore.edit { prefs ->
            if (voiceId == null) {
                prefs.remove(Keys.DEFAULT_ANDROID_VOICE)
            } else {
                prefs[Keys.DEFAULT_ANDROID_VOICE] = voiceId
            }
        }
    }

    suspend fun setDefaultVieNeuVoice(voiceId: String) {
        dataStore.edit { it[Keys.DEFAULT_VIENEU_VOICE] = voiceId }
    }

    suspend fun setDefaultPiperVoice(voiceId: String) {
        dataStore.edit { it[Keys.DEFAULT_PIPER_VOICE] = voiceId }
    }

    suspend fun setSpeechSpeed(speed: Float) {
        val clamped = if (speed.isNaN()) 1.0f else speed.coerceIn(0.5f, 3.0f)
        dataStore.edit { it[Keys.SPEECH_SPEED] = clamped }
    }

    suspend fun setVieNeuQuality(quality: VieNeuQuality) {
        dataStore.edit { it[Keys.VIENEU_QUALITY] = quality.name }
    }

    suspend fun setCleanupOptions(options: CleanupOptions) {
        dataStore.edit { prefs ->
            prefs[Keys.CLEANUP_STRIP_URLS] = options.stripUrls
            prefs[Keys.CLEANUP_UNWRAP_LINES] = options.unwrapLines
            prefs[Keys.CLEANUP_STRIP_PDF_HEADERS_FOOTERS] = options.stripPdfHeadersFooters
            prefs[Keys.CLEANUP_STRIP_CONTROL_CHARS] = options.stripControlChars
        }
    }
}
