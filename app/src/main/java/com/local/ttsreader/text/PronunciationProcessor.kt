package com.local.ttsreader.text

import com.local.ttsreader.data.db.PronunciationRuleEntity
import java.util.regex.PatternSyntaxException

/** Validates and applies user-defined pronunciation replacement rules before TTS synthesis. */
object PronunciationProcessor {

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
                if (rule.isRegex) {
                    val options = if (rule.ignoreCase) setOf(RegexOption.IGNORE_CASE) else emptySet()
                    Regex(rule.pattern, options).replace(result, rule.replacement)
                } else {
                    result.replace(rule.pattern, rule.replacement, ignoreCase = rule.ignoreCase)
                }
            }.getOrDefault(result)
        }
        return result
    }
}
