package com.local.ttsreader.tts

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.local.ttsreader.data.db.EngineId
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class AndroidSystemTtsEngine(private val context: Context) : TtsEngine {

    private class UtteranceCallback(
        val onStart: () -> Unit,
        val completion: CompletableDeferred<Unit>
    )

    override val engineId: EngineId = EngineId.ANDROID_TTS

    private val appContext: Context = context.applicationContext
    private val initLock = Any()
    private val speakMutex = Mutex()
    private val utteranceSeq = AtomicLong(0L)
    private val activeUtterances = ConcurrentHashMap<String, UtteranceCallback>()

    @Volatile
    private var tts: TextToSpeech? = null

    @Volatile
    private var initDeferred: CompletableDeferred<Boolean>? = null

    @Volatile
    private var initFailed: Boolean = false

    @Volatile
    private var released: Boolean = false

    override fun isReady(): Boolean = !released && !initFailed

    private suspend fun ensureTts(): TextToSpeech {
        val (instance, deferred) = synchronized(initLock) {
            if (released) throw CancellationException("Android TTS đã được giải phóng.")
            val existing = tts
            val existingDeferred = initDeferred
            if (existing != null && existingDeferred != null) {
                existing to existingDeferred
            } else {
                val createdDeferred = CompletableDeferred<Boolean>()
                lateinit var createdTts: TextToSpeech
                createdTts = TextToSpeech(appContext) { status ->
                    createdDeferred.complete(status == TextToSpeech.SUCCESS)
                }
                tts = createdTts
                initDeferred = createdDeferred
                createdTts to createdDeferred
            }
        }

        val ok = try {
            deferred.await()
        } catch (ce: CancellationException) {
            throw ce
        }

        if (!ok) {
            initFailed = true
            synchronized(initLock) {
                if (tts === instance) {
                    runCatching { instance.shutdown() }
                    tts = null
                    initDeferred = null
                }
            }
            throw IllegalStateException("Không thể khởi tạo Android Text-to-Speech.")
        }

        initFailed = false
        instance.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        instance.setOnUtteranceProgressListener(progressListener)
        return instance
    }

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            if (utteranceId != null) {
                activeUtterances[utteranceId]?.onStart?.invoke()
            }
        }

        override fun onDone(utteranceId: String?) {
            if (utteranceId != null) {
                activeUtterances.remove(utteranceId)?.completion?.complete(Unit)
            }
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            if (utteranceId != null) {
                activeUtterances.remove(utteranceId)?.completion?.cancel(
                    CancellationException("Android TTS stopped")
                )
            }
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            if (utteranceId != null) {
                activeUtterances.remove(utteranceId)?.completion?.completeExceptionally(
                    IllegalStateException("Lỗi Android Text-to-Speech.")
                )
            }
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            if (utteranceId != null) {
                activeUtterances.remove(utteranceId)?.completion?.completeExceptionally(
                    IllegalStateException("Lỗi Android Text-to-Speech (mã $errorCode).")
                )
            }
        }
    }

    override suspend fun listVoices(): List<VoiceInfo> {
        val engine = ensureTts()
        val voices = runCatching { engine.voices?.toList().orEmpty() }.getOrDefault(emptyList())
        return voices
            .sortedWith(
                compareBy<Voice>(
                    { it.locale.language != "vi" },
                    { it.isNetworkConnectionRequired },
                    { it.locale.toLanguageTag() },
                    { it.name }
                )
            )
            .distinctBy { it.name }
            .map { voice ->
                val langLabel = voice.locale.getDisplayName(Locale("vi", "VN"))
                    .ifBlank { voice.locale.toLanguageTag() }
                val networkNote = if (voice.isNetworkConnectionRequired) "Trực tuyến" else "Ngoại tuyến"
                VoiceInfo(
                    id = voice.name,
                    displayName = "$langLabel · ${voice.name}",
                    description = "$networkNote (${voice.locale.toLanguageTag()})",
                    engine = EngineId.ANDROID_TTS
                )
            }
    }

    override suspend fun speak(text: String, params: SpeakParams, onAudioStart: () -> Unit) {
        if (text.isBlank()) return
        val engine = ensureTts()

        speakMutex.withLock {
            currentCoroutineContext().ensureActive()
            applyVoice(engine, params.voiceId)
            engine.setSpeechRate(params.speed.coerceIn(0.5f, 3.0f))

            val maxLen = TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(500)
            val segments = splitForMaxLength(text.trim(), maxLen)
            val started = AtomicBoolean(false)

            for (segment in segments) {
                currentCoroutineContext().ensureActive()
                val uid = "utt_${utteranceSeq.incrementAndGet()}"
                val done = CompletableDeferred<Unit>()
                activeUtterances[uid] = UtteranceCallback(
                    onStart = {
                        if (started.compareAndSet(false, true)) {
                            onAudioStart()
                        }
                    },
                    completion = done
                )
                try {
                    val result = engine.speak(segment, TextToSpeech.QUEUE_FLUSH, null, uid)
                    if (result != TextToSpeech.SUCCESS) {
                        throw IllegalStateException("Android TTS không thể phát câu ($result).")
                    }
                    done.await()
                } catch (ce: CancellationException) {
                    runCatching { engine.stop() }
                    throw ce
                } finally {
                    activeUtterances.remove(uid)
                }
            }
        }
    }

    override fun prefetch(nextTexts: List<String>, params: SpeakParams) {
        // Android system TTS synthesizes on-demand without a preload cache.
    }

    override fun stop() {
        runCatching { tts?.stop() }
        val entries = activeUtterances.keys.toList()
        for (key in entries) {
            activeUtterances.remove(key)?.completion?.cancel(CancellationException("Android TTS stopped"))
        }
    }

    override fun release() {
        released = true
        stop()
        synchronized(initLock) {
            runCatching { tts?.shutdown() }
            tts = null
            initDeferred?.cancel()
            initDeferred = null
        }
    }

    private fun applyVoice(engine: TextToSpeech, voiceId: String?) {
        val voices = runCatching { engine.voices }.getOrNull()
        if (voiceId != null && voices != null) {
            val matched = voices.firstOrNull { it.name == voiceId }
            if (matched != null) {
                engine.voice = matched
                return
            }
        }

        val currentLang = runCatching { engine.voice?.locale?.language }.getOrNull()
        if (currentLang == "vi") return

        val viVoice = voices?.firstOrNull { it.locale.language == "vi" && !it.isNetworkConnectionRequired }
            ?: voices?.firstOrNull { it.locale.language == "vi" }
        if (viVoice != null) {
            engine.voice = viVoice
        } else {
            val viLocale = Locale("vi", "VN")
            if (engine.isLanguageAvailable(viLocale) >= TextToSpeech.LANG_AVAILABLE) {
                engine.language = viLocale
            }
        }
    }

    private fun splitForMaxLength(text: String, maxLen: Int): List<String> {
        if (text.length <= maxLen) return listOf(text)
        val out = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            val limit = (start + maxLen).coerceAtMost(text.length)
            if (limit == text.length) {
                out.add(text.substring(start).trim())
                break
            }
            var split = limit
            while (split > start && !text[split].isWhitespace()) {
                split--
            }
            if (split <= start) {
                split = limit
            }
            val piece = text.substring(start, split).trim()
            if (piece.isNotEmpty()) out.add(piece)
            start = split
            while (start < text.length && text[start].isWhitespace()) {
                start++
            }
        }
        return out
    }
}
