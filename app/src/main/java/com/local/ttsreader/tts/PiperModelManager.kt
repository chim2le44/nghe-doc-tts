package com.local.ttsreader.tts

import android.util.JsonReader
import com.local.ttsreader.diag.AppLogger
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

sealed interface ModelDownloadState {
    data object NotDownloaded : ModelDownloadState
    data class Downloading(
        val downloadedBytes: Long,
        val totalBytes: Long,
        val currentFile: String
    ) : ModelDownloadState

    data object Ready : ModelDownloadState
    data class Error(val message: String) : ModelDownloadState
}

class PiperModelManager(
    private val baseDir: File,
    private val client: OkHttpClient,
    private val packs: List<PiperVoicePack> = PiperVoiceCatalog.packs,
    private val freeBytesProvider: () -> Long = { baseDir.usableSpace },
    private val espeakDataUrl: String = PiperVoiceCatalog.ESPEAK_DATA_URL,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    private val scope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private val controlLock = Any()

    private val activeJobs = hashMapOf<String, Job>()
    private val activeCalls = hashMapOf<String, Call>()
    private val activeRunIds = hashMapOf<String, Long>()
    private var nextRunId = 1L

    private val _states = MutableStateFlow(buildInitialStates())
    val states: StateFlow<Map<String, ModelDownloadState>> = _states.asStateFlow()

    fun packDir(packId: String): File = File(baseDir, packId)

    fun isPackReady(packId: String): Boolean {
        val dir = packDir(packId)
        if (!File(dir, PiperVoiceCatalog.READY_MARKER).isFile) return false
        return PiperVoiceCatalog.locatePackFiles(dir) != null
    }

    fun isAnyPackReady(): Boolean = packs.any { isPackReady(it.id) }

    fun listDownloadedVoices(): List<VoiceInfo> =
        packs.filter { isPackReady(it.id) }.flatMap { PiperVoiceCatalog.voicesForPack(it) }

    fun downloadPack(packId: String): Job? {
        val pack = packs.firstOrNull { it.id == packId } ?: return null
        val prevJob: Job?
        val runId: Long
        synchronized(controlLock) {
            val current = activeJobs[packId]
            if (current != null && current.isActive) return current
            if (isPackReady(packId)) {
                updatePackState(packId, ModelDownloadState.Ready)
                return null
            }
            if (!baseDir.exists() && !baseDir.mkdirs()) {
                updatePackState(packId, ModelDownloadState.Error("Không thể tạo thư mục gói Piper."))
                return null
            }
            if (freeBytesProvider() < MIN_FREE_BYTES) {
                updatePackState(packId, ModelDownloadState.Error("Không đủ dung lượng trống (cần tối thiểu 150 MB)."))
                return null
            }
            prevJob = activeJobs[packId]
            runId = nextRunId++
            activeRunIds[packId] = runId
            updatePackState(
                packId,
                ModelDownloadState.Downloading(
                    downloadedBytes = 0L,
                    totalBytes = pack.approxSizeMb * 1024L * 1024L,
                    currentFile = pack.id
                )
            )
        }

        val job = scope.launch {
            prevJob?.join()
            runDownloadAndInstall(pack, runId)
        }
        synchronized(controlLock) {
            if (activeRunIds[packId] == runId) {
                activeJobs[packId] = job
            } else {
                job.cancel()
            }
        }
        return job
    }

    fun cancelDownload(packId: String) {
        synchronized(controlLock) {
            activeRunIds.remove(packId)
            activeCalls.remove(packId)?.cancel()
            activeJobs.remove(packId)?.cancel()
        }
        archivePartFile(packId).delete()
        espeakPartFile(packId).delete()
        stagingDir(packId).deleteRecursively()
        val state = if (isPackReady(packId)) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded
        updatePackState(packId, state)
    }

    fun deletePack(packId: String) {
        synchronized(controlLock) {
            activeRunIds.remove(packId)
            activeCalls.remove(packId)?.cancel()
            activeJobs.remove(packId)?.cancel()
        }
        archivePartFile(packId).delete()
        espeakPartFile(packId).delete()
        stagingDir(packId).deleteRecursively()
        packDir(packId).deleteRecursively()
        updatePackState(packId, ModelDownloadState.NotDownloaded)
        AppLogger.i("PiperModel", "Deleted pack=$packId")
    }

    private suspend fun runDownloadAndInstall(pack: PiperVoicePack, runId: Long) {
        val partFile = archivePartFile(pack.id)
        val espeakPart = espeakPartFile(pack.id)
        val stage = stagingDir(pack.id)
        try {
            stage.deleteRecursively()
            stage.mkdirs()

            when (pack.format) {
                PiperPackFormat.SHERPA_TAR_BZ2 -> {
                    downloadToFile(
                        packId = pack.id,
                        runId = runId,
                        url = pack.downloadUrl,
                        destFile = partFile,
                        fallbackTotalBytes = pack.approxSizeMb * 1024L * 1024L,
                        label = "Đang tải ${pack.id}..."
                    )
                    if (partFile.length() < pack.expectedMinBytes) {
                        throw IOException("Tệp tải về bị thiếu hoặc hỏng (${partFile.length()} bytes).")
                    }
                    checkActiveRun(pack.id, runId)
                    emitStage(pack.id, runId, partFile.length(), "Đang giải nén ${pack.id}...")
                    extractTarBz2Safely(partFile, stage)
                }

                PiperPackFormat.RAW_PIPER_ONNX -> {
                    val onnxFile = File(stage, "model.onnx")
                    val configFile = File(stage, "model.onnx.json")
                    val tokensFile = File(stage, "tokens.txt")

                    downloadToFile(
                        packId = pack.id,
                        runId = runId,
                        url = pack.downloadUrl,
                        destFile = onnxFile,
                        fallbackTotalBytes = pack.approxSizeMb * 1024L * 1024L,
                        label = "Đang tải mô hình ${pack.id}..."
                    )
                    if (onnxFile.length() < pack.expectedMinBytes) {
                        throw IOException("Tệp mô hình tải về bị thiếu hoặc hỏng (${onnxFile.length()} bytes).")
                    }
                    val cfgUrl = pack.configUrl
                        ?: throw IOException("Thiếu đường dẫn config cho gói ${pack.id}.")
                    downloadToFile(
                        packId = pack.id,
                        runId = runId,
                        url = cfgUrl,
                        destFile = configFile,
                        fallbackTotalBytes = 10_000L,
                        label = "Đang tải cấu hình ${pack.id}..."
                    )
                    checkActiveRun(pack.id, runId)
                    emitStage(pack.id, runId, onnxFile.length(), "Đang chuẩn bị bảng âm vị...")
                    writeTokensAndAppendOnnxMetadata(onnxFile, configFile, tokensFile)

                    val existingEspeak = findExistingEspeakDataDir()
                    if (existingEspeak != null) {
                        existingEspeak.copyRecursively(File(stage, "espeak-ng-data"), overwrite = true)
                    } else {
                        downloadToFile(
                            packId = pack.id,
                            runId = runId,
                            url = espeakDataUrl,
                            destFile = espeakPart,
                            fallbackTotalBytes = 7_500_000L,
                            label = "Đang tải dữ liệu phát âm espeak..."
                        )
                        checkActiveRun(pack.id, runId)
                        emitStage(pack.id, runId, espeakPart.length(), "Đang giải nén espeak-ng-data...")
                        extractTarBz2Safely(espeakPart, stage)
                    }
                }
            }

            if (PiperVoiceCatalog.locatePackFiles(stage) == null) {
                throw IOException("Gói ${pack.id} thiếu tệp mô hình hoặc espeak-ng-data.")
            }
            File(stage, PiperVoiceCatalog.READY_MARKER).writeText("ok")

            val targetDir = packDir(pack.id)
            targetDir.deleteRecursively()
            if (!stage.renameTo(targetDir)) {
                stage.copyRecursively(targetDir, overwrite = true)
                stage.deleteRecursively()
            }
            partFile.delete()
            espeakPart.delete()

            synchronized(controlLock) {
                if (activeRunIds[pack.id] == runId) {
                    activeRunIds.remove(pack.id)
                    activeCalls.remove(pack.id)
                    activeJobs.remove(pack.id)
                    updatePackState(pack.id, ModelDownloadState.Ready)
                }
            }
            AppLogger.i("PiperModel", "Ready pack=${pack.id}")
        } catch (ce: CancellationException) {
            partFile.delete()
            espeakPart.delete()
            stage.deleteRecursively()
            throw ce
        } catch (t: Throwable) {
            partFile.delete()
            espeakPart.delete()
            stage.deleteRecursively()
            AppLogger.e("PiperModel", "Download failed pack=${pack.id}", t)
            synchronized(controlLock) {
                if (activeRunIds[pack.id] == runId) {
                    activeRunIds.remove(pack.id)
                    activeCalls.remove(pack.id)
                    activeJobs.remove(pack.id)
                    updatePackState(
                        pack.id,
                        ModelDownloadState.Error(t.message ?: "Lỗi tải gói giọng ${pack.displayName}.")
                    )
                }
            }
        }
    }

    private suspend fun downloadToFile(
        packId: String,
        runId: Long,
        url: String,
        destFile: File,
        fallbackTotalBytes: Long,
        label: String
    ) {
        val request = Request.Builder().url(url).build()
        val call = client.newCall(request)
        synchronized(controlLock) {
            if (activeRunIds[packId] != runId) throw CancellationException("Cancelled")
            activeCalls[packId] = call
        }

        call.execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} khi tải $url")
            }
            val body = response.body ?: throw IOException("Phản hồi rỗng từ máy chủ.")
            val total = body.contentLength().takeIf { it > 0L } ?: fallbackTotalBytes

            destFile.parentFile?.mkdirs()
            FileOutputStream(destFile).use { fos ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var downloaded = 0L
                    var lastEmitMs = 0L
                    var lastEmitBytes = 0L
                    while (true) {
                        checkActiveRun(packId, runId)
                        val read = input.read(buffer)
                        if (read == -1) break
                        fos.write(buffer, 0, read)
                        downloaded += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= PROGRESS_INTERVAL_MS || downloaded - lastEmitBytes >= PROGRESS_BYTES_STEP) {
                            lastEmitMs = now
                            lastEmitBytes = downloaded
                            if (activeRunIds[packId] == runId) {
                                updatePackState(
                                    packId,
                                    ModelDownloadState.Downloading(
                                        downloadedBytes = downloaded,
                                        totalBytes = maxOf(total, downloaded),
                                        currentFile = label
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun checkActiveRun(packId: String, runId: Long) {
        kotlin.coroutines.coroutineContext.ensureActive()
        if (activeRunIds[packId] != runId) throw CancellationException("Cancelled")
    }

    private fun emitStage(packId: String, runId: Long, bytes: Long, label: String) {
        if (activeRunIds[packId] != runId) return
        updatePackState(
            packId,
            ModelDownloadState.Downloading(
                downloadedBytes = bytes,
                totalBytes = bytes.coerceAtLeast(1L),
                currentFile = label
            )
        )
    }

    private fun findExistingEspeakDataDir(): File? {
        for (pack in packs) {
            if (!isPackReady(pack.id)) continue
            val files = PiperVoiceCatalog.locatePackFiles(packDir(pack.id)) ?: continue
            if (files.espeakDataDir.isDirectory && File(files.espeakDataDir, "phontab").isFile) {
                return files.espeakDataDir
            }
        }
        return null
    }

    private fun extractTarBz2Safely(archive: File, destRoot: File) {
        val rootCanonical = destRoot.canonicalPath
        val rootPrefix = rootCanonical + File.separator
        BufferedInputStream(FileInputStream(archive)).use { bis ->
            BZip2CompressorInputStream(bis).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tarIn ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val entry = tarIn.nextEntry ?: break
                        val outFile = File(destRoot, entry.name)
                        val canonical = outFile.canonicalPath
                        if (canonical != rootCanonical && !canonical.startsWith(rootPrefix)) {
                            throw SecurityException("Zip-Slip blocked: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else if (!entry.isSymbolicLink && !entry.isLink) {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos ->
                                while (true) {
                                    val n = tarIn.read(buf)
                                    if (n == -1) break
                                    fos.write(buf, 0, n)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun archivePartFile(packId: String): File = File(baseDir, "$packId.tar.bz2.part")

    private fun espeakPartFile(packId: String): File = File(baseDir, "$packId.espeak.tar.bz2.part")

    private fun stagingDir(packId: String): File = File(baseDir, "$packId.staging")

    private fun buildInitialStates(): Map<String, ModelDownloadState> =
        packs.associate { pack ->
            pack.id to if (isPackReady(pack.id)) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded
        }

    private fun updatePackState(packId: String, state: ModelDownloadState) {
        _states.update { current -> current + (packId to state) }
    }

    companion object {
        const val MIN_FREE_BYTES: Long = 150L * 1024L * 1024L
        private const val PROGRESS_INTERVAL_MS = 150L
        private const val PROGRESS_BYTES_STEP = 256L * 1024L

        internal fun writeTokensAndAppendOnnxMetadata(
            onnxFile: File,
            configJsonFile: File,
            tokensFile: File
        ) {
            var sampleRate = 22_050
            var espeakVoice = "vi"
            var numSpeakers = 1
            var noiseScale = 0.667f
            var lengthScale = 1.0f
            var noiseW = 0.8f
            val tokenLines = mutableListOf<String>()

            JsonReader(configJsonFile.bufferedReader(Charsets.UTF_8)).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "audio" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "sample_rate" -> sampleRate = reader.nextInt()
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        }
                        "espeak" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "voice" -> espeakVoice = reader.nextString()
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        }
                        "num_speakers" -> numSpeakers = reader.nextInt()
                        "inference" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                when (reader.nextName()) {
                                    "noise_scale" -> noiseScale = reader.nextDouble().toFloat()
                                    "length_scale" -> lengthScale = reader.nextDouble().toFloat()
                                    "noise_w" -> noiseW = reader.nextDouble().toFloat()
                                    else -> reader.skipValue()
                                }
                            }
                            reader.endObject()
                        }
                        "phoneme_id_map" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val sym = reader.nextName()
                                var firstId: Int? = null
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    val id = reader.nextInt()
                                    if (firstId == null) firstId = id
                                }
                                reader.endArray()
                                if (firstId != null) {
                                    tokenLines.add("$sym $firstId")
                                }
                            }
                            reader.endObject()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }

            if (tokenLines.isEmpty()) {
                throw IOException("Tệp cấu hình thiếu phoneme_id_map.")
            }
            tokensFile.bufferedWriter(Charsets.UTF_8).use { writer ->
                for (line in tokenLines) {
                    writer.write(line)
                    writer.newLine()
                }
            }

            val metadata = mapOf(
                "model_type" to "vits",
                "comment" to "piper",
                "language" to "Vietnamese",
                "voice" to espeakVoice,
                "has_espeak" to "1",
                "n_speakers" to numSpeakers.toString(),
                "sample_rate" to sampleRate.toString(),
                "add_blank" to "1",
                "noise_scale" to noiseScale.toString(),
                "length_scale" to lengthScale.toString(),
                "noise_scale_w" to noiseW.toString()
            )
            appendOnnxMetadataProps(onnxFile, metadata)
        }

        private fun appendOnnxMetadataProps(onnxFile: File, metadata: Map<String, String>) {
            val out = ByteArrayOutputStream()
            for ((k, v) in metadata) {
                val entry = ByteArrayOutputStream()
                writeProtoStringField(entry, 0x0a, k)
                writeProtoStringField(entry, 0x12, v)
                val entryBytes = entry.toByteArray()
                out.write(0x72) // ModelProto field 14 (metadata_props), wire type 2
                writeVarint(out, entryBytes.size)
                out.write(entryBytes)
            }
            FileOutputStream(onnxFile, true).use { fos ->
                fos.write(out.toByteArray())
            }
        }

        private fun writeProtoStringField(out: ByteArrayOutputStream, tag: Int, value: String) {
            val bytes = value.toByteArray(Charsets.UTF_8)
            out.write(tag)
            writeVarint(out, bytes.size)
            out.write(bytes)
        }

        private fun writeVarint(out: ByteArrayOutputStream, value: Int) {
            var v = value
            while ((v and 0x7f.inv()) != 0) {
                out.write((v and 0x7f) or 0x80)
                v = v ushr 7
            }
            out.write(v and 0x7f)
        }
    }
}
