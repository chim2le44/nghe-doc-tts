package com.local.ttsreader.ingest

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.room.withTransaction
import com.local.ttsreader.data.db.AppDatabase
import com.local.ttsreader.data.db.ChapterEntity
import com.local.ttsreader.data.db.DocumentEntity
import com.local.ttsreader.data.db.SentenceEntity
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.data.prefs.CleanupOptions
import com.local.ttsreader.data.prefs.SettingsRepository
import com.local.ttsreader.text.ChapterChunker
import com.local.ttsreader.text.SentenceSplitter
import com.local.ttsreader.text.TextCleaner
import com.local.ttsreader.text.VirtualChapter
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

class DocumentImporter(
    private val context: Context,
    private val db: AppDatabase,
    private val settingsRepo: SettingsRepository,
    private val webFetcher: WebArticleFetcher
) {

    suspend fun importPlainText(text: String, title: String?, sourceType: SourceType): Long {
        val cleanup = settingsRepo.settings.first().cleanup
        val resolvedTitle = title?.trim().orEmpty()
        val parsed = ParsedDocument(
            title = resolvedTitle,
            chapters = listOf(RawChapter(title = resolvedTitle, rawText = text))
        )
        return persistParsed(
            parsed = parsed,
            sourceType = sourceType,
            sourceRef = null,
            cleanup = cleanup,
            deriveTitleFromFirstSentence = resolvedTitle.isEmpty()
        )
    }

    suspend fun importWebUrl(url: String): Long {
        val cleanup = settingsRepo.settings.first().cleanup
        val parsed = webFetcher.fetch(url)
        return persistParsed(
            parsed = parsed,
            sourceType = SourceType.WEB,
            sourceRef = url.trim(),
            cleanup = cleanup
        )
    }

    suspend fun importUri(uri: Uri): Long {
        val cleanup = settingsRepo.settings.first().cleanup
        val displayName = resolveDisplayName(uri)
        val mimeType = context.contentResolver.getType(uri)?.lowercase()
        val ext = displayName?.substringAfterLast('.', "")?.lowercase().orEmpty()

        val sourceType = when {
            ext == "epub" || mimeType == "application/epub+zip" -> SourceType.EPUB
            ext == "pdf" || mimeType == "application/pdf" -> SourceType.PDF
            ext == "txt" || mimeType == "text/plain" -> SourceType.TXT
            else -> throw ImportException("Định dạng tệp chưa được hỗ trợ. Hỗ trợ: TXT, EPUB, PDF.")
        }

        val fallbackTitle = displayName
            ?.substringBeforeLast('.')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: "Tài liệu"

        val parsed = withContext(Dispatchers.IO) {
            when (sourceType) {
                SourceType.TXT -> openUriStream(uri).use { stream ->
                    TxtParser.parse(stream.readBytes(), fallbackTitle)
                }
                SourceType.EPUB -> {
                    val temp = File.createTempFile("epub_import_", ".epub", context.cacheDir)
                    try {
                        openUriStream(uri).use { input ->
                            temp.outputStream().use { output -> input.copyTo(output) }
                        }
                        EpubParser.parse(temp, fallbackTitle)
                    } finally {
                        temp.delete()
                    }
                }
                SourceType.PDF -> {
                    ensurePdfBoxInitialized(context)
                    openUriStream(uri).use { stream ->
                        PdfParser.parse(stream, fallbackTitle, cleanup.stripPdfHeadersFooters)
                    }
                }
                else -> error("Unexpected sourceType: $sourceType")
            }
        }

        return persistParsed(
            parsed = parsed,
            sourceType = sourceType,
            sourceRef = uri.toString(),
            cleanup = cleanup
        )
    }

    private suspend fun persistParsed(
        parsed: ParsedDocument,
        sourceType: SourceType,
        sourceRef: String?,
        cleanup: CleanupOptions,
        deriveTitleFromFirstSentence: Boolean = false
    ): Long {
        val virtualChapters = mutableListOf<VirtualChapter>()
        for (rawChapter in parsed.chapters) {
            val paragraphs = TextCleaner.clean(rawChapter.rawText, cleanup)
            val sentences = SentenceSplitter.splitParagraphs(paragraphs)
            if (sentences.isEmpty()) continue
            virtualChapters.addAll(ChapterChunker.splitIfLarge(rawChapter.title, sentences))
        }

        val totalSentences = virtualChapters.sumOf { it.sentences.size }
        if (totalSentences == 0) {
            throw ImportException("Không có nội dung văn bản hợp lệ để nhập.")
        }
        val totalChars = virtualChapters.sumOf { ch -> ch.sentences.sumOf { it.text.length } }

        val documentTitle = if (deriveTitleFromFirstSentence) {
            deriveDefaultTitle(virtualChapters.first().sentences.first().text)
        } else {
            parsed.title.trim().ifEmpty { "Tài liệu" }
        }

        return db.withTransaction {
            val dao = db.documentDao()
            val now = System.currentTimeMillis()
            val docId = dao.insertDocument(
                DocumentEntity(
                    title = documentTitle,
                    sourceType = sourceType,
                    sourceRef = sourceRef,
                    createdAt = now,
                    lastOpenedAt = now,
                    totalSentences = totalSentences,
                    totalChars = totalChars
                )
            )

            val chapterEntities = mutableListOf<ChapterEntity>()
            val sentenceEntities = mutableListOf<SentenceEntity>()
            virtualChapters.forEachIndexed { chapterIndex, chapter ->
                val chapterTitle = chapter.title.trim().ifEmpty {
                    if (virtualChapters.size == 1) documentTitle else "Chương ${chapterIndex + 1}"
                }
                chapterEntities.add(
                    ChapterEntity(
                        documentId = docId,
                        chapterIndex = chapterIndex,
                        title = chapterTitle,
                        sentenceCount = chapter.sentences.size
                    )
                )
                chapter.sentences.forEachIndexed { sentenceIndex, sentence ->
                    sentenceEntities.add(
                        SentenceEntity(
                            documentId = docId,
                            chapterIndex = chapterIndex,
                            sentenceIndex = sentenceIndex,
                            paragraphIndex = sentence.paragraphIndex,
                            text = sentence.text
                        )
                    )
                }
            }

            dao.insertChapters(chapterEntities)
            sentenceEntities.chunked(500).forEach { batch ->
                dao.insertSentences(batch)
            }
            docId
        }
    }

    private fun openUriStream(uri: Uri) =
        context.contentResolver.openInputStream(uri)
            ?: throw ImportException("Không thể mở tệp đã chọn.")

    private fun resolveDisplayName(uri: Uri): String? {
        val queried = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        return queried?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment
    }

    private fun deriveDefaultTitle(firstSentence: String): String {
        val trimmed = firstSentence.trim()
        return if (trimmed.length <= 50) {
            trimmed
        } else {
            trimmed.take(50).trimEnd() + "…"
        }
    }

    private companion object {
        @Volatile
        var pdfBoxInitialized = false

        fun ensurePdfBoxInitialized(context: Context) {
            if (!pdfBoxInitialized) {
                synchronized(this) {
                    if (!pdfBoxInitialized) {
                        PDFBoxResourceLoader.init(context.applicationContext)
                        pdfBoxInitialized = true
                    }
                }
            }
        }
    }
}
