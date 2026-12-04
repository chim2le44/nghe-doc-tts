package com.local.ttsreader.tts

import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

object VieNeuAudioPost {

    const val DEFAULT_SAMPLE_RATE = 24_000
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
        speed: Float = 1.0f
    ): Int {
        val speedScale = 1f / sqrt(speed.coerceIn(0.5f, 3.0f))
        val target = (gap.silenceSeconds * speedScale * sampleRate).toInt()
        return maxOf(0, target - prevTailSilence - nextLeadSilence)
    }

    fun pausePadSamples(
        prev: FloatArray,
        next: FloatArray,
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        gap: GapType,
        speed: Float = 1.0f
    ): Int {
        val (prevLead, prevTailRaw) = edgeSilence(prev, sampleRate)
        val prevTail = if (prevLead >= prev.size) prev.size else prevTailRaw
        val (nextLead, _) = edgeSilence(next, sampleRate)
        return pausePadSamplesFromEdges(prevTail, nextLead, sampleRate, gap, speed)
    }
}
