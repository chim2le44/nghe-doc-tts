package com.local.ttsreader.ingest

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

object TxtParser {

    private val WINDOWS_1258: Charset = Charset.forName("windows-1258")
    private val WINDOWS_1252: Charset = Charset.forName("windows-1252")

    fun parse(bytes: ByteArray, fallbackTitle: String): ParsedDocument {
        val text = decodeBytes(bytes)
        val title = fallbackTitle.trim().ifEmpty { "Tài liệu" }
        return ParsedDocument(
            title = title,
            chapters = listOf(RawChapter(title = title, rawText = text))
        )
    }

    private fun decodeBytes(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }

        return decodeStrictOrNull(bytes, Charsets.UTF_8)
            ?: decodeStrictOrNull(bytes, WINDOWS_1258)
            ?: String(bytes, WINDOWS_1252)
    }

    private fun decodeStrictOrNull(bytes: ByteArray, charset: Charset): String? =
        try {
            charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
}
