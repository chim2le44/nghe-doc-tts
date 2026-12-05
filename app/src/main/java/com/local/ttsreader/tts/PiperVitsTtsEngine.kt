package com.local.ttsreader.tts

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.prefs.PauseDurations
import com.local.ttsreader.diag.AppLogger
import com.local.ttsreader.text.VietnameseTextNormalizer
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

interface PiperSynthesizer {
    val packId: String
    val sampleRate: Int
    val isLoaded: Boolean
    fun generate(text: String, sid: Int, speed: Float): FloatArray
    fun close()
}

class SherpaPiperSynthesizer(
    override val packId: String,
    packDir: File,
    fallbackSampleRate: Int
) : PiperSynthesizer {

    private val lock = Any()
    private val tts: OfflineTts
    override val sampleRate: Int

    @Volatile
    private var closed = false

    override val isLoaded: Boolean
        get() = !closed

    init {
        val startMs = System.currentTimeMillis()
        val files = PiperVoiceCatalog.locatePackFiles(packDir)
            ?: throw IllegalStateException("Gói Piper '$packId' chưa sẵn sàng hoặc thiếu tệp.")
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = OfflineTtsVitsModelConfig(
                    model = files.onnxFile.absolutePath,
                    tokens = files.tokensFile.absolutePath,
                    dataDir = files.espeakDataDir.absolutePath
                ),
                numThreads = 2,
                debug = false,
                provider = "cpu"
            ),
            silenceScale = 0.5f
        )
        tts = OfflineTts(assetManager = null, config = config)
        sampleRate = tts.sampleRate().takeIf { it > 0 } ?: fallbackSampleRate
        AppLogger.i(
            "Piper",
            "Loaded pack=$packId sampleRate=$sampleRate speakers=${tts.numSpeakers()} in ${System.currentTimeMillis() - startMs}ms"
        )
    }

    override fun generate(text: String, sid: Int, speed: Float): FloatArray = synchronized(lock) {
        if (closed) throw CancellationException("Piper synthesizer closed.")
        val audio = tts.generate(text = text, sid = sid, speed = speed.coerceIn(0.5f, 3.0f))
        val raw = audio.samples
        if (raw.isEmpty() && text.any { it.isLetterOrDigit() }) {
            throw IllegalStateException("Không thể tổng hợp âm thanh Piper cho đoạn văn này.")
        }
        for (i in raw.indices) {
            val s = raw[i]
            if (s.isNaN()) raw[i] = 0f else if (s > 1f) raw[i] = 1f else if (s < -1f) raw[i] = -1f
        }
        raw
    }

    override fun close() {
        closed = true
        synchronized(lock) {
            runCatching { tts.release() }
        }
    }
}

class PiperVitsTtsEngine(
    private val modelManager: PiperModelManager,
    private val synthesizerFactory: (PiperVoicePack, File) -> PiperSynthesizer = { pack, dir ->
        SherpaPiperSynthesizer(pack.id, dir, pack.sampleRate)
    },
    private val player: PcmAudioPlayer = AndroidAudioTrackPlayer(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val idleTimeoutMs: Long = 300_000L,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val screenInteractiveProvider: () -> Boolean = { true }
) : TtsEngine {

    private data class VoiceConfig(
        val packId: String,
        val sid: Int,
        val speed: Float,
        val minorPauseMs: Int,
        val sentencePauseMs: Int
    )

    private data class PrefetchKey(
        val text: String,
        val packId: String,
        val sid: Int,
        val speed: Float,
        val minorPauseMs: Int,
        val sentencePauseMs: Int
    )

    private class SynthesizedSpeech(
        val samples: FloatArray,
        val sampleRate: Int,
        val leadSilence: Int,
        val tailSilence: Int
    )

    override val engineId: EngineId = EngineId.PIPER_VITS

    private val synthLock = ReentrantLock()
    private val speakMutex = Mutex()
    private val stateLock = Any()
    private val speakPendingCount = AtomicInteger(0)
    private val urgentSynthCount = AtomicInteger(0)
    private val configGeneration = AtomicLong(0L)

    @Volatile
    private var synthesizer: PiperSynthesizer? = null

    @Volatile
    private var released: Boolean = false

    @Volatile
    private var activeSpeakCancelFlag: AtomicBoolean? = null

    private var activeConfig: VoiceConfig? = null
    private val prefetchCache = LinkedHashMap<PrefetchKey, SynthesizedSpeech>(4, 0.75f, true)
    private var pendingPrefetchTargets: List<String> = emptyList()
    private var pendingPrefetchParams: SpeakParams? = null
    private var inFlightPrefetchKey: PrefetchKey? = null
    private var prefetchJob: Job? = null
    private var idleJob: Job? = null

    private var lastPlayedTailSilence: Int? = null
    private var lastSampleRate: Int = 0
    private var lastAudioEndMs: Long = 0L

    override fun isReady(): Boolean = modelManager.isAnyPackReady()

    override suspend fun listVoices(): List<VoiceInfo> = withContext(Dispatchers.IO) {
        modelManager.listDownloadedVoices()
    }

    override suspend fun speak(text: String, params: SpeakParams, onAudioStart: () -> Unit) {
        val cleanText = preparePiperText(text)
        if (released || cleanText.isBlank()) return

        val resolved = resolvePackAndSid(params.voiceId)
        val minorMs = params.pauseDurations.minorMs.coerceIn(0, 1_000)
        val sentenceMs = params.pauseDurations.sentenceMs.coerceIn(0, 1_500)
        val config = VoiceConfig(resolved.first.id, resolved.second, params.speed, minorMs, sentenceMs)
        speakPendingCount.incrementAndGet()
        cancelIdleUnload()

        try {
            speakMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (released) return@withLock

                invalidateIfConfigChanged(config)
                val key = PrefetchKey(cleanText, config.packId, config.sid, config.speed, config.minorPauseMs, config.sentencePauseMs)
                val cached = synchronized(stateLock) { prefetchCache[key] }

                val cancelFlag = AtomicBoolean(false)
                activeSpeakCancelFlag = cancelFlag

                val audioStarted = AtomicBoolean(false)
                val notifyStart = {
                    if (audioStarted.compareAndSet(false, true)) onAudioStart()
                }

                var completedNormally = false
                try {
                    coroutineScope {
                        val cancelWatcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                            try {
                                awaitCancellation()
                            } finally {
                                if (!completedNormally) {
                                    cancelFlag.set(true)
                                    player.stop()
                                }
                            }
                        }
                        try {
                            currentCoroutineContext().ensureActive()
                            val speech = if (cached != null) {
                                AppLogger.d("Piper", "prefetch_hit chars=${cleanText.length}")
                                cached
                            } else {
                                AppLogger.d("Piper", "prefetch_miss chars=${cleanText.length}")
                                val urgentHeld = AtomicBoolean(true)
                                urgentSynthCount.incrementAndGet()
                                val releaseUrgent = {
                                    if (urgentHeld.compareAndSet(true, false)) {
                                        if (urgentSynthCount.decrementAndGet() == 0) {
                                            ensurePrefetchRunning()
                                        }
                                    }
                                }
                                player.setKeepAlive(true, resolved.first.sampleRate)
                                try {
                                    withContext(workDispatcher) {
                                        synthesizeOne(resolved.first, config.sid, config.speed, params.pauseDurations, cleanText, cancelFlag)
                                    }
                                } finally {
                                    player.setKeepAlive(false)
                                    releaseUrgent()
                                }
                            }

                            playWithGap(
                                speech = speech,
                                leadingGap = params.leadingGap,
                                speed = params.speed,
                                pauseDurations = params.pauseDurations,
                                cancelFlag = cancelFlag,
                                notifyStart = notifyStart
                            )
                            lastPlayedTailSilence = speech.tailSilence
                            lastSampleRate = speech.sampleRate
                            lastAudioEndMs = System.currentTimeMillis()
                            completedNormally = true
                        } finally {
                            player.setKeepAlive(false)
                            cancelWatcher.cancel()
                        }
                    }
                } finally {
                    if (activeSpeakCancelFlag === cancelFlag) {
                        activeSpeakCancelFlag = null
                    }
                }
            }
        } finally {
            val remaining = speakPendingCount.decrementAndGet()
            val shouldSchedule = synchronized(stateLock) {
                !released && remaining == 0 && prefetchJob == null
            }
            if (shouldSchedule) scheduleIdleUnload()
        }
    }

    override fun prefetch(nextTexts: List<String>, params: SpeakParams) {
        if (released || !isReady()) return
        val targets = nextTexts.map { preparePiperText(it) }
            .filter { it.isNotBlank() }
            .take(MAX_PREFETCH_CHUNKS)
        if (targets.isEmpty()) return

        val resolved = runCatching { resolvePackAndSid(params.voiceId) }.getOrNull() ?: return
        val minorMs = params.pauseDurations.minorMs.coerceIn(0, 1_000)
        val sentenceMs = params.pauseDurations.sentenceMs.coerceIn(0, 1_500)
        val config = VoiceConfig(resolved.first.id, resolved.second, params.speed, minorMs, sentenceMs)
        cancelIdleUnload()
        invalidateIfConfigChanged(config)

        synchronized(stateLock) {
            pendingPrefetchTargets = targets
            pendingPrefetchParams = params

            val targetKeys = targets.mapTo(HashSet()) {
                PrefetchKey(it, config.packId, config.sid, config.speed, config.minorPauseMs, config.sentencePauseMs)
            }
            val currentJob = prefetchJob
            if (currentJob != null && currentJob.isActive) {
                val activeKey = inFlightPrefetchKey
                if (activeKey != null && activeKey !in targetKeys) {
                    currentJob.cancel()
                    prefetchJob = null
                    inFlightPrefetchKey = null
                } else {
                    return
                }
            }
            ensurePrefetchRunningLocked()
        }
    }

    override fun stop() {
        activeSpeakCancelFlag?.set(true)
        synchronized(stateLock) {
            prefetchJob?.cancel()
            prefetchJob = null
            inFlightPrefetchKey = null
            pendingPrefetchTargets = emptyList()
            lastPlayedTailSilence = null
            lastSampleRate = 0
            lastAudioEndMs = 0L
        }
        player.stop()
        if (!released) scheduleIdleUnload()
    }

    fun clearPrefetchCache() {
        synchronized(stateLock) {
            prefetchJob?.cancel()
            prefetchJob = null
            inFlightPrefetchKey = null
            pendingPrefetchTargets = emptyList()
            prefetchCache.clear()
        }
        AppLogger.i("Piper", "Cleared prefetch cache")
    }

    fun onTrimMemory() {
        unloadSessions()
    }

    override fun release() {
        released = true
        stop()
        cancelIdleUnload()
        unloadSessions()
        player.release()
    }

    private fun resolvePackAndSid(voiceId: String?): Pair<PiperVoicePack, Int> {
        val (requestedPackId, requestedSid) = PiperVoiceCatalog.parseVoiceId(voiceId)
        val requestedPack = PiperVoiceCatalog.findPack(requestedPackId)
        if (requestedPack != null && modelManager.isPackReady(requestedPack.id)) {
            val validSid = requestedPack.speakers.firstOrNull { it.sid == requestedSid }?.sid
                ?: requestedPack.speakers.first().sid
            return requestedPack to validSid
        }
        val fallback = PiperVoiceCatalog.packs.firstOrNull { modelManager.isPackReady(it.id) }
            ?: throw IllegalStateException("Chưa tải gói giọng Piper tiếng Việt nào.")
        return fallback to fallback.speakers.first().sid
    }

    private fun synthesizeOne(
        pack: PiperVoicePack,
        sid: Int,
        speed: Float,
        pauseDurations: PauseDurations,
        text: String,
        cancelFlag: AtomicBoolean
    ): SynthesizedSpeech = synthLock.withLock {
        synthesizeSentenceLocked(
            pack = pack,
            sid = sid,
            speed = speed,
            pauseDurations = pauseDurations,
            text = text,
            isCancelled = { cancelFlag.get() || released },
            logPrefix = "synth_done"
        )
    }

    private fun synthesizeSentenceLocked(
        pack: PiperVoicePack,
        sid: Int,
        speed: Float,
        pauseDurations: PauseDurations,
        text: String,
        isCancelled: () -> Boolean,
        logPrefix: String
    ): SynthesizedSpeech {
        val startMs = System.currentTimeMillis()
        if (isCancelled()) throw CancellationException("Piper speak cancelled.")
        val synth = getOrCreateSynthesizer(pack)
        val clauses = splitPiperClauses(text)
        if (clauses.isEmpty()) {
            return SynthesizedSpeech(FloatArray(0), synth.sampleRate, 0, 0)
        }

        val rendered = ArrayList<Pair<AudioPost.TrimmedAudio, GapType?>>(clauses.size)
        for (clause in clauses) {
            if (isCancelled()) throw CancellationException("Piper speak cancelled.")
            val raw = synth.generate(clause.text, sid, speed)
            val trimmed = AudioPost.trimAndFadeWithEdges(raw, synth.sampleRate)
            if (trimmed.samples.isNotEmpty()) {
                rendered.add(trimmed to clause.gapAfter)
            }
        }
        if (rendered.isEmpty()) {
            return SynthesizedSpeech(FloatArray(0), synth.sampleRate, 0, 0)
        }

        val combined = stitchClausesWithPauses(rendered, synth.sampleRate, speed, pauseDurations)
        val elapsedMs = System.currentTimeMillis() - startMs
        val audioMs = (combined.samples.size * 1000L) / synth.sampleRate
        AppLogger.d(
            "Piper",
            "$logPrefix pack=${pack.id} sid=$sid clauses=${rendered.size} chars=${text.length} synthMs=$elapsedMs audioMs=$audioMs rtf=${formatRtf(elapsedMs, audioMs)} screenOn=${screenInteractiveProvider()}"
        )
        return combined
    }

    private fun stitchClausesWithPauses(
        clauses: List<Pair<AudioPost.TrimmedAudio, GapType?>>,
        sampleRate: Int,
        speed: Float,
        pauseDurations: PauseDurations
    ): SynthesizedSpeech {
        if (clauses.size == 1) {
            val only = clauses[0].first
            return SynthesizedSpeech(only.samples, sampleRate, only.leadSilence, only.tailSilence)
        }
        val gaps = IntArray(clauses.size - 1)
        var totalSamples = 0
        for (i in clauses.indices) {
            totalSamples += clauses[i].first.samples.size
            if (i > 0) {
                val gapType = clauses[i - 1].second ?: GapType.MINOR
                val gap = AudioPost.pausePadSamplesFromEdges(
                    prevTailSilence = clauses[i - 1].first.tailSilence,
                    nextLeadSilence = clauses[i].first.leadSilence,
                    sampleRate = sampleRate,
                    gap = gapType,
                    speed = speed,
                    targetSecondsOverride = pauseDurations.secondsFor(gapType)
                )
                gaps[i - 1] = gap
                totalSamples += gap
            }
        }
        val out = FloatArray(totalSamples)
        var cursor = 0
        for (i in clauses.indices) {
            if (i > 0) cursor += gaps[i - 1]
            val piece = clauses[i].first.samples
            piece.copyInto(out, destinationOffset = cursor)
            cursor += piece.size
        }
        return SynthesizedSpeech(
            samples = out,
            sampleRate = sampleRate,
            leadSilence = clauses.first().first.leadSilence,
            tailSilence = clauses.last().first.tailSilence
        )
    }

    private suspend fun playWithGap(
        speech: SynthesizedSpeech,
        leadingGap: GapType?,
        speed: Float,
        pauseDurations: PauseDurations,
        cancelFlag: AtomicBoolean,
        notifyStart: () -> Unit
    ) {
        if (cancelFlag.get() || released || !currentCoroutineContext().isActive) {
            throw CancellationException("Piper speak cancelled.")
        }
        if (speech.samples.isEmpty()) return

        val prevTail = lastPlayedTailSilence
        val pad = if (prevTail != null && leadingGap != null && lastSampleRate == speech.sampleRate) {
            AudioPost.pausePadSamplesFromEdges(
                prevTailSilence = prevTail,
                nextLeadSilence = speech.leadSilence,
                sampleRate = speech.sampleRate,
                gap = leadingGap,
                speed = speed,
                targetSecondsOverride = pauseDurations.secondsFor(leadingGap)
            )
        } else {
            0
        }

        val buffer = if (pad > 0) {
            FloatArray(pad + speech.samples.size).also { out ->
                speech.samples.copyInto(out, destinationOffset = pad)
            }
        } else {
            speech.samples
        }

        withContext(Dispatchers.IO) {
            player.play(
                samples = buffer,
                sampleRate = speech.sampleRate,
                onStart = notifyStart,
                isCancelled = { cancelFlag.get() || released }
            )
        }
        if (cancelFlag.get() || released || !currentCoroutineContext().isActive) {
            throw CancellationException("Piper speak cancelled.")
        }
    }

    private fun ensurePrefetchRunning() {
        synchronized(stateLock) { ensurePrefetchRunningLocked() }
    }

    private fun ensurePrefetchRunningLocked() {
        if (released || urgentSynthCount.get() > 0) return
        val existing = prefetchJob
        if (existing != null && existing.isActive) return

        val targets = pendingPrefetchTargets
        val params = pendingPrefetchParams ?: return
        if (targets.isEmpty()) return
        val resolved = runCatching { resolvePackAndSid(params.voiceId) }.getOrNull() ?: return
        val minorMs = params.pauseDurations.minorMs.coerceIn(0, 1_000)
        val sentenceMs = params.pauseDurations.sentenceMs.coerceIn(0, 1_500)
        val config = VoiceConfig(resolved.first.id, resolved.second, params.speed, minorMs, sentenceMs)

        if (targets.all { prefetchCache.containsKey(PrefetchKey(it, config.packId, config.sid, config.speed, config.minorPauseMs, config.sentencePauseMs)) }) {
            return
        }

        val generation = configGeneration.get()
        prefetchJob = scope.launch(workDispatcher) {
            val myJob = coroutineContext[Job]
            try {
                while (isActive && !released && configGeneration.get() == generation) {
                    if (urgentSynthCount.get() > 0) break

                    val nextText: String? = synchronized(stateLock) {
                        if (configGeneration.get() != generation) {
                            inFlightPrefetchKey = null
                            null
                        } else {
                            val chosen = pendingPrefetchTargets.firstOrNull { candidate ->
                                !prefetchCache.containsKey(PrefetchKey(candidate, config.packId, config.sid, config.speed, config.minorPauseMs, config.sentencePauseMs))
                            }
                            if (chosen != null) {
                                inFlightPrefetchKey = PrefetchKey(chosen, config.packId, config.sid, config.speed, config.minorPauseMs, config.sentencePauseMs)
                                chosen
                            } else {
                                inFlightPrefetchKey = null
                                null
                            }
                        }
                    }

                    val text = nextText ?: break
                    val key = PrefetchKey(text, config.packId, config.sid, config.speed, config.minorPauseMs, config.sentencePauseMs)
                    val speech = runCatching {
                        synthLock.withLock {
                            synthesizeSentenceLocked(
                                pack = resolved.first,
                                sid = config.sid,
                                speed = config.speed,
                                pauseDurations = params.pauseDurations,
                                text = text,
                                isCancelled = {
                                    !isActive || released || configGeneration.get() != generation || urgentSynthCount.get() > 0
                                },
                                logPrefix = "prefetch_done"
                            )
                        }
                    }.getOrNull() ?: break

                    synchronized(stateLock) {
                        if (configGeneration.get() == generation && !released) {
                            prefetchCache[key] = speech
                            evictPrefetchOverflowLocked()
                        }
                        if (inFlightPrefetchKey == key) inFlightPrefetchKey = null
                    }
                }
            } finally {
                val shouldSchedule = synchronized(stateLock) {
                    inFlightPrefetchKey = null
                    if (prefetchJob === myJob) prefetchJob = null
                    !released && speakPendingCount.get() == 0 && prefetchJob == null
                }
                if (shouldSchedule) scheduleIdleUnload()
            }
        }
    }

    private fun evictPrefetchOverflowLocked() {
        while (prefetchCache.size > MAX_PREFETCH_CHUNKS) {
            val eldest = prefetchCache.entries.iterator().next().key
            prefetchCache.remove(eldest)
        }
        var totalBytes = prefetchCache.values.sumOf { it.samples.size * 4L }
        while (prefetchCache.size > 1 && totalBytes > MAX_PREFETCH_BYTES) {
            val eldest = prefetchCache.entries.iterator().next()
            totalBytes -= eldest.value.samples.size * 4L
            prefetchCache.remove(eldest.key)
        }
    }

    private fun invalidateIfConfigChanged(nextConfig: VoiceConfig) {
        synchronized(stateLock) {
            if (activeConfig != nextConfig) {
                activeConfig = nextConfig
                configGeneration.incrementAndGet()
                prefetchJob?.cancel()
                prefetchJob = null
                inFlightPrefetchKey = null
                pendingPrefetchTargets = emptyList()
                pendingPrefetchParams = null
                prefetchCache.clear()
                lastPlayedTailSilence = null
                lastSampleRate = 0
                lastAudioEndMs = 0L
            }
        }
    }

    private fun getOrCreateSynthesizer(pack: PiperVoicePack): PiperSynthesizer {
        val existing = synthesizer
        if (existing != null && existing.isLoaded && existing.packId == pack.id) {
            return existing
        }
        runCatching { existing?.close() }
        synthesizer = null
        return synthesizerFactory(pack, modelManager.packDir(pack.id)).also { synthesizer = it }
    }

    private fun cancelIdleUnload() {
        synchronized(stateLock) {
            idleJob?.cancel()
            idleJob = null
        }
    }

    private fun scheduleIdleUnload() {
        if (idleTimeoutMs <= 0L || released) return
        synchronized(stateLock) {
            idleJob?.cancel()
            idleJob = scope.launch {
                delay(idleTimeoutMs)
                unloadSessions()
            }
        }
    }

    private fun unloadSessions() {
        synchronized(stateLock) {
            prefetchJob?.cancel()
            prefetchJob = null
            inFlightPrefetchKey = null
            pendingPrefetchTargets = emptyList()
            prefetchCache.clear()
            lastPlayedTailSilence = null
            lastSampleRate = 0
            lastAudioEndMs = 0L
        }
        synthLock.withLock {
            val s = synthesizer
            synthesizer = null
            if (s != null) {
                AppLogger.i("Piper", "unload_sessions pack=${s.packId}")
            }
            runCatching { s?.close() }
        }
    }

    private fun formatRtf(synthMs: Long, audioMs: Long): String {
        if (audioMs <= 0L) return "n/a"
        return String.format(Locale.US, "%.2f", synthMs.toDouble() / audioMs.toDouble())
    }

    companion object {
        const val MAX_PREFETCH_CHUNKS = 3
        const val MAX_PREFETCH_BYTES = 16L * 1024L * 1024L
        private const val MIN_CLAUSE_CHARS = 14
        private const val MIN_CLAUSE_WORDS = 3
        private val CLAUSE_PUNCT = setOf(',', ';', ':', '—', '–', '…')
        private val SENTENCE_PUNCT = setOf('.', '!', '?')
        private val CLOSING_WRAPPER = setOf('"', '\'', '”', '’', ')', ']')
        private val WORD_SPLIT_REGEX = Regex("""\s+""")

        private fun preparePiperText(text: String): String =
            VietnameseTextNormalizer.normalize(stripNonBmp(text).trim())

        internal fun splitPiperClauses(text: String): List<ChunkSpec> {
            val clean = stripNonBmp(text).trim()
            if (clean.isEmpty() || !clean.any(Char::isLetterOrDigit)) return emptyList()

            val rawPieces = mutableListOf<Pair<String, GapType?>>()
            var start = 0
            var i = 0
            while (i < clean.length) {
                val ch = clean[i]
                val isEllipsis = ch == '.' && i + 2 < clean.length && clean[i + 1] == '.' && clean[i + 2] == '.'
                val isClausePunct = ch in CLAUSE_PUNCT || isEllipsis
                val isSentencePunct = !isEllipsis && ch in SENTENCE_PUNCT
                if (isClausePunct || isSentencePunct) {
                    var punctEnd = if (isEllipsis) i + 3 else i + 1
                    if (isSentencePunct) {
                        while (punctEnd < clean.length && clean[punctEnd] in SENTENCE_PUNCT &&
                            !(clean[punctEnd] == '.' && punctEnd + 2 < clean.length &&
                                clean[punctEnd + 1] == '.' && clean[punctEnd + 2] == '.')
                        ) {
                            punctEnd++
                        }
                    }
                    val isNumericSep = (ch == ',' || ch == ':' || (ch == '.' && punctEnd == i + 1)) &&
                        i > 0 && clean[i - 1].isDigit() &&
                        punctEnd < clean.length && clean[punctEnd].isDigit()
                    if (!isNumericSep) {
                        var endPos = punctEnd
                        while (endPos < clean.length && clean[endPos] in CLOSING_WRAPPER) {
                            endPos++
                        }
                        if (endPos < clean.length && clean[endPos].isWhitespace()) {
                            val piece = clean.substring(start, endPos).trim()
                            val gap = if (isSentencePunct) GapType.SENTENCE else GapType.MINOR
                            if (piece.isNotEmpty()) rawPieces.add(piece to gap)
                            while (endPos < clean.length && clean[endPos].isWhitespace()) {
                                endPos++
                            }
                            start = endPos
                            i = endPos
                            continue
                        }
                    }
                    i = punctEnd
                    continue
                }
                i++
            }
            if (start < clean.length) {
                val tail = clean.substring(start).trim()
                if (tail.isNotEmpty()) rawPieces.add(tail to null)
            }

            val usable = rawPieces.filter { it.first.any(Char::isLetterOrDigit) }
            if (usable.isEmpty()) return emptyList()

            val merged = mutableListOf<ChunkSpec>()
            var pendingPrefix: String? = null
            for ((pieceText, pieceGap) in usable) {
                val combined = if (pendingPrefix != null) {
                    val p = "$pendingPrefix $pieceText"
                    pendingPrefix = null
                    p
                } else {
                    pieceText
                }
                val isTooShort = combined.length < MIN_CLAUSE_CHARS ||
                    combined.split(WORD_SPLIT_REGEX).count { it.isNotEmpty() } < MIN_CLAUSE_WORDS
                if (isTooShort) {
                    if (merged.isNotEmpty()) {
                        val prev = merged.last()
                        merged[merged.lastIndex] = ChunkSpec("${prev.text} $combined", pieceGap)
                    } else {
                        pendingPrefix = combined
                    }
                } else {
                    merged.add(ChunkSpec(combined, pieceGap))
                }
            }
            if (pendingPrefix != null) {
                if (merged.isNotEmpty()) {
                    val prev = merged.last()
                    merged[merged.lastIndex] = ChunkSpec("${prev.text} $pendingPrefix", null)
                } else {
                    merged.add(ChunkSpec(pendingPrefix, null))
                }
            }

            return merged.mapIndexed { idx, spec ->
                if (idx == merged.lastIndex) spec.copy(gapAfter = null) else spec
            }
        }
    }
}
