package com.local.ttsreader.tts

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

data class ModelArtifact(
    val filename: String,
    val url: String,
    val expectedMinBytes: Long
)

sealed interface ModelDownloadState {
    data object NotDownloaded : ModelDownloadState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val currentFile: String
    ) : ModelDownloadState

    data class Paused(
        val downloadedBytes: Long,
        val totalBytes: Long
    ) : ModelDownloadState

    data object Ready : ModelDownloadState
    data class Error(val message: String) : ModelDownloadState
}

class ModelDownloadManager(
    private val modelDir: File,
    private val client: OkHttpClient,
    private val artifacts: List<ModelArtifact> = DEFAULT_VIENEU_ARTIFACTS,
    private val freeBytesProvider: () -> Long = { modelDir.usableSpace }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val controlLock = Any()

    private var activeJob: Job? = null
    private var activeCall: Call? = null
    private var activeOutputStream: Closeable? = null
    private var activeRunId: Long = 0L
    private var nextRunId: Long = 1L

    private val _state = MutableStateFlow<ModelDownloadState>(
        if (isModelReady()) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded
    )
    val state: StateFlow<ModelDownloadState> = _state.asStateFlow()

    fun isModelReady(): Boolean = artifacts.all { artifact ->
        val file = File(modelDir, artifact.filename)
        file.isFile && file.length() >= artifact.expectedMinBytes
    }

    fun startOrResume() {
        val previousJob: Job?
        val myRunId: Long
        synchronized(controlLock) {
            if (activeRunId != 0L && activeJob?.isActive == true) {
                return
            }
            if (isModelReady()) {
                _state.value = ModelDownloadState.Ready
                return
            }
            if (!modelDir.exists() && !modelDir.mkdirs()) {
                _state.value = ModelDownloadState.Error("Không thể tạo thư mục lưu mô hình.")
                return
            }
            if (freeBytesProvider() < MIN_FREE_BYTES) {
                _state.value = ModelDownloadState.Error(
                    "Không đủ dung lượng trống (cần tối thiểu 500 MB)."
                )
                return
            }
            previousJob = activeJob
            myRunId = nextRunId++
            activeRunId = myRunId
        }

        val launched = scope.launch {
            previousJob?.join()
            runDownload(myRunId)
        }

        synchronized(controlLock) {
            if (activeRunId == myRunId) {
                activeJob = launched
            } else {
                launched.cancel()
            }
        }
    }

    fun pause() {
        synchronized(controlLock) {
            if (activeRunId == 0L) return
            activeRunId = 0L
            activeCall?.cancel()
            activeCall = null
            activeJob?.cancel()
            val (downloaded, total) = snapshotProgressFromDisk()
            _state.value = ModelDownloadState.Paused(downloadedBytes = downloaded, totalBytes = total)
        }
    }

    fun cancelAndDeletePartial() {
        synchronized(controlLock) {
            stopActiveLocked()
            deletePartFiles()
            _state.value = if (isModelReady()) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded
        }
    }

    fun deleteModel() {
        synchronized(controlLock) {
            stopActiveLocked()
            for (artifact in artifacts) {
                File(modelDir, artifact.filename).delete()
                partFileFor(artifact).delete()
            }
            _state.value = ModelDownloadState.NotDownloaded
        }
    }

    private fun stopActiveLocked() {
        activeRunId = 0L
        activeCall?.cancel()
        activeCall = null
        activeJob?.cancel()
        runCatching { activeOutputStream?.close() }
        activeOutputStream = null
    }

    private fun deletePartFiles() {
        for (artifact in artifacts) {
            partFileFor(artifact).delete()
        }
    }

    private fun partFileFor(artifact: ModelArtifact): File =
        File(modelDir, "${artifact.filename}.part")

    private fun isRunActive(runId: Long): Boolean =
        synchronized(controlLock) { activeRunId == runId }

    private fun snapshotProgressFromDisk(): Pair<Long, Long> {
        var downloaded = 0L
        var total = 0L
        for (artifact in artifacts) {
            val finalFile = File(modelDir, artifact.filename)
            val partFile = partFileFor(artifact)
            if (finalFile.isFile && finalFile.length() >= artifact.expectedMinBytes) {
                val len = finalFile.length()
                downloaded += len
                total += len
            } else {
                val partLen = if (partFile.isFile) partFile.length() else 0L
                downloaded += partLen
                total += maxOf(artifact.expectedMinBytes, partLen)
            }
        }
        return downloaded to maxOf(total, downloaded)
    }

    private fun runDownload(runId: Long) {
        val done = LongArray(artifacts.size)
        val knownSize = LongArray(artifacts.size)

        for (i in artifacts.indices) {
            val artifact = artifacts[i]
            val finalFile = File(modelDir, artifact.filename)
            val partFile = partFileFor(artifact)
            if (finalFile.isFile && finalFile.length() >= artifact.expectedMinBytes) {
                partFile.delete()
                done[i] = finalFile.length()
                knownSize[i] = finalFile.length()
            } else {
                if (finalFile.exists()) {
                    finalFile.delete()
                }
                val partLen = if (partFile.isFile) partFile.length() else 0L
                done[i] = partLen
                knownSize[i] = maxOf(artifact.expectedMinBytes, partLen)
            }
        }

        try {
            for (i in artifacts.indices) {
                if (!isRunActive(runId)) return
                val artifact = artifacts[i]
                val finalFile = File(modelDir, artifact.filename)
                if (finalFile.isFile && finalFile.length() >= artifact.expectedMinBytes) {
                    continue
                }
                emitDownloading(runId, done, knownSize, artifact.filename)
                downloadArtifact(runId, i, artifact, finalFile, done, knownSize)
            }

            synchronized(controlLock) {
                if (activeRunId == runId) {
                    activeRunId = 0L
                    activeJob = null
                    _state.value = if (isModelReady()) {
                        ModelDownloadState.Ready
                    } else {
                        ModelDownloadState.Error("Xác minh mô hình thất bại.")
                    }
                }
            }
        } catch (_: CancellationException) {
            // Handled by pause/cancel/delete caller.
        } catch (e: Exception) {
            synchronized(controlLock) {
                if (activeRunId == runId) {
                    activeRunId = 0L
                    activeJob = null
                    _state.value = ModelDownloadState.Error(
                        e.message?.takeIf { it.isNotBlank() }
                            ?: "Không thể tải xuống mô hình VieNeu."
                    )
                }
            }
        } finally {
            synchronized(controlLock) {
                activeCall = null
                runCatching { activeOutputStream?.close() }
                activeOutputStream = null
            }
        }
    }

    private fun downloadArtifact(
        runId: Long,
        index: Int,
        artifact: ModelArtifact,
        finalFile: File,
        done: LongArray,
        knownSize: LongArray
    ) {
        val partFile = partFileFor(artifact)
        var retriedAfter416 = false

        while (true) {
            if (!isRunActive(runId)) throw CancellationException()
            val offset = if (partFile.isFile) partFile.length() else 0L
            done[index] = offset

            val requestBuilder = Request.Builder().url(artifact.url).get()
            if (offset > 0L) {
                requestBuilder.header("Range", "bytes=$offset-")
            }

            val call = client.newCall(requestBuilder.build())
            synchronized(controlLock) {
                if (activeRunId != runId) throw CancellationException()
                activeCall = call
            }

            call.execute().use { response ->
                if (response.code == 416 && offset > 0L && !retriedAfter416) {
                    retriedAfter416 = true
                    partFile.delete()
                    done[index] = 0L
                    knownSize[index] = artifact.expectedMinBytes
                    return@use
                }

                val body = response.body ?: throw IOException(
                    "Phản hồi rỗng khi tải ${artifact.filename}."
                )

                val append: Boolean
                val expectedFullLength: Long
                val expectedStreamLength = body.contentLength()

                when {
                    response.code == 206 && offset > 0L -> {
                        append = true
                        expectedFullLength = resolveExpectedFullLengthFor206(
                            response = response,
                            offset = offset,
                            contentLength = expectedStreamLength
                        ) ?: run {
                            partFile.delete()
                            throw IOException(
                                "Header Content-Range không hợp lệ cho ${artifact.filename}."
                            )
                        }
                    }

                    response.code == 200 -> {
                        append = false
                        done[index] = 0L
                        expectedFullLength = expectedStreamLength
                    }

                    else -> throw IOException(
                        "Không thể tải ${artifact.filename} (mã lỗi ${response.code})."
                    )
                }

                if (expectedFullLength >= 0L) {
                    knownSize[index] = maxOf(expectedFullLength, artifact.expectedMinBytes)
                }

                var streamBytesRead = 0L
                val fos = synchronized(controlLock) {
                    if (activeRunId != runId) throw CancellationException()
                    FileOutputStream(partFile, append).also { activeOutputStream = it }
                }

                try {
                    body.byteStream().use { input ->
                        val buffer = ByteArray(16 * 1024)
                        var lastEmitMs = 0L
                        var lastEmitBytes = done[index]
                        while (true) {
                            if (!isRunActive(runId)) throw CancellationException()
                            val read = input.read(buffer)
                            if (read == -1) break
                            fos.write(buffer, 0, read)
                            streamBytesRead += read
                            done[index] += read
                            knownSize[index] = maxOf(knownSize[index], done[index])
                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastEmitMs >= PROGRESS_EMIT_INTERVAL_MS ||
                                done[index] - lastEmitBytes >= PROGRESS_EMIT_BYTES_STEP
                            ) {
                                lastEmitMs = nowMs
                                lastEmitBytes = done[index]
                                emitDownloading(runId, done, knownSize, artifact.filename)
                            }
                        }
                        emitDownloading(runId, done, knownSize, artifact.filename)
                        fos.fd.sync()
                    }
                } finally {
                    synchronized(controlLock) {
                        if (activeOutputStream === fos) {
                            activeOutputStream = null
                        }
                    }
                    runCatching { fos.close() }
                }

                val actualPartLength = partFile.length()
                val streamTruncated = expectedStreamLength >= 0L && streamBytesRead != expectedStreamLength
                val sizeInvalid = actualPartLength < artifact.expectedMinBytes ||
                    (expectedFullLength >= 0L && actualPartLength != expectedFullLength)

                if (streamTruncated || sizeInvalid) {
                    partFile.delete()
                    done[index] = 0L
                    throw IOException(
                        "Tệp ${artifact.filename} bị lỗi kích thước hoặc chưa tải đủ."
                    )
                }

                if (finalFile.exists() && !finalFile.delete()) {
                    throw IOException("Không thể ghi đè ${artifact.filename}.")
                }
                if (!partFile.renameTo(finalFile)) {
                    partFile.delete()
                    throw IOException("Không thể hoàn tất tệp ${artifact.filename}.")
                }

                done[index] = finalFile.length()
                knownSize[index] = finalFile.length()
                return
            }
        }
    }

    private fun resolveExpectedFullLengthFor206(
        response: Response,
        offset: Long,
        contentLength: Long
    ): Long? {
        val contentRange = response.header("Content-Range")
        if (contentRange != null) {
            val match = CONTENT_RANGE_REGEX.matchEntire(contentRange.trim()) ?: return null
            val start = match.groupValues[1].toLongOrNull() ?: return null
            val end = match.groupValues[2].toLongOrNull() ?: return null
            if (start != offset || end < start) return null
            val totalPart = match.groupValues[3]
            return if (totalPart == "*") {
                if (contentLength >= 0L) offset + contentLength else -1L
            } else {
                totalPart.toLongOrNull()
            }
        }
        return if (contentLength >= 0L) offset + contentLength else -1L
    }

    private fun emitDownloading(
        runId: Long,
        done: LongArray,
        knownSize: LongArray,
        currentFile: String
    ) {
        synchronized(controlLock) {
            if (activeRunId != runId) return
            val downloaded = done.sum()
            val total = maxOf(knownSize.sum(), downloaded)
            _state.value = ModelDownloadState.Downloading(
                downloadedBytes = downloaded,
                totalBytes = total,
                currentFile = currentFile
            )
        }
    }

    companion object {
        const val MIN_FREE_BYTES: Long = 500L * 1024 * 1024
        private const val PROGRESS_EMIT_INTERVAL_MS = 150L
        private const val PROGRESS_EMIT_BYTES_STEP = 256L * 1024L

        private val CONTENT_RANGE_REGEX =
            Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)

        val DEFAULT_VIENEU_ARTIFACTS: List<ModelArtifact> = listOf(
            ModelArtifact(
                filename = "config.json",
                url = "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Nano/resolve/main/config.json",
                expectedMinBytes = 1_000L
            ),
            ModelArtifact(
                filename = "constants.npz",
                url = "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Nano/resolve/main/constants.npz",
                expectedMinBytes = 10_000L
            ),
            ModelArtifact(
                filename = "text_encoder.onnx",
                url = "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Nano/resolve/main/text_encoder.onnx",
                expectedMinBytes = 10_000_000L
            ),
            ModelArtifact(
                filename = "duration_predictor.onnx",
                url = "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Nano/resolve/main/duration_predictor.onnx",
                expectedMinBytes = 100_000L
            ),
            ModelArtifact(
                filename = "vector_estimator.onnx",
                url = "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Nano/resolve/main/vector_estimator.onnx",
                expectedMinBytes = 50_000_000L
            ),
            ModelArtifact(
                filename = "codec_decoder.onnx",
                url = "https://huggingface.co/pnnbao-ump/VieNeu-TTS-v3-Nano/resolve/main/codec_decoder.onnx",
                expectedMinBytes = 50_000_000L
            ),
            ModelArtifact(
                filename = "voices_v3_nano.json",
                url = "https://raw.githubusercontent.com/pnnbao97/VieNeu-TTS/main/src/vieneu/assets/voices_v3_nano.json",
                expectedMinBytes = 100_000L
            ),
            ModelArtifact(
                filename = "sea_g2p.bin",
                url = "https://github.com/pnnbao97/sea-g2p/releases/download/v0.10.0/sea_g2p.bin",
                expectedMinBytes = 10_000_000L
            )
        )
    }
}
