package com.local.ttsreader.playback

import kotlin.math.ceil
import kotlin.math.roundToLong

/** Estimates remaining listening duration scaled by playback speed. */
object ListeningTimeEstimator {

    const val CHARS_PER_SECOND_AT_1X = 15.0

    fun estimateRemainingSeconds(
        totalChars: Int,
        totalSentences: Int,
        currentGlobalSentenceIndex: Int,
        isCompleted: Boolean,
        speed: Float
    ): Long {
        if (isCompleted || totalChars <= 0 || totalSentences <= 0) return 0L
        val clampedIndex = currentGlobalSentenceIndex.coerceIn(0, totalSentences)
        val remainingFraction = ((totalSentences - clampedIndex).toDouble() / totalSentences.toDouble())
            .coerceIn(0.0, 1.0)
        if (remainingFraction <= 0.0) return 0L

        val effectiveSpeed = (if (speed.isNaN()) 1.0f else speed).coerceIn(0.5f, 3.0f).toDouble()
        val remainingChars = totalChars.toDouble() * remainingFraction
        return ceil(remainingChars / (CHARS_PER_SECOND_AT_1X * effectiveSpeed)).roundToLong()
    }

    fun formatRemainingTime(seconds: Long, isCompleted: Boolean = false): String {
        if (isCompleted) return "Đã nghe xong"
        if (seconds <= 0L) return ""
        if (seconds < 60L) return "< 1 phút"
        val totalMinutes = ((seconds + 30L) / 60L).coerceAtLeast(1L)
        val hours = totalMinutes / 60L
        val minutes = totalMinutes % 60L
        return if (hours > 0L) {
            if (minutes > 0L) "~${hours}g ${minutes}p" else "~${hours}g"
        } else {
            "~$totalMinutes phút"
        }
    }
}
