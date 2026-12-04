package com.local.ttsreader.tts

import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.diag.AppLogger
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
            )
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
        val speed: Float
    )

    private data class PrefetchKey(
        val text: String,
        val packId: String,
        val sid: Int,
        val speed: Float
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
        val cleanText = VieNeuChunker.stripNonBmp(text).trim()
        if (released || cleanText.isBlank()) return

        val resolved = resolvePackAndSid(params.voiceId)
        val config = VoiceConfig(resolved.first.id, resolved.second, params.speed)
        speakPendingCount.incrementAndGet()
        cancelIdleUnload()

        try {
            speakMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (released) return@withLock

                invalidateIfConfigChanged(config)
                val key = PrefetchKey(cleanText, config.packId, config.sid, config.speed)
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
                                        synthesizeOne(resolved.first, config.sid, config.speed, cleanText, cancelFlag)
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
        val targets = nextTexts.map { VieNeuChunker.stripNonBmp(it).trim() }
            .filter { it.isNotBlank() }
            .take(MAX_PREFETCH_CHUNKS)
        if (targets.isEmpty()) return

        val resolved = runCatching { resolvePackAndSid(params.voiceId) }.getOrNull() ?: return
        val config = VoiceConfig(resolved.first.id, resolved.second, params.speed)
        cancelIdleUnload()
        invalidateIfConfigChanged(config)

        synchronized(stateLock) {
            pendingPrefetchTargets = targets
            pendingPrefetchParams = params

            val targetKeys = targets.mapTo(HashSet()) {
                PrefetchKey(it, config.packId, config.sid, config.speed)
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
        text: String,
        cancelFlag: AtomicBoolean
    ): SynthesizedSpeech {
        val startMs = System.currentTimeMillis()
        return synthLock.withLock {
            if (cancelFlag.get() || released) throw CancellationException("Piper speak cancelled.")
            val synth = getOrCreateSynthesizer(pack)
            val raw = synth.generate(text, sid, speed)
            val trimmed = VieNeuAudioPost.trimAndFadeWithEdges(raw, synth.sampleRate)
            val elapsedMs = System.currentTimeMillis() - startMs
            val audioMs = (trimmed.samples.size * 1000L) / synth.sampleRate
            AppLogger.d(
                "Piper",
                "synth_done pack=${pack.id} sid=$sid chars=${text.length} synthMs=$elapsedMs audioMs=$audioMs rtf=${formatRtf(elapsedMs, audioMs)} screenOn=${screenInteractiveProvider()}"
            )
            SynthesizedSpeech(
                samples = trimmed.samples,
                sampleRate = synth.sampleRate,
                leadSilence = trimmed.leadSilence,
                tailSilence = trimmed.tailSilence
            )
        }
    }

    private suspend fun playWithGap(
        speech: SynthesizedSpeech,
        leadingGap: GapType?,
        speed: Float,
        cancelFlag: AtomicBoolean,
        notifyStart: () -> Unit
    ) {
        if (cancelFlag.get() || released || !currentCoroutineContext().isActive) {
            throw CancellationException("Piper speak cancelled.")
        }
        if (speech.samples.isEmpty()) return

        val prevTail = lastPlayedTailSilence
        val pad = if (prevTail != null && leadingGap != null && lastSampleRate == speech.sampleRate) {
            VieNeuAudioPost.pausePadSamplesFromEdges(
                prevTailSilence = prevTail,
                nextLeadSilence = speech.leadSilence,
                sampleRate = speech.sampleRate,
                gap = leadingGap,
                speed = speed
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
        val config = VoiceConfig(resolved.first.id, resolved.second, params.speed)

        if (targets.all { prefetchCache.containsKey(PrefetchKey(it, config.packId, config.sid, config.speed)) }) {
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
                                !prefetchCache.containsKey(PrefetchKey(candidate, config.packId, config.sid, config.speed))
                            }
                            if (chosen != null) {
                                inFlightPrefetchKey = PrefetchKey(chosen, config.packId, config.sid, config.speed)
                                chosen
                            } else {
                                inFlightPrefetchKey = null
                                null
                            }
                        }
                    }

                    val text = nextText ?: break
                    val key = PrefetchKey(text, config.packId, config.sid, config.speed)
                    val speech = runCatching {
                        synthLock.withLock {
                            if (!isActive || released || configGeneration.get() != generation || urgentSynthCount.get() > 0) {
                                throw CancellationException("Prefetch preempted.")
                            }
                            val startMs = System.currentTimeMillis()
                            val synth = getOrCreateSynthesizer(resolved.first)
                            val raw = synth.generate(text, config.sid, config.speed)
                            val trimmed = VieNeuAudioPost.trimAndFadeWithEdges(raw, synth.sampleRate)
                            val elapsedMs = System.currentTimeMillis() - startMs
                            val audioMs = (trimmed.samples.size * 1000L) / synth.sampleRate
                            AppLogger.d(
                                "Piper",
                                "prefetch_done pack=${resolved.first.id} chars=${text.length} synthMs=$elapsedMs audioMs=$audioMs screenOn=${screenInteractiveProvider()}"
                            )
                            SynthesizedSpeech(trimmed.samples, synth.sampleRate, trimmed.leadSilence, trimmed.tailSilence)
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
    }
}
