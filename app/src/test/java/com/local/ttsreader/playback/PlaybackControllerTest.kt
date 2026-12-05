package com.local.ttsreader.playback

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Looper
import android.os.PowerManager
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.media3.common.Player
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.local.ttsreader.MainActivity
import org.robolectric.Robolectric
import com.local.ttsreader.data.db.AppDatabase
import com.local.ttsreader.data.db.ChapterEntity
import com.local.ttsreader.data.db.DocumentEntity
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.db.PronunciationRuleEntity
import com.local.ttsreader.data.db.SentenceEntity
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.data.prefs.SettingsRepository
import com.local.ttsreader.tts.GapType
import com.local.ttsreader.tts.PcmAudioPlayer
import com.local.ttsreader.tts.PiperModelManager
import com.local.ttsreader.tts.PiperSynthesizer
import com.local.ttsreader.tts.PiperVitsTtsEngine
import com.local.ttsreader.tts.PiperVoiceCatalog
import com.local.ttsreader.tts.SpeakParams
import com.local.ttsreader.tts.TtsEngine
import com.local.ttsreader.tts.VoiceInfo
import java.io.File
import okhttp3.OkHttpClient
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowPowerManager

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class PlaybackControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var dsScope: CoroutineScope
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var androidEngine: FakeTtsEngine
    private lateinit var piperEngine: FakeTtsEngine
    private val fakeClock = AtomicLong(10_000L)

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Executor { it.run() })
            .setTransactionExecutor(Executor { it.run() })
            .build()
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = dsScope,
            produceFile = { tempFolder.newFile("playback_settings.preferences_pb") }
        )
        settingsRepo = SettingsRepository(dataStore)
        androidEngine = FakeTtsEngine(EngineId.ANDROID_TTS, initialReady = true)
        piperEngine = FakeTtsEngine(EngineId.PIPER_VITS, initialReady = true)
    }

    @After
    fun tearDown() {
        db.close()
        dsScope.cancel()
    }

    @Test
    fun playback_advancesAcrossSentencesChaptersAndAutoAdvancesQueue() = runTest {
        val controller = createController()
        try {
            db.dictionaryDao().upsertRule(
                PronunciationRuleEntity(pattern = "TTS", replacement = "ti ti ét", sortOrder = 1)
            )
            db.dictionaryDao().upsertRule(
                PronunciationRuleEntity(pattern = "SKIPME", replacement = "", sortOrder = 2)
            )

            val doc1 = insertDoc(
                title = "Sách một",
                chapters = listOf(
                    "Chương 1" to listOf("Câu một TTS.", "SKIPME", "Câu ba."),
                    "Chương 2" to listOf("Chương hai câu một.")
                )
            )
            val doc2 = insertDoc(
                title = "Sách hai",
                chapters = listOf("Chương duy nhất" to listOf("Tài liệu hai.")),
                isCompleted = true
            )
            db.queueDao().appendToQueue(doc1)
            db.queueDao().appendToQueue(doc2)

            controller.playDocument(doc1)
            awaitUntil(controller) { !it.isPlaying && it.documentId == doc2 && androidEngine.speakCalls.size == 4 }

            assertEquals(
                listOf("Câu một ti ti ét.", "Câu ba.", "Chương hai câu một.", "Tài liệu hai."),
                androidEngine.speakCalls.map { it.text }
            )
            // Prefetch at end of chapter 0 crosses into chapter 1
            assertTrue(
                "Expected cross-chapter prefetch of 'Chương hai câu một.'",
                androidEngine.prefetchCalls.any { call -> call.nextTexts.contains("Chương hai câu một.") }
            )
            // Prefetch caps at 3 upcoming texts and skips blank transformed sentences
            assertTrue(androidEngine.prefetchCalls.all { it.nextTexts.size <= 3 })
            assertTrue(androidEngine.prefetchCalls.none { it.nextTexts.any { t -> t.isBlank() } })

            assertTrue(db.documentDao().getDocumentById(doc1)!!.isCompleted)
            assertTrue(db.documentDao().getDocumentById(doc2)!!.isCompleted)
            assertFalse(controller.state.value.isPlaying)
            assertEquals(listOf(doc1, doc2), db.queueDao().getQueueOrdered().map { it.document.id })
        } finally {
            controller.release()
        }
    }

    @Test
    fun quickReadSession_interruptsBook_stopsOnFinish_andPreservesBookProgressAndQueue() = runTest {
        val controller = createController()
        try {
            val bookId = insertDoc(
                title = "Tiểu thuyết",
                chapters = listOf("Chương 1" to listOf("Câu 0", "Câu 1 đang đọc", "Câu 2", "Câu 3"))
            )
            val nextQueuedId = insertDoc(
                title = "Sách kế tiếp",
                chapters = listOf("Chương 1" to listOf("Không được tự phát"))
            )
            val quickId = insertDoc(
                title = "Đoạn đọc nhanh",
                chapters = listOf("Đọc ngay" to listOf("Tin nhanh một.", "Tin nhanh hai."))
            )
            db.queueDao().appendToQueue(bookId)
            db.queueDao().appendToQueue(nextQueuedId)

            androidEngine.blockOnText("Câu 1 đang đọc")
            controller.playDocument(bookId)
            awaitUntil(controller) {
                it.documentId == bookId && it.sentenceIndex == 1 && androidEngine.activeBlockedText == "Câu 1 đang đọc"
            }

            controller.playQuickSnippet(quickId)
            awaitUntil(controller) {
                !it.isPlaying && it.documentId == quickId && androidEngine.speakCalls.size == 4
            }

            assertTrue(androidEngine.stopCalls.get() >= 1)
            assertEquals(
                listOf("Câu 0", "Câu 1 đang đọc", "Tin nhanh một.", "Tin nhanh hai."),
                androidEngine.speakCalls.map { it.text }
            )
            assertTrue(controller.state.value.isQuickReadSession)
            assertFalse(controller.state.value.isPlaying)

            val savedBook = db.documentDao().getDocumentById(bookId)!!
            assertEquals(0, savedBook.currentChapterIndex)
            assertEquals(1, savedBook.currentSentenceIndex)
            assertFalse(savedBook.isCompleted)

            assertEquals(listOf(bookId, nextQueuedId), db.queueDao().getQueueOrdered().map { it.document.id })
        } finally {
            controller.release()
        }
    }

    @Test
    fun rapidSeekAndSpeedChange_cancelsInFlightUtterance_andPersistsExactPosition() = runTest {
        val controller = createController()
        try {
            val docId = insertDoc(
                title = "Sách dài",
                chapters = listOf(
                    "Chương 1" to listOf("C0", "C1", "C2", "C3", "C4"),
                    "Chương 2" to listOf("C2-0", "C2-1")
                )
            )
            androidEngine.blockOnText("C0")
            controller.playDocument(docId)
            awaitUntil(controller) { androidEngine.activeBlockedText == "C0" }

            androidEngine.blockOnText("C4")
            controller.seekToSentence(2)
            controller.seekToSentence(4)
            controller.setSpeed(1.75f)

            awaitUntil(controller) {
                it.sentenceIndex == 4 && it.speed == 1.75f && androidEngine.activeBlockedText == "C4"
            }
            assertTrue(androidEngine.stopCalls.get() >= 1)

            controller.pause()
            awaitUntil(controller) { !it.isPlaying }

            val c4Call = androidEngine.speakCalls.last { it.text == "C4" }
            assertEquals(1.75f, c4Call.params.speed, 0.001f)

            val saved = db.documentDao().getDocumentById(docId)!!
            assertEquals(0, saved.currentChapterIndex)
            assertEquals(4, saved.currentSentenceIndex)
            assertEquals(1.75f, settingsRepo.settings.first().speechSpeed, 0.001f)
        } finally {
            controller.release()
        }
    }

    @Test
    fun perDocumentVoice_overridesGlobalDefault_andFallsBackToAndroidTtsIfPiperNotReady() = runTest {
        val controller = createController()
        try {
            settingsRepo.setDefaultEngine(EngineId.ANDROID_TTS)
            settingsRepo.setDefaultAndroidVoice("vi-android-default")
            settingsRepo.setDefaultPiperVoice("cake_v4:0")

            val docOverride = insertDoc(
                title = "Truyện giọng riêng",
                chapters = listOf("Chương 1" to listOf("Xin chào Piper.")),
                preferredEngineId = EngineId.PIPER_VITS,
                preferredVoiceId = "cake_v4:2"
            )

            piperEngine.ready.set(true)
            controller.playDocument(docOverride)
            awaitUntil(controller) { !it.isPlaying && piperEngine.speakCalls.size == 1 }

            assertEquals(EngineId.PIPER_VITS, controller.state.value.activeEngine)
            assertEquals("cake_v4:2", controller.state.value.activeVoiceId)
            assertNull(controller.state.value.errorMessage)
            assertEquals("cake_v4:2", piperEngine.speakCalls.single().params.voiceId)
            assertTrue(androidEngine.speakCalls.isEmpty())

            // Now Piper model is NOT ready -> must fall back to Android TTS with Vietnamese warning
            piperEngine.ready.set(false)
            controller.playDocument(docOverride)
            awaitUntil(controller) { !it.isPlaying && androidEngine.speakCalls.size == 1 }

            assertEquals(EngineId.ANDROID_TTS, controller.state.value.activeEngine)
            assertEquals("vi-android-default", controller.state.value.activeVoiceId)
            assertEquals(
                PlaybackController.PIPER_NOT_READY_WARNING,
                controller.state.value.errorMessage
            )
            assertEquals("vi-android-default", androidEngine.speakCalls.single().params.voiceId)
        } finally {
            controller.release()
        }
    }

    @Test
    fun sleepTimer_durationWaitsForCurrentSentenceFinish_andEndOfChapter_persistsProgress() = runTest {
        val controller = createController()
        try {
            // Part A: Duration sleep timer expires mid-sentence, waits for sentence to finish, then pauses cleanly before next sentence
            val docDuration = insertDoc(
                title = "Sách hẹn giờ",
                chapters = listOf("Chương 1" to listOf("Câu 0", "Câu 1", "Câu 2", "Câu 3"))
            )
            androidEngine.blockOnText("Câu 1")
            controller.playDocument(docDuration)
            awaitUntil(controller) {
                it.isPlaying && it.documentId == docDuration && it.sentenceIndex == 1 &&
                    androidEngine.activeBlockedText == "Câu 1"
            }

            controller.setSleepTimer(SleepTimerMode.Duration(1_500L))
            assertEquals(SleepTimerMode.Duration(1_500L), controller.state.value.sleepTimer)

            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(SleepTimerMode.Duration(500L), controller.state.value.sleepTimer)
            assertTrue(controller.state.value.isPlaying)

            // Extend timer by 500ms -> 1000ms remaining
            controller.extendSleepTimer(500L)
            assertEquals(SleepTimerMode.Duration(1_000L), controller.state.value.sleepTimer)

            advanceTimeBy(1_000L)
            runCurrent()
            awaitUntil(controller) { it.sleepTimer == SleepTimerMode.Off }
            // Still finishing active sentence without chopping it mid-speech
            assertEquals(0, androidEngine.stopCalls.get())

            // Unblock active sentence -> finishes Câu 1, pauses before Câu 2
            androidEngine.unblockAll()
            awaitUntil(controller) { !it.isPlaying && it.sentenceIndex == 2 }

            assertEquals(listOf("Câu 0", "Câu 1"), androidEngine.speakCalls.map { it.text })
            val afterDuration = db.documentDao().getDocumentById(docDuration)!!
            assertEquals(0, afterDuration.currentChapterIndex)
            assertEquals(2, afterDuration.currentSentenceIndex)
            assertEquals(0, androidEngine.stopCalls.get())

            // Part B: EndOfChapter stops after last sentence of chapter 0 and advances saved progress to (1, 0)
            androidEngine.speakCalls.clear()
            val docChapters = insertDoc(
                title = "Sách nhiều chương",
                chapters = listOf(
                    "Chương 1" to listOf("C1-0", "C1-1"),
                    "Chương 2" to listOf("C2-0", "C2-1")
                )
            )
            androidEngine.blockOnText("C1-0")
            controller.playDocument(docChapters)
            awaitUntil(controller) { it.isPlaying && it.documentId == docChapters && androidEngine.activeBlockedText == "C1-0" }

            controller.setSleepTimer(SleepTimerMode.EndOfChapter)
            assertEquals(SleepTimerMode.EndOfChapter, controller.state.value.sleepTimer)
            androidEngine.unblockAll()

            awaitUntil(controller) { !it.isPlaying && it.sleepTimer == SleepTimerMode.Off }

            assertEquals(listOf("C1-0", "C1-1"), androidEngine.speakCalls.map { it.text })
            assertEquals(1, controller.state.value.chapterIndex)
            assertEquals(0, controller.state.value.sentenceIndex)
            val savedChapters = db.documentDao().getDocumentById(docChapters)!!
            assertEquals(1, savedChapters.currentChapterIndex)
            assertEquals(0, savedChapters.currentSentenceIndex)
            assertFalse(savedChapters.isCompleted)
        } finally {
            controller.release()
        }
    }

    @Test
    fun ttsMediaPlayer_mapsSeekNextPreviousPlayPauseAndMetadata() = runTest {
        val controller = createController()
        val player = TtsMediaPlayer(Looper.getMainLooper(), controller)
        try {
            val docId = insertDoc(
                title = "Sách Media3",
                chapters = listOf("Chương mở đầu" to listOf("Câu đầu tiên", "Câu thứ hai", "Câu thứ ba"))
            )
            androidEngine.blockOnText("Câu đầu tiên")
            controller.playDocument(docId)
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "Câu đầu tiên" }
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals(Player.STATE_READY, player.playbackState)
            assertTrue(player.playWhenReady)
            assertEquals("Sách Media3", player.mediaMetadata.title?.toString())
            assertEquals("Câu đầu tiên", player.mediaMetadata.artist?.toString())

            androidEngine.blockOnText("Câu thứ hai")
            player.seekToNext()
            awaitUntil(controller) { it.sentenceIndex == 1 && androidEngine.activeBlockedText == "Câu thứ hai" }

            androidEngine.blockOnText("Câu đầu tiên")
            player.seekToPrevious()
            awaitUntil(controller) { it.sentenceIndex == 0 && androidEngine.activeBlockedText == "Câu đầu tiên" }

            player.pause()
            awaitUntil(controller) { !it.isPlaying }
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(player.playWhenReady)

            androidEngine.blockOnText("Câu đầu tiên")
            player.play()
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "Câu đầu tiên" }
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(player.playWhenReady)
        } finally {
            player.release()
            shadowOf(Looper.getMainLooper()).idle()
            controller.release()
        }
    }

    @Test
    fun ttsPlaybackService_handlesAudioFocusBecomingNoisyAndLifecycle() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val audioManager = context.getSystemService(AudioManager::class.java)
        val shadowAudio = shadowOf(audioManager)
        shadowAudio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)

        val controller = createController()
        TtsPlaybackService.setControllerProvider { controller }
        val serviceCtrl = Robolectric.buildService(TtsPlaybackService::class.java).create()
        val service = serviceCtrl.get()
        try {
            val docId = insertDoc(
                title = "Sách Service",
                chapters = listOf("Chương 1" to listOf("Câu 1", "Câu 2"))
            )
            androidEngine.blockOnText("Câu 1")
            controller.playDocument(docId)
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "Câu 1" }
            shadowOf(Looper.getMainLooper()).idle()

            val wakeLock = ShadowPowerManager.getLatestWakeLock()
            assertNotNull("Expected PARTIAL_WAKE_LOCK created by service", wakeLock)
            assertTrue("Expected WakeLock held while playing", wakeLock!!.isHeld)

            val shadowFocusReq = shadowAudio.lastAudioFocusRequest
            val focusReq = shadowFocusReq.audioFocusRequest
            assertEquals(AudioManager.AUDIOFOCUS_GAIN, focusReq.focusGain)
            assertEquals(AudioAttributes.USAGE_MEDIA, focusReq.audioAttributes.usage)
            assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, focusReq.audioAttributes.contentType)
            val listener = shadowFocusReq.listener

            // Transient loss pauses and retains focus request; regain auto-resumes
            listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
            awaitUntil(controller) { !it.isPlaying }

            androidEngine.blockOnText("Câu 1")
            listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "Câu 1" }

            // Becoming noisy pauses immediately and prevents later focus regain from resuming
            context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            shadowOf(Looper.getMainLooper()).idle()
            awaitUntil(controller) { !it.isPlaying }

            listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(controller.state.value.isPlaying)

            // Permanent focus loss pauses and does NOT auto-resume on subsequent gain
            androidEngine.blockOnText("Câu 1")
            controller.resume()
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "Câu 1" }
            shadowOf(Looper.getMainLooper()).idle()

            listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS)
            awaitUntil(controller) { !it.isPlaying }
            listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
            runCurrent()
            assertFalse(controller.state.value.isPlaying)

            // sessionActivity PendingIntent launches MainActivity directly to PlayerScreen
            val sessionActivity = service.sessions.singleOrNull()?.sessionActivity
            assertNotNull(sessionActivity)
            val savedIntent = shadowOf(sessionActivity!!).savedIntent
            assertTrue(savedIntent.getBooleanExtra(MainActivity.EXTRA_OPEN_PLAYER, false))
            val expectedFlags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            assertEquals(expectedFlags, savedIntent.flags and expectedFlags)

            // onTrimMemory delegates cleanly without crashing
            service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)

            // onDestroy pauses active playback
            androidEngine.blockOnText("Câu 1")
            controller.resume()
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "Câu 1" }
            serviceCtrl.destroy()
            awaitUntil(controller) { !it.isPlaying }
            assertFalse("Expected WakeLock released on service destroy", wakeLock.isHeld)
        } finally {
            TtsPlaybackService.setControllerProvider(null)
            shadowOf(Looper.getMainLooper()).idle()
            controller.release()
        }
    }

    @Test
    fun interruptedPlaybackJob_isJoinedBeforeNextCommandRuns() = runTest {
        val controller = createController()
        try {
            val docId = insertDoc(
                title = "Kiểm tra join",
                chapters = listOf("Chương 1" to listOf("Câu 0", "Câu 1"))
            )
            androidEngine.teardownYields = 3
            androidEngine.blockOnText("Câu 0")
            controller.playDocument(docId)
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "Câu 0" }

            controller.seekToSentence(1)
            awaitUntil(controller) { !it.isPlaying && androidEngine.speakCalls.size == 2 }

            assertEquals(listOf("Câu 0", "Câu 1"), androidEngine.speakCalls.map { it.text })
            assertEquals(0, androidEngine.speakCalls[0].teardownCountAtStart)
            assertEquals(1, androidEngine.speakCalls[1].teardownCountAtStart)
        } finally {
            controller.release()
        }
    }

    @Test
    fun supersededCommand_afterSlowIoSuspension_doesNotStartPlaybackOrClobberNewerState() = runTest {
        val gatedIo = GatedDispatcher(StandardTestDispatcher(testScheduler))
        val controller = createController(ioDispatcher = gatedIo)
        try {
            val doc1 = insertDoc(
                title = "Tài liệu 1",
                chapters = listOf("Chương 1" to listOf("S0", "S1", "S2"))
            )
            val doc2 = insertDoc(
                title = "Tài liệu 2",
                chapters = listOf("Chương 1" to listOf("D2-0"))
            )

            androidEngine.blockOnText("S0")
            controller.playDocument(doc1)
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "S0" }
            controller.pause()
            awaitUntil(controller) { !it.isPlaying }
            androidEngine.speakCalls.clear()

            // Suspend resume() mid-I/O, then supersede with seekToSentence(2) + setSpeed(1.75f)
            gatedIo.gated = true
            controller.resume()
            runCurrent()
            controller.seekToSentence(2)
            controller.setSpeed(1.75f)
            runCurrent()

            androidEngine.blockOnText("S2")
            gatedIo.openAndFlush()
            awaitUntil(controller) {
                it.isPlaying && it.sentenceIndex == 2 && it.speed == 1.75f &&
                    androidEngine.activeBlockedText == "S2"
            }

            assertEquals(listOf("S2"), androidEngine.speakCalls.map { it.text })
            assertEquals(1.75f, androidEngine.speakCalls.single().params.speed, 0.001f)

            // Superseded missing-doc playDocument must not clobber succeeding playDocument(doc2)
            gatedIo.gated = true
            controller.playDocument(9_999L)
            runCurrent()
            controller.playDocument(doc2)
            runCurrent()

            androidEngine.blockOnText("D2-0")
            gatedIo.openAndFlush()
            awaitUntil(controller) {
                it.isPlaying && it.documentId == doc2 && androidEngine.activeBlockedText == "D2-0"
            }

            assertTrue(controller.state.value.isPlaying)
            assertEquals(doc2, controller.state.value.documentId)
            assertNull(controller.state.value.errorMessage)
        } finally {
            gatedIo.openAndFlush()
            controller.release()
        }
    }

    @Test
    fun clearDocumentIfActive_stopsPlaybackClearsSessionAndResetsState() = runTest {
        val controller = createController()
        try {
            val doc1 = insertDoc(
                title = "Tài liệu đang phát",
                chapters = listOf("Chương 1" to listOf("C0", "C1"))
            )
            val doc2 = insertDoc(
                title = "Tài liệu khác",
                chapters = listOf("Chương 1" to listOf("D2"))
            )

            androidEngine.blockOnText("C0")
            controller.playDocument(doc1)
            awaitUntil(controller) { it.isPlaying && it.documentId == doc1 && androidEngine.activeBlockedText == "C0" }

            // Clearing an unrelated document must leave active doc1 untouched
            controller.clearDocumentIfActive(doc2)
            assertEquals(doc1, controller.state.value.documentId)
            assertTrue(controller.state.value.isPlaying)

            // Clearing the active document cancels playback, stops engine, and resets state + session
            controller.clearDocumentIfActive(doc1)
            assertEquals(PlaybackUiState(), controller.state.value)
            assertTrue(androidEngine.stopCalls.get() >= 1)

            // Subsequent resume() must be a no-op because activeSession was cleared
            controller.resume()
            runCurrent()
            assertEquals(PlaybackUiState(), controller.state.value)
        } finally {
            controller.release()
        }
    }

    @Test
    @Suppress("DEPRECATION")
    fun onTrimMemory_neverUnloadsOnnxWhilePlaying_unloadsWhenIdle() = runTest {
        assertEquals(MemoryTrimAction.NONE, resolveTtsMemoryTrimAction(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, isPlaying = false))
        assertEquals(MemoryTrimAction.NONE, resolveTtsMemoryTrimAction(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN, isPlaying = true))
        assertEquals(MemoryTrimAction.CLEAR_PREFETCH_ONLY, resolveTtsMemoryTrimAction(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND, isPlaying = false))
        assertEquals(MemoryTrimAction.CLEAR_PREFETCH_ONLY, resolveTtsMemoryTrimAction(ComponentCallbacks2.TRIM_MEMORY_MODERATE, isPlaying = true))
        assertEquals(MemoryTrimAction.CLEAR_PREFETCH_ONLY, resolveTtsMemoryTrimAction(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, isPlaying = true))
        assertEquals(MemoryTrimAction.CLEAR_PREFETCH_ONLY, resolveTtsMemoryTrimAction(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, isPlaying = true))
        assertEquals(MemoryTrimAction.CLEAR_PREFETCH_ONLY, resolveTtsMemoryTrimAction(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, isPlaying = true))

        assertTrue(shouldUnloadTtsOnTrimMemory(ComponentCallbacks2.TRIM_MEMORY_MODERATE, isPlaying = false))
        assertTrue(shouldUnloadTtsOnTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW, isPlaying = false))
        assertTrue(shouldUnloadTtsOnTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, isPlaying = false))
        assertTrue(shouldUnloadTtsOnTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE, isPlaying = false))
        assertFalse(shouldUnloadTtsOnTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL, isPlaying = true))

        var synthLoaded = false
        var synthClosedCount = 0
        val fakeSynth = object : PiperSynthesizer {
            override val packId: String = "vais1000"
            override val sampleRate: Int = 22_050
            override val isLoaded: Boolean get() = synthLoaded
            override fun generate(text: String, sid: Int, speed: Float): FloatArray {
                synthLoaded = true
                return FloatArray(240) { 0.25f }
            }
            override fun close() {
                synthLoaded = false
                synthClosedCount++
            }
        }
        val baseDir = tempFolder.newFolder("trim_piper")
        val packDir = File(baseDir, "vais1000").apply { mkdirs() }
        File(packDir, "model.onnx").writeBytes(byteArrayOf(1, 2, 3))
        File(packDir, "tokens.txt").writeText("a 0\n")
        File(packDir, "espeak-ng-data").mkdirs()
        File(packDir, PiperVoiceCatalog.READY_MARKER).writeText("ok")
        val manager = PiperModelManager(baseDir = baseDir, client = OkHttpClient())
        val piper = PiperVitsTtsEngine(
            modelManager = manager,
            synthesizerFactory = { _, _ ->
                synthLoaded = true
                fakeSynth
            },
            player = object : PcmAudioPlayer {
                override fun play(
                    samples: FloatArray,
                    sampleRate: Int,
                    onStart: () -> Unit,
                    isCancelled: () -> Boolean
                ) {
                    onStart()
                }
                override fun stop() {}
                override fun release() {}
            },
            scope = this,
            idleTimeoutMs = 60_000L
        )
        val controller = PlaybackController(
            db = db,
            settingsRepo = settingsRepo,
            androidEngine = androidEngine,
            piperEngine = piper,
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        TtsPlaybackService.setControllerProvider { controller }
        val serviceCtrl = Robolectric.buildService(TtsPlaybackService::class.java).create()
        val service = serviceCtrl.get()
        try {
            piper.speak("Xin chào kiểm tra bộ nhớ.", SpeakParams("vais1000:0", 1.0f)) {}
            assertTrue(synthLoaded)

            // UI_HIDDEN (screen-off) must NOT unload ONNX sessions
            service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
            assertTrue(synthLoaded)
            assertEquals(0, synthClosedCount)

            // While not playing, genuine memory pressure DOES unload ONNX sessions
            service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            assertFalse(synthLoaded)
            assertEquals(1, synthClosedCount)

            // While actively playing, RUNNING_CRITICAL must NOT unload ONNX sessions
            val docId = insertDoc("Sách trim", listOf("Chương 1" to listOf("Đang đọc")))
            androidEngine.blockOnText("Đang đọc")
            controller.playDocument(docId)
            awaitUntil(controller) { it.isPlaying && androidEngine.activeBlockedText == "Đang đọc" }

            piper.prefetch(listOf("Câu dự bị khi đang phát dài hơn hai mươi ký tự."), SpeakParams("vais1000:0", 1.0f))
            runCurrent()
            service.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            assertEquals(1, synthClosedCount)
        } finally {
            serviceCtrl.destroy()
            TtsPlaybackService.setControllerProvider(null)
            shadowOf(Looper.getMainLooper()).idle()
            controller.release()
        }
    }

    @Test
    fun playback_passesLeadingGapAcrossSentencesAndParagraphs() = runTest {
        val controller = createController()
        try {
            val docId = db.documentDao().insertDocument(
                DocumentEntity(
                    title = "Kiểm tra nhịp",
                    sourceType = SourceType.TXT,
                    sourceRef = null,
                    createdAt = 1000L,
                    lastOpenedAt = 1000L,
                    totalSentences = 3
                )
            )
            db.documentDao().insertChapters(
                listOf(ChapterEntity(documentId = docId, chapterIndex = 0, title = "Chương 1", sentenceCount = 3))
            )
            db.documentDao().insertSentences(
                listOf(
                    SentenceEntity(documentId = docId, chapterIndex = 0, sentenceIndex = 0, paragraphIndex = 0, text = "Đoạn 1 câu 1."),
                    SentenceEntity(documentId = docId, chapterIndex = 0, sentenceIndex = 1, paragraphIndex = 0, text = "Đoạn 1 câu 2."),
                    SentenceEntity(documentId = docId, chapterIndex = 0, sentenceIndex = 2, paragraphIndex = 1, text = "Đoạn 2 câu 1.")
                )
            )

            controller.playDocument(docId)
            awaitUntil(controller) { !it.isPlaying && androidEngine.speakCalls.size == 3 }

            assertEquals(null, androidEngine.speakCalls[0].params.leadingGap)
            assertEquals(GapType.SENTENCE, androidEngine.speakCalls[1].params.leadingGap)
            assertEquals(GapType.PARA, androidEngine.speakCalls[2].params.leadingGap)
        } finally {
            controller.release()
        }
    }

    @Test
    fun restoreLastSessionIfIdle_hydratesPausedState_andListeningTimeEstimatorFormatsCleanly() = runTest {
        val docId = insertDoc(
            title = "Sách mở lại",
            chapters = listOf(
                "Chương 1" to listOf("Câu một dài.", "Câu hai dài."),
                "Chương 2" to listOf("Câu ba dài.", "Câu bốn dài.")
            )
        )
        db.documentDao().updateProgressWithGlobal(docId, chapterIndex = 1, sentenceIndex = 0, globalSentenceIndex = 2, lastOpenedAt = 9999L)

        val controller = createController()
        try {
            controller.restoreLastSessionIfIdle()
            awaitUntil(controller) { it.documentId == docId }

            val state = controller.state.value
            assertFalse(state.isPlaying)
            assertEquals("Sách mở lại", state.documentTitle)
            assertEquals(1, state.chapterIndex)
            assertEquals(0, state.sentenceIndex)
            assertEquals(2, state.globalSentenceIndex)
            assertEquals(4, state.totalSentencesInDocument)
            assertTrue(androidEngine.speakCalls.isEmpty())

            val rem1x = ListeningTimeEstimator.estimateRemainingSeconds(
                totalChars = 1800,
                totalSentences = 10,
                currentGlobalSentenceIndex = 5,
                isCompleted = false,
                speed = 1.0f
            )
            assertEquals(60L, rem1x)
            assertEquals("~1 phút", ListeningTimeEstimator.formatRemainingTime(rem1x))
            assertEquals("Đã nghe xong", ListeningTimeEstimator.formatRemainingTime(0L, isCompleted = true))
        } finally {
            controller.release()
        }
    }

    @Test
    fun piperEngine_playsWhenReadyAndFallsBackToAndroidWhenNotDownloaded() = runTest {
        val controller = createController()
        try {
            settingsRepo.setDefaultEngine(EngineId.PIPER_VITS)
            settingsRepo.setDefaultPiperVoice("vivos:2")
            val docId = insertDoc(
                title = "Sách Piper",
                chapters = listOf("Chương 1" to listOf("Xin chào Piper."))
            )

            controller.playDocument(docId)
            awaitUntil(controller) { !it.isPlaying && piperEngine.speakCalls.size == 1 }
            assertEquals(EngineId.PIPER_VITS, controller.state.value.activeEngine)
            assertEquals("vivos:2", piperEngine.speakCalls.single().params.voiceId)

            piperEngine.ready.set(false)
            controller.playDocument(docId)
            awaitUntil(controller) { !it.isPlaying && androidEngine.speakCalls.size == 1 }
            assertEquals(EngineId.ANDROID_TTS, controller.state.value.activeEngine)
            assertEquals(PlaybackController.PIPER_NOT_READY_WARNING, controller.state.value.errorMessage)
        } finally {
            controller.release()
        }
    }

    private fun TestScope.createController(
        ioDispatcher: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
    ): PlaybackController = PlaybackController(
        db = db,
        settingsRepo = settingsRepo,
        androidEngine = androidEngine,
        piperEngine = piperEngine,
        scope = this,
        ioDispatcher = ioDispatcher,
        clockMs = { fakeClock.incrementAndGet() },
        elapsedClockMs = { testScheduler.currentTime }
    )

    private suspend fun TestScope.awaitUntil(
        controller: PlaybackController,
        predicate: (PlaybackUiState) -> Boolean
    ) {
        val deadlineMs = System.currentTimeMillis() + 5_000L
        while (!predicate(controller.state.value)) {
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate(controller.state.value)) return
            if (System.currentTimeMillis() >= deadlineMs) {
                throw AssertionError("Timed out waiting for playback state; last=${controller.state.value}")
            }
            withContext(Dispatchers.Default) {
                delay(10)
            }
        }
    }

    private suspend fun insertDoc(
        title: String,
        chapters: List<Pair<String, List<String>>>,
        isCompleted: Boolean = false,
        preferredEngineId: EngineId? = null,
        preferredVoiceId: String? = null
    ): Long {
        val total = chapters.sumOf { it.second.size }
        val docId = db.documentDao().insertDocument(
            DocumentEntity(
                title = title,
                sourceType = SourceType.TXT,
                sourceRef = null,
                createdAt = 1000L,
                lastOpenedAt = 1000L,
                totalSentences = total,
                isCompleted = isCompleted,
                preferredEngineId = preferredEngineId,
                preferredVoiceId = preferredVoiceId
            )
        )
        val chapterEntities = chapters.mapIndexed { cIdx, (cTitle, sentences) ->
            ChapterEntity(
                documentId = docId,
                chapterIndex = cIdx,
                title = cTitle,
                sentenceCount = sentences.size
            )
        }
        val sentenceEntities = chapters.flatMapIndexed { cIdx, (_, sentences) ->
            sentences.mapIndexed { sIdx, text ->
                SentenceEntity(
                    documentId = docId,
                    chapterIndex = cIdx,
                    sentenceIndex = sIdx,
                    paragraphIndex = 0,
                    text = text
                )
            }
        }
        db.documentDao().insertChapters(chapterEntities)
        db.documentDao().insertSentences(sentenceEntities)
        return docId
    }

    private data class SpeakCall(
        val text: String,
        val params: SpeakParams,
        val teardownCountAtStart: Int = 0
    )
    private data class PrefetchCall(val nextTexts: List<String>, val params: SpeakParams)

    private class GatedDispatcher(private val delegate: CoroutineDispatcher) : CoroutineDispatcher() {
        @Volatile
        var gated: Boolean = false
        private val pending = ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (gated) {
                pending.add(context to block)
            } else {
                delegate.dispatch(context, block)
            }
        }

        fun openAndFlush() {
            gated = false
            while (true) {
                val next = pending.poll() ?: break
                delegate.dispatch(next.first, next.second)
            }
        }
    }

    private class FakeTtsEngine(
        override val engineId: EngineId,
        initialReady: Boolean
    ) : TtsEngine {
        val ready = AtomicBoolean(initialReady)
        val speakCalls = CopyOnWriteArrayList<SpeakCall>()
        val prefetchCalls = CopyOnWriteArrayList<PrefetchCall>()
        val stopCalls = AtomicInteger(0)
        val teardownCount = AtomicInteger(0)

        @Volatile
        var teardownYields: Int = 0

        @Volatile
        var activeBlockedText: String? = null

        private val armedGates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

        @Volatile
        private var activeGate: CompletableDeferred<Unit>? = null

        fun blockOnText(text: String) {
            armedGates[text] = CompletableDeferred()
        }

        fun unblockAll() {
            armedGates.values.forEach { it.complete(Unit) }
            armedGates.clear()
            activeGate?.complete(Unit)
            activeGate = null
            activeBlockedText = null
        }

        override fun isReady(): Boolean = ready.get()

        override suspend fun listVoices(): List<VoiceInfo> = emptyList()

        override suspend fun speak(text: String, params: SpeakParams, onAudioStart: () -> Unit) {
            speakCalls.add(SpeakCall(text, params, teardownCount.get()))
            onAudioStart()
            val gate = armedGates.remove(text)
            if (gate != null) {
                activeGate = gate
                activeBlockedText = text
                try {
                    gate.await()
                } finally {
                    if (activeGate === gate) activeGate = null
                    if (activeBlockedText == text) activeBlockedText = null
                    if (teardownYields > 0) {
                        withContext(NonCancellable) {
                            repeat(teardownYields) { yield() }
                            teardownCount.incrementAndGet()
                        }
                    }
                }
            }
        }

        override fun prefetch(nextTexts: List<String>, params: SpeakParams) {
            prefetchCalls.add(PrefetchCall(nextTexts, params))
        }

        override fun stop() {
            stopCalls.incrementAndGet()
            activeGate?.cancel(CancellationException("Stopped"))
            activeGate = null
            activeBlockedText = null
        }

        override fun release() {
            stop()
        }
    }
}
