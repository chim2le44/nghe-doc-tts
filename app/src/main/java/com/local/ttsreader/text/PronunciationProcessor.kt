package com.local.ttsreader.text

import com.local.ttsreader.data.db.PronunciationRuleEntity
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.PatternSyntaxException

/** Validates and applies user-defined pronunciation replacement rules before TTS synthesis. */
object PronunciationProcessor {

    private const val MAX_REGEX_CACHE_SIZE = 256

    private data class RegexCacheKey(
        val pattern: String,
        val isRegex: Boolean,
        val ignoreCase: Boolean,
        val wholeWord: Boolean
    )

    private val regexCache = ConcurrentHashMap<RegexCacheKey, Regex>()

    fun validateRule(pattern: String, isRegex: Boolean): String? {
        if (pattern.isBlank()) {
            return "Mẫu thay thế không được để trống"
        }
        if (isRegex) {
            try {
                Regex(pattern)
            } catch (_: PatternSyntaxException) {
                return "Biểu thức chính quy (Regex) không hợp lệ"
            }
        }
        return null
    }

    fun apply(text: String, rules: List<PronunciationRuleEntity>): String {
        if (text.isEmpty() || rules.isEmpty()) return text

        var result = text
        val activeRules = rules.asSequence()
            .filter { it.isEnabled && it.pattern.isNotEmpty() }
            .sortedBy { it.sortOrder }

        for (rule in activeRules) {
            result = runCatching {
                when {
                    rule.isRegex || rule.wholeWord -> {
                        val regex = getOrCompileRegex(rule)
                        if (rule.isRegex) {
                            regex.replace(result, rule.replacement)
                        } else {
                            regex.replace(result) { rule.replacement }
                        }
                    }
                    else -> result.replace(rule.pattern, rule.replacement, ignoreCase = rule.ignoreCase)
                }
            }.getOrDefault(result)
        }
        return result
    }

    private fun getOrCompileRegex(rule: PronunciationRuleEntity): Regex {
        val key = RegexCacheKey(
            pattern = rule.pattern,
            isRegex = rule.isRegex,
            ignoreCase = rule.ignoreCase,
            wholeWord = rule.wholeWord
        )
        regexCache[key]?.let { return it }

        val options = if (rule.ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
        val compiled = if (rule.isRegex) {
            Regex(rule.pattern, options)
        } else {
            val escaped = Regex.escape(rule.pattern)
            Regex("(?<![\\p{L}\\p{N}_])$escaped(?![\\p{L}\\p{N}_])", options)
        }
        if (regexCache.size >= MAX_REGEX_CACHE_SIZE) {
            regexCache.clear()
        }
        regexCache.putIfAbsent(key, compiled)
        return regexCache[key] ?: compiled
    }
}
