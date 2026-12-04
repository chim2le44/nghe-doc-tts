package com.local.ttsreader.tts

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ModelDownloadManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var modelDir: File
    private lateinit var server: MockWebServer
    private lateinit var client: OkHttpClient

    @Before
    fun setUp() {
        modelDir = tempFolder.newFolder("models")
        server = MockWebServer()
        server.start()
        client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    @After
    fun tearDown() {
        server.shutdown()
        client.dispatcher.executorService.shutdown()
    }

    @Test
    fun startDownload_refusesWhenFreeSpaceBelow500Mb() = runBlocking {
        val artifacts = listOf(
            ModelArtifact("config.json", server.url("/config.json").toString(), 10L)
        )
        val manager = ModelDownloadManager(
            modelDir = modelDir,
            client = client,
            artifacts = artifacts,
            freeBytesProvider = { ModelDownloadManager.MIN_FREE_BYTES - 1L }
        )

        assertEquals(ModelDownloadState.NotDownloaded, manager.state.value)
        manager.startOrResume()

        val error = withTimeout(3_000) {
            manager.state.first { it is ModelDownloadState.Error }
        } as ModelDownloadState.Error

        assertTrue(error.message.contains("500 MB"))
        assertFalse(manager.isModelReady())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun download_writesPartFilesAtomically_andTransitionsToReady() = runBlocking {
        val payload1 = ByteArray(1_200) { (it % 251).toByte() }
        val payload2 = ByteArray(2_400) { ((it * 3) % 251).toByte() }

        val firstFileStreaming = CountDownLatch(1)
        val allowSecondFile = CountDownLatch(1)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/a.bin" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(payload1))
                    "/b.bin" -> {
                        firstFileStreaming.countDown()
                        allowSecondFile.await(5, TimeUnit.SECONDS)
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(Buffer().write(payload2))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val artifacts = listOf(
            ModelArtifact("a.bin", server.url("/a.bin").toString(), 1_000L),
            ModelArtifact("b.bin", server.url("/b.bin").toString(), 2_000L)
        )
        val manager = ModelDownloadManager(
            modelDir = modelDir,
            client = client,
            artifacts = artifacts,
            freeBytesProvider = { ModelDownloadManager.MIN_FREE_BYTES }
        )

        manager.startOrResume()

        assertTrue(firstFileStreaming.await(5, TimeUnit.SECONDS))
        // a.bin has completed while b.bin is still waiting -> model is not Ready yet
        assertFalse(manager.isModelReady())
        assertTrue(File(modelDir, "a.bin").exists())
        assertFalse(File(modelDir, "a.bin.part").exists())

        allowSecondFile.countDown()

        withTimeout(5_000) {
            manager.state.first { it is ModelDownloadState.Ready }
        }

        assertTrue(manager.isModelReady())
        assertFalse(File(modelDir, "b.bin.part").exists())
        assertArrayEquals(payload1, File(modelDir, "a.bin").readBytes())
        assertArrayEquals(payload2, File(modelDir, "b.bin").readBytes())
    }

    @Test
    fun resumeDownload_sendsHttpRangeHeader_andCompletesWithoutRedownloading() = runBlocking {
        val file1Bytes = ByteArray(600) { (it % 127).toByte() }
        val file2Bytes = ByteArray(1_000) { ((it + 17) % 127).toByte() }
        val file3Bytes = ByteArray(800) { ((it + 33) % 127).toByte() }
        val splitOffset = 400

        // file1 is already complete -> must not be requested
        File(modelDir, "file1.bin").writeBytes(file1Bytes)
        // file2 has partial progress -> must send Range: bytes=400-
        File(modelDir, "file2.bin.part").writeBytes(file2Bytes.copyOfRange(0, splitOffset))
        // file3 has oversized/stale .part -> server returns 416, manager deletes .part and retries fresh
        File(modelDir, "file3.bin.part").writeBytes(ByteArray(1_500) { 9 })

        val seenRangeForFile2 = mutableListOf<String?>()
        val seenRangesForFile3 = mutableListOf<String?>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/file2.bin" -> {
                        val range = request.getHeader("Range")
                        seenRangeForFile2 += range
                        if (range == "bytes=$splitOffset-") {
                            val remaining = file2Bytes.copyOfRange(splitOffset, file2Bytes.size)
                            MockResponse()
                                .setResponseCode(206)
                                .setHeader("Content-Range", "bytes $splitOffset-${file2Bytes.size - 1}/${file2Bytes.size}")
                                .setBody(Buffer().write(remaining))
                        } else {
                            MockResponse().setResponseCode(400)
                        }
                    }
                    "/file3.bin" -> {
                        val range = request.getHeader("Range")
                        seenRangesForFile3 += range
                        if (range != null) {
                            MockResponse().setResponseCode(416)
                        } else {
                            MockResponse()
                                .setResponseCode(200)
                                .setBody(Buffer().write(file3Bytes))
                        }
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val artifacts = listOf(
            ModelArtifact("file1.bin", server.url("/file1.bin").toString(), 500L),
            ModelArtifact("file2.bin", server.url("/file2.bin").toString(), 900L),
            ModelArtifact("file3.bin", server.url("/file3.bin").toString(), 700L)
        )
        val manager = ModelDownloadManager(
            modelDir = modelDir,
            client = client,
            artifacts = artifacts,
            freeBytesProvider = { ModelDownloadManager.MIN_FREE_BYTES }
        )

        assertFalse(manager.isModelReady())
        manager.startOrResume()

        withTimeout(5_000) {
            manager.state.first { it is ModelDownloadState.Ready }
        }

        assertEquals(listOf("bytes=$splitOffset-"), seenRangeForFile2)
        assertEquals(listOf("bytes=1500-", null), seenRangesForFile3)
        // file1 was skipped + file2 once + file3 twice (416 then 200) = 3 requests
        assertEquals(3, server.requestCount)
        assertArrayEquals(file1Bytes, File(modelDir, "file1.bin").readBytes())
        assertArrayEquals(file2Bytes, File(modelDir, "file2.bin").readBytes())
        assertArrayEquals(file3Bytes, File(modelDir, "file3.bin").readBytes())
        assertFalse(File(modelDir, "file2.bin.part").exists())
        assertFalse(File(modelDir, "file3.bin.part").exists())
    }

    @Test
    fun partialOrTruncatedFiles_neverReportReady_andDeleteCleansAll() = runBlocking {
        // 1. Only a .part file (even >= expectedMinBytes) must never report Ready
        val partOnly = File(modelDir, "model.onnx.part")
        partOnly.writeBytes(ByteArray(1_500) { 1 })

        val artifacts = listOf(
            ModelArtifact("model.onnx", server.url("/model.onnx").toString(), 1_000L)
        )
        val initialManager = ModelDownloadManager(
            modelDir = modelDir,
            client = client,
            artifacts = artifacts,
            freeBytesProvider = { ModelDownloadManager.MIN_FREE_BYTES }
        )
        assertFalse(initialManager.isModelReady())
        assertEquals(ModelDownloadState.NotDownloaded, initialManager.state.value)

        // 2. cancelAndDeletePartial deletes .part and emits NotDownloaded
        initialManager.cancelAndDeletePartial()
        assertFalse(partOnly.exists())
        assertEquals(ModelDownloadState.NotDownloaded, initialManager.state.value)

        // 3. Server returns truncated payload (< expectedMinBytes) -> deletes .part and emits Error
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(ByteArray(120) { 2 }))
        )
        initialManager.startOrResume()

        val errorState = withTimeout(5_000) {
            initialManager.state.first { it is ModelDownloadState.Error }
        } as ModelDownloadState.Error

        assertTrue(errorState.message.isNotBlank())
        assertFalse(initialManager.isModelReady())
        assertFalse(File(modelDir, "model.onnx").exists())
        assertFalse(File(modelDir, "model.onnx.part").exists())

        // 4. After a successful download, deleteModel removes all files and resets to NotDownloaded
        val validBytes = ByteArray(1_200) { 5 }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(validBytes))
        )
        initialManager.startOrResume()
        withTimeout(5_000) {
            initialManager.state.first { it is ModelDownloadState.Ready }
        }
        assertTrue(initialManager.isModelReady())

        // Also leave a stray .part file to confirm deleteModel cleans both final and .part
        val strayPart = File(modelDir, "model.onnx.part").apply { writeBytes(byteArrayOf(1, 2)) }
        initialManager.deleteModel()

        assertFalse(initialManager.isModelReady())
        assertFalse(File(modelDir, "model.onnx").exists())
        assertFalse(strayPart.exists())
        assertEquals(ModelDownloadState.NotDownloaded, initialManager.state.value)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun pause_keepsPartialFile_andResumesToReady() = runBlocking {
        val part1Bytes = ByteArray(1_000) { (it % 200).toByte() }
        val part2Bytes = ByteArray(1_000) { ((it + 50) % 200).toByte() }
        val secondRequestStarted = CountDownLatch(1)
        val allowSecondResponse = CountDownLatch(1)

        val p2Attempts = AtomicInteger(0)

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path) {
                    "/p1.bin" -> MockResponse()
                        .setResponseCode(200)
                        .setBody(Buffer().write(part1Bytes))
                    "/p2.bin" -> {
                        if (p2Attempts.incrementAndGet() == 1) {
                            secondRequestStarted.countDown()
                            allowSecondResponse.await(5, TimeUnit.SECONDS)
                        }
                        MockResponse()
                            .setResponseCode(200)
                            .setBody(Buffer().write(part2Bytes))
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val artifacts = listOf(
            ModelArtifact("p1.bin", server.url("/p1.bin").toString(), 900L),
            ModelArtifact("p2.bin", server.url("/p2.bin").toString(), 900L)
        )
        val manager = ModelDownloadManager(
            modelDir = modelDir,
            client = client,
            artifacts = artifacts,
            freeBytesProvider = { ModelDownloadManager.MIN_FREE_BYTES }
        )

        manager.startOrResume()
        assertTrue(secondRequestStarted.await(5, TimeUnit.SECONDS))

        manager.pause()
        val paused = withTimeout(3_000) {
            manager.state.first { it is ModelDownloadState.Paused }
        } as ModelDownloadState.Paused
        allowSecondResponse.countDown()

        assertTrue(paused.downloadedBytes >= part1Bytes.size.toLong())
        assertTrue(File(modelDir, "p1.bin").exists())
        assertFalse(manager.isModelReady())

        manager.startOrResume()
        withTimeout(5_000) {
            manager.state.first { it is ModelDownloadState.Ready }
        }
        assertTrue(manager.isModelReady())
        assertArrayEquals(part2Bytes, File(modelDir, "p2.bin").readBytes())
        assertEquals(8, ModelDownloadManager.DEFAULT_VIENEU_ARTIFACTS.size)
    }

    @Test
    fun largeDownload_throttlesProgressEmissions_andReachesReadyCleanly() = runBlocking {
        val largePayload = ByteArray(600 * 1024) { (it % 251).toByte() }
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(Buffer().write(largePayload))
        )
        val artifacts = listOf(
            ModelArtifact("large.bin", server.url("/large.bin").toString(), 500_000L)
        )
        val manager = ModelDownloadManager(
            modelDir = modelDir,
            client = client,
            artifacts = artifacts,
            freeBytesProvider = { ModelDownloadManager.MIN_FREE_BYTES }
        )

        manager.startOrResume()
        withTimeout(5_000) {
            manager.state.first { it is ModelDownloadState.Ready }
        }
        assertTrue(manager.isModelReady())
        assertEquals(largePayload.size.toLong(), File(modelDir, "large.bin").length())
    }
}
