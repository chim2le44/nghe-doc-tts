package com.local.ttsreader.tts

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

enum class GapType(val silenceSeconds: Float) {
    PARA(0.70f),
    SENTENCE(0.50f),
    MINOR(0.30f)
}

data class ChunkSpec(
    val text: String,
    val gapAfter: GapType?
)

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

object AudioPost {

    const val DEFAULT_SAMPLE_RATE = 22_050
    const val EDGE_THRESH_DB = -45.0f
    const val EDGE_KEEP_S = 0.04f
    const val EDGE_FADE_S = 0.005f

    private val THRESH_RATIO = 10f.pow(EDGE_THRESH_DB / 20f)
    private const val ABS_FLOOR = 1e-4f

    data class TrimmedAudio(
        val samples: FloatArray,
        val leadSilence: Int,
        val tailSilence: Int
    )

    fun edgeSilence(samples: FloatArray, sampleRate: Int = DEFAULT_SAMPLE_RATE): Pair<Int, Int> {
        if (samples.isEmpty()) return 0 to 0
        val hop = maxOf(1, sampleRate / 100)
        val nWin = samples.size / hop
        if (nWin == 0) return samples.size to 0

        val env = FloatArray(nWin)
        var peak = 0f
        for (w in 0 until nWin) {
            var sum = 0f
            val base = w * hop
            for (k in 0 until hop) {
                sum += abs(samples[base + k])
            }
            val mean = sum / hop
            env[w] = mean
            if (mean > peak) peak = mean
        }

        val threshold = maxOf(peak * THRESH_RATIO, ABS_FLOOR)
        var firstAbove = -1
        var lastAbove = -1
        for (w in 0 until nWin) {
            if (env[w] > threshold) {
                if (firstAbove == -1) firstAbove = w
                lastAbove = w
            }
        }

        if (firstAbove == -1) return samples.size to 0
        val lead = firstAbove * hop
        val tail = samples.size - (lastAbove + 1) * hop
        return lead to tail
    }

    fun trimAndFadeWithEdges(
        samples: FloatArray,
        sampleRate: Int = DEFAULT_SAMPLE_RATE
    ): TrimmedAudio {
        if (samples.isEmpty()) return TrimmedAudio(samples, 0, 0)
        val (lead, tail) = edgeSilence(samples, sampleRate)
        val keep = (EDGE_KEEP_S * sampleRate).toInt()
        val start = maxOf(0, lead - keep)
        val end = samples.size - maxOf(0, tail - keep)
        if (end <= start) return TrimmedAudio(FloatArray(0), 0, 0)

        val out = samples.copyOfRange(start, end)
        val fadeSamples = minOf((EDGE_FADE_S * sampleRate).toInt(), out.size / 2)
        if (fadeSamples > 0) {
            val denom = fadeSamples.toFloat()
            for (i in 0 until fadeSamples) {
                val gain = i / denom
                out[i] *= gain
                out[out.size - 1 - i] *= gain
            }
        }
        val (postLead, postTailRaw) = edgeSilence(out, sampleRate)
        val postTail = if (postLead >= out.size) out.size else postTailRaw
        return TrimmedAudio(out, postLead, postTail)
    }

    fun trimAndFade(samples: FloatArray, sampleRate: Int = DEFAULT_SAMPLE_RATE): FloatArray =
        trimAndFadeWithEdges(samples, sampleRate).samples

    fun pausePadSamplesFromEdges(
        prevTailSilence: Int,
        nextLeadSilence: Int,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        gap: GapType,
        speed: Float = 1.0f,
        targetSecondsOverride: Float? = null
    ): Int {
        val baseSeconds = targetSecondsOverride ?: gap.silenceSeconds
        if (baseSeconds <= 0f) return 0
        val speedScale = 1f / sqrt(speed.coerceIn(0.5f, 3.0f))
        val target = (baseSeconds * speedScale * sampleRate).toInt()
        return maxOf(0, target - prevTailSilence - nextLeadSilence)
    }
}
