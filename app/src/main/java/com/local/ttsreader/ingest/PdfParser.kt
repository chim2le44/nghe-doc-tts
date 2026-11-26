package com.local.ttsreader.ingest

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.InputStream

object PdfParser {

    private data class BookmarkAnchor(val pageIndex: Int, val title: String)

    private val DIGIT_REGEX = Regex("\\d")

    fun stripRepeatedHeadersFooters(pages: List<String>): List<String> {
        if (pages.size < 3) return pages

        val pageLines = pages.map { it.lines() }
        val edgeIndicesPerPage = pageLines.map { lines ->
            val nonBlank = lines.indices.filter { lines[it].isNotBlank() }
            (nonBlank.take(2) + nonBlank.takeLast(2)).toSet()
        }

        val frequency = mutableMapOf<String, Int>()
        pageLines.forEachIndexed { pageIdx, lines ->
            val seenOnPage = hashSetOf<String>()
            for (lineIdx in edgeIndicesPerPage[pageIdx]) {
                val normalized = normalizeEdgeLine(lines[lineIdx])
                if (normalized.isNotEmpty() && seenOnPage.add(normalized)) {
                    frequency[normalized] = (frequency[normalized] ?: 0) + 1
                }
            }
        }

        val repeated = frequency.filterValues { count -> count * 100 > pages.size * 40 }.keys
        if (repeated.isEmpty()) return pages

        return pageLines.mapIndexed { pageIdx, lines ->
            val edgeIndices = edgeIndicesPerPage[pageIdx]
            lines.filterIndexed { lineIdx, line ->
                lineIdx !in edgeIndices || normalizeEdgeLine(line) !in repeated
            }.joinToString("\n")
        }
    }

    fun parse(input: InputStream, fallbackTitle: String, stripHeadersFooters: Boolean): ParsedDocument {
        val doc = try {
            PDDocument.load(input)
        } catch (_: InvalidPasswordException) {
            throw ImportException("File PDF được bảo vệ bằng mật khẩu.")
        }

        doc.use { pdf ->
            val pageCount = pdf.numberOfPages
            if (pageCount == 0) {
                throw ImportException("Không trích xuất được chữ từ PDF (có thể là file scan/ảnh).")
            }

            val stripper = PDFTextStripper()
            val rawPages = (1..pageCount).map { pageNum ->
                stripper.startPage = pageNum
                stripper.endPage = pageNum
                stripper.getText(pdf).orEmpty()
            }

            val pages = if (stripHeadersFooters) stripRepeatedHeadersFooters(rawPages) else rawPages
            if (pages.all { it.isBlank() }) {
                throw ImportException("Không trích xuất được chữ từ PDF (có thể là file scan/ảnh).")
            }

            val docTitle = pdf.documentInformation?.title?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackTitle.trim().ifEmpty { "Tài liệu" }

            val anchors = extractBookmarkAnchors(pdf)
            val chapters = if (anchors.isNotEmpty()) {
                buildChaptersFromAnchors(pages, anchors)
            } else {
                listOf(
                    RawChapter(
                        title = docTitle,
                        rawText = pages.filter { it.isNotBlank() }.joinToString("\n\n")
                    )
                )
            }

            if (chapters.isEmpty()) {
                throw ImportException("Không trích xuất được chữ từ PDF (có thể là file scan/ảnh).")
            }
            return ParsedDocument(title = docTitle, chapters = chapters)
        }
    }

    private fun extractBookmarkAnchors(pdf: PDDocument): List<BookmarkAnchor> {
        val outline = pdf.documentCatalog?.documentOutline ?: return emptyList()
        val anchors = mutableListOf<BookmarkAnchor>()
        val seenPages = hashSetOf<Int>()

        for (item in outline.children()) {
            collectBookmark(pdf, item, anchors, seenPages)
        }
        return anchors.sortedBy { it.pageIndex }
    }

    private fun collectBookmark(
        pdf: PDDocument,
        item: PDOutlineItem,
        out: MutableList<BookmarkAnchor>,
        seenPages: MutableSet<Int>
    ) {
        val title = item.title?.trim().orEmpty()
        val destPage = runCatching { item.findDestinationPage(pdf) }.getOrNull()
        val pageIndex = if (destPage != null) pdf.pages.indexOf(destPage) else -1
        if (title.isNotEmpty() && pageIndex in 0 until pdf.numberOfPages && seenPages.add(pageIndex)) {
            out.add(BookmarkAnchor(pageIndex, title))
        }
    }

    private fun buildChaptersFromAnchors(
        pages: List<String>,
        anchors: List<BookmarkAnchor>
    ): List<RawChapter> {
        val chapters = mutableListOf<RawChapter>()
        val firstStart = anchors.first().pageIndex
        if (firstStart > 0) {
            val intro = pages.subList(0, firstStart).filter { it.isNotBlank() }.joinToString("\n\n")
            if (intro.isNotBlank()) {
                chapters.add(RawChapter(title = "Phần mở đầu", rawText = intro))
            }
        }

        for (i in anchors.indices) {
            val start = anchors[i].pageIndex
            val endExclusive = if (i + 1 < anchors.size) anchors[i + 1].pageIndex else pages.size
            if (start >= endExclusive) continue
            val text = pages.subList(start, endExclusive).filter { it.isNotBlank() }.joinToString("\n\n")
            if (text.isNotBlank()) {
                chapters.add(RawChapter(title = anchors[i].title, rawText = text))
            }
        }
        return chapters
    }

    private fun normalizeEdgeLine(line: String): String =
        DIGIT_REGEX.replace(line.trim(), "#")
}
