package com.local.ttsreader.tts

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.JsonReader
import com.local.ttsreader.data.prefs.VieNeuQuality
import com.local.ttsreader.diag.AppLogger
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException

interface ChunkSynthesizer {
    val isLoaded: Boolean
    fun listPresetVoices(): List<VoiceInfo>
    fun normalizeAndChunk(text: String): List<ChunkSpec>
    fun synthesizeChunk(
        text: String,
        voiceId: String?,
        speed: Float,
        quality: VieNeuQuality,
        isCancelled: () -> Boolean
    ): FloatArray
    fun close()
}

private data class VieNeuModelConfig(
    val vocab: Map<String, Int>,
    val bosId: Int,
    val eosId: Int,
    val padId: Int,
    val flowFps: Double,
    val sampleRate: Int,
    val emotionTags: Map<String, String>
)

class VieNeuOnnxSynthesizer(private val modelDir: File) : ChunkSynthesizer {

    private val inferenceLock = Any()
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val config: VieNeuModelConfig
    private val presetStore: VieNeuPresetStore
    private val nullSpk: FloatArray
    private val nullStyle: FloatArray
    private val styleRows: Long
    private val styleCols: Long
    private val nullCtx: FloatArray
    private val nullCtxShape: LongArray
    private val nullMask = booleanArrayOf(true, true)

    private val textEncoder: OrtSession
    private val durationPredictor: OrtSession
    private val vectorEstimator: OrtSession
    private val codecDecoder: OrtSession
    private val nullCtxT: OnnxTensor
    private val nullMaskT: OnnxTensor
    private val nullSpkT: OnnxTensor
    private val nullStyleT: OnnxTensor
    private var seaG2pHandle: Long = 0L

    @Volatile
    private var closed: Boolean = false

    override val isLoaded: Boolean
        get() = !closed

    init {
        val loadStartMs = System.currentTimeMillis()
        var openedHandle = 0L
        var openedText: OrtSession? = null
        var openedDur: OrtSession? = null
        var openedVe: OrtSession? = null
        var openedDec: OrtSession? = null
        var createdNullCtxT: OnnxTensor? = null
        var createdNullMaskT: OnnxTensor? = null
        var createdNullSpkT: OnnxTensor? = null
        var createdNullStyleT: OnnxTensor? = null

        try {
            config = loadConfig(File(modelDir, "config.json"))
            val constants = NpzReader.read(File(modelDir, "constants.npz"))
            nullSpk = constants["null_spk"]
                ?: throw IllegalStateException("Thiếu null_spk trong constants.npz.")
            nullStyle = constants["null_style"]
                ?: throw IllegalStateException("Thiếu null_style trong constants.npz.")
            styleCols = 256L
            require(nullStyle.isNotEmpty() && nullStyle.size % 256 == 0) {
                "Kích thước null_style không hợp lệ (${nullStyle.size})."
            }
            styleRows = (nullStyle.size / 256).toLong()

            presetStore = VieNeuPresetStore.load(File(modelDir, "voices_v3_nano.json"))
            openedHandle = SeaG2pNative.open(File(modelDir, "sea_g2p.bin").absolutePath)
            seaG2pHandle = openedHandle

            val intraThreads = minOf(maxOf(Runtime.getRuntime().availableProcessors() / 2, 1), 2)
            OrtSession.SessionOptions().use { opts ->
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                opts.setIntraOpNumThreads(intraThreads)
                opts.setInterOpNumThreads(1)
                opts.addConfigEntry("session.intra_op.allow_spinning", "0")

                openedText = env.createSession(File(modelDir, "text_encoder.onnx").absolutePath, opts)
                openedDur = env.createSession(File(modelDir, "duration_predictor.onnx").absolutePath, opts)
                openedVe = env.createSession(File(modelDir, "vector_estimator.onnx").absolutePath, opts)
                openedDec = env.createSession(File(modelDir, "codec_decoder.onnx").absolutePath, opts)
            }

            textEncoder = openedText!!
            durationPredictor = openedDur!!
            vectorEstimator = openedVe!!
            codecDecoder = openedDec!!

            val nullIds = longArrayOf(config.bosId.toLong(), config.eosId.toLong())
            val (ctxData, ctxShape) = encodeTextContext(nullIds, nullStyle, styleRows, styleCols)
            nullCtx = ctxData
            nullCtxShape = ctxShape
            nullMask[0] = config.bosId != config.padId
            nullMask[1] = config.eosId != config.padId

            createdNullCtxT = OnnxTensor.createTensor(env, FloatBuffer.wrap(nullCtx), nullCtxShape)
            createdNullMaskT = OnnxTensor.createTensor(env, Array(1) { nullMask })
            createdNullSpkT = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(nullSpk),
                longArrayOf(1L, nullSpk.size.toLong())
            )
            createdNullStyleT = OnnxTensor.createTensor(
                env,
                FloatBuffer.wrap(nullStyle),
                longArrayOf(1L, styleRows, styleCols)
            )
            nullCtxT = createdNullCtxT
            nullMaskT = createdNullMaskT
            nullSpkT = createdNullSpkT
            nullStyleT = createdNullStyleT

            val elapsedMs = System.currentTimeMillis() - loadStartMs
            AppLogger.i("VieNeuOnnx", "Loaded 4 ONNX sessions + sea-g2p in ${elapsedMs}ms (threads=$intraThreads)")
        } catch (t: Throwable) {
            AppLogger.e("VieNeuOnnx", "Failed to load ONNX sessions", t)
            runCatching { createdNullCtxT?.close() }
            runCatching { createdNullMaskT?.close() }
            runCatching { createdNullSpkT?.close() }
            runCatching { createdNullStyleT?.close() }
            runCatching { openedText?.close() }
            runCatching { openedDur?.close() }
            runCatching { openedVe?.close() }
            runCatching { openedDec?.close() }
            if (openedHandle != 0L) runCatching { SeaG2pNative.close(openedHandle) }
            throw t
        }
    }

    override fun listPresetVoices(): List<VoiceInfo> = presetStore.listVoices()

    override fun normalizeAndChunk(text: String): List<ChunkSpec> =
        synchronized(inferenceLock) {
            if (closed) throw CancellationException("VieNeu synthesizer đã đóng.")
            val handle = seaG2pHandle
            VieNeuChunker.chunk(
                text = text,
                normalize = { para -> SeaG2pNative.normalize(handle, para, puncNorm = true) },
                puncNorm = { chunk -> SeaG2pNative.puncNorm(chunk) }
            )
        }

    override fun synthesizeChunk(
        text: String,
        voiceId: String?,
        speed: Float,
        quality: VieNeuQuality,
        isCancelled: () -> Boolean
    ): FloatArray = synchronized(inferenceLock) {
        if (closed || isCancelled()) throw CancellationException("VieNeu synthesis cancelled.")

        val preset = presetStore.resolve(voiceId)
        val safeText = VieNeuChunker.stripNonBmp(text)
        if (safeText.isBlank()) return@synchronized FloatArray(0)

        val phonemes = phonemizeWithEmotions(safeText)
        val ids = encodePhones(phonemes)
        if (ids.size <= 2) return@synchronized FloatArray(0)
        val ctxMask = BooleanArray(ids.size) { ids[it] != config.padId.toLong() }

        val pStyleRows = if (preset.styleRows > 0) preset.styleRows.toLong() else styleRows
        val pStyleCols = if (preset.styleCols > 0) preset.styleCols.toLong() else styleCols

        val (ctxData, ctxShape) = encodeTextContext(ids, preset.style, pStyleRows, pStyleCols)
        val spkShape = longArrayOf(1L, preset.speakerEmb.size.toLong())
        val styleShape = longArrayOf(1L, pStyleRows, pStyleCols)

        OnnxTensor.createTensor(env, FloatBuffer.wrap(ctxData), ctxShape).use { ctxT ->
            OnnxTensor.createTensor(env, Array(1) { ctxMask }).use { maskT ->
                OnnxTensor.createTensor(env, FloatBuffer.wrap(preset.speakerEmb), spkShape).use { spkT ->
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(preset.style), styleShape).use { styleT ->
                        val logS = predictLogDurationWithTensors(ctxT, maskT, spkT)

                        val effectiveSpeed = maxOf(speed.toDouble(), 0.5)
                        val secs = minOf(exp(logS.toDouble()) / effectiveSpeed, MAX_CHUNK_SECONDS)
                        val tFrames = maxOf(MIN_FRAMES, (secs * config.flowFps).roundToInt())

                        val latentSize = LATENT_CHANNELS * tFrames
                        val x = FloatArray(latentSize)
                        val rng = Random()
                        for (i in x.indices) {
                            x[i] = rng.nextGaussian().toFloat()
                        }

                        val n = maxOf(1, quality.steps)
                        val sway = quality.sway.toDouble()
                        val tg = DoubleArray(n + 1) { idx ->
                            val u = idx.toDouble() / n.toDouble()
                            u + sway * (cos(PI / 2.0 * u) - 1.0 + u)
                        }

                        val latentShape = longArrayOf(1L, LATENT_CHANNELS.toLong(), tFrames.toLong())
                        val tShape = longArrayOf(1L)

                        for (i in 0 until n) {
                            if (closed || isCancelled()) throw CancellationException("VieNeu synthesis cancelled.")

                            val tVal = floatArrayOf(tg[i].toFloat())
                            var v: FloatArray
                            var vu: FloatArray
                            OnnxTensor.createTensor(env, FloatBuffer.wrap(x), latentShape).use { xT ->
                                OnnxTensor.createTensor(env, FloatBuffer.wrap(tVal), tShape).use { tT ->
                                    v = runVectorEstimatorWithTensors(
                                        xT = xT,
                                        tT = tT,
                                        ctxT = ctxT,
                                        maskT = maskT,
                                        spkT = spkT,
                                        styleT = styleT
                                    )
                                    if (closed || isCancelled()) throw CancellationException("VieNeu synthesis cancelled.")
                                    vu = runVectorEstimatorWithTensors(
                                        xT = xT,
                                        tT = tT,
                                        ctxT = nullCtxT,
                                        maskT = nullMaskT,
                                        spkT = nullSpkT,
                                        styleT = nullStyleT
                                    )
                                }
                            }

                            val dt = (tg[i + 1] - tg[i]).toFloat()
                            for (k in x.indices) {
                                val guided = vu[k] + CFG_DEFAULT * (v[k] - vu[k])
                                x[k] += dt * guided
                            }
                        }

                        if (closed || isCancelled()) throw CancellationException("VieNeu synthesis cancelled.")

                        val rawWav = decodeCodec(x, latentShape)
                        for (k in rawWav.indices) {
                            val s = rawWav[k]
                            rawWav[k] = if (s.isNaN()) 0f else s.coerceIn(-1.0f, 1.0f)
                        }
                        return@synchronized VieNeuAudioPost.trimAndFade(rawWav, config.sampleRate)
                    }
                }
            }
        }
    }

    override fun close() {
        closed = true
        synchronized(inferenceLock) {
            runCatching { nullCtxT.close() }
            runCatching { nullMaskT.close() }
            runCatching { nullSpkT.close() }
            runCatching { nullStyleT.close() }
            runCatching { textEncoder.close() }
            runCatching { durationPredictor.close() }
            runCatching { vectorEstimator.close() }
            runCatching { codecDecoder.close() }
            if (seaG2pHandle != 0L) {
                runCatching { SeaG2pNative.close(seaG2pHandle) }
                seaG2pHandle = 0L
            }
            AppLogger.i("VieNeuOnnx", "Closed ONNX sessions")
        }
    }

    private fun encodeTextContext(
        ids: LongArray,
        style: FloatArray,
        rows: Long,
        cols: Long
    ): Pair<FloatArray, LongArray> {
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1L, ids.size.toLong())).use { idsT ->
            OnnxTensor.createTensor(env, FloatBuffer.wrap(style), longArrayOf(1L, rows, cols)).use { styleT ->
                textEncoder.run(mapOf("ids" to idsT, "style" to styleT)).use { res ->
                    val out = res[0] as OnnxTensor
                    val buf = out.floatBuffer
                    val arr = FloatArray(buf.remaining())
                    buf.get(arr)
                    return arr to out.info.shape
                }
            }
        }
    }

    private fun predictLogDurationWithTensors(
        ctxT: OnnxTensor,
        maskT: OnnxTensor,
        spkT: OnnxTensor
    ): Float {
        durationPredictor.run(
            mapOf("ctx" to ctxT, "ctx_mask" to maskT, "spk" to spkT)
        ).use { res ->
            val out = res[0] as OnnxTensor
            return out.floatBuffer.get(0)
        }
    }

    private fun runVectorEstimatorWithTensors(
        xT: OnnxTensor,
        tT: OnnxTensor,
        ctxT: OnnxTensor,
        maskT: OnnxTensor,
        spkT: OnnxTensor,
        styleT: OnnxTensor
    ): FloatArray {
        vectorEstimator.run(
            mapOf(
                "x" to xT,
                "t" to tT,
                "ctx" to ctxT,
                "ctx_mask" to maskT,
                "spk" to spkT,
                "style" to styleT
            )
        ).use { res ->
            val out = res[0] as OnnxTensor
            val buf = out.floatBuffer
            val arr = FloatArray(buf.remaining())
            buf.get(arr)
            return arr
        }
    }

    private fun decodeCodec(x: FloatArray, xShape: LongArray): FloatArray {
        OnnxTensor.createTensor(env, FloatBuffer.wrap(x), xShape).use { xT ->
            codecDecoder.run(mapOf("x" to xT)).use { res ->
                val out = res[0] as OnnxTensor
                val buf = out.floatBuffer
                val arr = FloatArray(buf.remaining())
                buf.get(arr)
                return arr
            }
        }
    }

    private fun phonemizeWithEmotions(text: String): String {
        if (!text.contains("[") && !text.contains("<|emotion_")) {
            return SeaG2pNative.phonemize(seaG2pHandle, text, puncNorm = true)
        }
        val sb = StringBuilder()
        var lastIdx = 0
        for (match in EMOTION_SPLIT_REGEX.findAll(text)) {
            val part = text.substring(lastIdx, match.range.first)
            appendPhonemeFragment(sb, part)
            val tag = resolveEmotionToken(match.value)
            if (tag != null) {
                if (sb.isNotEmpty()) sb.append(' ')
                sb.append(tag)
            } else {
                appendPhonemeFragment(sb, match.value)
            }
            lastIdx = match.range.last + 1
        }
        if (lastIdx < text.length) {
            appendPhonemeFragment(sb, text.substring(lastIdx))
        }
        return SeaG2pNative.puncNorm(sb.toString())
    }

    private fun appendPhonemeFragment(sb: StringBuilder, fragment: String) {
        if (fragment.isBlank()) return
        val ph = SeaG2pNative.phonemize(seaG2pHandle, fragment, puncNorm = false)
        if (ph.isEmpty()) return
        if (sb.isEmpty()) {
            sb.append(ph)
        } else if (ph[0] in ATTACHING_PUNCT) {
            sb.append(ph)
        } else {
            sb.append(' ').append(ph)
        }
    }

    private fun resolveEmotionToken(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("<|")) return trimmed
        if (trimmed.length >= 2 && trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val k = EMOTION_TAG_MAP[trimmed.substring(1, trimmed.length - 1).trim().lowercase()]
            if (k != null) return "<|emotion_$k|>"
        }
        return null
    }

    private fun encodePhones(phones: String): LongArray {
        var s = phones
        for ((tag, ch) in config.emotionTags) {
            s = s.replace(tag, ch)
        }
        val ids = ArrayList<Long>(s.length + 2)
        ids.add(config.bosId.toLong())
        for (ch in s) {
            val id = config.vocab[ch.toString()] ?: continue
            ids.add(id.toLong())
        }
        ids.add(config.eosId.toLong())
        return ids.toLongArray()
    }

    private fun loadConfig(file: File): VieNeuModelConfig {
        val vocab = hashMapOf<String, Int>()
        val emotionTags = hashMapOf<String, String>()
        var bosId = 1
        var eosId = 2
        var padId = 0
        var flowFps = 15.625
        var sampleRate = 24_000

        JsonReader(file.bufferedReader(Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "vocab" -> {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            vocab[reader.nextName()] = reader.nextInt()
                        }
                        reader.endObject()
                    }
                    "emotion_tags" -> {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            emotionTags[reader.nextName()] = reader.nextString()
                        }
                        reader.endObject()
                    }
                    "bos_id" -> bosId = reader.nextInt()
                    "eos_id" -> eosId = reader.nextInt()
                    "pad_id" -> padId = reader.nextInt()
                    "flow_fps" -> flowFps = reader.nextDouble()
                    "sample_rate" -> sampleRate = reader.nextInt()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }

        return VieNeuModelConfig(
            vocab = vocab,
            bosId = bosId,
            eosId = eosId,
            padId = padId,
            flowFps = flowFps,
            sampleRate = sampleRate,
            emotionTags = emotionTags
        )
    }

    companion object {
        private const val LATENT_CHANNELS = 144
        private const val MIN_FRAMES = 2
        private const val MAX_CHUNK_SECONDS = 15.0
        private const val CFG_DEFAULT = 3.0f
        private val EMOTION_SPLIT_REGEX = Regex("""(\[[^\]]+\]|<\|emotion_\d+\|>)""")
        private val ATTACHING_PUNCT = setOf('.', ',', '!', '?', ';', ':', '…', ')', ']', '}', '"', '\'', '’', '”')
        private val EMOTION_TAG_MAP = mapOf(
            "chuckle" to 1, "cười" to 1, "cuoi" to 1,
            "sigh" to 2, "thở dài" to 2, "tho dai" to 2,
            "clear throat" to 3, "hắng giọng" to 3, "hang giong" to 3
        )
    }
}
