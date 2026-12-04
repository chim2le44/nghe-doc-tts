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
                downloadUrl = server.url("/vais1000.tar.bz2").toString()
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
                downloadUrl = server.url("/evil.tar.bz2").toString()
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
