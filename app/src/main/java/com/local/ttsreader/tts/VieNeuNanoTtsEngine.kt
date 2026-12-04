package com.local.ttsreader.tts

import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.prefs.VieNeuQuality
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class VieNeuNanoTtsEngine(
    private val modelDir: File,
    private val synthesizerFactory: (File) -> ChunkSynthesizer = { VieNeuOnnxSynthesizer(it) },
    private val player: PcmAudioPlayer = AndroidAudioTrackPlayer(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val idleTimeoutMs: Long = 300_000L,
    private val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val screenInteractiveProvider: () -> Boolean = { true }
) : TtsEngine {

    private data class VoiceConfig(
        val voiceId: String?,
        val speed: Float,
        val quality: VieNeuQuality
    )

    private data class PrefetchKey(
        val text: String,
        val voiceId: String?,
        val speed: Float,
        val quality: VieNeuQuality
    )

    private class SynthesizedChunk(
        val spec: ChunkSpec,
        val samples: FloatArray,
        val leadSilence: Int,
        val tailSilence: Int
    )

    override val engineId: EngineId = EngineId.VIENEU_NANO

    private val synthLock = ReentrantLock()
    private val speakMutex = Mutex()
    private val stateLock = Any()
    private val speakPendingCount = AtomicInteger(0)
    private val urgentSynthCount = AtomicInteger(0)
    private val configGeneration = AtomicLong(0L)

    @Volatile
    private var synthesizer: ChunkSynthesizer? = null

    @Volatile
    private var released: Boolean = false

    @Volatile
    private var activeSpeakCancelFlag: AtomicBoolean? = null

    private var activeConfig: VoiceConfig? = null
    private val prefetchCache = LinkedHashMap<PrefetchKey, List<SynthesizedChunk>>(4, 0.75f, true)
    private var pendingPrefetchTargets: List<String> = emptyList()
    private var pendingPrefetchParams: SpeakParams? = null
    private var inFlightPrefetchKey: PrefetchKey? = null
    private var prefetchJob: Job? = null
    private var idleJob: Job? = null

    private var lastPlayedTailSilence: Int? = null
    private var lastAudioEndMs: Long = 0L

    override fun isReady(): Boolean = ModelDownloadManager.DEFAULT_VIENEU_ARTIFACTS.all { artifact ->
        val file = File(modelDir, artifact.filename)
        file.isFile && file.length() >= artifact.expectedMinBytes
    }

    override suspend fun listVoices(): List<VoiceInfo> = withContext(Dispatchers.IO) {
        val loaded = synthLock.withLock { synthesizer }
        if (loaded != null && loaded.isLoaded) {
            return@withContext loaded.listPresetVoices()
        }
        val voicesJson = File(modelDir, "voices_v3_nano.json")
        if (voicesJson.isFile) {
            return@withContext VieNeuPresetStore.loadVoiceList(voicesJson)
        }
        synthLock.withLock { getOrCreateSynthesizer().listPresetVoices() }
    }

    override suspend fun speak(text: String, params: SpeakParams, onAudioStart: () -> Unit) {
        if (released || VieNeuChunker.stripNonBmp(text).isBlank()) return
        speakPendingCount.incrementAndGet()
        cancelIdleUnload()

        try {
            speakMutex.withLock {
                currentCoroutineContext().ensureActive()
                if (released) return@withLock

                invalidateIfConfigChanged(params)
                val key = PrefetchKey(text, params.voiceId, params.speed, params.vieNeuQuality)
                val cached = synchronized(stateLock) { prefetchCache[key] }

                val cancelFlag = AtomicBoolean(false)
                activeSpeakCancelFlag = cancelFlag

                val audioStarted = AtomicBoolean(false)
                val notifyStart: () -> Unit = {
                    if (audioStarted.compareAndSet(false, true)) {
                        onAudioStart()
                    }
                }

                val initialPrevTail = if (params.leadingGap != null) lastPlayedTailSilence else null
                val initialPrevGap = if (initialPrevTail != null) params.leadingGap else null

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

                            if (cached != null) {
                                AppLogger.d("VieNeu", "prefetch_hit chars=${text.length} chunks=${cached.size}")
                                val lastTail = playChunks(
                                    chunks = cached,
                                    initialPrevTail = initialPrevTail,
                                    initialPrevGap = initialPrevGap,
                                    speed = params.speed,
                                    cancelFlag = cancelFlag,
                                    notifyStart = notifyStart
                                )
                                lastPlayedTailSilence = lastTail
                                lastAudioEndMs = System.currentTimeMillis()
                                completedNormally = true
                                return@coroutineScope
                            }

                            AppLogger.d("VieNeu", "prefetch_miss chars=${text.length}")
                            val urgentHeld = AtomicBoolean(true)
                            urgentSynthCount.incrementAndGet()
                            val releaseUrgentSynth = {
                                if (urgentHeld.compareAndSet(true, false)) {
                                    if (urgentSynthCount.decrementAndGet() == 0) {
                                        ensurePrefetchRunning()
                                    }
                                }
                            }

                            try {
                                player.setKeepAlive(true, VieNeuAudioPost.DEFAULT_SAMPLE_RATE)
                                val chunks = withContext(workDispatcher) {
                                    synthLock.withLock {
                                        if (cancelFlag.get() || released) {
                                            throw CancellationException("VieNeu speak cancelled.")
                                        }
                                        getOrCreateSynthesizer().normalizeAndChunk(text)
                                    }
                                }
                                if (chunks.isEmpty()) {
                                    releaseUrgentSynth()
                                    completedNormally = true
                                    return@coroutineScope
                                }

                                var prevTail: Int? = initialPrevTail
                                var prevGap: GapType? = initialPrevGap

                                if (chunks.size == 1) {
                                    val chunkSpec = chunks[0]
                                    val synthesized = withContext(workDispatcher) {
                                        synthesizeSingleChunk(chunkSpec, params, cancelFlag)
                                    }
                                    releaseUrgentSynth()
                                    player.setKeepAlive(false)
                                    prevTail = playChunkWithGap(
                                        chunk = synthesized,
                                        prevTailSilence = prevTail,
                                        prevGap = prevGap,
                                        speed = params.speed,
                                        cancelFlag = cancelFlag,
                                        notifyStart = notifyStart
                                    )
                                } else {
                                    val chunkChannel = Channel<SynthesizedChunk>(capacity = 2)
                                    val producer = launch(workDispatcher) {
                                        try {
                                            for (chunkSpec in chunks) {
                                                if (cancelFlag.get() || released || !isActive) {
                                                    throw CancellationException("VieNeu speak cancelled.")
                                                }
                                                val synthesized = synthesizeSingleChunk(chunkSpec, params, cancelFlag)
                                                chunkChannel.send(synthesized)
                                            }
                                            chunkChannel.close()
                                        } catch (t: Throwable) {
                                            chunkChannel.close(t)
                                            throw t
                                        } finally {
                                            releaseUrgentSynth()
                                        }
                                    }

                                    try {
                                        for (synthesized in chunkChannel) {
                                            prevTail = playChunkWithGap(
                                                chunk = synthesized,
                                                prevTailSilence = prevTail,
                                                prevGap = prevGap,
                                                speed = params.speed,
                                                cancelFlag = cancelFlag,
                                                notifyStart = notifyStart
                                            )
                                            prevGap = synthesized.spec.gapAfter
                                        }
                                        producer.join()
                                    } catch (t: Throwable) {
                                        producer.cancel()
                                        chunkChannel.cancel()
                                        throw t
                                    }
                                }

                                lastPlayedTailSilence = prevTail
                                lastAudioEndMs = System.currentTimeMillis()
                                completedNormally = true
                            } finally {
                                player.setKeepAlive(false)
                                releaseUrgentSynth()
                            }
                        } finally {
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
            if (shouldSchedule) {
                scheduleIdleUnload()
            }
        }
    }

    override fun prefetch(nextTexts: List<String>, params: SpeakParams) {
        if (released) return
        val targets = nextTexts.filter { VieNeuChunker.stripNonBmp(it).isNotBlank() }.take(MAX_PREFETCH_CHUNKS)
        if (targets.isEmpty()) return

        cancelIdleUnload()
        invalidateIfConfigChanged(params)

        synchronized(stateLock) {
            pendingPrefetchTargets = targets
            pendingPrefetchParams = params

            val targetKeys = targets.mapTo(HashSet()) {
                PrefetchKey(it, params.voiceId, params.speed, params.vieNeuQuality)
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
            lastAudioEndMs = 0L
        }
        player.stop()
        if (!released) {
            scheduleIdleUnload()
        }
    }

    fun clearPrefetchCache() {
        synchronized(stateLock) {
            prefetchJob?.cancel()
            prefetchJob = null
            inFlightPrefetchKey = null
            pendingPrefetchTargets = emptyList()
            prefetchCache.clear()
        }
        AppLogger.i("VieNeu", "Cleared prefetch cache (kept ONNX sessions)")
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

    private fun synthesizeSingleChunk(
        chunkSpec: ChunkSpec,
        params: SpeakParams,
        cancelFlag: AtomicBoolean
    ): SynthesizedChunk {
        val synthStartMs = System.currentTimeMillis()
        val samples = synthLock.withLock {
            if (cancelFlag.get() || released) {
                throw CancellationException("VieNeu speak cancelled.")
            }
            getOrCreateSynthesizer().synthesizeChunk(
                text = chunkSpec.text,
                voiceId = params.voiceId,
                speed = params.speed,
                quality = params.vieNeuQuality,
                isCancelled = { cancelFlag.get() || released }
            )
        }
        val elapsedMs = System.currentTimeMillis() - synthStartMs
        val audioMs = (samples.size * 1000L) / VieNeuAudioPost.DEFAULT_SAMPLE_RATE
        AppLogger.d(
            "VieNeu",
            "synth_done chars=${chunkSpec.text.length} synthMs=$elapsedMs audioMs=$audioMs rtf=${formatRtf(elapsedMs, audioMs)} screenOn=${screenInteractiveProvider()}"
        )
        return buildSynthesizedChunk(chunkSpec, samples)
    }

    private fun buildSynthesizedChunk(spec: ChunkSpec, samples: FloatArray): SynthesizedChunk {
        if (samples.isEmpty()) return SynthesizedChunk(spec, samples, 0, 0)
        val (lead, tailRaw) = VieNeuAudioPost.edgeSilence(samples, VieNeuAudioPost.DEFAULT_SAMPLE_RATE)
        val tail = if (lead >= samples.size) samples.size else tailRaw
        return SynthesizedChunk(spec, samples, lead, tail)
    }

    private fun ensurePrefetchRunning() {
        synchronized(stateLock) {
            ensurePrefetchRunningLocked()
        }
    }

    private fun ensurePrefetchRunningLocked() {
        if (released || urgentSynthCount.get() > 0) return
        val existing = prefetchJob
        if (existing != null && existing.isActive) return

        val targets = pendingPrefetchTargets
        val params = pendingPrefetchParams ?: return
        if (targets.isEmpty()) return

        val allCached = targets.all { text ->
            prefetchCache.containsKey(PrefetchKey(text, params.voiceId, params.speed, params.vieNeuQuality))
        }
        if (allCached) return

        val generation = configGeneration.get()
        prefetchJob = scope.launch(workDispatcher) {
            val myJob = coroutineContext[Job]
            try {
                while (isActive && !released && configGeneration.get() == generation) {
                    if (urgentSynthCount.get() > 0) break

                    val nextEntry: Pair<String, SpeakParams>? = synchronized(stateLock) {
                        val currentParams = pendingPrefetchParams
                        if (currentParams == null || configGeneration.get() != generation) {
                            inFlightPrefetchKey = null
                            null
                        } else {
                            val chosen = pendingPrefetchTargets.firstOrNull { candidate ->
                                val key = PrefetchKey(
                                    candidate,
                                    currentParams.voiceId,
                                    currentParams.speed,
                                    currentParams.vieNeuQuality
                                )
                                !prefetchCache.containsKey(key)
                            }
                            if (chosen != null) {
                                inFlightPrefetchKey = PrefetchKey(
                                    chosen,
                                    currentParams.voiceId,
                                    currentParams.speed,
                                    currentParams.vieNeuQuality
                                )
                                chosen to currentParams
                            } else {
                                inFlightPrefetchKey = null
                                null
                            }
                        }
                    }

                    if (nextEntry == null) break
                    val (text, p) = nextEntry
                    val key = PrefetchKey(text, p.voiceId, p.speed, p.vieNeuQuality)

                    val synthStartMs = System.currentTimeMillis()
                    val synthesized = runCatching {
                        synthLock.withLock {
                            if (!isActive || released || configGeneration.get() != generation || urgentSynthCount.get() > 0) {
                                throw CancellationException("Prefetch preempted.")
                            }
                            val synth = getOrCreateSynthesizer()
                            val chunkSpecs = synth.normalizeAndChunk(text)
                            chunkSpecs.map { spec ->
                                if (!isActive || released || configGeneration.get() != generation || urgentSynthCount.get() > 0) {
                                    throw CancellationException("Prefetch preempted.")
                                }
                                val samples = synth.synthesizeChunk(
                                    text = spec.text,
                                    voiceId = p.voiceId,
                                    speed = p.speed,
                                    quality = p.vieNeuQuality,
                                    isCancelled = {
                                        !isActive || released ||
                                            configGeneration.get() != generation ||
                                            urgentSynthCount.get() > 0
                                    }
                                )
                                buildSynthesizedChunk(spec, samples)
                            }
                        }
                    }.getOrNull() ?: break

                    val elapsedMs = System.currentTimeMillis() - synthStartMs
                    val totalSamples = synthesized.sumOf { it.samples.size }
                    val audioMs = (totalSamples * 1000L) / VieNeuAudioPost.DEFAULT_SAMPLE_RATE
                    AppLogger.d(
                        "VieNeu",
                        "prefetch_done chars=${text.length} chunks=${synthesized.size} synthMs=$elapsedMs audioMs=$audioMs screenOn=${screenInteractiveProvider()}"
                    )

                    synchronized(stateLock) {
                        if (configGeneration.get() == generation && !released) {
                            prefetchCache[key] = synthesized
                            evictPrefetchOverflowLocked()
                        }
                        if (inFlightPrefetchKey == key) {
                            inFlightPrefetchKey = null
                        }
                    }
                }
            } finally {
                val shouldSchedule = synchronized(stateLock) {
                    inFlightPrefetchKey = null
                    if (prefetchJob === myJob) {
                        prefetchJob = null
                    }
                    !released && speakPendingCount.get() == 0 && prefetchJob == null
                }
                if (shouldSchedule) {
                    scheduleIdleUnload()
                }
            }
        }
    }

    private fun evictPrefetchOverflowLocked() {
        while (prefetchCache.size > MAX_PREFETCH_CHUNKS) {
            val eldest = prefetchCache.entries.iterator().next().key
            prefetchCache.remove(eldest)
        }
        var totalBytes = prefetchCache.values.sumOf { list ->
            list.sumOf { it.samples.size * 4L }
        }
        while (prefetchCache.size > 1 && totalBytes > MAX_PREFETCH_BYTES) {
            val eldest = prefetchCache.entries.iterator().next()
            val entryBytes = eldest.value.sumOf { it.samples.size * 4L }
            prefetchCache.remove(eldest.key)
            totalBytes -= entryBytes
        }
    }

    private suspend fun playChunks(
        chunks: List<SynthesizedChunk>,
        initialPrevTail: Int?,
        initialPrevGap: GapType?,
        speed: Float,
        cancelFlag: AtomicBoolean,
        notifyStart: () -> Unit
    ): Int? {
        var prevTail: Int? = initialPrevTail
        var prevGap: GapType? = initialPrevGap
        for (chunk in chunks) {
            prevTail = playChunkWithGap(
                chunk = chunk,
                prevTailSilence = prevTail,
                prevGap = prevGap,
                speed = speed,
                cancelFlag = cancelFlag,
                notifyStart = notifyStart
            )
            prevGap = chunk.spec.gapAfter
        }
        return prevTail
    }

    private suspend fun playChunkWithGap(
        chunk: SynthesizedChunk,
        prevTailSilence: Int?,
        prevGap: GapType?,
        speed: Float,
        cancelFlag: AtomicBoolean,
        notifyStart: () -> Unit
    ): Int? {
        if (cancelFlag.get() || released || !currentCoroutineContext().isActive) {
            throw CancellationException("VieNeu speak cancelled.")
        }
        val samples = chunk.samples
        if (samples.isEmpty()) return prevTailSilence

        val pad = if (prevTailSilence != null && prevGap != null) {
            VieNeuAudioPost.pausePadSamplesFromEdges(
                prevTailSilence = prevTailSilence,
                nextLeadSilence = chunk.leadSilence,
                sampleRate = VieNeuAudioPost.DEFAULT_SAMPLE_RATE,
                gap = prevGap,
                speed = speed
            )
        } else {
            0
        }

        val bufferToPlay = if (pad > 0) {
            val padMs = (pad * 1000L) / VieNeuAudioPost.DEFAULT_SAMPLE_RATE
            val wallGapMs = if (lastAudioEndMs > 0L) System.currentTimeMillis() - lastAudioEndMs else 0L
            AppLogger.d("VieNeu", "gap_pad type=${prevGap?.name} padMs=$padMs wallGapMs=$wallGapMs")
            FloatArray(pad + samples.size).also { out ->
                samples.copyInto(out, destinationOffset = pad)
            }
        } else {
            samples
        }

        if (cancelFlag.get() || released || !currentCoroutineContext().isActive) {
            throw CancellationException("VieNeu speak cancelled.")
        }
        withContext(Dispatchers.IO) {
            player.play(
                samples = bufferToPlay,
                sampleRate = VieNeuAudioPost.DEFAULT_SAMPLE_RATE,
                onStart = notifyStart,
                isCancelled = { cancelFlag.get() || released }
            )
        }
        if (cancelFlag.get() || released || !currentCoroutineContext().isActive) {
            throw CancellationException("VieNeu speak cancelled.")
        }
        return chunk.tailSilence
    }

    private fun invalidateIfConfigChanged(params: SpeakParams) {
        val nextConfig = VoiceConfig(params.voiceId, params.speed, params.vieNeuQuality)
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
                lastAudioEndMs = 0L
            }
        }
    }

    private fun getOrCreateSynthesizer(): ChunkSynthesizer {
        val existing = synthesizer
        if (existing != null && existing.isLoaded) return existing
        return synthesizerFactory(modelDir).also { synthesizer = it }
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
            lastAudioEndMs = 0L
        }
        synthLock.withLock {
            val s = synthesizer
            synthesizer = null
            if (s != null) {
                AppLogger.i("VieNeu", "unload_sessions idleTimeoutMs=$idleTimeoutMs")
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
