package com.local.ttsreader.text

/**
 * Normalizes Vietnamese story/book text (Roman numerals, dates, times, currency, units,
 * abbreviations, and numbers) into spoken Vietnamese words for Piper VITS synthesis.
 */
object VietnameseTextNormalizer {

    private val DIGITS = arrayOf(
        "không", "một", "hai", "ba", "bốn", "năm", "sáu", "bảy", "tám", "chín"
    )
    private val SCALES = arrayOf("", "nghìn", "triệu", "tỷ")

    private val ROMAN_CONTEXT_REGEX = Regex(
        """(?<![\p{L}\p{N}])(?i:(Chương|Phần|Quyển|Tập|Hồi|Mục|Đoạn|Thế kỷ|Vua|Hoàng đế|Quận|Cấp|Loại))\s+([IVXLCDM]+)(?![\p{L}\p{N}])"""
    )

    private val FULL_DATE_REGEX = Regex(
        """(?<![\p{N}/.\-])(\d{1,2})[/-](\d{1,2})[/-](\d{4})(?![\p{N}/.\-])"""
    )

    private val SHORT_DATE_REGEX = Regex(
        """(?<![\p{L}\p{N}])(?i:(ngày|hôm|sáng|chiều|tối|đêm|mùng|từ|đến|vào))\s+(\d{1,2})/(\d{1,2})(?![\p{N}/.\-])"""
    )

    private val TIME_H_REGEX = Regex(
        """(?<![\p{L}\p{N}])(\d{1,2})(?:[hH](\d{2})?|[gG](\d{2}))(?![\p{L}\p{N}])"""
    )

    private val TIME_COLON_REGEX = Regex(
        """(?<![\p{N}:])(\d{1,2}):(\d{2})(?![\p{N}:])"""
    )

    private val VND_REGEX = Regex(
        """(?<![\p{L}\p{N}])(\d+(?:[.,]\d+)*)\s*(?i:vnđ|vnd|đồng|đ)(?![\p{L}\p{N}])"""
    )

    private val DOLLAR_POST_REGEX = Regex(
        """(?<![\p{L}\p{N}])(\d+(?:[.,]\d+)*)\s*(?:\$|(?i:usd))(?![\p{L}\p{N}])"""
    )

    private val DOLLAR_PRE_REGEX = Regex(
        """(?<![\p{L}\p{N}])\$\s*(\d+(?:[.,]\d+)*)(?![\p{L}\p{N}])"""
    )

    private val PERCENT_REGEX = Regex(
        """(?<![\p{L}\p{N}])(\d+(?:[.,]\d+)*)\s*%"""
    )

    private val UNIT_REGEX = Regex(
        """(?<![\p{L}\p{N}])(\d+(?:[.,]\d+)*)\s*(km/h|km|cm|mm|kg|°\s*C)(?![\p{L}\p{N}])""",
        RegexOption.IGNORE_CASE
    )

    private val STANDALONE_METER_GRAM_REGEX = Regex(
        """(?<![\p{L}\p{N}])(\d+(?:[.,]\d+)*)\s+(m|g)(?![\p{L}\p{N}])"""
    )

    private val RANGE_REGEX = Regex(
        """(?<![\p{L}\p{N}\-–])(\d+)[-–](\d+)(?![\p{L}\p{N}\-–])"""
    )

    private val ABBREV_TPHCM = Regex("""(?<![\p{L}\p{N}])TP\.\s*HCM(?![\p{L}\p{N}])""")
    private val ABBREV_TP = Regex("""(?<![\p{L}\p{N}])TP\.(?!\p{L})""")
    private val ABBREV_NXB = Regex("""(?<![\p{L}\p{N}])NXB(?![\p{L}\p{N}])""")
    private val ABBREV_UBND = Regex("""(?<![\p{L}\p{N}])UBND(?![\p{L}\p{N}])""")
    private val ABBREV_PGS = Regex("""(?<![\p{L}\p{N}])PGS\.(?!\p{L})""")
    private val ABBREV_GS = Regex("""(?<![\p{L}\p{N}])GS\.(?!\p{L})""")
    private val ABBREV_THS = Regex("""(?<![\p{L}\p{N}])ThS\.(?!\p{L})""")
    private val ABBREV_TS = Regex("""(?<![\p{L}\p{N}])TS\.(?!\p{L})""")
    private val ABBREV_BS = Regex("""(?<![\p{L}\p{N}])BS\.(?!\p{L})""")
    private val ABBREV_KS = Regex("""(?<![\p{L}\p{N}])KS\.(?!\p{L})""")
    private val ABBREV_VV = Regex("""(?<![\p{L}\p{N}])(?i:v\.v\.)(?!\p{L})""")

    private val NEGATIVE_SIGN_REGEX = Regex("""(?<![\p{L}\p{N}])-(?=\d)""")
    private val NUMBER_TOKEN_REGEX = Regex("""(?<![\p{L}\p{N}])\d+(?:[.,]\d+)*(?![\p{L}\p{N}])""")
    private val MULTI_SPACE_REGEX = Regex("""[ \t]{2,}""")

    fun normalize(text: String): String {
        if (text.isBlank()) return text
        var out = text

        out = ROMAN_CONTEXT_REGEX.replace(out) { m ->
            val label = m.groupValues[1]
            val roman = m.groupValues[2]
            val value = parseStrictRoman(roman)
            if (value != null) "$label ${readInteger(value.toLong())}" else m.value
        }

        out = FULL_DATE_REGEX.replace(out) { m ->
            val day = m.groupValues[1].toIntOrNull()
            val month = m.groupValues[2].toIntOrNull()
            val year = m.groupValues[3].toIntOrNull()
            if (day != null && month != null && year != null &&
                day in 1..31 && month in 1..12 && year in 1000..2999
            ) {
                "${readInteger(day.toLong())} tháng ${readInteger(month.toLong())} năm ${readInteger(year.toLong())}"
            } else {
                m.value
            }
        }

        out = SHORT_DATE_REGEX.replace(out) { m ->
            val cue = m.groupValues[1]
            val day = m.groupValues[2].toIntOrNull()
            val month = m.groupValues[3].toIntOrNull()
            if (day != null && month != null && day in 1..31 && month in 1..12) {
                "$cue ${readInteger(day.toLong())} tháng ${readInteger(month.toLong())}"
            } else {
                m.value
            }
        }

        out = TIME_H_REGEX.replace(out) { m ->
            val hour = m.groupValues[1].toIntOrNull()
            val minStr = m.groupValues[2].ifEmpty { m.groupValues[3] }
            val minute = if (minStr.isEmpty()) null else minStr.toIntOrNull()
            if (hour != null && hour in 0..23 && (minute == null || minute in 0..59)) {
                formatTime(hour, minute)
            } else {
                m.value
            }
        }

        out = TIME_COLON_REGEX.replace(out) { m ->
            val hour = m.groupValues[1].toIntOrNull()
            val minute = m.groupValues[2].toIntOrNull()
            if (hour != null && minute != null && hour in 0..23 && minute in 0..59) {
                formatTime(hour, minute)
            } else {
                m.value
            }
        }

        out = VND_REGEX.replace(out) { m -> "${readNumberToken(m.groupValues[1])} đồng" }
        out = DOLLAR_POST_REGEX.replace(out) { m -> "${readNumberToken(m.groupValues[1])} đô la" }
        out = DOLLAR_PRE_REGEX.replace(out) { m -> "${readNumberToken(m.groupValues[1])} đô la" }
        out = PERCENT_REGEX.replace(out) { m -> "${readNumberToken(m.groupValues[1])} phần trăm" }

        out = UNIT_REGEX.replace(out) { m ->
            val num = readNumberToken(m.groupValues[1])
            val unitWord = when (m.groupValues[2].replace(" ", "").lowercase()) {
                "km/h" -> "ki lô mét trên giờ"
                "km" -> "ki lô mét"
                "cm" -> "xăng ti mét"
                "mm" -> "mi li mét"
                "kg" -> "ki lô gam"
                "°c" -> "độ xê"
                else -> m.groupValues[2]
            }
            "$num $unitWord"
        }

        out = STANDALONE_METER_GRAM_REGEX.replace(out) { m ->
            val num = readNumberToken(m.groupValues[1])
            val unitWord = if (m.groupValues[2] == "m") "mét" else "gam"
            "$num $unitWord"
        }

        out = RANGE_REGEX.replace(out) { m ->
            "${readNumberToken(m.groupValues[1])} đến ${readNumberToken(m.groupValues[2])}"
        }

        out = ABBREV_TPHCM.replace(out, "Thành phố Hồ Chí Minh")
        out = ABBREV_TP.replace(out, "Thành phố")
        out = ABBREV_NXB.replace(out, "Nhà xuất bản")
        out = ABBREV_UBND.replace(out, "Ủy ban nhân dân")
        out = ABBREV_PGS.replace(out, "Phó giáo sư")
        out = ABBREV_GS.replace(out, "Giáo sư")
        out = ABBREV_THS.replace(out, "Thạc sĩ")
        out = ABBREV_TS.replace(out, "Tiến sĩ")
        out = ABBREV_BS.replace(out, "Bác sĩ")
        out = ABBREV_KS.replace(out, "Kỹ sư")
        out = ABBREV_VV.replace(out, "vân vân")

        out = NEGATIVE_SIGN_REGEX.replace(out, "âm ")
        out = NUMBER_TOKEN_REGEX.replace(out) { m -> readNumberToken(m.value) }

        return MULTI_SPACE_REGEX.replace(out, " ").trim()
    }

    private fun formatTime(hour: Int, minute: Int?): String {
        val hourWords = readInteger(hour.toLong())
        return when {
            minute == null || minute == 0 -> "$hourWords giờ"
            minute < 10 -> "$hourWords giờ linh ${readInteger(minute.toLong())}"
            else -> "$hourWords giờ ${readInteger(minute.toLong())}"
        }
    }

    internal fun readNumberToken(token: String): String {
        // Thousands-grouped integer like 1.500 or 2.500.000
        if (token.matches(Regex("""\d{1,3}(?:\.\d{3})+"""))) {
            return readIntegerDigits(token.replace(".", ""))
        }

        // Vietnamese formatted number with thousands dots and decimal comma: 1.500,25
        val commaIdx = token.indexOf(',')
        if (commaIdx > 0 && commaIdx == token.lastIndexOf(',')) {
            val intPart = token.substring(0, commaIdx)
            val fracPart = token.substring(commaIdx + 1)
            if (intPart.matches(Regex("""\d+|\d{1,3}(?:\.\d{3})+""")) && fracPart.matches(Regex("""\d+"""))) {
                val cleanInt = intPart.replace(".", "")
                return "${readIntegerDigits(cleanInt)} phẩy ${readDecimalFraction(fracPart)}"
            }
        }

        // Simple decimal with single dot not matching 3-digit thousands group, e.g. 3.5 or 12.25
        val dotIdx = token.indexOf('.')
        if (dotIdx > 0 && dotIdx == token.lastIndexOf('.')) {
            val intPart = token.substring(0, dotIdx)
            val fracPart = token.substring(dotIdx + 1)
            if (intPart.matches(Regex("""\d+""")) && fracPart.matches(Regex("""\d+"""))) {
                return "${readIntegerDigits(intPart)} phẩy ${readDecimalFraction(fracPart)}"
            }
        }

        // Plain integer
        if (token.all(Char::isDigit)) {
            return readIntegerDigits(token)
        }

        // Fallback (e.g. version numbers 1.2.3)
        return token.split('.', ',').joinToString(" chấm ") { part ->
            if (part.all(Char::isDigit)) readIntegerDigits(part) else part
        }
    }

    private fun readDecimalFraction(frac: String): String {
        if (frac.length > 3 || frac.startsWith("0")) {
            return frac.map { DIGITS[it - '0'] }.joinToString(" ")
        }
        return readIntegerDigits(frac)
    }

    private fun readIntegerDigits(digits: String): String {
        if (digits.isEmpty()) return ""
        if (digits.length >= 2 && digits.startsWith("0")) {
            return digits.map { DIGITS[it - '0'] }.joinToString(" ")
        }
        val parsed = digits.toLongOrNull()
        if (parsed == null || digits.length > 12) {
            return digits.map { DIGITS[it - '0'] }.joinToString(" ")
        }
        return readInteger(parsed)
    }

    internal fun readInteger(number: Long): String {
        if (number == 0L) return DIGITS[0]
        if (number < 0L) return "âm ${readInteger(-number)}"

        val groups = ArrayList<Int>(4)
        var n = number
        while (n > 0L) {
            groups.add((n % 1000L).toInt())
            n /= 1000L
        }

        val parts = ArrayList<String>()
        for (idx in groups.lastIndex downTo 0) {
            val g = groups[idx]
            if (g == 0) continue
            val full = idx < groups.lastIndex
            parts.add(readThreeDigits(g, full))
            val scale = SCALES.getOrElse(idx) { "" }
            if (scale.isNotEmpty()) parts.add(scale)
        }
        return parts.joinToString(" ")
    }

    private fun readThreeDigits(n: Int, full: Boolean): String {
        val hundreds = n / 100
        val tens = (n % 100) / 10
        val units = n % 10
        val parts = ArrayList<String>(5)

        if (full || hundreds > 0) {
            parts.add(DIGITS[hundreds])
            parts.add("trăm")
        }

        when {
            tens > 1 -> {
                parts.add(DIGITS[tens])
                parts.add("mươi")
                when (units) {
                    1 -> parts.add("mốt")
                    4 -> parts.add("tư")
                    5 -> parts.add("lăm")
                    in 2..9 -> parts.add(DIGITS[units])
                }
            }
            tens == 1 -> {
                parts.add("mười")
                when (units) {
                    5 -> parts.add("lăm")
                    in 1..9 -> parts.add(DIGITS[units])
                }
            }
            else -> {
                if (units > 0) {
                    if (full || hundreds > 0) {
                        parts.add("linh")
                    }
                    parts.add(DIGITS[units])
                }
            }
        }
        return parts.joinToString(" ")
    }

    internal fun parseStrictRoman(roman: String): Int? {
        if (roman.isEmpty()) return null
        var total = 0
        var prev = 0
        for (i in roman.lastIndex downTo 0) {
            val value = when (roman[i]) {
                'I' -> 1
                'V' -> 5
                'X' -> 10
                'L' -> 50
                'C' -> 100
                'D' -> 500
                'M' -> 1000
                else -> return null
            }
            if (value < prev) total -= value else total += value
            prev = value
        }
        if (total !in 1..3999) return null
        return if (toRoman(total) == roman) total else null
    }

    private fun toRoman(num: Int): String {
        val values = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val symbols = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var n = num
        val sb = StringBuilder()
        for (i in values.indices) {
            while (n >= values[i]) {
                n -= values[i]
                sb.append(symbols[i])
            }
        }
        return sb.toString()
    }
}
