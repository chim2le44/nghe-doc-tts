package com.local.ttsreader.tts

import android.os.Looper
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.prefs.VieNeuQuality
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VieNeuPipelineTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun npzReader_readsFloat32ArraysFromSyntheticNpzZip() {
        val spk = floatArrayOf(0.25f, -1.5f, 3.75f, 0.0f)
        val style = floatArrayOf(1.1f, 2.2f, -3.3f, 4.4f, 5.5f, -6.6f)

        val npzFile = tempFolder.newFile("constants.npz")
        ZipOutputStream(npzFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("null_spk.npy"))
            zos.write(buildNpy(versionMajor = 1, shape = "(4,)", values = spk))
            zos.closeEntry()

            zos.putNextEntry(ZipEntry("null_style.npy"))
            zos.write(buildNpy(versionMajor = 2, shape = "(2, 3)", values = style))
            zos.closeEntry()
        }

        val arrays = NpzReader.read(npzFile)
        assertEquals(setOf("null_spk", "null_style"), arrays.keys)
        assertArrayEquals(spk, arrays.getValue("null_spk"), 1e-6f)
        assertArrayEquals(style, arrays.getValue("null_style"), 1e-6f)
    }

    @Test
    fun vieNeuPresetStore_parsesVoicesJsonAndFlattensStyle() {
        val spk = (0 until 192).map { (it * 0.01f) }
        val styleRows = (0 until 50).map { r -> (0 until 256).map { c -> ((r + c) * 0.001f) } }
        val spkJson = spk.joinToString(",")
        val styleJson = styleRows.joinToString(",") { row -> "[${row.joinToString(",")}]" }

        val jsonFile = tempFolder.newFile("voices_v3_nano.json")
        jsonFile.writeText(
            """
            {
              "meta": {"note": "test"},
              "default_voice": "Ái Hân",
              "presets": {
                "Ái Hân": {
                  "description": "Nữ · Nam · Phong cách tin tức",
                  "gender": "female",
                  "ref_seconds": 5.0,
                  "speaker_emb": [$spkJson],
                  "style": [$styleJson]
                }
              }
            }
            """.trimIndent(),
            Charsets.UTF_8
        )

        val store = VieNeuPresetStore.load(jsonFile)
        assertEquals("Ái Hân", store.defaultVoice)
        val preset = store.resolve("Ái Hân")
        assertEquals(192, preset.speakerEmb.size)
        assertEquals(50 * 256, preset.style.size)
        assertEquals(0.5f, preset.speakerEmb[50], 1e-5f)
        assertEquals((49 + 255) * 0.001f, preset.style[49 * 256 + 255], 1e-5f)
        assertEquals(1, store.listVoices().size)
        assertEquals(EngineId.VIENEU_NANO, store.listVoices().first().engine)
    }

    @Test
    fun vieNeuChunker_splits600CharUnpunctuatedTextUnder140Chars_keepingEnTagsIntact_andMergingShortFragments() {
        val longUnpunctuated = buildString {
            append("Hôm nay chúng ta sẽ cùng tìm hiểu sâu hơn về kiến trúc hệ thống ")
            append("<en>machine learning model</en> đang được triển khai rộng rãi trên điện thoại di động ")
            append("để xử lý ngôn ngữ tự nhiên tiếng Việt một cách nhanh chóng và chính xác ")
            append("kết hợp với công nghệ <en>artificial intelligence</en> hiện đại giúp tiết kiệm pin ")
            append("đồng thời bảo vệ quyền riêng tư hoàn toàn ngoại tuyến mà không cần gửi dữ liệu lên máy chủ ")
            append("nhờ tối ưu hóa bộ nhớ đệm và tính toán song song hiệu quả trên bộ xử lý <en>arm64</en> thế hệ mới ")
            append("giúp giảm thiểu độ trễ tổng thể xuống mức thấp nhất có thể ngay cả trên những thiết bị tầm trung ")
            append("mang lại trải nghiệm đọc sách mượt mà liên tục suốt nhiều giờ liền")
        }
        assertTrue("Expected > 600 chars, got ${longUnpunctuated.length}", longUnpunctuated.length > 600)

        val chunks = VieNeuChunker.chunk(longUnpunctuated)
        assertTrue("Expected multiple chunks", chunks.size >= 5)
        for (chunk in chunks) {
            assertTrue("Chunk exceeds 140 chars (${chunk.text.length}): ${chunk.text}", chunk.text.length <= 140)
            val openCount = Regex("<en>").findAll(chunk.text).count()
            val closeCount = Regex("</en>").findAll(chunk.text).count()
            assertEquals("Unbalanced <en> tags in chunk: ${chunk.text}", openCount, closeCount)
        }
        val joined = chunks.joinToString(" ") { it.text }
        assertTrue(joined.contains("<en>machine learning model</en>"))
        assertTrue(joined.contains("<en>artificial intelligence</en>"))
        assertTrue(joined.contains("<en>arm64</en>"))

        // Short fragment (< 20 chars) must merge with adjacent chunk
        val withShort = "Xin chào.\nĐây là một đoạn văn bản tiếng Việt đủ dài để vượt ngưỡng hai mươi ký tự."
        val mergedChunks = VieNeuChunker.chunk(withShort)
        assertEquals(1, mergedChunks.size)
        assertTrue(mergedChunks[0].text.startsWith("Xin chào."))

        // Paragraph break & quote awareness
        val multiPara = "Anh hỏi: \"Đi đâu? Mấy giờ về?\" rất khẽ.\n\nĐoạn thứ hai dài hơn hai mươi ký tự rõ ràng."
        val paraChunks = VieNeuChunker.chunk(multiPara)
        assertEquals(2, paraChunks.size)
        assertEquals(GapType.PARA, paraChunks[0].gapAfter)
        assertEquals(null, paraChunks[1].gapAfter)

        // Surrogate / non-BMP stripping
        assertEquals("Xin  chào", VieNeuChunker.stripNonBmp("Xin 😀 chào"))
    }

    @Test
    fun vieNeuChunker_emptyInput_returnsEmpty() {
        assertEquals(emptyList<ChunkSpec>(), VieNeuChunker.chunk(""))
        assertEquals(emptyList<ChunkSpec>(), VieNeuChunker.chunk("   \n\t\r\n  "))
        assertEquals(emptyList<ChunkSpec>(), VieNeuChunker.chunk("😀🎉"))
    }

    @Test
    fun audioPost_trimAndFade_andCalibratedGapSilence_matchSpecThresholds() {
        val sr = 24_000
        val leadSilence = FloatArray(4_800) { 0f } // 200 ms
        val speech = FloatArray(2_400) { i -> (0.5f * sin(2.0 * Math.PI * 440.0 * i / sr)).toFloat() } // 100 ms
        val tailSilence = FloatArray(7_200) { 0f } // 300 ms
        val input = leadSilence + speech + tailSilence

        val trimmed = VieNeuAudioPost.trimAndFade(input, sr)
        // Expected: ~40ms (960) lead + 100ms (2400) speech + ~40ms (960) tail = 4320 samples (+/- 1 hop = 240)
        assertTrue("Expected trimmed length near 4320, got ${trimmed.size}", trimmed.size in 4_080..4_800)
        assertEquals(0f, abs(trimmed.first()), 1e-5f)
        assertEquals(0f, abs(trimmed.last()), 1e-5f)
        assertTrue(trimmed.maxOf { abs(it) } > 0.45f)

        // Gap calibration: 100 ms trailing in prev + 100 ms leading in next = 200 ms (4800 samples)
        val prev = speech + FloatArray(2_400) { 0f }
        val next = FloatArray(2_400) { 0f } + speech
        assertEquals(12_000, VieNeuAudioPost.pausePadSamples(prev, next, sr, GapType.PARA))
        assertEquals(7_200, VieNeuAudioPost.pausePadSamples(prev, next, sr, GapType.SENTENCE))
        assertEquals(2_400, VieNeuAudioPost.pausePadSamples(prev, next, sr, GapType.MINOR))

        // Already enough silence -> 0 padding
        val longSilence = speech + FloatArray(12_000) { 0f }
        assertEquals(0, VieNeuAudioPost.pausePadSamples(longSilence, next, sr, GapType.MINOR))

        // trimAndFadeWithEdges + pausePadSamplesFromEdges matches exact calibrated pad
        val postPrev = VieNeuAudioPost.trimAndFadeWithEdges(prev, sr)
        val postNext = VieNeuAudioPost.trimAndFadeWithEdges(next, sr)
        val directPad = VieNeuAudioPost.pausePadSamples(postPrev.samples, postNext.samples, sr, GapType.SENTENCE, speed = 1.0f)
        val cachedPad = VieNeuAudioPost.pausePadSamplesFromEdges(postPrev.tailSilence, postNext.leadSilence, sr, GapType.SENTENCE, speed = 1.0f)
        assertEquals(directPad, cachedPad)
    }

    @Test
    fun vieNeuEngine_prefetchesNextChunks_invalidatesCacheOnSpeedOrVoiceChange_andCancelsImmediately() = runBlocking {
        val modelDir = tempFolder.newFolder("vieneu_model")
        val synth = FakeChunkSynthesizer()
        val player = FakePcmAudioPlayer()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = VieNeuNanoTtsEngine(
            modelDir = modelDir,
            synthesizerFactory = { synth },
            player = player,
            scope = testScope,
            idleTimeoutMs = 150L
        )

        // isReady checks all 8 artifacts + min sizes
        assertFalse(engine.isReady())
        for (artifact in ModelDownloadManager.DEFAULT_VIENEU_ARTIFACTS) {
            File(modelDir, artifact.filename).writeBytes(ByteArray(16)) // too small
        }
        assertFalse(engine.isReady())

        // Empty/whitespace input must not touch synthesizer or player
        val emptyStarted = AtomicBoolean(false)
        engine.speak("   \n  ", SpeakParams("Ái Hân", 1.0f)) { emptyStarted.set(true) }
        assertFalse(emptyStarted.get())
        assertEquals(0, synth.synthesizeCalls.get())
        assertEquals(0, player.played.size)

        val params1 = SpeakParams(voiceId = "Ái Hân", speed = 1.0f, vieNeuQuality = VieNeuQuality.FAST_8)
        val text1 = "Câu dự bị một dài hơn hai mươi ký tự."
        val text2 = "Câu dự bị hai dài hơn hai mươi ký tự."
        val text3 = "Câu dự bị ba dài hơn hai mươi ký tự."
        val text4 = "Câu dự bị bốn dài hơn hai mươi ký tự."

        // Prefetch caps at 3 upcoming texts
        engine.prefetch(listOf(text1, text2, text3, text4), params1)
        withTimeout(3_000) {
            while (synth.synthesizeCalls.get() < 3) {
                delay(10)
            }
        }
        delay(50)
        assertEquals(3, synth.synthesizeCalls.get())

        // Speaking text1 hits prefetch cache (no new synth call)
        val started = AtomicBoolean(false)
        engine.speak(text1, params1) { started.set(true) }
        assertTrue(started.get())
        assertEquals(3, synth.synthesizeCalls.get())
        assertEquals(1, player.played.size)

        // Speed change invalidates cache -> text2 must be re-synthesized
        val paramsFast = params1.copy(speed = 1.5f)
        engine.speak(text2, paramsFast) {}
        assertEquals(4, synth.synthesizeCalls.get())

        // Voice change also invalidates prefetch cache
        engine.prefetch(listOf(text3), paramsFast)
        withTimeout(3_000) {
            while (synth.synthesizeCalls.get() < 5) {
                delay(10)
            }
        }
        engine.speak(text3, paramsFast.copy(voiceId = "Minh Quân")) {}
        assertEquals(6, synth.synthesizeCalls.get())

        // Rapid cancellation during blocking playback calls player.stop() immediately
        player.blockNextPlay()
        val playStarted = CountDownLatch(1)
        val speakJob = launch(Dispatchers.Default) {
            engine.speak("Câu đang phát để kiểm tra hủy tức thì.", paramsFast) {
                playStarted.countDown()
            }
        }
        assertTrue(playStarted.await(3, TimeUnit.SECONDS))
        val cancelStartMs = System.currentTimeMillis()
        speakJob.cancelAndJoin()
        val cancelElapsedMs = System.currentTimeMillis() - cancelStartMs
        assertTrue("Expected immediate cancellation (< 1000ms), took ${cancelElapsedMs}ms", cancelElapsedMs < 1_000L)
        assertTrue(player.stopCalls.get() >= 1)

        // onTrimMemory immediately closes synthesizer
        assertTrue(synth.isLoaded)
        engine.onTrimMemory()
        assertFalse(synth.isLoaded)
        assertTrue(synth.closeCalls.get() >= 1)

        // Idle timeout automatically unloads newly loaded synthesizer
        engine.speak("Câu kích hoạt lại mô hình sau trim.", paramsFast) {}
        assertTrue(synth.isLoaded)
        withTimeout(3_000) {
            while (synth.isLoaded) {
                delay(20)
            }
        }
        assertFalse(synth.isLoaded)

        engine.release()
    }

    @Test
    fun vieNeuChunker_keepsQuotedAndParenthesizedEnTagsIntact_withoutStraySpaces() {
        val text = buildString {
            append("Hệ thống xử lý ngôn ngữ tự nhiên hiện đại ngày nay kết hợp nhiều kỹ thuật tiên tiến ")
            append("(<en>machine learning model</en>) cùng với kiến trúc xử lý song song \"<en>artificial intelligence</en>\" ")
            append("chạy hoàn toàn ngoại tuyến trên vi xử lý <en>arm64</en>, giúp bảo mật dữ liệu người dùng tuyệt đối ")
            append("và tiết kiệm năng lượng tối đa trong suốt quá trình đọc văn bản dài liên tục")
        }

        val chunks = VieNeuChunker.chunk(text)
        assertTrue("Expected multiple chunks", chunks.size >= 3)
        for (chunk in chunks) {
            assertTrue("Chunk exceeds 140 chars (${chunk.text.length}): ${chunk.text}", chunk.text.length <= 140)
            val opens = Regex("<en>", RegexOption.IGNORE_CASE).findAll(chunk.text).count()
            val closes = Regex("</en>", RegexOption.IGNORE_CASE).findAll(chunk.text).count()
            assertEquals("Split <en> tag in chunk: ${chunk.text}", opens, closes)
        }
        val joined = chunks.joinToString(" ") { it.text }
        assertTrue("Missing parenthesized <en> tag in: $joined", joined.contains("(<en>machine learning model</en>)"))
        assertTrue("Missing quoted <en> tag in: $joined", joined.contains("\"<en>artificial intelligence</en>\""))
        assertTrue("Missing comma-attached <en> tag in: $joined", joined.contains("<en>arm64</en>,"))
    }

    @Test
    fun vieNeuEngine_prefetchAlone_schedulesIdleUnloadAfterTimeout() = runBlocking {
        val modelDir = tempFolder.newFolder("vieneu_prefetch_idle")
        val synth = FakeChunkSynthesizer()
        val player = FakePcmAudioPlayer()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = VieNeuNanoTtsEngine(
            modelDir = modelDir,
            synthesizerFactory = { synth },
            player = player,
            scope = testScope,
            idleTimeoutMs = 150L
        )

        engine.prefetch(
            listOf("Câu dự bị dài hơn hai mươi ký tự để kiểm tra tự giải phóng."),
            SpeakParams("Ái Hân", 1.0f)
        )
        withTimeout(3_000) {
            while (synth.synthesizeCalls.get() < 1) {
                delay(10)
            }
        }
        assertTrue(synth.isLoaded)

        withTimeout(3_000) {
            while (synth.isLoaded) {
                delay(20)
            }
        }
        assertFalse(synth.isLoaded)
        assertTrue(synth.closeCalls.get() >= 1)

        engine.release()
    }

    @Test
    fun vieNeuEngine_rapidRestartWithoutAwaitingJoin_serializesAndNeverKillsNewPlayback() = runBlocking {
        val modelDir = tempFolder.newFolder("vieneu_rapid_restart")
        val synth = FakeChunkSynthesizer()
        val player = FakePcmAudioPlayer()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = VieNeuNanoTtsEngine(
            modelDir = modelDir,
            synthesizerFactory = { synth },
            player = player,
            scope = testScope,
            idleTimeoutMs = 5_000L
        )
        val params = SpeakParams("Ái Hân", 1.0f)

        player.blockNextPlay()
        val firstStarted = CountDownLatch(1)
        val job1 = launch(Dispatchers.Default) {
            engine.speak("Câu thứ nhất đang phát và sẽ bị hủy đột ngột.", params) {
                firstStarted.countDown()
            }
        }
        assertTrue(firstStarted.await(3, TimeUnit.SECONDS))

        // Cancel outgoing speak WITHOUT awaiting join(), then immediately start new speak()
        job1.cancel()
        val secondStarted = AtomicBoolean(false)
        val job2 = launch(Dispatchers.Default) {
            engine.speak("Câu thứ hai phải phát trọn vẹn không bị ngắt.", params) {
                secondStarted.set(true)
            }
        }

        withTimeout(3_000) {
            job2.join()
        }
        job1.join()

        assertTrue(secondStarted.get())
        assertEquals(1, player.maxConcurrentPlays.get())
        assertTrue("Second playback was interrupted by stale stop()", player.lastPlayCompletedWithoutStop)

        engine.release()
    }

    @Test
    fun vieNeuChunker_mergeShortChunks_neverExceedsMaxChars() {
        val longChunk = "ab ".repeat(44) + "cd."
        assertEquals(135, longChunk.length)
        val shortFrag = "Ngắn gọn!!"
        assertEquals(10, shortFrag.length)

        val chunks = VieNeuChunker.chunk("$longChunk $shortFrag")
        assertEquals(2, chunks.size)
        assertTrue(
            "Expected all chunks <= 140 chars, got ${chunks.map { it.text.length }}",
            chunks.all { it.text.length <= 140 }
        )
    }

    @Test
    fun vieNeuChunker_paraGapBefore_preservedWhenPuncNormEmptiesInitialPiece() {
        val para1 = "Đoạn thứ nhất có độ dài vượt quá hai mươi ký tự."
        val dropPiece = "DROPME " + "b".repeat(80) + "."
        val keepPiece = "Đoạn thứ hai phần sau có độ dài đủ lớn hơn tám mươi ký tự để tách riêng ra một mảnh khác."
        val input = "$para1\n$dropPiece $keepPiece"

        val chunks = VieNeuChunker.chunk(
            text = input,
            puncNorm = { piece ->
                if (piece.startsWith("DROPME")) "" else VieNeuChunker.defaultPuncNorm(piece)
            }
        )

        assertEquals(2, chunks.size)
        assertEquals(GapType.PARA, chunks[0].gapAfter)
    }

    @Test
    fun vieNeuEngine_emojiOnlyInput_doesNotInstantiateSynthesizer() = runBlocking {
        val modelDir = tempFolder.newFolder("vieneu_emoji_only")
        val factoryCalls = AtomicInteger(0)
        val player = FakePcmAudioPlayer()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = VieNeuNanoTtsEngine(
            modelDir = modelDir,
            synthesizerFactory = {
                factoryCalls.incrementAndGet()
                FakeChunkSynthesizer()
            },
            player = player,
            scope = testScope,
            idleTimeoutMs = 5_000L
        )

        val started = AtomicBoolean(false)
        engine.speak("😀🎉🚀", SpeakParams("Ái Hân", 1.0f)) { started.set(true) }

        assertFalse(started.get())
        assertEquals(0, factoryCalls.get())
        assertTrue(player.played.isEmpty())
        engine.release()
    }

    @Test
    fun vieNeuEngine_speakAndListVoices_offloadOffMainThread() = runBlocking {
        val mainThread = Looper.getMainLooper().thread
        assertEquals(mainThread, Thread.currentThread())

        val modelDir = tempFolder.newFolder("vieneu_offload")
        val voicesJson = File(modelDir, "voices_v3_nano.json")
        voicesJson.writeText(
            """
            {
              "default_voice": "Ái Hân",
              "presets": {
                "Ái Hân": {
                  "description": "Nữ",
                  "speaker_emb": [0.1],
                  "style": [[0.1]]
                }
              }
            }
            """.trimIndent(),
            Charsets.UTF_8
        )

        val workExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "vieneu-work-test") }
        val workDispatcher = workExecutor.asCoroutineDispatcher()
        val synthThreads = CopyOnWriteArrayList<Thread>()
        val playThreads = CopyOnWriteArrayList<Thread>()
        val synth = FakeChunkSynthesizer(onSynthesizeThread = { synthThreads.add(Thread.currentThread()) })
        val player = FakePcmAudioPlayer(onPlayThread = { playThreads.add(Thread.currentThread()) })
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = VieNeuNanoTtsEngine(
            modelDir = modelDir,
            synthesizerFactory = {
                synthThreads.add(Thread.currentThread())
                synth
            },
            player = player,
            scope = testScope,
            idleTimeoutMs = 5_000L,
            workDispatcher = workDispatcher
        )

        try {
            val voices = engine.listVoices()
            assertEquals(1, voices.size)

            engine.speak("Xin chào, kiểm tra chạy nền ngoài luồng chính.", SpeakParams("Ái Hân", 1.0f)) {}

            assertTrue(synthThreads.isNotEmpty())
            assertTrue("Expected synthesis on workDispatcher", synthThreads.all { it.name == "vieneu-work-test" })
            assertTrue("Synthesizer ran on Main thread", synthThreads.none { it === mainThread })
            assertTrue(playThreads.isNotEmpty())
            assertTrue("AudioTrack player ran on Main thread", playThreads.none { it === mainThread })

            // Also verify listVoices() fallback path (when voices JSON is absent) runs off Main
            val noJsonDir = tempFolder.newFolder("vieneu_offload_nojson")
            val listVoiceThreads = CopyOnWriteArrayList<Thread>()
            val noJsonEngine = VieNeuNanoTtsEngine(
                modelDir = noJsonDir,
                synthesizerFactory = {
                    listVoiceThreads.add(Thread.currentThread())
                    FakeChunkSynthesizer(onSynthesizeThread = { listVoiceThreads.add(Thread.currentThread()) })
                },
                player = FakePcmAudioPlayer(),
                scope = testScope,
                idleTimeoutMs = 5_000L,
                workDispatcher = workDispatcher
            )
            assertEquals(2, noJsonEngine.listVoices().size)
            assertTrue(listVoiceThreads.isNotEmpty())
            assertTrue("listVoices ran on Main thread", listVoiceThreads.none { it === mainThread })
            noJsonEngine.release()
        } finally {
            engine.release()
            workExecutor.shutdown()
        }
    }

    @Test
    fun androidAudioTrackPlayer_cancelledBeforePlay_returnsWithoutStarting() {
        val trackPlayer = AndroidAudioTrackPlayer()
        val started = AtomicBoolean(false)
        trackPlayer.play(
            samples = floatArrayOf(0.1f, -0.1f),
            sampleRate = 24_000,
            onStart = { started.set(true) },
            isCancelled = { true }
        )
        assertFalse(started.get())
        trackPlayer.release()
    }

    @Test
    fun vieNeuEngine_prefetchesNextSentenceConcurrentlyWhilePlayingCurrentAudio() = runBlocking {
        val modelDir = tempFolder.newFolder("vieneu_concurrent_prefetch")
        val synth = FakeChunkSynthesizer()
        val player = FakePcmAudioPlayer()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = VieNeuNanoTtsEngine(
            modelDir = modelDir,
            synthesizerFactory = { synth },
            player = player,
            scope = testScope,
            idleTimeoutMs = 5_000L
        )
        try {
            val params = SpeakParams("Ái Hân", 1.0f)
            val s0 = "Câu số không đang phát trên loa."
            val s1 = "Câu số một cần được tổng hợp song song."
            val s2 = "Câu số hai cũng phải xong trước khi câu không dừng."

            player.blockNextPlay()
            val playStarted = CountDownLatch(1)
            engine.prefetch(listOf(s1, s2), params)
            val speakJob = launch(Dispatchers.Default) {
                engine.speak(s0, params) { playStarted.countDown() }
            }
            assertTrue(playStarted.await(3, TimeUnit.SECONDS))

            // While s0 is still blocked inside player.play(), s1 and s2 must finish synthesizing concurrently
            withTimeout(3_000) {
                while (synth.synthesizeCalls.get() < 3) {
                    delay(10)
                }
            }
            player.unblockCurrentPlay()
            speakJob.join()

            val callsAfterS0 = synth.synthesizeCalls.get()
            engine.speak(s1, params.copy(leadingGap = GapType.SENTENCE)) {}
            assertEquals("s1 should be a prefetch hit with 0 extra synth calls", callsAfterS0, synth.synthesizeCalls.get())
        } finally {
            engine.release()
        }
    }

    @Test
    fun vieNeuEngine_pipelinesMultiChunkSentenceConcurrently() = runBlocking {
        val modelDir = tempFolder.newFolder("vieneu_multichunk_pipeline")
        val synth = FakeChunkSynthesizer()
        val player = FakePcmAudioPlayer()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = VieNeuNanoTtsEngine(
            modelDir = modelDir,
            synthesizerFactory = { synth },
            player = player,
            scope = testScope,
            idleTimeoutMs = 5_000L
        )
        try {
            val longSentence = "Đây là câu đầu tiên dài hơn hai mươi ký tự để tách thành chunk một.\n\n" +
                "Đây là đoạn thứ hai cũng đủ dài để tách thành chunk hai riêng biệt."
            player.blockNextPlay()
            val firstChunkStarted = CountDownLatch(1)
            val speakJob = launch(Dispatchers.Default) {
                engine.speak(longSentence, SpeakParams("Ái Hân", 1.0f)) {
                    firstChunkStarted.countDown()
                }
            }
            assertTrue(firstChunkStarted.await(3, TimeUnit.SECONDS))

            // Chunk 2 must synthesize while chunk 1 is still blocked playing!
            withTimeout(3_000) {
                while (synth.synthesizeCalls.get() < 2) {
                    delay(10)
                }
            }
            player.unblockCurrentPlay()
            speakJob.join()
            assertEquals(2, player.played.size)
        } finally {
            engine.release()
        }
    }

    @Test
    fun vieNeuEngine_calibratesInterSentenceAndParagraphGaps_andScalesWithSpeed() = runBlocking {
        val modelDir = tempFolder.newFolder("vieneu_inter_sentence_gap")
        val toneSamples = FloatArray(2_400) { 0.4f } // 100ms speech with 0 edge silence
        val synth = FakeChunkSynthesizer(fixedSamples = toneSamples)
        val player = FakePcmAudioPlayer()
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        val engine = VieNeuNanoTtsEngine(
            modelDir = modelDir,
            synthesizerFactory = { synth },
            player = player,
            scope = testScope,
            idleTimeoutMs = 5_000L
        )
        try {
            val baseParams = SpeakParams("Ái Hân", 1.0f)
            engine.speak("Câu một không có khoảng nghỉ trước.", baseParams.copy(leadingGap = null)) {}
            engine.speak("Câu hai cùng đoạn với câu một.", baseParams.copy(leadingGap = GapType.SENTENCE)) {}
            engine.speak("Câu ba sang đoạn văn mới.", baseParams.copy(leadingGap = GapType.PARA)) {}

            assertEquals(2_400, player.played[0].size)
            // SENTENCE = 0.50s * 24000 = 12000 pad + 2400 speech = 14400
            assertEquals(12_000 + 2_400, player.played[1].size)
            // PARA = 0.70s * 24000 = 16800 pad + 2400 speech = 19200
            assertEquals(16_800 + 2_400, player.played[2].size)

            // At speed = 2.0f, target scales by 1 / sqrt(2.0)
            val fastParams = SpeakParams("Ái Hân", 2.0f)
            engine.speak("Câu nhanh một.", fastParams.copy(leadingGap = null)) {}
            engine.speak("Câu nhanh hai.", fastParams.copy(leadingGap = GapType.SENTENCE)) {}
            val expectedFastPad = (GapType.SENTENCE.silenceSeconds * (1f / kotlin.math.sqrt(2.0f)) * 24_000).toInt()
            assertEquals(expectedFastPad + 2_400, player.played[4].size)

            // clearPrefetchCache preserves loaded synthesizer
            engine.prefetch(listOf("Câu giữ cache dài hơn hai mươi ký tự."), fastParams)
            withTimeout(3_000) {
                while (synth.synthesizeCalls.get() < 6) {
                    delay(10)
                }
            }
            engine.clearPrefetchCache()
            assertTrue(synth.isLoaded)
            assertEquals(0, synth.closeCalls.get())
        } finally {
            engine.release()
        }
    }

    @Test
    fun speak_togglesAudioKeepAliveDuringPrefetchMissAndClearsAfterward() = runBlocking {
        val dir = tempFolder.newFolder("vieneu_keepalive")
        val synth = FakeChunkSynthesizer(fixedSamples = FloatArray(4_800) { 0.3f })
        val player = FakePcmAudioPlayer()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = VieNeuNanoTtsEngine(
            modelDir = dir,
            synthesizerFactory = { synth },
            player = player,
            scope = scope,
            idleTimeoutMs = 0L
        )
        try {
            engine.speak("Xin chào.", SpeakParams("Ái Hân", 1.0f)) {}
            assertEquals(true, player.keepAliveHistory.firstOrNull())
            assertEquals(false, player.keepAliveHistory.lastOrNull())
            assertEquals(1, player.played.size)
        } finally {
            engine.release()
        }
    }

    private fun buildNpy(versionMajor: Int, shape: String, values: FloatArray): ByteArray {
        val dict = "{'descr': '<f4', 'fortran_order': False, 'shape': $shape, }"
        val preambleLen = if (versionMajor == 1) 10 else 12
        val rawHeader = dict.toByteArray(Charsets.US_ASCII)
        val pad = (16 - ((preambleLen + rawHeader.size + 1) % 16)) % 16
        val headerLen = rawHeader.size + pad + 1

        val baos = ByteArrayOutputStream()
        baos.write(byteArrayOf(0x93.toByte(), 'N'.code.toByte(), 'U'.code.toByte(), 'M'.code.toByte(), 'P'.code.toByte(), 'Y'.code.toByte()))
        baos.write(versionMajor)
        baos.write(0)
        if (versionMajor == 1) {
            val buf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN).putShort(headerLen.toShort())
            baos.write(buf.array())
        } else {
            val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(headerLen)
            baos.write(buf.array())
        }
        baos.write(rawHeader)
        repeat(pad) { baos.write(' '.code) }
        baos.write('\n'.code)

        val dataBuf = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { dataBuf.putFloat(it) }
        baos.write(dataBuf.array())
        return baos.toByteArray()
    }

    private class FakeChunkSynthesizer(
        private val onSynthesizeThread: () -> Unit = {},
        private val fixedSamples: FloatArray = FloatArray(2_400) { 0.25f }
    ) : ChunkSynthesizer {
        override var isLoaded: Boolean = true
        val synthesizeCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)

        override fun listPresetVoices(): List<VoiceInfo> {
            onSynthesizeThread()
            return listOf(
                VoiceInfo("Ái Hân", "Ái Hân", "Test voice", EngineId.VIENEU_NANO),
                VoiceInfo("Minh Quân", "Minh Quân", "Test voice 2", EngineId.VIENEU_NANO)
            )
        }

        override fun normalizeAndChunk(text: String): List<ChunkSpec> {
            onSynthesizeThread()
            isLoaded = true
            return VieNeuChunker.chunk(text)
        }

        override fun synthesizeChunk(
            text: String,
            voiceId: String?,
            speed: Float,
            quality: VieNeuQuality,
            isCancelled: () -> Boolean
        ): FloatArray {
            onSynthesizeThread()
            isLoaded = true
            if (isCancelled()) throw CancellationException("cancelled")
            synthesizeCalls.incrementAndGet()
            return fixedSamples.copyOf()
        }

        override fun close() {
            isLoaded = false
            closeCalls.incrementAndGet()
        }
    }

    private class FakePcmAudioPlayer(
        private val onPlayThread: () -> Unit = {}
    ) : PcmAudioPlayer {
        val played = CopyOnWriteArrayList<FloatArray>()
        val keepAliveHistory = CopyOnWriteArrayList<Boolean>()
        val stopCalls = AtomicInteger(0)
        val activePlays = AtomicInteger(0)
        val maxConcurrentPlays = AtomicInteger(0)
        @Volatile
        var lastPlayCompletedWithoutStop: Boolean = false
        @Volatile
        private var stopRequested: Boolean = false
        @Volatile
        private var armedLatch: CountDownLatch? = null
        @Volatile
        private var waitingLatch: CountDownLatch? = null

        fun blockNextPlay() {
            armedLatch = CountDownLatch(1)
        }

        fun unblockCurrentPlay() {
            armedLatch?.countDown()
            waitingLatch?.countDown()
        }

        override fun play(
            samples: FloatArray,
            sampleRate: Int,
            onStart: () -> Unit,
            isCancelled: () -> Boolean
        ) {
            onPlayThread()
            if (isCancelled()) return
            val concurrent = activePlays.incrementAndGet()
            maxConcurrentPlays.accumulateAndGet(concurrent, ::maxOf)
            stopRequested = false
            val latch = armedLatch
            if (latch != null) {
                armedLatch = null
                waitingLatch = latch
            }
            try {
                onStart()
                played.add(samples)
                if (latch != null) {
                    try {
                        latch.await(5, TimeUnit.SECONDS)
                    } finally {
                        if (waitingLatch === latch) waitingLatch = null
                    }
                } else {
                    Thread.sleep(25)
                }
                lastPlayCompletedWithoutStop = !stopRequested && !isCancelled()
            } finally {
                activePlays.decrementAndGet()
            }
        }

        override fun setKeepAlive(active: Boolean, sampleRate: Int) {
            keepAliveHistory.add(active)
        }

        override fun stop() {
            stopRequested = true
            stopCalls.incrementAndGet()
            armedLatch?.countDown()
            waitingLatch?.countDown()
        }

        override fun release() {
            stop()
        }
    }
}
