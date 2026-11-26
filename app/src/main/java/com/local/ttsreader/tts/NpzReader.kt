package com.local.ttsreader.tts

import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipInputStream

object NpzReader {

    private val NPY_MAGIC = byteArrayOf(
        0x93.toByte(),
        'N'.code.toByte(),
        'U'.code.toByte(),
        'M'.code.toByte(),
        'P'.code.toByte(),
        'Y'.code.toByte()
    )
    private val DESCR_REGEX = Regex("""'descr'\s*:\s*'([^']+)'""")
    private val FORTRAN_REGEX = Regex("""'fortran_order'\s*:\s*(True|False)""")

    fun read(file: File): Map<String, FloatArray> =
        file.inputStream().buffered().use { read(it) }

    fun read(input: InputStream): Map<String, FloatArray> {
        val result = linkedMapOf<String, FloatArray>()
        ZipInputStream(input).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                try {
                    if (!entry.isDirectory && entry.name.endsWith(".npy")) {
                        val key = entry.name.substringAfterLast('/').removeSuffix(".npy")
                        result[key] = parseNpy(zis.readBytes())
                    }
                } finally {
                    zis.closeEntry()
                }
            }
        }
        return result
    }

    fun parseNpy(bytes: ByteArray): FloatArray {
        require(bytes.size >= 10) { "NPY quá ngắn (${bytes.size} bytes)." }
        for (i in NPY_MAGIC.indices) {
            require(bytes[i] == NPY_MAGIC[i]) { "Header NPY không hợp lệ." }
        }

        val major = bytes[6].toInt() and 0xFF
        val headerStart: Int
        val headerLen: Int
        when (major) {
            1 -> {
                headerLen = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
                headerStart = 10
            }
            2, 3 -> {
                require(bytes.size >= 12) { "Header NPY v$major bị cắt cụt." }
                headerLen = ByteBuffer.wrap(bytes, 8, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .int
                headerStart = 12
            }
            else -> throw IllegalArgumentException("Không hỗ trợ phiên bản NPY $major.")
        }

        val dataOffset = headerStart + headerLen
        require(headerLen >= 0 && dataOffset <= bytes.size) {
            "Độ dài header NPY không hợp lệ ($headerLen)."
        }

        val header = String(bytes, headerStart, headerLen, Charsets.UTF_8)
        val descr = DESCR_REGEX.find(header)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("Thiếu descr trong header NPY: $header")
        require(descr == "<f4" || descr == "=f4") {
            "Chỉ hỗ trợ float32 little-endian (<f4), nhận được '$descr'."
        }

        val fortran = FORTRAN_REGEX.find(header)?.groupValues?.get(1)
        require(fortran != "True") { "Không hỗ trợ mảng Fortran-order trong NPY." }

        val dataLen = bytes.size - dataOffset
        require(dataLen % 4 == 0) { "Kích thước dữ liệu float32 NPY không chia hết cho 4 ($dataLen)." }

        val out = FloatArray(dataLen / 4)
        ByteBuffer.wrap(bytes, dataOffset, dataLen)
            .order(ByteOrder.LITTLE_ENDIAN)
            .asFloatBuffer()
            .get(out)
        return out
    }
}
