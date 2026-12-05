package com.local.ttsreader.text

import com.local.ttsreader.data.db.PronunciationRuleEntity
import com.local.ttsreader.data.prefs.CleanupOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextPipelineTest {

    @Test
    fun clean_stripsUrlsControlCharsAndUnwrapsBrokenLines_preservingParagraphs() {
        val decomposed = "Ho\u0300a bi\u0300nh" // Hòa bình in NFD
        val raw = buildString {
            append("\uFEFF$decomposed\u200B trên\u0007\r\n")
            append("một   trang   sách.\r\n")
            append("Xem thêm tại https://example.com/a/b?x=1&y=2 và www.test.vn nhé.\r\n")
            append("\r\n")
            append("-----\r\n")
            append("====\r\n")
            append("\r\n")
            append("Đoạn   hai\t\tcó\n")
            append("dòng ngắt giữa chừng.")
        }

        val paragraphs = TextCleaner.clean(raw, CleanupOptions())

        assertEquals(
            listOf(
                "Hòa bình trên một trang sách. Xem thêm tại và nhé.",
                "Đoạn hai có dòng ngắt giữa chừng."
            ),
            paragraphs
        )

        val keepUrlsAndLines = TextCleaner.clean(
            "Dòng 1 https://a.b\nDòng 2\n\nĐoạn 2",
            CleanupOptions(stripUrls = false, unwrapLines = false, stripControlChars = false)
        )
        assertEquals(listOf("Dòng 1 https://a.b\nDòng 2", "Đoạn 2"), keepUrlsAndLines)
    }

    @Test
    fun clean_whitespaceOrPunctuationOnly_returnsEmptyList() {
        val inputs = listOf(
            "",
            "   \n\t\r\n   ",
            "\u200B\u200C\uFEFF\u0007",
            "--- ... ! ? , ; : () [] \"\" ''",
            "=====\n-----\n~~~~~\n*****"
        )

        for (input in inputs) {
            assertEquals("Expected empty list for: $input", emptyList<String>(), TextCleaner.clean(input, CleanupOptions()))
        }
    }

    @Test
    fun clean_stripsSceneBreaksAdjacentToStoryLines() {
        val raw = "Hết cảnh một.\n***\n* * *\n• • •\nSang cảnh hai."
        assertEquals(listOf("Hết cảnh một.", "Sang cảnh hai."), TextCleaner.clean(raw, CleanupOptions()))
    }

    @Test
    fun splitParagraphs_preservesQuotesBracketsAndVietnameseAbbreviations() {
        val p0 = "Anh hỏi: \"Đi đâu? Mấy giờ về?\", ở TP. Hồ Chí Minh lúc 3.5 giờ."
        val p1 = "ThS. Nguyễn và Dr. Smith (xem mục [1.2] — v.v.) nói don't worry! Họ đi rồi…” Đúng vậy."

        val result = SentenceSplitter.splitParagraphs(listOf(p0, "---", p1))

        assertEquals(
            listOf(
                SegmentedSentence(0, p0),
                SegmentedSentence(2, "ThS. Nguyễn và Dr. Smith (xem mục [1.2] — v.v.) nói don't worry!"),
                SegmentedSentence(2, "Họ đi rồi…”"),
                SegmentedSentence(2, "Đúng vậy.")
            ),
            result
        )
    }

    @Test
    fun chapterChunker_splits1000SentencesInto4VirtualChaptersMax300Each() {
        val sentences = (1..1000).map { i ->
            SegmentedSentence(paragraphIndex = i / 5, text = "Câu số $i.")
        }

        val chapters = ChapterChunker.splitIfLarge("Chương 1", sentences)

        assertEquals(4, chapters.size)
        assertEquals("Chương 1 — Phần 1", chapters[0].title)
        assertEquals(300, chapters[0].sentences.size)
        assertEquals("Chương 1 — Phần 2", chapters[1].title)
        assertEquals(300, chapters[1].sentences.size)
        assertEquals("Chương 1 — Phần 3", chapters[2].title)
        assertEquals(300, chapters[2].sentences.size)
        assertEquals("Chương 1 — Phần 4", chapters[3].title)
        assertEquals(100, chapters[3].sentences.size)
        assertTrue(chapters.all { it.sentences.size <= ChapterChunker.MAX_SENTENCES_PER_CHAPTER })

        val small = sentences.take(ChapterChunker.MAX_SENTENCES_PER_CHAPTER)
        val single = ChapterChunker.splitIfLarge("Ngắn", small)
        assertEquals(1, single.size)
        assertEquals("Ngắn", single[0].title)
        assertEquals(300, single[0].sentences.size)

        val untitledSplit = ChapterChunker.splitIfLarge("   ", sentences.take(301))
        assertEquals(listOf("Phần 1", "Phần 2"), untitledSplit.map { it.title })
    }

    @Test
    fun pronunciationProcessor_validatesMalformedOrEmptyRegex_andSkipsSafelyAtRuntime() {
        assertNotNull(PronunciationProcessor.validateRule("", isRegex = false))
        assertNotNull(PronunciationProcessor.validateRule("   ", isRegex = true))
        assertNotNull(PronunciationProcessor.validateRule("[unclosed", isRegex = true))

        assertNull(PronunciationProcessor.validateRule("[unclosed", isRegex = false))
        assertNull(PronunciationProcessor.validateRule("\\bAI\\b", isRegex = true))

        val rules = listOf(
            PronunciationRuleEntity(id = 1, pattern = "[unclosed", replacement = "BAD", isRegex = true, sortOrder = 0),
            PronunciationRuleEntity(id = 2, pattern = "AI", replacement = "ây ai", isRegex = false, ignoreCase = false, sortOrder = 1)
        )

        val output = PronunciationProcessor.apply("Học AI cùng [unclosed.", rules)
        assertEquals("Học ây ai cùng [unclosed.", output)
    }

    @Test
    fun pronunciationProcessor_appliesPlainAndRegexRulesInSortOrder_withoutMutatingSource() {
        val source = "Dùng TTS và tts, 2025."
        val rules = listOf(
            PronunciationRuleEntity(
                id = 1,
                pattern = "Tê tê ét",
                replacement = "Ti ti ét",
                isRegex = false,
                ignoreCase = false,
                isEnabled = true,
                sortOrder = 20
            ),
            PronunciationRuleEntity(
                id = 2,
                pattern = "\\btts\\b",
                replacement = "Tê tê ét",
                isRegex = true,
                ignoreCase = true,
                isEnabled = true,
                sortOrder = 10
            ),
            PronunciationRuleEntity(
                id = 3,
                pattern = "2025",
                replacement = "hai nghìn không trăm hai lăm",
                isRegex = false,
                isEnabled = false,
                sortOrder = 5
            )
        )

        val output = PronunciationProcessor.apply(source, rules)

        assertEquals("Dùng Ti ti ét và Ti ti ét, 2025.", output)
        assertEquals("Dùng TTS và tts, 2025.", source)
    }

    @Test
    fun pronunciationProcessor_wholeWordRule_neverCorruptsVietnameseCompoundWords() {
        val rules = listOf(
            PronunciationRuleEntity(
                id = 1,
                pattern = "AI",
                replacement = "ây ai",
                isRegex = false,
                ignoreCase = true,
                wholeWord = true,
                sortOrder = 1
            )
        )
        val input = "Ngày mai bài toán sai, nhưng ai cũng học AI và (AI)."
        val output = PronunciationProcessor.apply(input, rules)
        assertEquals("Ngày mai bài toán sai, nhưng ây ai cũng học ây ai và (ây ai).", output)
    }

    @Test
    fun splitParagraphs_handlesUnbalancedQuotes_andVietnameseAbbreviations() {
        val unbalanced = "Cô nói: \"Mở cửa ra! Rồi đi vào."
        val abbrev = "Tại p. Bến Nghé, q. 1, bs. Lan và ubnd. đã họp xong. Câu tiếp theo."

        val result = SentenceSplitter.splitParagraphs(listOf(unbalanced, abbrev))
        assertEquals(
            listOf(
                SegmentedSentence(0, "Cô nói: \"Mở cửa ra!"),
                SegmentedSentence(0, "Rồi đi vào."),
                SegmentedSentence(1, "Tại p. Bến Nghé, q. 1, bs. Lan và ubnd. đã họp xong."),
                SegmentedSentence(1, "Câu tiếp theo.")
            ),
            result
        )
    }
}
