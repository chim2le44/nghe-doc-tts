package com.local.ttsreader.data.prefs

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.tts.GapType
import com.local.ttsreader.tts.PiperVoiceCatalog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

data class PauseDurations(
    val minorMs: Int = 300,
    val sentenceMs: Int = 500,
    val paragraphMs: Int = 700
) {
    fun clamped(): PauseDurations = PauseDurations(
        minorMs = minorMs.coerceIn(0, 1_000),
        sentenceMs = sentenceMs.coerceIn(0, 1_500),
        paragraphMs = paragraphMs.coerceIn(0, 2_000)
    )

    fun secondsFor(gap: GapType): Float = when (gap) {
        GapType.MINOR -> minorMs.coerceIn(0, 1_000) / 1000f
        GapType.SENTENCE -> sentenceMs.coerceIn(0, 1_500) / 1000f
        GapType.PARA -> paragraphMs.coerceIn(0, 2_000) / 1000f
    }

    companion object {
        val COMPACT = PauseDurations(minorMs = 150, sentenceMs = 300, paragraphMs = 450)
        val DEFAULT = PauseDurations(minorMs = 300, sentenceMs = 500, paragraphMs = 700)
        val RELAXED = PauseDurations(minorMs = 450, sentenceMs = 750, paragraphMs = 1_050)
    }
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
    val defaultPiperVoice: String = PiperVoiceCatalog.DEFAULT_VOICE_ID,
    val speechSpeed: Float = 1.0f,
    val pauseDurations: PauseDurations = PauseDurations.DEFAULT,
    val cleanup: CleanupOptions = CleanupOptions()
)

class SettingsRepository(private val dataStore: DataStore<Preferences>) {

    private object Keys {
        val DEFAULT_ENGINE = stringPreferencesKey("default_engine")
        val DEFAULT_ANDROID_VOICE = stringPreferencesKey("default_android_voice")
        val DEFAULT_PIPER_VOICE = stringPreferencesKey("default_piper_voice")
        val SPEECH_SPEED = floatPreferencesKey("speech_speed")
        val PAUSE_MINOR_MS = intPreferencesKey("pause_minor_ms")
        val PAUSE_SENTENCE_MS = intPreferencesKey("pause_sentence_ms")
        val PAUSE_PARAGRAPH_MS = intPreferencesKey("pause_paragraph_ms")
        val CLEANUP_STRIP_URLS = booleanPreferencesKey("cleanup_strip_urls")
        val CLEANUP_UNWRAP_LINES = booleanPreferencesKey("cleanup_unwrap_lines")
        val CLEANUP_STRIP_PDF_HEADERS_FOOTERS = booleanPreferencesKey("cleanup_strip_pdf_headers_footers")
        val CLEANUP_STRIP_CONTROL_CHARS = booleanPreferencesKey("cleanup_strip_control_chars")
    }

    val settings: Flow<AppSettings> = dataStore.data.map { prefs ->
        AppSettings(
            defaultEngine = prefs[Keys.DEFAULT_ENGINE]?.let { raw ->
                runCatching { EngineId.valueOf(raw) }.getOrElse { EngineId.PIPER_VITS }
            } ?: EngineId.ANDROID_TTS,
            defaultAndroidVoice = prefs[Keys.DEFAULT_ANDROID_VOICE],
            defaultPiperVoice = prefs[Keys.DEFAULT_PIPER_VOICE] ?: PiperVoiceCatalog.DEFAULT_VOICE_ID,
            speechSpeed = (prefs[Keys.SPEECH_SPEED] ?: 1.0f).let {
                if (it.isNaN()) 1.0f else it.coerceIn(0.5f, 3.0f)
            },
            pauseDurations = PauseDurations(
                minorMs = prefs[Keys.PAUSE_MINOR_MS] ?: 300,
                sentenceMs = prefs[Keys.PAUSE_SENTENCE_MS] ?: 500,
                paragraphMs = prefs[Keys.PAUSE_PARAGRAPH_MS] ?: 700
            ).clamped(),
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

    suspend fun setDefaultPiperVoice(voiceId: String) {
        dataStore.edit { it[Keys.DEFAULT_PIPER_VOICE] = voiceId }
    }

    suspend fun setSpeechSpeed(speed: Float) {
        val clamped = if (speed.isNaN()) 1.0f else speed.coerceIn(0.5f, 3.0f)
        dataStore.edit { it[Keys.SPEECH_SPEED] = clamped }
    }

    suspend fun setPauseDurations(pauses: PauseDurations) {
        val clamped = pauses.clamped()
        dataStore.edit { prefs ->
            prefs[Keys.PAUSE_MINOR_MS] = clamped.minorMs
            prefs[Keys.PAUSE_SENTENCE_MS] = clamped.sentenceMs
            prefs[Keys.PAUSE_PARAGRAPH_MS] = clamped.paragraphMs
        }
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
