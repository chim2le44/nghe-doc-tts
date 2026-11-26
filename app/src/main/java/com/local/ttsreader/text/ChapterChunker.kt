package com.local.ttsreader.text

data class VirtualChapter(
    val title: String,
    val sentences: List<SegmentedSentence>
)

/** Splits oversized chapters into bounded virtual chapters for smooth TTS buffering and UI navigation. */
object ChapterChunker {
    const val MAX_SENTENCES_PER_CHAPTER = 300

    fun splitIfLarge(title: String, sentences: List<SegmentedSentence>): List<VirtualChapter> {
        if (sentences.size <= MAX_SENTENCES_PER_CHAPTER) {
            return listOf(VirtualChapter(title, sentences))
        }

        val baseTitle = title.trim()
        return sentences.chunked(MAX_SENTENCES_PER_CHAPTER).mapIndexed { index, chunk ->
            val part = index + 1
            val chunkTitle = if (baseTitle.isBlank()) "Phần $part" else "$baseTitle — Phần $part"
            VirtualChapter(chunkTitle, chunk)
        }
    }
}
