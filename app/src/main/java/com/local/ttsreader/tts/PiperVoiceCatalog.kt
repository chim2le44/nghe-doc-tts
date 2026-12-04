package com.local.ttsreader.tts

import com.local.ttsreader.data.db.EngineId
import java.io.File

data class PiperSpeaker(
    val sid: Int,
    val label: String
)

data class PiperVoicePack(
    val id: String,
    val displayName: String,
    val description: String,
    val downloadUrl: String,
    val approxSizeMb: Int,
    val expectedMinBytes: Long,
    val sampleRate: Int,
    val speakers: List<PiperSpeaker>
)

data class PiperPackFiles(
    val onnxFile: File,
    val tokensFile: File,
    val espeakDataDir: File
)

object PiperVoiceCatalog {

    const val DEFAULT_PACK_ID = "vais1000"
    const val DEFAULT_VOICE_ID = "vais1000:0"
    const val READY_MARKER = ".ready"

    private const val RELEASE_BASE =
        "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models"

    val packs: List<PiperVoicePack> = listOf(
        PiperVoicePack(
            id = "vais1000",
            displayName = "VAIS1000 — Nữ miền Bắc",
            description = "Giọng đọc tin tức / sách rõ ràng, tự nhiên (22 kHz)",
            downloadUrl = "$RELEASE_BASE/vits-piper-vi_VN-vais1000-medium-int8.tar.bz2",
            approxSizeMb = 22,
            expectedMinBytes = 15_000_000L,
            sampleRate = 22_050,
            speakers = listOf(
                PiperSpeaker(sid = 0, label = "VAIS1000 — Nữ miền Bắc chuẩn")
            )
        ),
        PiperVoicePack(
            id = "25hours",
            displayName = "25Hours — Nữ kể chuyện",
            description = "Giọng nữ trầm ấm, hợp đọc truyện dài (16 kHz)",
            downloadUrl = "$RELEASE_BASE/vits-piper-vi_VN-25hours_single-low-int8.tar.bz2",
            approxSizeMb = 21,
            expectedMinBytes = 15_000_000L,
            sampleRate = 16_000,
            speakers = listOf(
                PiperSpeaker(sid = 0, label = "25Hours — Nữ kể chuyện")
            )
        ),
        PiperVoicePack(
            id = "vivos",
            displayName = "VIVOS — Đa giọng thuần Việt",
            description = "10 giọng đọc nam/nữ đa vùng miền (16 kHz)",
            downloadUrl = "$RELEASE_BASE/vits-piper-vi_VN-vivos-x_low-int8.tar.bz2",
            approxSizeMb = 15,
            expectedMinBytes = 10_000_000L,
            sampleRate = 16_000,
            speakers = (0 until 10).map { idx ->
                PiperSpeaker(sid = idx, label = "VIVOS Giọng ${idx + 1}")
            }
        )
    )

    fun findPack(packId: String): PiperVoicePack? = packs.firstOrNull { it.id == packId }

    fun formatVoiceId(packId: String, sid: Int): String = "$packId:$sid"

    fun parseVoiceId(voiceId: String?): Pair<String, Int> {
        if (voiceId.isNullOrBlank()) return DEFAULT_PACK_ID to 0
        val sep = voiceId.indexOf(':')
        if (sep <= 0) {
            return (findPack(voiceId.trim())?.id ?: DEFAULT_PACK_ID) to 0
        }
        val packId = voiceId.substring(0, sep).trim().ifEmpty { DEFAULT_PACK_ID }
        val sid = voiceId.substring(sep + 1).trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
        return packId to sid
    }

    fun voicesForPack(pack: PiperVoicePack): List<VoiceInfo> = pack.speakers.map { speaker ->
        VoiceInfo(
            id = formatVoiceId(pack.id, speaker.sid),
            displayName = speaker.label,
            description = pack.description,
            engine = EngineId.PIPER_VITS
        )
    }

    fun locatePackFiles(packDir: File): PiperPackFiles? {
        if (!packDir.isDirectory) return null
        val onnx = packDir.walkTopDown().maxDepth(3)
            .firstOrNull { it.isFile && it.extension == "onnx" && it.length() > 0L }
            ?: return null
        val tokens = packDir.walkTopDown().maxDepth(3)
            .firstOrNull { it.isFile && it.name == "tokens.txt" && it.length() > 0L }
            ?: return null
        val espeak = packDir.walkTopDown().maxDepth(3)
            .firstOrNull { it.isDirectory && it.name == "espeak-ng-data" }
            ?: return null
        return PiperPackFiles(onnxFile = onnx, tokensFile = tokens, espeakDataDir = espeak)
    }
}
