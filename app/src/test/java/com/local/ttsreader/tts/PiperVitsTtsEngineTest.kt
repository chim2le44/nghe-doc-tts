package com.local.ttsreader.tts

import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.prefs.PauseDurations
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PiperVitsTtsEngineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun piperEngine_synthesizesPrefetchesSwitchesPacksAndIdleUnloads() = runBlocking {
        val baseDir = tempFolder.newFolder("piper_vi")
        createFakePackFiles(File(baseDir, "vais1000"))
        createFakePackFiles(File(baseDir, "vivos"))

        val manager = PiperModelManager(baseDir = baseDir, client = OkHttpClient())
        val createdSynths = CopyOnWriteArrayList<FakePiperSynthesizer>()
        val player = RecordingPlayer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = PiperVitsTtsEngine(
            modelManager = manager,
            synthesizerFactory = { pack, _ ->
                FakePiperSynthesizer(pack.id, pack.sampleRate).also { createdSynths.add(it) }
            },
            player = player,
            scope = scope,
            idleTimeoutMs = 120L
        )

        try {
            assertTrue(engine.isReady())
            val voices = engine.listVoices()
            assertTrue(voices.any { it.id == "vais1000:0" && it.engine == EngineId.PIPER_VITS })
            assertTrue(voices.any { it.id == "vivos:3" && it.engine == EngineId.PIPER_VITS })
            assertFalse(voices.any { it.id.startsWith("25hours:") })

            engine.prefetch(listOf("Câu hai."), SpeakParams("vais1000:0", 1.0f))
            withTimeout(2_000L) {
                while (createdSynths.sumOf { it.generateCalls.get() } < 1) {
                    delay(10)
                }
            }

            engine.speak("Câu một.", SpeakParams("vais1000:0", 1.0f)) {}
            assertEquals(true, player.keepAliveEvents.firstOrNull())
            assertEquals(false, player.keepAliveEvents.lastOrNull())

            val callsBeforeHit = createdSynths.sumOf { it.generateCalls.get() }
            engine.speak("Câu hai.", SpeakParams("vais1000:0", 1.0f)) {}
            assertEquals(callsBeforeHit, createdSynths.sumOf { it.generateCalls.get() })

            engine.speak("Chuyển sang VIVOS.", SpeakParams("vivos:2", 1.25f)) {}
            assertEquals(2, createdSynths.size)
            assertEquals("vivos", createdSynths[1].packId)
            assertEquals(2, createdSynths[1].lastSid)
            assertTrue(createdSynths[0].closed.get())

            withTimeout(2_000L) {
                while (!createdSynths[1].closed.get()) {
                    delay(15)
                }
            }
            assertTrue(createdSynths[1].closed.get())
        } finally {
            engine.release()
        }
    }

    @Test
    fun piperEngine_stopCancelsActivePlaybackCleanly() = runBlocking {
        val baseDir = tempFolder.newFolder("piper_stop")
        createFakePackFiles(File(baseDir, "vais1000"))
        val manager = PiperModelManager(baseDir = baseDir, client = OkHttpClient())
        val player = RecordingPlayer(playDelayMs = 2_000L)
        val engine = PiperVitsTtsEngine(
            modelManager = manager,
            synthesizerFactory = { pack, _ -> FakePiperSynthesizer(pack.id, pack.sampleRate) },
            player = player,
            idleTimeoutMs = 0L
        )
        try {
            val job = launch {
                engine.speak("Đoạn văn dài để hủy.", SpeakParams("vais1000:0", 1.0f)) {}
            }
            withTimeout(2_000L) {
                while (player.playCount.get() == 0) {
                    delay(10)
                }
            }
            engine.stop()
            job.cancel()
            job.join()
            assertTrue(player.stopCount.get() >= 1)
        } finally {
            engine.release()
        }
    }

    @Test
    fun splitPiperClauses_splitsLongSentencePreservesNumbersAndMergesShortFragments() {
        val clauses = PiperVitsTtsEngine.splitPiperClauses(
            "Lúc 9:30 sáng, giá tăng 3,5 lần; ồ, tuy vậy mọi người vẫn bình tĩnh bước ra khỏi giáo đường."
        )
        assertEquals(3, clauses.size)
        assertEquals("Lúc 9:30 sáng,", clauses[0].text)
        assertEquals(GapType.MINOR, clauses[0].gapAfter)
        assertEquals("giá tăng 3,5 lần; ồ,", clauses[1].text)
        assertEquals(GapType.MINOR, clauses[1].gapAfter)
        assertEquals("tuy vậy mọi người vẫn bình tĩnh bước ra khỏi giáo đường.", clauses[2].text)
        assertEquals(null, clauses[2].gapAfter)
    }

    @Test
    fun splitPiperClauses_splitsMultiSentenceDialogueWithSentenceGaps() {
        val clauses = PiperVitsTtsEngine.splitPiperClauses(
            "\"Tôi đã nói rồi. Anh đừng đi nữa! Nguy hiểm lắm.\""
        )
        assertEquals(3, clauses.size)
        assertEquals("\"Tôi đã nói rồi.", clauses[0].text)
        assertEquals(GapType.SENTENCE, clauses[0].gapAfter)
        assertEquals("Anh đừng đi nữa!", clauses[1].text)
        assertEquals(GapType.SENTENCE, clauses[1].gapAfter)
        assertEquals("Nguy hiểm lắm.\"", clauses[2].text)
        assertEquals(null, clauses[2].gapAfter)
    }

    @Test
    fun piperEngine_normalizesVietnameseBeforeSynthesizerGenerate() = runBlocking {
        val baseDir = tempFolder.newFolder("piper_norm")
        createFakePackFiles(File(baseDir, "vais1000"))
        val manager = PiperModelManager(baseDir = baseDir, client = OkHttpClient())
        val synth = FakePiperSynthesizer("vais1000", 20_000)
        val player = RecordingPlayer()
        val engine = PiperVitsTtsEngine(
            modelManager = manager,
            synthesizerFactory = { _, _ -> synth },
            player = player,
            idleTimeoutMs = 0L
        )
        try {
            engine.speak("Chương IV lúc 8h30.", SpeakParams("vais1000:0", 1.0f)) {}
            assertEquals("Chương bốn lúc tám giờ ba mươi.", synth.lastText)
        } finally {
            engine.release()
        }
    }

    @Test
    fun piperEngine_stitchesMultiClauseSentenceWithMinorPausePadding() = runBlocking {
        val baseDir = tempFolder.newFolder("piper_clauses")
        createFakePackFiles(File(baseDir, "vais1000"))
        val manager = PiperModelManager(baseDir = baseDir, client = OkHttpClient())
        val synth = FakePiperSynthesizer("vais1000", 20_000)
        val player = RecordingPlayer()
        val engine = PiperVitsTtsEngine(
            modelManager = manager,
            synthesizerFactory = { _, _ -> synth },
            player = player,
            idleTimeoutMs = 0L
        )
        try {
            engine.speak(
                "Klein chờ một lúc ở sảnh, rồi chậm rãi bước ra khỏi giáo đường.",
                SpeakParams("vais1000:0", 1.0f)
            ) {}
            assertEquals(2, synth.generateCalls.get())
            assertEquals(1, player.playedBuffers.size)
            val chunkLen = 20_000 / 4
            val expectedMinLen = chunkLen * 2 + (GapType.MINOR.silenceSeconds * 20_000).toInt()
            assertTrue(
                "Expected padded PCM >= $expectedMinLen, actual=${player.playedBuffers[0].size}",
                player.playedBuffers[0].size >= expectedMinLen
            )

            engine.speak(
                "Klein chờ một lúc ở sảnh, rồi chậm rãi bước ra khỏi giáo đường.",
                SpeakParams("vais1000:0", 1.0f, pauseDurations = PauseDurations(minorMs = 0))
            ) {}
            assertEquals(chunkLen * 2, player.playedBuffers[1].size)
        } finally {
            engine.release()
        }
    }

    @Test
    fun audioPost_trimsEdgeSilenceAndScalesPauseWithSpeed() {
        val sr = 20_000
        val raw = FloatArray(sr)
        for (i in (sr / 4) until (3 * sr / 4)) {
            raw[i] = 0.4f
        }
        val trimmed = AudioPost.trimAndFadeWithEdges(raw, sr)
        assertTrue(trimmed.samples.size < raw.size)
        assertTrue(trimmed.leadSilence <= (AudioPost.EDGE_KEEP_S * sr).toInt() + 200)

        val pad1x = AudioPost.pausePadSamplesFromEdges(0, 0, sr, GapType.SENTENCE, speed = 1.0f)
        val pad2x = AudioPost.pausePadSamplesFromEdges(0, 0, sr, GapType.SENTENCE, speed = 2.0f)
        assertEquals(10_000, pad1x)
        assertTrue(pad2x in 6_900..7_200)
    }

    private fun createFakePackFiles(dir: File) {
        dir.mkdirs()
        File(dir, "model.onnx").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(dir, "tokens.txt").writeText("a 0\n")
        File(dir, "espeak-ng-data").mkdirs()
        File(dir, PiperVoiceCatalog.READY_MARKER).writeText("ok")
    }

    private class FakePiperSynthesizer(
        override val packId: String,
        override val sampleRate: Int
    ) : PiperSynthesizer {
        val generateCalls = AtomicInteger(0)
        val closed = AtomicBoolean(false)
        @Volatile
        var lastSid: Int = -1
        @Volatile
        var lastText: String = ""
        override val isLoaded: Boolean
            get() = !closed.get()

        override fun generate(text: String, sid: Int, speed: Float): FloatArray {
            generateCalls.incrementAndGet()
            lastSid = sid
            lastText = text
            return FloatArray(sampleRate / 4) { 0.25f }
        }

        override fun close() {
            closed.set(true)
        }
    }

    private class RecordingPlayer(private val playDelayMs: Long = 5L) : PcmAudioPlayer {
        val keepAliveEvents = CopyOnWriteArrayList<Boolean>()
        val playedBuffers = CopyOnWriteArrayList<FloatArray>()
        val playCount = AtomicInteger(0)
        val stopCount = AtomicInteger(0)
        @Volatile
        private var stopped = false

        override fun setKeepAlive(active: Boolean, sampleRate: Int) {
            keepAliveEvents.add(active)
        }

        override fun play(
            samples: FloatArray,
            sampleRate: Int,
            onStart: () -> Unit,
            isCancelled: () -> Boolean
        ) {
            stopped = false
            playCount.incrementAndGet()
            playedBuffers.add(samples)
            onStart()
            val deadline = System.currentTimeMillis() + playDelayMs
            while (!stopped && !isCancelled() && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
        }

        override fun stop() {
            stopped = true
            stopCount.incrementAndGet()
        }

        override fun release() {
            stop()
        }
    }
}
