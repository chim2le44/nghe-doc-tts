package com.local.ttsreader.playback

import android.content.ComponentCallbacks2
import android.os.SystemClock
import com.local.ttsreader.data.db.AppDatabase
import com.local.ttsreader.data.db.ChapterEntity
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.db.PronunciationRuleEntity
import com.local.ttsreader.data.db.SentenceEntity
import com.local.ttsreader.data.prefs.AppSettings
import com.local.ttsreader.data.prefs.SettingsRepository
import com.local.ttsreader.data.prefs.VieNeuQuality
import com.local.ttsreader.diag.AppLogger
import com.local.ttsreader.text.PronunciationProcessor
import com.local.ttsreader.tts.GapType
import com.local.ttsreader.tts.PiperVitsTtsEngine
import com.local.ttsreader.tts.SpeakParams
import com.local.ttsreader.tts.TtsEngine
import com.local.ttsreader.tts.VieNeuNanoTtsEngine
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Coordinates document/chapter/sentence playback, live pronunciation, sleep timer, and engine selection. */
class PlaybackController(
    private val db: AppDatabase,
    private val settingsRepo: SettingsRepository,
    private val androidEngine: TtsEngine,
    private val vieNeuEngine: TtsEngine,
    private val piperEngine: TtsEngine? = null,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val elapsedClockMs: () -> Long = { SystemClock.elapsedRealtime() }
) {
    private class LruChapterCache(
        private val maxEntries: Int = MAX_CACHED_CHAPTERS
    ) : LinkedHashMap<Int, List<SentenceEntity>>(maxEntries + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<SentenceEntity>>?): Boolean =
            size > maxEntries
    }

    private data class LoadedSession(
        val documentId: Long,
        val documentTitle: String,
        val chapters: List<ChapterEntity>,
        val totalSentencesInDocument: Int,
        val totalChars: Int,
        val isQuickReadSession: Boolean,
        val chapterCache: MutableMap<Int, List<SentenceEntity>> = LruChapterCache()
    )

    private data class ResolvedVoice(
        val engine: EngineId,
        val voiceId: String?,
        val warningMessage: String?
    )

    private class QueuedCommand(
        val gen: Long,
        val block: suspend (cmdGen: Long) -> Unit
    )

    private data class ProgressWrite(
        val documentId: Long,
        val chapterIndex: Int,
        val sentenceIndex: Int,
        val globalSentenceIndex: Int,
        val timestampMs: Long
    )

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private val dispatchLock = Any()
    private val commandGeneration = AtomicLong(0L)
    private val commandChannel = Channel<QueuedCommand>(Channel.UNLIMITED)
    private val progressChannel = Channel<ProgressWrite>(Channel.CONFLATED)
    private val cachedEnabledRules = AtomicReference<List<PronunciationRuleEntity>?>(null)

    @Volatile
    private var released = false

    @Volatile
    private var desiredPlaying = false

    @Volatile
    private var pendingSleepPause = false

    @Volatile
    private var activePlaybackJob: Job? = null

    @Volatile
    private var activeEngineRunning: TtsEngine? = null

    private var activeSession: LoadedSession? = null

    private val sleepTimerManager = SleepTimerManager(scope, elapsedClockMs) {
        handleSleepTimerExpired()
    }

    private val sleepObserverJob = scope.launch {
        sleepTimerManager.mode.collect { mode ->
            _state.update { it.copy(sleepTimer = mode) }
        }
    }

    private val rulesObserverJob = scope.launch {
        db.dictionaryDao().observeAllRules().collect { allRules ->
            cachedEnabledRules.set(allRules.filter { it.isEnabled })
        }
    }

    private val progressWriterJob = scope.launch(ioDispatcher) {
        for (write in progressChannel) {
            runCatching {
                db.documentDao().updateProgressWithGlobal(
                    documentId = write.documentId,
                    chapterIndex = write.chapterIndex,
                    sentenceIndex = write.sentenceIndex,
                    globalSentenceIndex = write.globalSentenceIndex,
                    lastOpenedAt = write.timestampMs
                )
            }
        }
    }

    private val commandProcessorJob = scope.launch {
        for (cmd in commandChannel) {
            if (released) break
            activePlaybackJob?.cancelAndJoin()
            activePlaybackJob = null
            cmd.block(cmd.gen)
        }
    }

    fun playDocument(documentId: Long, fromQueue: Boolean = false) {
        interruptAndEnqueue(playing = true) { cmdGen ->
            startDocumentInternal(documentId, isQuickRead = false, cmdGen = cmdGen)
        }
    }

    fun playQuickSnippet(documentId: Long) {
        interruptAndEnqueue(playing = true) { cmdGen ->
            startDocumentInternal(documentId, isQuickRead = true, cmdGen = cmdGen)
        }
    }

    fun togglePlayPause() {
        if (desiredPlaying) {
            pause()
        } else {
            resume()
        }
    }

    fun pause() {
        interruptAndEnqueue(playing = false) { _ ->
            persistCurrentPositionIfNeeded()
            _state.update { it.copy(isPlaying = false) }
        }
    }

    fun resume() {
        if (_state.value.documentId == null && activeSession == null) return
        interruptAndEnqueue(playing = true) { cmdGen ->
            val current = _state.value
            val docId = current.documentId ?: return@interruptAndEnqueue
            val session = ensureSession(docId, current.isQuickReadSession) ?: run {
                if (isLatestGen(cmdGen)) {
                    desiredPlaying = false
                    _state.update { it.copy(isPlaying = false) }
                }
                return@interruptAndEnqueue
            }
            if (!isLatestGen(cmdGen)) return@interruptAndEnqueue
            val appSettings = settingsRepo.settings.first()
            val doc = withContext(ioDispatcher) { db.documentDao().getDocumentById(docId) }
            if (!isLatestGen(cmdGen)) return@interruptAndEnqueue
            if (doc == null) {
                desiredPlaying = false
                _state.update { it.copy(isPlaying = false) }
                return@interruptAndEnqueue
            }

            var targetChap = current.chapterIndex.coerceIn(0, session.chapters.lastIndex)
            var targetSent = current.sentenceIndex
            if (!current.isQuickReadSession && doc.isCompleted) {
                targetChap = 0
                targetSent = 0
                withContext(ioDispatcher + NonCancellable) {
                    db.documentDao().markCompleted(docId, false)
                    db.documentDao().updateProgress(docId, 0, 0, clockMs())
                }
            }
            val sentences = getChapterSentences(session, targetChap)
            if (!isLatestGen(cmdGen)) return@interruptAndEnqueue
            targetSent = if (sentences.isEmpty()) 0 else targetSent.coerceIn(0, sentences.lastIndex)

            val resolved = resolveVoice(doc.preferredEngineId, doc.preferredVoiceId, appSettings)
            val globalSent = computeGlobalSentenceIndex(session.chapters, targetChap, targetSent)
            _state.update {
                it.copy(
                    chapterIndex = targetChap,
                    chapterTitle = session.chapters[targetChap].title,
                    totalChapters = session.chapters.size,
                    sentenceIndex = targetSent,
                    totalSentencesInChapter = sentences.size,
                    globalSentenceIndex = globalSent,
                    totalSentencesInDocument = session.totalSentencesInDocument,
                    totalChars = session.totalChars,
                    currentSentenceText = sentences.getOrNull(targetSent)?.text.orEmpty(),
                    activeEngine = resolved.engine,
                    activeVoiceId = resolved.voiceId,
                    speed = appSettings.speechSpeed,
                    vieNeuQuality = appSettings.vieNeuQuality,
                    isPlaying = desiredPlaying,
                    errorMessage = resolved.warningMessage
                )
            }
            if (isLatestGen(cmdGen) && desiredPlaying) {
                launchPlaybackLoop(session, targetChap, targetSent, cmdGen)
            }
        }
    }

    fun seekToSentence(sentenceIndex: Int) {
        interruptAndEnqueue(playing = null) { cmdGen ->
            val s = _state.value
            val docId = s.documentId ?: return@interruptAndEnqueue
            val session = ensureSession(docId, s.isQuickReadSession) ?: return@interruptAndEnqueue
            val cIdx = s.chapterIndex.coerceIn(0, session.chapters.lastIndex)
            val sentences = getChapterSentences(session, cIdx)
            if (sentences.isEmpty()) return@interruptAndEnqueue
            val targetSent = sentenceIndex.coerceIn(0, sentences.lastIndex)
            moveAndMaybePlay(session, cIdx, targetSent, sentences, cmdGen)
        }
    }

    fun nextSentence() {
        interruptAndEnqueue(playing = null) { cmdGen ->
            val s = _state.value
            val docId = s.documentId ?: return@interruptAndEnqueue
            val session = ensureSession(docId, s.isQuickReadSession) ?: return@interruptAndEnqueue
            val cIdx = s.chapterIndex.coerceIn(0, session.chapters.lastIndex)
            val currentSentences = getChapterSentences(session, cIdx)

            if (s.sentenceIndex + 1 < currentSentences.size) {
                moveAndMaybePlay(session, cIdx, s.sentenceIndex + 1, currentSentences, cmdGen)
                return@interruptAndEnqueue
            }

            val nextChap = ((cIdx + 1) until session.chapters.size).firstOrNull { idx ->
                getChapterSentences(session, idx).isNotEmpty()
            }
            if (nextChap != null) {
                val nextSentences = getChapterSentences(session, nextChap)
                moveAndMaybePlay(session, nextChap, 0, nextSentences, cmdGen)
            } else if (isLatestGen(cmdGen)) {
                val lastIdx = (currentSentences.size - 1).coerceAtLeast(0)
                desiredPlaying = false
                _state.update {
                    it.copy(
                        sentenceIndex = lastIdx,
                        currentSentenceText = currentSentences.getOrNull(lastIdx)?.text.orEmpty(),
                        isPlaying = false
                    )
                }
                persistCurrentPositionIfNeeded()
            }
        }
    }

    fun previousSentence() {
        interruptAndEnqueue(playing = null) { cmdGen ->
            val s = _state.value
            val docId = s.documentId ?: return@interruptAndEnqueue
            val session = ensureSession(docId, s.isQuickReadSession) ?: return@interruptAndEnqueue
            val cIdx = s.chapterIndex.coerceIn(0, session.chapters.lastIndex)
            val currentSentences = getChapterSentences(session, cIdx)

            if (s.sentenceIndex > 0 && currentSentences.isNotEmpty()) {
                val targetSent = (s.sentenceIndex - 1).coerceIn(0, currentSentences.lastIndex)
                moveAndMaybePlay(session, cIdx, targetSent, currentSentences, cmdGen)
                return@interruptAndEnqueue
            }

            val prevChap = ((cIdx - 1) downTo 0).firstOrNull { idx ->
                getChapterSentences(session, idx).isNotEmpty()
            }
            if (prevChap != null) {
                val prevSentences = getChapterSentences(session, prevChap)
                moveAndMaybePlay(session, prevChap, prevSentences.lastIndex, prevSentences, cmdGen)
            } else {
                moveAndMaybePlay(session, cIdx, 0, currentSentences, cmdGen)
            }
        }
    }

    fun nextChapter() {
        selectChapterRelative(delta = 1)
    }

    fun previousChapter() {
        selectChapterRelative(delta = -1)
    }

    fun selectChapter(chapterIndex: Int) {
        interruptAndEnqueue(playing = null) { cmdGen ->
            val s = _state.value
            val docId = s.documentId ?: return@interruptAndEnqueue
            val session = ensureSession(docId, s.isQuickReadSession) ?: return@interruptAndEnqueue
            val targetChap = chapterIndex.coerceIn(0, session.chapters.lastIndex)
            val sentences = getChapterSentences(session, targetChap)
            moveAndMaybePlay(session, targetChap, 0, sentences, cmdGen)
        }
    }

    fun setDocumentVoice(engine: EngineId, voiceId: String?) {
        interruptAndEnqueue(playing = null) { cmdGen ->
            persistCurrentPositionIfNeeded()
            val s = _state.value
            val docId = s.documentId
            if (docId != null) {
                withContext(ioDispatcher + NonCancellable) {
                    db.documentDao().updatePreferredVoice(docId, engine, voiceId)
                }
            }
            val appSettings = settingsRepo.settings.first()
            val resolved = resolveVoice(engine, voiceId, appSettings)
            if (isLatestGen(cmdGen)) {
                _state.update {
                    it.copy(
                        activeEngine = resolved.engine,
                        activeVoiceId = resolved.voiceId,
                        errorMessage = resolved.warningMessage
                    )
                }
            }
            if (isLatestGen(cmdGen) && desiredPlaying && docId != null) {
                val session = ensureSession(docId, s.isQuickReadSession) ?: return@interruptAndEnqueue
                val updated = _state.value
                if (isLatestGen(cmdGen) && desiredPlaying) {
                    launchPlaybackLoop(session, updated.chapterIndex, updated.sentenceIndex, cmdGen)
                }
            }
        }
    }

    fun setSpeed(speed: Float) {
        val clamped = if (speed.isNaN()) 1.0f else speed.coerceIn(0.5f, 3.0f)
        _state.update { it.copy(speed = clamped) }
        interruptAndEnqueue(playing = null) { cmdGen ->
            persistCurrentPositionIfNeeded()
            withContext(NonCancellable) {
                settingsRepo.setSpeechSpeed(clamped)
            }
            if (!isLatestGen(cmdGen)) return@interruptAndEnqueue
            _state.update { it.copy(speed = clamped) }
            val s = _state.value
            val docId = s.documentId
            if (desiredPlaying && docId != null) {
                val session = ensureSession(docId, s.isQuickReadSession) ?: return@interruptAndEnqueue
                if (isLatestGen(cmdGen) && desiredPlaying) {
                    launchPlaybackLoop(session, s.chapterIndex, s.sentenceIndex, cmdGen)
                }
            }
        }
    }

    fun setVieNeuQuality(quality: VieNeuQuality) {
        _state.update { it.copy(vieNeuQuality = quality) }
        interruptAndEnqueue(playing = null) { cmdGen ->
            persistCurrentPositionIfNeeded()
            withContext(NonCancellable) {
                settingsRepo.setVieNeuQuality(quality)
            }
            if (!isLatestGen(cmdGen)) return@interruptAndEnqueue
            _state.update { it.copy(vieNeuQuality = quality) }
            val s = _state.value
            val docId = s.documentId
            if (desiredPlaying && docId != null) {
                val session = ensureSession(docId, s.isQuickReadSession) ?: return@interruptAndEnqueue
                if (isLatestGen(cmdGen) && desiredPlaying) {
                    launchPlaybackLoop(session, s.chapterIndex, s.sentenceIndex, cmdGen)
                }
            }
        }
    }

    fun setSleepTimer(mode: SleepTimerMode) {
        pendingSleepPause = false
        sleepTimerManager.setMode(mode)
        _state.update { it.copy(sleepTimer = sleepTimerManager.mode.value) }
    }

    fun extendSleepTimer(extraMs: Long) {
        pendingSleepPause = false
        sleepTimerManager.extendBy(extraMs)
        _state.update { it.copy(sleepTimer = sleepTimerManager.mode.value) }
    }

    fun restoreLastSessionIfIdle() {
        if (released || _state.value.documentId != null || desiredPlaying) return
        scope.launch {
            if (released || _state.value.documentId != null || desiredPlaying) return@launch
            val doc = withContext(ioDispatcher) { db.documentDao().getMostRecentActiveDocument() } ?: return@launch
            val chapters = withContext(ioDispatcher) { db.documentDao().getChapters(doc.id) }
            if (chapters.isEmpty()) return@launch
            if (released || _state.value.documentId != null || desiredPlaying) return@launch

            val totalSents = doc.totalSentences.takeIf { it > 0 } ?: chapters.sumOf { it.sentenceCount }
            val session = LoadedSession(
                documentId = doc.id,
                documentTitle = doc.title,
                chapters = chapters,
                totalSentencesInDocument = totalSents,
                totalChars = doc.totalChars,
                isQuickReadSession = false
            )
            val startChap = doc.currentChapterIndex.coerceIn(0, chapters.lastIndex)
            val sentences = getChapterSentences(session, startChap)
            if (released || _state.value.documentId != null || desiredPlaying) return@launch
            val startSent = if (sentences.isEmpty()) 0 else doc.currentSentenceIndex.coerceIn(0, sentences.lastIndex)
            val appSettings = settingsRepo.settings.first()
            if (released || _state.value.documentId != null || desiredPlaying) return@launch

            val resolved = resolveVoice(doc.preferredEngineId, doc.preferredVoiceId, appSettings)
            activeSession = session
            _state.update {
                if (it.documentId != null || desiredPlaying) return@update it
                it.copy(
                    documentId = doc.id,
                    documentTitle = doc.title,
                    chapterIndex = startChap,
                    chapterTitle = chapters[startChap].title,
                    totalChapters = chapters.size,
                    sentenceIndex = startSent,
                    totalSentencesInChapter = sentences.size,
                    globalSentenceIndex = computeGlobalSentenceIndex(chapters, startChap, startSent),
                    totalSentencesInDocument = totalSents,
                    totalChars = doc.totalChars,
                    currentSentenceText = sentences.getOrNull(startSent)?.text.orEmpty(),
                    isPlaying = false,
                    isQuickReadSession = false,
                    activeEngine = resolved.engine,
                    activeVoiceId = resolved.voiceId,
                    speed = appSettings.speechSpeed,
                    vieNeuQuality = appSettings.vieNeuQuality,
                    errorMessage = resolved.warningMessage
                )
            }
            AppLogger.i("Playback", "Restored last session doc=${doc.id} chap=$startChap sent=$startSent")
        }
    }

    fun clearDocumentIfActive(documentId: Long) {
        synchronized(dispatchLock) {
            if (released) return
            if (activeSession?.documentId != documentId && _state.value.documentId != documentId) {
                return
            }
            desiredPlaying = false
            val gen = commandGeneration.incrementAndGet()
            activePlaybackJob?.cancel()
            activeEngineRunning?.stop()
            activeEngineRunning = null
            sleepTimerManager.cancel()
            if (activeSession?.documentId == documentId) {
                activeSession = null
            }
            if (_state.value.documentId == documentId) {
                _state.value = PlaybackUiState()
            }
            commandChannel.trySend(
                QueuedCommand(gen) { cmdGen ->
                    if (isLatestGen(cmdGen)) {
                        if (activeSession?.documentId == documentId) {
                            activeSession = null
                        }
                        if (_state.value.documentId == documentId) {
                            _state.value = PlaybackUiState()
                        }
                    }
                }
            )
        }
    }

    fun onTrimMemory() {
        (vieNeuEngine as? VieNeuNanoTtsEngine)?.onTrimMemory()
        (piperEngine as? PiperVitsTtsEngine)?.onTrimMemory()
    }

    fun onTrimMemory(level: Int) {
        val playing = _state.value.isPlaying
        val action = resolveTtsMemoryTrimAction(level, playing)
        AppLogger.i("Playback", "onTrimMemory level=$level playing=$playing action=$action")
        val vieNeu = vieNeuEngine as? VieNeuNanoTtsEngine
        val piper = piperEngine as? PiperVitsTtsEngine
        when (action) {
            MemoryTrimAction.NONE -> Unit
            MemoryTrimAction.CLEAR_PREFETCH_ONLY -> {
                vieNeu?.clearPrefetchCache()
                piper?.clearPrefetchCache()
            }
            MemoryTrimAction.UNLOAD_ALL -> {
                vieNeu?.onTrimMemory()
                piper?.onTrimMemory()
            }
        }
    }

    fun release() {
        synchronized(dispatchLock) {
            released = true
            desiredPlaying = false
            commandGeneration.incrementAndGet()
            activePlaybackJob?.cancel()
            activePlaybackJob = null
            activeEngineRunning?.stop()
            activeEngineRunning = null
            commandChannel.close()
            progressChannel.close()
        }
        sleepTimerManager.cancel()
        sleepObserverJob.cancel()
        rulesObserverJob.cancel()
        progressWriterJob.cancel()
        commandProcessorJob.cancel()
        androidEngine.release()
        vieNeuEngine.release()
        piperEngine?.release()
    }

    private fun selectChapterRelative(delta: Int) {
        interruptAndEnqueue(playing = null) { cmdGen ->
            val s = _state.value
            val docId = s.documentId ?: return@interruptAndEnqueue
            val session = ensureSession(docId, s.isQuickReadSession) ?: return@interruptAndEnqueue
            val targetChap = (s.chapterIndex + delta).coerceIn(0, session.chapters.lastIndex)
            val sentences = getChapterSentences(session, targetChap)
            moveAndMaybePlay(session, targetChap, 0, sentences, cmdGen)
        }
    }

    private fun interruptAndEnqueue(
        playing: Boolean?,
        block: suspend (cmdGen: Long) -> Unit
    ) {
        synchronized(dispatchLock) {
            if (released) return
            pendingSleepPause = false
            if (playing != null) {
                desiredPlaying = playing
                if (!playing) {
                    _state.update { it.copy(isPlaying = false) }
                }
            }
            val gen = commandGeneration.incrementAndGet()
            activePlaybackJob?.cancel()
            activeEngineRunning?.stop()
            activeEngineRunning = null
            commandChannel.trySend(QueuedCommand(gen, block))
        }
    }

    private fun isLatestGen(cmdGen: Long): Boolean = !released && cmdGen == commandGeneration.get()

    private fun handleSleepTimerExpired() {
        if (activeEngineRunning != null && desiredPlaying) {
            pendingSleepPause = true
            AppLogger.i("Playback", "Sleep timer expired mid-sentence; waiting for sentence completion")
        } else {
            pause()
        }
    }

    private suspend fun startDocumentInternal(
        documentId: Long,
        isQuickRead: Boolean,
        cmdGen: Long
    ) {
        persistCurrentPositionIfNeeded()

        val doc = withContext(ioDispatcher) { db.documentDao().getDocumentById(documentId) }
        if (doc == null) {
            if (isLatestGen(cmdGen)) {
                desiredPlaying = false
                _state.update {
                    it.copy(
                        isPlaying = false,
                        errorMessage = "Không tìm thấy tài liệu."
                    )
                }
            }
            return
        }

        val chapters = withContext(ioDispatcher) { db.documentDao().getChapters(documentId) }
        if (chapters.isEmpty()) {
            if (isLatestGen(cmdGen)) {
                desiredPlaying = false
                _state.update {
                    it.copy(
                        documentId = doc.id,
                        documentTitle = doc.title,
                        totalChapters = 0,
                        totalSentencesInChapter = 0,
                        currentSentenceText = "",
                        isPlaying = false,
                        isQuickReadSession = isQuickRead,
                        errorMessage = "Tài liệu không có nội dung."
                    )
                }
            }
            return
        }

        if (!isLatestGen(cmdGen)) return
        val totalSents = doc.totalSentences.takeIf { it > 0 } ?: chapters.sumOf { it.sentenceCount }
        val session = LoadedSession(
            documentId = doc.id,
            documentTitle = doc.title,
            chapters = chapters,
            totalSentencesInDocument = totalSents,
            totalChars = doc.totalChars,
            isQuickReadSession = isQuickRead
        )
        activeSession = session

        var startChap = 0
        var startSent = 0
        if (!isQuickRead) {
            if (doc.isCompleted) {
                withContext(ioDispatcher + NonCancellable) {
                    db.documentDao().markCompleted(doc.id, false)
                    db.documentDao().updateProgressWithGlobal(doc.id, 0, 0, 0, clockMs())
                }
            } else {
                startChap = doc.currentChapterIndex.coerceIn(0, chapters.lastIndex)
                val chapterSentences = getChapterSentences(session, startChap)
                startSent = if (chapterSentences.isEmpty()) {
                    0
                } else {
                    doc.currentSentenceIndex.coerceIn(0, chapterSentences.lastIndex)
                }
                val globalSent = computeGlobalSentenceIndex(chapters, startChap, startSent)
                withContext(ioDispatcher + NonCancellable) {
                    db.documentDao().updateProgressWithGlobal(doc.id, startChap, startSent, globalSent, clockMs())
                }
            }
        }

        val sentences = getChapterSentences(session, startChap)
        val appSettings = settingsRepo.settings.first()
        val resolved = resolveVoice(doc.preferredEngineId, doc.preferredVoiceId, appSettings)
        val shouldStart = isLatestGen(cmdGen) && desiredPlaying
        val globalSent = computeGlobalSentenceIndex(chapters, startChap, startSent)

        _state.update {
            it.copy(
                documentId = doc.id,
                documentTitle = doc.title,
                chapterIndex = startChap,
                chapterTitle = chapters[startChap].title,
                totalChapters = chapters.size,
                sentenceIndex = startSent,
                totalSentencesInChapter = sentences.size,
                globalSentenceIndex = globalSent,
                totalSentencesInDocument = totalSents,
                totalChars = doc.totalChars,
                currentSentenceText = sentences.getOrNull(startSent)?.text.orEmpty(),
                isPlaying = shouldStart,
                isQuickReadSession = isQuickRead,
                activeEngine = resolved.engine,
                activeVoiceId = resolved.voiceId,
                speed = if (isLatestGen(cmdGen)) appSettings.speechSpeed else it.speed,
                vieNeuQuality = if (isLatestGen(cmdGen)) appSettings.vieNeuQuality else it.vieNeuQuality,
                errorMessage = resolved.warningMessage
            )
        }

        if (shouldStart) {
            launchPlaybackLoop(session, startChap, startSent, cmdGen)
        }
    }

    private suspend fun moveAndMaybePlay(
        session: LoadedSession,
        targetChapter: Int,
        targetSentence: Int,
        sentences: List<SentenceEntity>,
        cmdGen: Long
    ) {
        val clampedSent = if (sentences.isEmpty()) 0 else targetSentence.coerceIn(0, sentences.lastIndex)
        val globalSent = computeGlobalSentenceIndex(session.chapters, targetChapter, clampedSent)
        _state.update {
            it.copy(
                chapterIndex = targetChapter,
                chapterTitle = session.chapters[targetChapter].title,
                totalChapters = session.chapters.size,
                sentenceIndex = clampedSent,
                totalSentencesInChapter = sentences.size,
                globalSentenceIndex = globalSent,
                totalSentencesInDocument = session.totalSentencesInDocument,
                totalChars = session.totalChars,
                currentSentenceText = sentences.getOrNull(clampedSent)?.text.orEmpty(),
                isPlaying = desiredPlaying
            )
        }
        if (!session.isQuickReadSession) {
            withContext(ioDispatcher + NonCancellable) {
                db.documentDao().updateProgressWithGlobal(
                    session.documentId,
                    targetChapter,
                    clampedSent,
                    globalSent,
                    clockMs()
                )
            }
        }
        if (isLatestGen(cmdGen) && desiredPlaying) {
            launchPlaybackLoop(session, targetChapter, clampedSent, cmdGen)
        }
    }

    private fun launchPlaybackLoop(
        session: LoadedSession,
        startChapterIndex: Int,
        startSentenceIndex: Int,
        gen: Long
    ) {
        val snapshot = _state.value
        val engine = when (snapshot.activeEngine) {
            EngineId.VIENEU_NANO -> vieNeuEngine
            EngineId.PIPER_VITS -> piperEngine ?: androidEngine
            EngineId.ANDROID_TTS -> androidEngine
        }
        val speakParams = SpeakParams(
            voiceId = snapshot.activeVoiceId,
            speed = snapshot.speed,
            vieNeuQuality = snapshot.vieNeuQuality
        )

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val myJob = coroutineContext[Job]
            val initialRules = withContext(ioDispatcher) {
                db.dictionaryDao().getEnabledRulesOrdered()
            }
            cachedEnabledRules.compareAndSet(null, initialRules)
            AppLogger.i(
                "Playback",
                "Loop start doc=${session.documentId} engine=${snapshot.activeEngine} chap=$startChapterIndex sent=$startSentenceIndex speed=${snapshot.speed}"
            )
            try {
                var cIdx = startChapterIndex
                var sIdx = startSentenceIndex
                var prevParagraphKey: Pair<Int, Int>? = null
                while (isActive && gen == commandGeneration.get() && cIdx < session.chapters.size) {
                    val chapter = session.chapters[cIdx]
                    val sentences = getChapterSentences(session, cIdx)
                    if (sentences.isEmpty() || sIdx >= sentences.size) {
                        if (handleEndOfChapter(session, cIdx)) return@launch
                        cIdx++
                        sIdx = 0
                        continue
                    }

                    val sentence = sentences[sIdx]
                    val currentGlobal = computeGlobalSentenceIndex(session.chapters, cIdx, sIdx)
                    _state.update {
                        it.copy(
                            chapterIndex = cIdx,
                            chapterTitle = chapter.title,
                            totalChapters = session.chapters.size,
                            sentenceIndex = sIdx,
                            totalSentencesInChapter = sentences.size,
                            globalSentenceIndex = currentGlobal,
                            totalSentencesInDocument = session.totalSentencesInDocument,
                            totalChars = session.totalChars,
                            currentSentenceText = sentence.text,
                            isPlaying = true
                        )
                    }
                    if (!session.isQuickReadSession) {
                        progressChannel.trySend(
                            ProgressWrite(
                                documentId = session.documentId,
                                chapterIndex = cIdx,
                                sentenceIndex = sIdx,
                                globalSentenceIndex = currentGlobal,
                                timestampMs = clockMs()
                            )
                        )
                    }

                    ensureActive()
                    if (gen != commandGeneration.get()) return@launch

                    val rules = cachedEnabledRules.get() ?: initialRules
                    val spokenText = PronunciationProcessor.apply(sentence.text, rules)
                    if (spokenText.isNotBlank()) {
                        val upcoming = collectUpcomingTexts(session, cIdx, sIdx, rules)
                        if (upcoming.isNotEmpty()) {
                            engine.prefetch(upcoming, speakParams)
                        }
                        ensureActive()
                        if (gen != commandGeneration.get()) return@launch

                        val currentParagraphKey = cIdx to sentence.paragraphIndex
                        val leadingGap = when {
                            prevParagraphKey == null -> null
                            prevParagraphKey != currentParagraphKey -> GapType.PARA
                            else -> GapType.SENTENCE
                        }

                        activeEngineRunning = engine
                        try {
                            engine.speak(spokenText, speakParams.copy(leadingGap = leadingGap)) {}
                        } finally {
                            if (activeEngineRunning === engine) {
                                activeEngineRunning = null
                            }
                        }
                        prevParagraphKey = currentParagraphKey
                    }

                    ensureActive()
                    if (gen != commandGeneration.get()) return@launch

                    if (pendingSleepPause) {
                        pendingSleepPause = false
                        desiredPlaying = false
                        AppLogger.i("Playback", "Sleep timer paused cleanly after sentence chap=$cIdx sent=$sIdx")
                        if (sIdx + 1 < sentences.size) {
                            val nextSent = sIdx + 1
                            val nextGlobal = computeGlobalSentenceIndex(session.chapters, cIdx, nextSent)
                            _state.update {
                                it.copy(
                                    sentenceIndex = nextSent,
                                    globalSentenceIndex = nextGlobal,
                                    currentSentenceText = sentences[nextSent].text,
                                    isPlaying = false
                                )
                            }
                            if (!session.isQuickReadSession) {
                                withContext(ioDispatcher + NonCancellable) {
                                    db.documentDao().updateProgressWithGlobal(
                                        session.documentId,
                                        cIdx,
                                        nextSent,
                                        nextGlobal,
                                        clockMs()
                                    )
                                }
                            }
                        } else {
                            val nextChap = ((cIdx + 1) until session.chapters.size).firstOrNull { idx ->
                                getChapterSentences(session, idx).isNotEmpty()
                            }
                            if (nextChap != null) {
                                val nextSentences = getChapterSentences(session, nextChap)
                                val nextGlobal = computeGlobalSentenceIndex(session.chapters, nextChap, 0)
                                _state.update {
                                    it.copy(
                                        chapterIndex = nextChap,
                                        chapterTitle = session.chapters[nextChap].title,
                                        sentenceIndex = 0,
                                        totalSentencesInChapter = nextSentences.size,
                                        globalSentenceIndex = nextGlobal,
                                        currentSentenceText = nextSentences.firstOrNull()?.text.orEmpty(),
                                        isPlaying = false
                                    )
                                }
                                if (!session.isQuickReadSession) {
                                    withContext(ioDispatcher + NonCancellable) {
                                        db.documentDao().updateProgressWithGlobal(
                                            session.documentId,
                                            nextChap,
                                            0,
                                            nextGlobal,
                                            clockMs()
                                        )
                                    }
                                }
                            } else {
                                _state.update { it.copy(isPlaying = false) }
                                if (!session.isQuickReadSession) {
                                    withContext(ioDispatcher + NonCancellable) {
                                        db.documentDao().markCompleted(session.documentId, true)
                                    }
                                }
                            }
                        }
                        return@launch
                    }

                    if (sIdx + 1 < sentences.size) {
                        sIdx++
                    } else {
                        if (handleEndOfChapter(session, cIdx)) return@launch
                        cIdx++
                        sIdx = 0
                    }
                }

                if (isActive && gen == commandGeneration.get()) {
                    handleDocumentCompleted(session, gen)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                AppLogger.e("Playback", "Playback loop failed", t)
                if (gen == commandGeneration.get()) {
                    desiredPlaying = false
                    _state.update {
                        it.copy(
                            isPlaying = false,
                            errorMessage = t.message ?: "Lỗi phát âm thanh."
                        )
                    }
                    if (!session.isQuickReadSession) {
                        withContext(ioDispatcher + NonCancellable) {
                            val s = _state.value
                            db.documentDao().updateProgress(session.documentId, s.chapterIndex, s.sentenceIndex, clockMs())
                        }
                    }
                }
            } finally {
                if (activePlaybackJob === myJob) {
                    activePlaybackJob = null
                }
            }
        }
        activePlaybackJob = job
        job.start()
    }

    private suspend fun handleEndOfChapter(
        session: LoadedSession,
        completedChapterIndex: Int
    ): Boolean {
        if (sleepTimerManager.mode.value !is SleepTimerMode.EndOfChapter) {
            return false
        }
        val nextChapterIdx = ((completedChapterIndex + 1) until session.chapters.size).firstOrNull { idx ->
            getChapterSentences(session, idx).isNotEmpty()
        }
        val nextGlobal = nextChapterIdx?.let { computeGlobalSentenceIndex(session.chapters, it, 0) } ?: 0
        if (!session.isQuickReadSession) {
            withContext(ioDispatcher + NonCancellable) {
                if (nextChapterIdx != null) {
                    db.documentDao().updateProgressWithGlobal(
                        session.documentId,
                        nextChapterIdx,
                        0,
                        nextGlobal,
                        clockMs()
                    )
                } else {
                    db.documentDao().markCompleted(session.documentId, true)
                }
            }
        }
        if (nextChapterIdx != null) {
            val nextChapter = session.chapters[nextChapterIdx]
            val nextSentences = getChapterSentences(session, nextChapterIdx)
            _state.update {
                it.copy(
                    chapterIndex = nextChapterIdx,
                    chapterTitle = nextChapter.title,
                    sentenceIndex = 0,
                    totalSentencesInChapter = nextSentences.size,
                    globalSentenceIndex = nextGlobal,
                    currentSentenceText = nextSentences.firstOrNull()?.text.orEmpty(),
                    isPlaying = false
                )
            }
        } else {
            _state.update { it.copy(isPlaying = false) }
        }
        desiredPlaying = false
        sleepTimerManager.onChapterCompleted()
        return true
    }

    private suspend fun handleDocumentCompleted(session: LoadedSession, gen: Long) {
        if (session.isQuickReadSession) {
            desiredPlaying = false
            _state.update { it.copy(isPlaying = false) }
            return
        }

        withContext(ioDispatcher + NonCancellable) {
            db.documentDao().markCompleted(session.documentId, true)
        }

        val queue = withContext(ioDispatcher) { db.queueDao().getQueueOrdered() }
        val idx = queue.indexOfFirst { it.document.id == session.documentId }
        val nextDocId = if (idx != -1 && idx + 1 < queue.size) queue[idx + 1].document.id else null

        if (nextDocId != null) {
            var scheduledNext = false
            synchronized(dispatchLock) {
                if (!released && gen == commandGeneration.get() && desiredPlaying) {
                    scheduledNext = true
                    val nextGen = commandGeneration.incrementAndGet()
                    commandChannel.trySend(
                        QueuedCommand(nextGen) { cmdGen ->
                            startDocumentInternal(
                                documentId = nextDocId,
                                isQuickRead = false,
                                cmdGen = cmdGen
                            )
                        }
                    )
                }
            }
            if (scheduledNext) return
        }

        desiredPlaying = false
        _state.update { it.copy(isPlaying = false) }
    }

    private suspend fun persistCurrentPositionIfNeeded() {
        val s = _state.value
        val docId = s.documentId ?: return
        if (s.isQuickReadSession) return
        val globalSent = activeSession?.let {
            computeGlobalSentenceIndex(it.chapters, s.chapterIndex, s.sentenceIndex)
        } ?: s.globalSentenceIndex
        withContext(ioDispatcher + NonCancellable) {
            db.documentDao().updateProgressWithGlobal(
                documentId = docId,
                chapterIndex = s.chapterIndex,
                sentenceIndex = s.sentenceIndex,
                globalSentenceIndex = globalSent,
                lastOpenedAt = clockMs()
            )
        }
    }

    private suspend fun ensureSession(documentId: Long, isQuickRead: Boolean): LoadedSession? {
        val existing = activeSession
        if (existing != null && existing.documentId == documentId && existing.chapters.isNotEmpty()) {
            return existing
        }
        val doc = withContext(ioDispatcher) { db.documentDao().getDocumentById(documentId) } ?: return null
        val chapters = withContext(ioDispatcher) { db.documentDao().getChapters(documentId) }
        if (chapters.isEmpty()) return null
        val totalSents = doc.totalSentences.takeIf { it > 0 } ?: chapters.sumOf { it.sentenceCount }
        return LoadedSession(
            documentId = doc.id,
            documentTitle = doc.title,
            chapters = chapters,
            totalSentencesInDocument = totalSents,
            totalChars = doc.totalChars,
            isQuickReadSession = isQuickRead
        ).also { activeSession = it }
    }

    private fun computeGlobalSentenceIndex(
        chapters: List<ChapterEntity>,
        chapterIndex: Int,
        sentenceIndex: Int
    ): Int {
        var prior = 0
        for (i in 0 until minOf(chapterIndex, chapters.size)) {
            prior += chapters[i].sentenceCount
        }
        return prior + sentenceIndex.coerceAtLeast(0)
    }

    private suspend fun getChapterSentences(session: LoadedSession, chapterIndex: Int): List<SentenceEntity> {
        session.chapterCache[chapterIndex]?.let { return it }
        val loaded = withContext(ioDispatcher) {
            db.documentDao().getSentencesForChapter(session.documentId, chapterIndex)
        }
        session.chapterCache[chapterIndex] = loaded
        return loaded
    }

    private suspend fun collectUpcomingTexts(
        session: LoadedSession,
        chapterIndex: Int,
        sentenceIndex: Int,
        rules: List<PronunciationRuleEntity>
    ): List<String> {
        val upcoming = ArrayList<String>(MAX_PREFETCH)
        var cIdx = chapterIndex
        var sStart = sentenceIndex + 1

        while (upcoming.size < MAX_PREFETCH && cIdx < session.chapters.size) {
            val sentences = getChapterSentences(session, cIdx)
            for (i in sStart until sentences.size) {
                val transformed = PronunciationProcessor.apply(sentences[i].text, rules)
                if (transformed.isNotBlank()) {
                    upcoming.add(transformed)
                    if (upcoming.size == MAX_PREFETCH) break
                }
            }
            cIdx++
            sStart = 0
        }
        return upcoming
    }

    private fun resolveVoice(
        preferredEngine: EngineId?,
        preferredVoice: String?,
        settings: AppSettings
    ): ResolvedVoice {
        val requestedEngine = preferredEngine ?: settings.defaultEngine
        val defaultVoiceForEngine = when (requestedEngine) {
            EngineId.ANDROID_TTS -> settings.defaultAndroidVoice
            EngineId.VIENEU_NANO -> settings.defaultVieNeuVoice
            EngineId.PIPER_VITS -> settings.defaultPiperVoice
        }
        val requestedVoice = preferredVoice ?: defaultVoiceForEngine

        if (requestedEngine == EngineId.VIENEU_NANO && !vieNeuEngine.isReady()) {
            AppLogger.w("Playback", "VieNeu model not ready -> fallback to Android TTS")
            return ResolvedVoice(
                engine = EngineId.ANDROID_TTS,
                voiceId = settings.defaultAndroidVoice,
                warningMessage = VIENEU_NOT_READY_WARNING
            )
        }
        if (requestedEngine == EngineId.PIPER_VITS && piperEngine?.isReady() != true) {
            AppLogger.w("Playback", "Piper model not ready -> fallback to Android TTS")
            return ResolvedVoice(
                engine = EngineId.ANDROID_TTS,
                voiceId = settings.defaultAndroidVoice,
                warningMessage = PIPER_NOT_READY_WARNING
            )
        }
        return ResolvedVoice(
            engine = requestedEngine,
            voiceId = requestedVoice,
            warningMessage = null
        )
    }

    companion object {
        private const val MAX_PREFETCH = 3
        private const val MAX_CACHED_CHAPTERS = 5
        const val VIENEU_NOT_READY_WARNING =
            "Model VieNeu chưa sẵn sàng — đang phát tạm bằng Android TTS."
        const val PIPER_NOT_READY_WARNING =
            "Gói giọng Piper chưa sẵn sàng — đang phát tạm bằng Android TTS."
    }
}

enum class MemoryTrimAction {
    NONE,
    CLEAR_PREFETCH_ONLY,
    UNLOAD_ALL
}

@Suppress("DEPRECATION")
internal fun resolveTtsMemoryTrimAction(level: Int, isPlaying: Boolean): MemoryTrimAction {
    if (isPlaying) {
        return when {
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
                level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE ||
                level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> MemoryTrimAction.CLEAR_PREFETCH_ONLY
            else -> MemoryTrimAction.NONE
        }
    }
    return when {
        level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE ||
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> MemoryTrimAction.UNLOAD_ALL
        level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> MemoryTrimAction.CLEAR_PREFETCH_ONLY
        else -> MemoryTrimAction.NONE
    }
}

internal fun shouldUnloadTtsOnTrimMemory(level: Int, isPlaying: Boolean): Boolean =
    resolveTtsMemoryTrimAction(level, isPlaying) == MemoryTrimAction.UNLOAD_ALL
