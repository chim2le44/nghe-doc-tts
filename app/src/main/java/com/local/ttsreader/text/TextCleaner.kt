package com.local.ttsreader.text

import com.local.ttsreader.data.prefs.CleanupOptions
import java.text.Normalizer

/** Normalizes raw text and extracts non-junk paragraphs according to [CleanupOptions]. */
object TextCleaner {

    private val CONTROL_CHARS_REGEX =
        Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\u200B-\\u200D\\uFEFF]")
    private val SCENE_BREAK_LINE_REGEX =
        Regex("(?m)^[ \\t]*(?:[*\\-=_~•·][ \\t]*){3,}[ \\t]*$")
    private val SEPARATOR_REGEX = Regex("[=\\-*_~]{4,}")
    private val URL_REGEX = Regex("(?:https?://\\S+|www\\.\\S+)", RegexOption.IGNORE_CASE)
    private val PARAGRAPH_SPLIT_REGEX = Regex("\\n\\s*\\n+")
    private val LINE_BREAK_REGEX = Regex("[ \\t]*\\n[ \\t]*")
    private val HORIZONTAL_SPACE_REGEX = Regex("[ \\t]+")

    fun clean(raw: String, options: CleanupOptions): List<String> {
        if (raw.isEmpty()) return emptyList()

        var text = Normalizer.normalize(raw, Normalizer.Form.NFC)
            .replace("\r\n", "\n")
            .replace('\r', '\n')

        if (options.stripControlChars) {
            text = CONTROL_CHARS_REGEX.replace(text, "")
            text = SCENE_BREAK_LINE_REGEX.replace(text, "")
            text = SEPARATOR_REGEX.replace(text, "")
        }

        if (options.stripUrls) {
            text = URL_REGEX.replace(text, "")
        }

        return PARAGRAPH_SPLIT_REGEX.split(text)
            .mapNotNull { paragraph ->
                val normalized = if (options.unwrapLines) {
                    LINE_BREAK_REGEX.replace(paragraph, " ")
                        .replace(HORIZONTAL_SPACE_REGEX, " ")
                        .trim()
                } else {
                    paragraph.lines()
                        .map { it.replace(HORIZONTAL_SPACE_REGEX, " ").trim() }
                        .filter { it.isNotEmpty() }
                        .joinToString("\n")
                }
                normalized.takeIf { it.any(Char::isLetterOrDigit) }
            }
    }
}
