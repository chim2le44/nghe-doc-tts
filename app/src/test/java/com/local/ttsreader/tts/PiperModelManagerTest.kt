package com.local.ttsreader.tts

import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class PiperModelManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun downloadPack_extractsTarBz2AndDeleteCleansPack() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val archiveBytes = buildTarBz2(
                listOf(
                    "vits-piper-vi_VN-vais1000-medium-int8/vi_VN-vais1000-medium.onnx" to byteArrayOf(1, 2, 3, 4),
                    "vits-piper-vi_VN-vais1000-medium-int8/tokens.txt" to "a 0\n".toByteArray(),
                    "vits-piper-vi_VN-vais1000-medium-int8/espeak-ng-data/phontab" to byteArrayOf(5, 6)
                )
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(archiveBytes))
            )

            val pack = PiperVoiceCatalog.findPack("vais1000")!!.copy(
                downloadUrl = server.url("/vais1000.tar.bz2").toString(),
                expectedMinBytes = 1L
            )
            val baseDir = tempFolder.newFolder("piper_base")
            val manager = PiperModelManager(
                baseDir = baseDir,
                client = OkHttpClient(),
                packs = listOf(pack),
                freeBytesProvider = { 500L * 1024L * 1024L }
            )

            assertFalse(manager.isPackReady("vais1000"))
            manager.downloadPack("vais1000")?.join()

            assertTrue(manager.isPackReady("vais1000"))
            assertEquals(ModelDownloadState.Ready, manager.states.value["vais1000"])
            assertEquals(listOf("vais1000:0"), manager.listDownloadedVoices().map { it.id })

            manager.deletePack("vais1000")
            assertFalse(manager.isPackReady("vais1000"))
            assertEquals(ModelDownloadState.NotDownloaded, manager.states.value["vais1000"])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun downloadPack_blocksZipSlipPathTraversal() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val maliciousBytes = buildTarBz2(
                listOf(
                    "../escaped.txt" to "pwned".toByteArray(),
                    "pack/model.onnx" to byteArrayOf(1, 2)
                )
            )
            server.enqueue(
                MockResponse()
                    .setResponseCode(200)
                    .setBody(Buffer().write(maliciousBytes))
            )

            val pack = PiperVoiceCatalog.findPack("vais1000")!!.copy(
                downloadUrl = server.url("/evil.tar.bz2").toString(),
                expectedMinBytes = 1L
            )
            val rootDir = tempFolder.newFolder("piper_zipslip")
            val baseDir = File(rootDir, "packs")
            val manager = PiperModelManager(
                baseDir = baseDir,
                client = OkHttpClient(),
                packs = listOf(pack),
                freeBytesProvider = { 500L * 1024L * 1024L }
            )

            manager.downloadPack("vais1000")?.join()

            assertFalse(manager.isPackReady("vais1000"))
            assertFalse(File(baseDir, "escaped.txt").exists())
            assertTrue(manager.states.value["vais1000"] is ModelDownloadState.Error)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun downloadPack_rawPiperOnnxDownloadsJsonGeneratesTokensAppendsOnnxMetadataAndUnpacksEspeak() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val espeakBytes = buildTarBz2(
                listOf("espeak-ng-data/phontab" to byteArrayOf(7, 8, 9))
            )
            val configJson = """
                {
                  "audio": {"sample_rate": 22050},
                  "espeak": {"voice": "vi"},
                  "num_speakers": 5,
                  "inference": {"noise_scale": 0.667, "length_scale": 1.0, "noise_w": 0.8},
                  "phoneme_id_map": {"_": [0], " ": [3], "a": [14]}
                }
            """.trimIndent()

            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(byteArrayOf(0x08, 0x09))))
            server.enqueue(MockResponse().setResponseCode(200).setBody(configJson))
            server.enqueue(MockResponse().setResponseCode(200).setBody(Buffer().write(espeakBytes)))

            val cakePack = PiperVoiceCatalog.findPack("cake_v4")!!.copy(
                downloadUrl = server.url("/vi_VN-csa-voice-piper-v3-medium.onnx").toString(),
                configUrl = server.url("/vi_VN-csa-voice-piper-v3-medium.onnx.json").toString(),
                expectedMinBytes = 1L
            )
            val baseDir = tempFolder.newFolder("piper_raw")
            val manager = PiperModelManager(
                baseDir = baseDir,
                client = OkHttpClient(),
                packs = listOf(cakePack),
                freeBytesProvider = { 500L * 1024L * 1024L },
                espeakDataUrl = server.url("/espeak-ng-data.tar.bz2").toString()
            )

            manager.downloadPack("cake_v4")?.join()

            assertTrue(manager.isPackReady("cake_v4"))
            val files = PiperVoiceCatalog.locatePackFiles(manager.packDir("cake_v4"))!!
            val tokenLines = files.tokensFile.readLines(Charsets.UTF_8)
            assertTrue(tokenLines.contains("_ 0"))
            assertTrue(tokenLines.contains("  3"))
            assertTrue(tokenLines.contains("a 14"))

            val onnxText = files.onnxFile.readBytes().toString(Charsets.UTF_8)
            assertTrue(onnxText.contains("model_type"))
            assertTrue(onnxText.contains("vits"))
            assertTrue(onnxText.contains("piper"))
            assertTrue(onnxText.contains("n_speakers"))

            val voices = manager.listDownloadedVoices()
            assertEquals(listOf("cake_v4:0", "cake_v4:1", "cake_v4:2", "cake_v4:3", "cake_v4:4"), voices.map { it.id })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun downloadPack_failsWhenDownloadedFileSmallerThanExpectedMinBytes() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("<html>error</html>"))

            val pack = PiperVoiceCatalog.findPack("cake_v4")!!.copy(
                downloadUrl = server.url("/truncated.onnx").toString(),
                configUrl = server.url("/truncated.onnx.json").toString(),
                expectedMinBytes = 10_000L
            )
            val baseDir = tempFolder.newFolder("piper_small")
            val manager = PiperModelManager(
                baseDir = baseDir,
                client = OkHttpClient(),
                packs = listOf(pack),
                freeBytesProvider = { 500L * 1024L * 1024L }
            )

            manager.downloadPack("cake_v4")?.join()

            assertFalse(manager.isPackReady("cake_v4"))
            assertTrue(manager.states.value["cake_v4"] is ModelDownloadState.Error)
        } finally {
            server.shutdown()
        }
    }

    private fun buildTarBz2(entries: List<Pair<String, ByteArray>>): ByteArray {
        val baos = ByteArrayOutputStream()
        BZip2CompressorOutputStream(baos).use { bzOut ->
            TarArchiveOutputStream(bzOut).use { tarOut ->
                tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
                for ((name, data) in entries) {
                    val entry = TarArchiveEntry(name)
                    entry.size = data.size.toLong()
                    tarOut.putArchiveEntry(entry)
                    tarOut.write(data)
                    tarOut.closeArchiveEntry()
                }
            }
        }
        return baos.toByteArray()
    }
}
