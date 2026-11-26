package com.local.ttsreader.tts

import android.util.JsonReader
import android.util.JsonToken
import com.local.ttsreader.data.db.EngineId
import java.io.File

data class VieNeuPresetVoice(
    val id: String,
    val description: String,
    val gender: String,
    val speakerEmb: FloatArray,
    val style: FloatArray,
    val styleRows: Int,
    val styleCols: Int
)

class VieNeuPresetStore(
    val defaultVoice: String?,
    val presets: Map<String, VieNeuPresetVoice>
) {

    fun listVoices(): List<VoiceInfo> = presets.values.map { preset ->
        val display = if (preset.description.isNotBlank()) {
            "${preset.id} — ${preset.description}"
        } else {
            preset.id
        }
        VoiceInfo(
            id = preset.id,
            displayName = display,
            description = preset.description,
            engine = EngineId.VIENEU_NANO
        )
    }

    fun resolve(voiceId: String?): VieNeuPresetVoice {
        if (voiceId != null) {
            presets[voiceId]?.let { return it }
        }
        if (defaultVoice != null) {
            presets[defaultVoice]?.let { return it }
        }
        return presets.values.firstOrNull()
            ?: throw IllegalStateException("Không tìm thấy giọng preset VieNeu nào.")
    }

    companion object {
        fun load(file: File): VieNeuPresetStore = parse(file, includeVectors = true).first

        fun loadVoiceList(file: File): List<VoiceInfo> = parse(file, includeVectors = false).second

        private fun parse(file: File, includeVectors: Boolean): Pair<VieNeuPresetStore, List<VoiceInfo>> {
            var defaultVoice: String? = null
            val presets = linkedMapOf<String, VieNeuPresetVoice>()
            val voiceInfos = mutableListOf<VoiceInfo>()

            JsonReader(file.bufferedReader(Charsets.UTF_8)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "default_voice" -> {
                            defaultVoice = if (reader.peek() == JsonToken.NULL) {
                                reader.nextNull()
                                null
                            } else {
                                reader.nextString()
                            }
                        }
                        "presets" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val id = reader.nextName()
                                val preset = readPreset(reader, id, includeVectors)
                                presets[id] = preset
                                val display = if (preset.description.isNotBlank()) {
                                    "${preset.id} — ${preset.description}"
                                } else {
                                    preset.id
                                }
                                voiceInfos.add(
                                    VoiceInfo(
                                        id = preset.id,
                                        displayName = display,
                                        description = preset.description,
                                        engine = EngineId.VIENEU_NANO
                                    )
                                )
                            }
                            reader.endObject()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }

            return VieNeuPresetStore(defaultVoice, presets) to voiceInfos
        }

        private fun readPreset(
            reader: JsonReader,
            id: String,
            includeVectors: Boolean
        ): VieNeuPresetVoice {
            var description = ""
            var gender = ""
            var speakerEmb = FloatArray(0)
            var style = FloatArray(0)
            var styleRows = 0
            var styleCols = 0

            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "description" -> description = reader.nextStringOrEmpty()
                    "gender" -> gender = reader.nextStringOrEmpty()
                    "speaker_emb" -> {
                        if (includeVectors) {
                            speakerEmb = readFloatArray(reader)
                        } else {
                            reader.skipValue()
                        }
                    }
                    "style" -> {
                        if (includeVectors) {
                            val (flat, rows, cols) = readFloatMatrixFlattened(reader)
                            style = flat
                            styleRows = rows
                            styleCols = cols
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            return VieNeuPresetVoice(
                id = id,
                description = description,
                gender = gender,
                speakerEmb = speakerEmb,
                style = style,
                styleRows = styleRows,
                styleCols = styleCols
            )
        }

        private fun JsonReader.nextStringOrEmpty(): String =
            if (peek() == JsonToken.NULL) {
                nextNull()
                ""
            } else {
                nextString()
            }

        private fun readFloatArray(reader: JsonReader): FloatArray {
            val list = ArrayList<Float>(192)
            reader.beginArray()
            while (reader.hasNext()) {
                list.add(reader.nextDouble().toFloat())
            }
            reader.endArray()
            return FloatArray(list.size) { list[it] }
        }

        private fun readFloatMatrixFlattened(reader: JsonReader): Triple<FloatArray, Int, Int> {
            val flat = ArrayList<Float>(50 * 256)
            var rows = 0
            var cols = 0
            reader.beginArray()
            while (reader.hasNext()) {
                var rowCols = 0
                reader.beginArray()
                while (reader.hasNext()) {
                    flat.add(reader.nextDouble().toFloat())
                    rowCols++
                }
                reader.endArray()
                if (cols == 0) cols = rowCols
                rows++
            }
            reader.endArray()
            return Triple(FloatArray(flat.size) { flat[it] }, rows, cols)
        }
    }
}
