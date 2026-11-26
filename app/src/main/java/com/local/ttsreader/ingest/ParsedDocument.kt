package com.local.ttsreader.ingest

import org.jsoup.nodes.Document

data class RawChapter(
    val title: String,
    val rawText: String
)

data class ParsedDocument(
    val title: String,
    val chapters: List<RawChapter>
)

class ImportException(message: String) : Exception(message)

private const val BLOCK_SELECTOR = "p, h1, h2, h3, h4, h5, h6, li, blockquote"

/** Extracts readable block elements separated by blank lines without duplicating nested blocks. */
internal fun extractReadableBlocks(doc: Document): String {
    doc.select("script, style, noscript").remove()
    val body = doc.body() ?: return ""
    val blocks = body.select(BLOCK_SELECTOR)
        .filter { el -> el.select(BLOCK_SELECTOR).none { nested -> nested !== el } }
        .mapNotNull { el -> el.text().trim().takeIf { it.isNotEmpty() } }

    return if (blocks.isNotEmpty()) {
        blocks.joinToString("\n\n")
    } else {
        body.text().trim()
    }
}
