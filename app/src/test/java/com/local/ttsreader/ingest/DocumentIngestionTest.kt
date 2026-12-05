package com.local.ttsreader.ingest

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.local.ttsreader.data.db.AppDatabase
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.data.prefs.SettingsRepository
import com.local.ttsreader.text.ChapterChunker
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DocumentIngestionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var dsScope: CoroutineScope
    private lateinit var settingsRepo: SettingsRepository
    private lateinit var webServer: MockWebServer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(
            scope = dsScope,
            produceFile = { tempFolder.newFile("ingest_settings.preferences_pb") }
        )
        settingsRepo = SettingsRepository(dataStore)
        webServer = MockWebServer()
        webServer.start()
    }

    @After
    fun tearDown() {
        webServer.shutdown()
        db.close()
        dsScope.cancel()
    }

    @Test
    fun txtParser_decodesUtf8BomAndWindows1258() {
        val utf8Text = "Xin chào thế giới.\n\nĐoạn thứ hai."
        val utf8BomBytes = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            utf8Text.toByteArray(Charsets.UTF_8)

        val utf8Doc = TxtParser.parse(utf8BomBytes, "utf8.txt")
        assertEquals("utf8.txt", utf8Doc.title)
        assertEquals(1, utf8Doc.chapters.size)
        assertEquals(utf8Text, utf8Doc.chapters[0].rawText)
        assertFalse(utf8Doc.chapters[0].rawText.startsWith("\uFEFF"))

        val utf16Text = "Nội dung UTF-16."
        val utf16LeBomBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) +
            utf16Text.toByteArray(Charsets.UTF_16LE)
        val utf16Doc = TxtParser.parse(utf16LeBomBytes, "utf16.txt")
        assertEquals(utf16Text, utf16Doc.chapters[0].rawText)

        val cp1258Source = "Chào ba\u0323n, đây là tiê\u0301ng Viê\u0323t."
        val cp1258Bytes = cp1258Source.toByteArray(Charset.forName("windows-1258"))
        val cp1258Doc = TxtParser.parse(cp1258Bytes, "legacy.txt")
        assertEquals(cp1258Source, cp1258Doc.chapters[0].rawText)
    }

    @Test
    fun epubParser_extractsOrderedSpineChaptersAndTitles_fromSyntheticEpubZip() {
        val epubFile = tempFolder.newFile("sample.epub")
        writeZip(
            epubFile,
            mapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0" unique-identifier="uid">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
                        <dc:title>Sách Thử Nghiệm</dc:title>
                      </metadata>
                      <manifest>
                        <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
                        <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
                        <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
                      </manifest>
                      <spine toc="ncx">
                        <itemref idref="ch1"/>
                        <itemref idref="ch2"/>
                      </spine>
                    </package>
                """.trimIndent(),
                "OEBPS/toc.ncx" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
                      <navMap>
                        <navPoint id="np1" playOrder="1">
                          <navLabel><text>Chương Một: Khởi đầu</text></navLabel>
                          <content src="text/ch1.xhtml#start"/>
                        </navPoint>
                        <navPoint id="np2" playOrder="2">
                          <navLabel><text>Chương Hai: Kết thúc</text></navLabel>
                          <content src="text/ch2.xhtml"/>
                        </navPoint>
                      </navMap>
                    </ncx>
                """.trimIndent(),
                "OEBPS/text/ch1.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                      <body>
                        <p>Đoạn mở đầu.</p>
                        <blockquote><p>Trích dẫn ngắn.</p></blockquote>
                      </body>
                    </html>
                """.trimIndent(),
                "OEBPS/text/ch2.xhtml" to """
                    <html xmlns="http://www.w3.org/1999/xhtml">
                      <body>
                        <h2>Tiêu đề phụ</h2>
                        <p>Đoạn thứ hai.</p>
                        <ul><li>Mục danh sách</li></ul>
                      </body>
                    </html>
                """.trimIndent()
            )
        )

        val parsed = EpubParser.parse(epubFile, "fallback")
        assertEquals("Sách Thử Nghiệm", parsed.title)
        assertEquals(2, parsed.chapters.size)
        assertEquals("Chương Một: Khởi đầu", parsed.chapters[0].title)
        assertEquals("Đoạn mở đầu.\n\nTrích dẫn ngắn.", parsed.chapters[0].rawText)
        assertEquals("Chương Hai: Kết thúc", parsed.chapters[1].title)
        assertEquals("Tiêu đề phụ\n\nĐoạn thứ hai.\n\nMục danh sách", parsed.chapters[1].rawText)

        val traversalEpub = tempFolder.newFile("traversal.epub")
        writeZip(
            traversalEpub,
            mapOf(
                "META-INF/container.xml" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
                      <rootfiles>
                        <rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/>
                      </rootfiles>
                    </container>
                """.trimIndent(),
                "OEBPS/content.opf" to """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <package xmlns="http://www.idpf.org/2007/opf" version="2.0">
                      <metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:title>X</dc:title></metadata>
                      <manifest><item id="bad" href="../../etc/passwd" media-type="application/xhtml+xml"/></manifest>
                      <spine><itemref idref="bad"/></spine>
                    </package>
                """.trimIndent()
            )
        )
        var traversalThrown = false
        try {
            EpubParser.parse(traversalEpub, "fallback")
        } catch (_: ImportException) {
            traversalThrown = true
        }
        assertTrue("Expected ImportException for zip path traversal", traversalThrown)
    }

    @Test
    fun pdfHeaderFooterStripper_removesLinesRepeatingOnOver40PercentOfPages() {
        val pages = listOf(
            "Tên Sách Hay\nDòng phụ\nNội dung trang một.\nTrang 1",
            "Tên Sách Hay\nDòng phụ\nNội dung trang hai.\nTrang 2",
            "Tên Sách Hay\nDòng phụ\nNội dung trang ba.\nTrang 3",
            "Tên Sách Hay\nNội dung trang bốn.",
            "Tên Sách Hay\nNội dung trang năm."
        )

        val stripped = PdfParser.stripRepeatedHeadersFooters(pages)

        assertEquals("Nội dung trang một.", stripped[0].trim())
        assertEquals("Nội dung trang hai.", stripped[1].trim())
        assertEquals("Nội dung trang ba.", stripped[2].trim())
        assertEquals("Nội dung trang bốn.", stripped[3].trim())
        assertEquals("Nội dung trang năm.", stripped[4].trim())

        // Verify a line on exactly 40% (2/5 pages) is NOT stripped
        val borderlinePages = listOf(
            "Ghi chú\nNội dung 1.",
            "Ghi chú\nNội dung 2.",
            "Nội dung 3.",
            "Nội dung 4.",
            "Nội dung 5."
        )
        val kept = PdfParser.stripRepeatedHeadersFooters(borderlinePages)
        assertTrue(kept[0].contains("Ghi chú"))
        assertTrue(kept[1].contains("Ghi chú"))
    }

    @Test
    fun pdfParser_imageOnlyEmptyPages_throwsVietnameseImportException() {
        val out = ByteArrayOutputStream()
        PDDocument().use { doc ->
            doc.addPage(PDPage())
            doc.addPage(PDPage())
            doc.save(out)
        }

        var error: ImportException? = null
        try {
            PdfParser.parse(
                input = ByteArrayInputStream(out.toByteArray()),
                fallbackTitle = "scan.pdf",
                stripHeadersFooters = true
            )
        } catch (e: ImportException) {
            error = e
        }

        assertTrue(error != null)
        assertTrue(error!!.message!!.contains("PDF") && error.message!!.contains("ảnh"))
    }

    @Test
    fun webArticleFetcher_extractsReadableArticle_andRejectsJsEmptyHtml() = runTest {
        val articleHtml = """
            <!DOCTYPE html>
            <html lang="vi">
              <head><title>Bài viết mẫu</title></head>
              <body>
                <nav><a href="/">Trang chủ</a></nav>
                <article>
                  <h1>Tiêu đề bài báo</h1>
                  <p>Đoạn văn thứ nhất trình bày câu chuyện dài về công nghệ đọc sách tiếng Việt trên thiết bị di động hiện đại.</p>
                  <p>Đoạn văn thứ hai bổ sung chi tiết về trải nghiệm người dùng khi nghe đọc ngoại tuyến không cần mạng.</p>
                </article>
              </body>
            </html>
        """.trimIndent()
        webServer.enqueue(MockResponse().setResponseCode(200).setBody(articleHtml))

        val fetcher = WebArticleFetcher(OkHttpClient())
        val parsed = fetcher.fetch(webServer.url("/article").toString())
        val req1 = webServer.takeRequest()
        assertFalse(req1.getHeader("User-Agent").isNullOrBlank())
        assertTrue(parsed.title.contains("Bài viết mẫu"))
        assertTrue(parsed.chapters.single().rawText.contains("Đoạn văn thứ nhất"))
        assertTrue(parsed.chapters.single().rawText.contains("Đoạn văn thứ hai"))

        val jsOnlyHtml = """
            <!DOCTYPE html>
            <html>
              <head><title>Loading...</title></head>
              <body><div id="app"></div><script>window.__BOOT__=true;</script></body>
            </html>
        """.trimIndent()
        webServer.enqueue(MockResponse().setResponseCode(200).setBody(jsOnlyHtml))

        var jsError: ImportException? = null
        try {
            fetcher.fetch(webServer.url("/spa").toString())
        } catch (e: ImportException) {
            jsError = e
        }
        assertTrue(jsError != null)
        assertTrue(jsError!!.message!!.contains("JavaScript"))

        webServer.enqueue(
            MockResponse()
                .setResponseCode(200)
                .addHeader("Content-Type", "application/pdf")
                .setBody("%PDF-1.4")
        )
        var nonHtmlError: ImportException? = null
        try {
            fetcher.fetch(webServer.url("/file.pdf").toString())
        } catch (e: ImportException) {
            nonHtmlError = e
        }
        assertTrue(nonHtmlError != null)
        assertTrue(nonHtmlError!!.message!!.contains("HTML"))
    }

    @Test
    fun documentImporter_persistsVirtualChaptersForHugeText_andRejectsEmptyText() = runTest {
        val importer = DocumentImporter(
            context = context,
            db = db,
            settingsRepo = settingsRepo,
            webFetcher = WebArticleFetcher(OkHttpClient())
        )

        var emptyError: ImportException? = null
        try {
            importer.importPlainText("   \n\t-----\n   ", null, SourceType.PASTE)
        } catch (e: ImportException) {
            emptyError = e
        }
        assertTrue(emptyError != null)
        assertTrue(db.documentDao().observeAllDocuments().first().isEmpty())

        val hugeText = (1..1050).joinToString(" ") { "Đây là câu thứ $it trong tài liệu." }
        val docId = importer.importPlainText(hugeText, "Tài liệu lớn", SourceType.PASTE)

        val doc = db.documentDao().getDocumentById(docId)!!
        assertEquals("Tài liệu lớn", doc.title)
        assertEquals(1050, doc.totalSentences)

        val chapters = db.documentDao().getChapters(docId)
        assertEquals(4, chapters.size)
        assertEquals(listOf(300, 300, 300, 150), chapters.map { it.sentenceCount })
        assertTrue(chapters.all { it.sentenceCount <= ChapterChunker.MAX_SENTENCES_PER_CHAPTER })

        val ch0Sentences = db.documentDao().getSentencesForChapter(docId, 0)
        assertEquals(300, ch0Sentences.size)
        assertEquals(0, ch0Sentences.first().sentenceIndex)
        assertEquals(299, ch0Sentences.last().sentenceIndex)

        val ch3Sentences = db.documentDao().getSentencesForChapter(docId, 3)
        assertEquals(150, ch3Sentences.size)
        assertEquals("Đây là câu thứ 1050 trong tài liệu.", ch3Sentences.last().text)

        val untitledId = importer.importPlainText(
            "Một câu mở đầu rất dài để kiểm tra cách tạo tiêu đề tự động khi không nhập tên.",
            null,
            SourceType.PASTE
        )
        val untitledDoc = db.documentDao().getDocumentById(untitledId)!!
        assertTrue(untitledDoc.title.isNotBlank() && untitledDoc.title.length <= 55)
    }

    private fun writeZip(file: File, entries: Map<String, String>) {
        ZipOutputStream(file.outputStream()).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
    }
}
