package com.local.ttsreader.tts

import kotlin.math.abs

enum class GapType(val silenceSeconds: Float) {
    PARA(0.70f),
    SENTENCE(0.50f),
    MINOR(0.30f)
}

data class ChunkSpec(
    val text: String,
    val gapAfter: GapType?
)

object VieNeuChunker {

    const val DEFAULT_MAX_CHARS = 140
    const val DEFAULT_MIN_CHUNK_CHARS = 20

    private val RE_NEWLINE = Regex("""[\r\n]+""")
    private val RE_TOKEN_KEEP_EN = Regex("""[^\s<]*(?:<en>.*?</en>[^\s<]*)+|\S+""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val RE_EMOTION_TOKEN = Regex("""<\|emotion_\d+\|>""")
    private val RE_WHITESPACE = Regex("""\s+""")

    private val OPEN_TO_CLOSE = mapOf(
        '(' to ')',
        '[' to ']',
        '{' to '}',
        '“' to '”',
        '«' to '»',
        '‘' to '’',
        '‹' to '›',
        '「' to '」',
        '『' to '』'
    )
    private val CLOSING_CHARS = OPEN_TO_CLOSE.values.toSet()
    private val TRAILING_CLOSE = CLOSING_CHARS + setOf('"', '\'', '’', '”')
    private val SENTENCE_END_CHARS = setOf('.', '!', '?', '…')
    private val MINOR_PUNCT_CHARS = setOf(',', ';', ':', '-', '–', '—')
    private val TERMINAL_PUNC_NORM = setOf(',', '.', '!', '?', '…')

    private val CONN_WORDS = setOf(
        "và", "nhưng", "hoặc", "song", "rồi", "nên", "vì", "nếu", "khi", "để", "do", "bởi"
    )
    private val CONN_PAIRS = setOf(
        "sau" to "khi",
        "trước" to "khi",
        "trong" to "khi",
        "mỗi" to "khi",
        "đến" to "khi",
        "tới" to "khi",
        "cho" to "nên",
        "cho" to "đến",
        "bởi" to "vì",
        "nếu" to "như",
        "tuy" to "nhiên",
        "thế" to "nhưng",
        "vì" to "vậy",
        "vì" to "thế",
        "do" to "đó",
        "sau" to "đó"
    )
    private val NUMBER_WORDS = setOf(
        "không", "một", "mốt", "hai", "ba", "bốn", "tư", "năm", "lăm", "sáu", "bảy",
        "tám", "chín", "mười", "mươi", "trăm", "nghìn", "ngàn", "triệu", "tỷ", "tỉ",
        "linh", "lẻ", "phẩy", "chấm"
    )
    private const val CONN_STRIP_CHARS = "\"'“”‘’()[]«»…"

    fun stripNonBmp(text: String): String {
        if (text.isEmpty()) return ""
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (!Character.isSurrogate(ch) && ch != '\u0000') {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun defaultPuncNorm(text: String): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        val words = trimmed.split(RE_WHITESPACE).filter { it.isNotEmpty() }
        if (words.size < 5) {
            val stripped = trimmed.trimEnd { it in ",;:.!?…" }
            return if (stripped.isEmpty()) "." else "$stripped."
        }
        val lastEffective = trimmed.trimEnd { it in TRAILING_CLOSE }.lastOrNull()
        return if (lastEffective != null && lastEffective in TERMINAL_PUNC_NORM) {
            trimmed
        } else {
            "$trimmed."
        }
    }

    fun chunk(
        text: String,
        maxChars: Int = DEFAULT_MAX_CHARS,
        minChunkChars: Int = DEFAULT_MIN_CHUNK_CHARS,
        normalize: (String) -> String = { it.trim() },
        puncNorm: (String) -> String = ::defaultPuncNorm
    ): List<ChunkSpec> {
        val safeInput = stripNonBmp(text)
        if (safeInput.isBlank()) return emptyList()

        val rawChunks = mutableListOf<String>()
        val paraGapBefore = mutableListOf<Boolean>()

        for (rawPara in RE_NEWLINE.split(safeInput)) {
            if (rawPara.isBlank()) continue
            val normalized = stripNonBmp(normalize(rawPara)).trim()
            if (normalized.isBlank() || (!normalized.any(Char::isLetterOrDigit) && !normalized.contains("<|emotion_"))) {
                continue
            }
            val sentences = splitIntoSentences(normalized)
            val packed = packSentencesIntoChunks(sentences, maxChars)
            var firstInPara = true
            for (piece in packed) {
                val finalized = stripNonBmp(puncNorm(piece)).trim()
                if (finalized.isNotEmpty()) {
                    rawChunks.add(finalized)
                    if (rawChunks.size > 1) {
                        paraGapBefore.add(firstInPara)
                    }
                    firstInPara = false
                }
            }
        }

        if (rawChunks.isEmpty()) return emptyList()

        val gaps = MutableList(rawChunks.size - 1) { idx ->
            if (paraGapBefore[idx]) GapType.PARA else classifyGap(rawChunks[idx])
        }

        mergeShortChunks(rawChunks, gaps, minChunkChars, maxChars)

        return rawChunks.mapIndexed { idx, chunkText ->
            ChunkSpec(
                text = chunkText,
                gapAfter = if (idx < rawChunks.lastIndex) gaps[idx] else null
            )
        }
    }

    private fun splitIntoSentences(text: String): List<String> {
        val (firstPass, balanced) = scanSentences(text, quoteAware = true)
        return if (balanced) firstPass else scanSentences(text, quoteAware = false).first
    }

    private fun scanSentences(text: String, quoteAware: Boolean): Pair<List<String>, Boolean> {
        val out = mutableListOf<String>()
        val n = text.length
        val stack = mutableListOf<Char>()
        var inQuote = false
        var inEnTag = false
        var start = 0
        var i = 0

        while (i < n) {
            if (text.regionMatches(i, "<en>", 0, 4, ignoreCase = true)) {
                inEnTag = true
                i += 4
                continue
            }
            if (text.regionMatches(i, "</en>", 0, 5, ignoreCase = true)) {
                inEnTag = false
                i += 5
                continue
            }
            if (inEnTag) {
                i++
                continue
            }

            val ch = text[i]
            if (quoteAware && ch == '"') {
                inQuote = !inQuote
                i++
                continue
            }
            val expectedCloser = if (quoteAware) OPEN_TO_CLOSE[ch] else null
            if (expectedCloser != null) {
                stack.add(expectedCloser)
                i++
                continue
            }
            if (quoteAware && ch in CLOSING_CHARS) {
                val idx = stack.lastIndexOf(ch)
                if (idx >= 0) stack.removeAt(idx)
                i++
                continue
            }

            if (ch in SENTENCE_END_CHARS && stack.isEmpty() && !inQuote) {
                var j = i + 1
                while (j < n && text[j] in SENTENCE_END_CHARS) j++
                while (j < n && text[j] in TRAILING_CLOSE) j++

                val isDecimal = ch == '.' &&
                    i > 0 && text[i - 1].isDigit() &&
                    i + 1 < n && text[i + 1].isDigit()

                if (!isDecimal && (j >= n || text[j].isWhitespace())) {
                    val candidate = text.substring(start, j).trim()
                    if (candidate.isNotEmpty()) out.add(candidate)
                    start = j
                    i = j
                    continue
                }
                i = j
                continue
            }
            i++
        }

        if (start < n) {
            val tail = text.substring(start).trim()
            if (tail.isNotEmpty()) out.add(tail)
        }

        return out to (stack.isEmpty() && !inQuote)
    }

    private fun packSentencesIntoChunks(sentences: List<String>, maxChars: Int): List<String> {
        val result = mutableListOf<String>()
        var buffer = ""

        for (rawSentence in sentences) {
            val sentence = rawSentence.trim()
            if (sentence.isEmpty()) continue

            val effectiveLimit = effectiveMaxChars(sentence, maxChars)
            if (sentence.length > effectiveLimit) {
                if (buffer.isNotEmpty()) {
                    result.add(buffer)
                    buffer = ""
                }
                for (part in splitMinorPunctPreservingEn(sentence)) {
                    if (part.isEmpty()) continue
                    val partLimit = effectiveMaxChars(part, maxChars)
                    if (fits(buffer, part, partLimit)) {
                        buffer = if (buffer.isEmpty()) part else "$buffer $part"
                    } else {
                        if (buffer.isNotEmpty()) result.add(buffer)
                        buffer = part
                        if (buffer.length > partLimit) {
                            val pieces = splitLongPart(buffer, maxChars)
                            for (k in 0 until pieces.lastIndex) {
                                result.add(pieces[k])
                            }
                            buffer = pieces.lastOrNull().orEmpty()
                        }
                    }
                }
            } else {
                if (buffer.isNotEmpty() && !fits(buffer, sentence, effectiveLimit)) {
                    result.add(buffer)
                    buffer = sentence
                } else {
                    buffer = if (buffer.isEmpty()) sentence else "$buffer $sentence"
                }
            }
        }

        if (buffer.isNotEmpty()) {
            result.add(buffer)
        }
        return result
    }

    private fun effectiveMaxChars(text: String, maxChars: Int): Int {
        val last = text.trimEnd { it in TRAILING_CLOSE }.lastOrNull()
        return if (last != null && last in TERMINAL_PUNC_NORM) maxChars else (maxChars - 1).coerceAtLeast(1)
    }

    private fun fits(buffer: String, addition: String, maxChars: Int): Boolean {
        val len = if (buffer.isEmpty()) addition.length else buffer.length + 1 + addition.length
        return len <= maxChars
    }

    private fun splitMinorPunctPreservingEn(sentence: String): List<String> {
        val out = mutableListOf<String>()
        var start = 0
        var i = 0
        var inEnTag = false
        val n = sentence.length

        while (i < n) {
            if (sentence.regionMatches(i, "<en>", 0, 4, ignoreCase = true)) {
                inEnTag = true
                i += 4
                continue
            }
            if (sentence.regionMatches(i, "</en>", 0, 5, ignoreCase = true)) {
                inEnTag = false
                i += 5
                continue
            }
            if (!inEnTag && sentence[i] in MINOR_PUNCT_CHARS && i + 1 < n && sentence[i + 1].isWhitespace()) {
                val piece = sentence.substring(start, i + 1).trim()
                if (piece.isNotEmpty()) out.add(piece)
                var next = i + 1
                while (next < n && sentence[next].isWhitespace()) next++
                start = next
                i = next
                continue
            }
            i++
        }
        if (start < n) {
            val tail = sentence.substring(start).trim()
            if (tail.isNotEmpty()) out.add(tail)
        }
        return out
    }

    private fun splitLongPart(part: String, maxChars: Int): List<String> {
        // Reserve 1 char when puncNorm may append '.' so finalized chunks stay <= maxChars.
        val splitCap = (maxChars - 1).coerceAtLeast(1)
        val rawTokens = RE_TOKEN_KEEP_EN.findAll(part).map { it.value }.toList()
        if (rawTokens.isEmpty()) return emptyList()

        val tokens = mutableListOf<String>()
        for (tok in rawTokens) {
            val hasEn = tok.contains("<en>", ignoreCase = true)
            if (!hasEn && tok.length > splitCap) {
                var idx = 0
                while (idx < tok.length) {
                    val end = (idx + splitCap).coerceAtMost(tok.length)
                    tokens.add(tok.substring(idx, end))
                    idx = end
                }
            } else {
                tokens.add(tok)
            }
        }

        val minLeft = maxChars / 3
        val pieces = mutableListOf<String>()
        var start = 0
        while (start < tokens.size) {
            val rest = spanLength(tokens, start, tokens.size)
            val restCap = if (tokens.last().lastOrNull() in TERMINAL_PUNC_NORM) maxChars else splitCap
            if (rest <= restCap) {
                pieces.add(tokens.subList(start, tokens.size).joinToString(" "))
                break
            }
            val nPieces = (rest + splitCap - 1) / splitCap
            val end = balancedCut(tokens, start, rest.toDouble() / nPieces, splitCap, minLeft)
            pieces.add(tokens.subList(start, end).joinToString(" "))
            start = end
        }
        return pieces
    }

    private fun spanLength(tokens: List<String>, start: Int, end: Int): Int {
        if (end <= start) return 0
        var sum = end - start - 1
        for (i in start until end) sum += tokens[i].length
        return sum
    }

    private fun connKey(token: String): String =
        token.trim { it in CONN_STRIP_CHARS }.lowercase()

    private fun isNumberWord(token: String): Boolean {
        val key = connKey(token)
        return key in NUMBER_WORDS || (key.isNotEmpty() && key.all(Char::isDigit))
    }

    private fun balancedCut(
        tokens: List<String>,
        start: Int,
        target: Double,
        cap: Int,
        minLeft: Int
    ): Int {
        var bestNatDist = Double.MAX_VALUE
        var bestNatEnd = -1
        var bestPlainDist = Double.MAX_VALUE
        var bestPlainEnd = -1
        var endCap = start + 1

        for (j in (start + 1) until tokens.size) {
            val left = spanLength(tokens, start, j)
            if (left > cap) break
            endCap = j

            val key = connKey(tokens[j])
            val prev = connKey(tokens[j - 1])
            val next = if (j + 1 < tokens.size) connKey(tokens[j + 1]) else ""
            val dist = abs(left - target)
            val insidePair = (prev to key) in CONN_PAIRS
            val natural = (key in CONN_WORDS || (key to next) in CONN_PAIRS) && prev !in CONN_WORDS

            if (natural && !insidePair && left >= minLeft && dist < bestNatDist) {
                bestNatDist = dist
                bestNatEnd = j
            }
            val plainOk = !insidePair && !(isNumberWord(tokens[j - 1]) && isNumberWord(tokens[j]))
            if (plainOk && dist < bestPlainDist) {
                bestPlainDist = dist
                bestPlainEnd = j
            }
        }

        if (bestNatEnd != -1) return bestNatEnd
        if (bestPlainEnd != -1) return bestPlainEnd

        var end = endCap
        while (end > start + 1 && (connKey(tokens[end - 1]) to connKey(tokens[end])) in CONN_PAIRS) {
            end--
        }
        return end
    }

    private fun classifyGap(chunk: String): GapType {
        val trimmed = chunk.trimEnd { it.isWhitespace() || it in TRAILING_CLOSE }
        val last = trimmed.lastOrNull()
        return if (last != null && last in SENTENCE_END_CHARS) GapType.SENTENCE else GapType.MINOR
    }

    private fun effectiveLength(chunk: String): Int =
        RE_EMOTION_TOKEN.replace(chunk, "").trim().length

    private fun mergeShortChunks(
        chunks: MutableList<String>,
        gaps: MutableList<GapType>,
        minChunkChars: Int,
        maxChars: Int
    ) {
        while (chunks.size > 1) {
            var shortestIdx = -1
            var shortestLen = Int.MAX_VALUE
            for (i in chunks.indices) {
                val len = effectiveLength(chunks[i])
                if (len >= minChunkChars || len >= shortestLen) continue
                val canRight = i < chunks.lastIndex && chunks[i].length + 1 + chunks[i + 1].length <= maxChars
                val canLeft = i > 0 && chunks[i - 1].length + 1 + chunks[i].length <= maxChars
                if (canRight || canLeft) {
                    shortestLen = len
                    shortestIdx = i
                }
            }
            if (shortestIdx == -1) break

            val canMergeRight = shortestIdx < chunks.lastIndex &&
                chunks[shortestIdx].length + 1 + chunks[shortestIdx + 1].length <= maxChars
            val canMergeLeft = shortestIdx > 0 &&
                chunks[shortestIdx - 1].length + 1 + chunks[shortestIdx].length <= maxChars
            val mergeRight = when {
                canMergeRight && !canMergeLeft -> true
                !canMergeRight && canMergeLeft -> false
                else -> {
                    val rightNonPara = gaps[shortestIdx] != GapType.PARA
                    val leftNonPara = gaps[shortestIdx - 1] != GapType.PARA
                    when {
                        rightNonPara != leftNonPara -> rightNonPara
                        chunks[shortestIdx + 1].length != chunks[shortestIdx - 1].length ->
                            chunks[shortestIdx + 1].length < chunks[shortestIdx - 1].length
                        else -> true
                    }
                }
            }

            if (mergeRight) {
                val right = chunks.removeAt(shortestIdx + 1)
                chunks[shortestIdx] = "${chunks[shortestIdx]} $right"
                gaps.removeAt(shortestIdx)
            } else {
                val curr = chunks.removeAt(shortestIdx)
                chunks[shortestIdx - 1] = "${chunks[shortestIdx - 1]} $curr"
                gaps.removeAt(shortestIdx - 1)
            }
        }
    }
}
