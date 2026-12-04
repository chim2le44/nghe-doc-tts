package com.local.ttsreader.text

data class SegmentedSentence(
    val paragraphIndex: Int,
    val text: String
)

/** Splits cleaned paragraphs into sentences while respecting quotes, brackets, decimals, and abbreviations. */
object SentenceSplitter {

    private val ABBREVIATIONS = setOf(
        "tp.", "ths.", "ts.", "pgs.", "gs.",
        "p.", "q.", "tx.", "tt.", "bs.", "ks.", "tr.", "sđt.", "ubnd.",
        "mr.", "mrs.", "ms.", "dr.", "st.",
        "v.v.", "etc."
    )

    private val OPENING_TO_CLOSING = mapOf(
        '(' to ')',
        '[' to ']',
        '{' to '}',
        '“' to '”',
        '«' to '»',
        '‘' to '’'
    )

    private val CLOSING_CHARS = setOf(')', ']', '}', '"', '”', '»', '’')
    private val TERMINAL_CHARS = setOf('.', '!', '?', '…')

    fun splitParagraphs(paragraphs: List<String>): List<SegmentedSentence> {
        val sentences = mutableListOf<SegmentedSentence>()
        for ((paragraphIndex, paragraph) in paragraphs.withIndex()) {
            splitParagraph(paragraph, paragraphIndex, sentences)
        }
        return sentences
    }

    private fun splitParagraph(
        text: String,
        paragraphIndex: Int,
        out: MutableList<SegmentedSentence>
    ) {
        if (text.isBlank()) return
        val (firstPass, balanced) = scanParagraph(text, paragraphIndex, quoteAware = true)
        if (balanced) {
            out.addAll(firstPass)
        } else {
            out.addAll(scanParagraph(text, paragraphIndex, quoteAware = false).first)
        }
    }

    private fun scanParagraph(
        text: String,
        paragraphIndex: Int,
        quoteAware: Boolean
    ): Pair<List<SegmentedSentence>, Boolean> {
        val out = mutableListOf<SegmentedSentence>()
        val stack = mutableListOf<Char>()
        var start = 0
        var i = 0
        val length = text.length

        while (i < length) {
            val ch = text[i]

            if (quoteAware) {
                val expectedClosing = OPENING_TO_CLOSING[ch]
                if (expectedClosing != null) {
                    stack.add(expectedClosing)
                    i++
                    continue
                }

                if (ch == '"') {
                    val idx = stack.lastIndexOf('"')
                    if (idx >= 0) stack.removeAt(idx) else stack.add('"')
                    i++
                    continue
                }

                if (ch in CLOSING_CHARS) {
                    val idx = stack.lastIndexOf(ch)
                    if (idx >= 0) stack.removeAt(idx)
                    i++
                    continue
                }
            }

            if (stack.isEmpty() && ch in TERMINAL_CHARS && isSentenceBreak(text, i)) {
                var end = i + 1
                while (end < length && text[end] in TERMINAL_CHARS) {
                    end++
                }
                while (end < length && text[end] in CLOSING_CHARS) {
                    end++
                }
                addIfValid(text.substring(start, end), paragraphIndex, out)
                start = end
                i = end
                continue
            }

            i++
        }

        if (start < length) {
            addIfValid(text.substring(start), paragraphIndex, out)
        }
        return out to stack.isEmpty()
    }

    private fun isSentenceBreak(text: String, index: Int): Boolean {
        val ch = text[index]
        val next = text.getOrNull(index + 1)

        // Wait until the end of a punctuation run (e.g., "...", "?!").
        if (next != null && next in TERMINAL_CHARS) return false

        if (ch == '.') {
            val prev = text.getOrNull(index - 1)
            if (prev != null && prev.isDigit() && next != null && next.isDigit()) return false
            if (next != null && next.isLetterOrDigit()) return false
            if (isAbbreviation(text, index)) return false
        }

        return true
    }

    private fun isAbbreviation(text: String, dotIndex: Int): Boolean {
        var start = dotIndex
        while (start > 0) {
            val prev = text[start - 1]
            if (prev.isLetter() || prev == '.') {
                start--
            } else {
                break
            }
        }
        return text.substring(start, dotIndex + 1).lowercase() in ABBREVIATIONS
    }

    private fun addIfValid(
        raw: String,
        paragraphIndex: Int,
        out: MutableList<SegmentedSentence>
    ) {
        val trimmed = raw.trim()
        if (trimmed.any(Char::isLetterOrDigit)) {
            out.add(SegmentedSentence(paragraphIndex, trimmed))
        }
    }
}
