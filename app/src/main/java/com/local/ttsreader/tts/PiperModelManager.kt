package com.local.ttsreader.tts

import com.local.ttsreader.diag.AppLogger
import java.io.BufferedInputStream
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

class PiperModelManager(
    private val baseDir: File,
    private val client: OkHttpClient,
    private val packs: List<PiperVoicePack> = PiperVoiceCatalog.packs,
    private val freeBytesProvider: () -> Long = { baseDir.usableSpace },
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
                updatePackState(packId, ModelDownloadState.Error("Không đủ dung lượng trống (cần tối thiểu 120 MB)."))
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
                    currentFile = "${pack.id}.tar.bz2"
                )
            )
        }

        val job = scope.launch {
            prevJob?.join()
            runDownloadAndExtract(pack, runId)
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
        stagingDir(packId).deleteRecursively()
        packDir(packId).deleteRecursively()
        updatePackState(packId, ModelDownloadState.NotDownloaded)
        AppLogger.i("PiperModel", "Deleted pack=$packId")
    }

    private suspend fun runDownloadAndExtract(pack: PiperVoicePack, runId: Long) {
        val partFile = archivePartFile(pack.id)
        val stage = stagingDir(pack.id)
        try {
            val request = Request.Builder().url(pack.downloadUrl).build()
            val call = client.newCall(request)
            synchronized(controlLock) {
                if (activeRunIds[pack.id] != runId) return
                activeCalls[pack.id] = call
            }

            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} khi tải gói ${pack.displayName}")
                }
                val body = response.body ?: throw IOException("Phản hồi rỗng từ máy chủ.")
                val total = body.contentLength().takeIf { it > 0L }
                    ?: (pack.approxSizeMb * 1024L * 1024L)

                partFile.parentFile?.mkdirs()
                FileOutputStream(partFile).use { fos ->
                    body.byteStream().use { input ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var downloaded = 0L
                        var lastEmitMs = 0L
                        var lastEmitBytes = 0L
                        while (true) {
                            kotlin.coroutines.coroutineContext.ensureActive()
                            if (activeRunIds[pack.id] != runId) throw CancellationException("Cancelled")
                            val read = input.read(buffer)
                            if (read == -1) break
                            fos.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= PROGRESS_INTERVAL_MS || downloaded - lastEmitBytes >= PROGRESS_BYTES_STEP) {
                                lastEmitMs = now
                                lastEmitBytes = downloaded
                                if (activeRunIds[pack.id] == runId) {
                                    updatePackState(
                                        pack.id,
                                        ModelDownloadState.Downloading(
                                            downloadedBytes = downloaded,
                                            totalBytes = maxOf(total, downloaded),
                                            currentFile = "Đang tải ${pack.id}..."
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }

            kotlin.coroutines.coroutineContext.ensureActive()
            if (activeRunIds[pack.id] != runId) throw CancellationException("Cancelled")

            updatePackState(
                pack.id,
                ModelDownloadState.Downloading(
                    downloadedBytes = partFile.length(),
                    totalBytes = partFile.length().coerceAtLeast(1L),
                    currentFile = "Đang giải nén ${pack.id}..."
                )
            )

            stage.deleteRecursively()
            stage.mkdirs()
            extractTarBz2Safely(partFile, stage)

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
            stage.deleteRecursively()
            throw ce
        } catch (t: Throwable) {
            partFile.delete()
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

    private fun stagingDir(packId: String): File = File(baseDir, "$packId.staging")

    private fun buildInitialStates(): Map<String, ModelDownloadState> =
        packs.associate { pack ->
            pack.id to if (isPackReady(pack.id)) ModelDownloadState.Ready else ModelDownloadState.NotDownloaded
        }

    private fun updatePackState(packId: String, state: ModelDownloadState) {
        _states.update { current -> current + (packId to state) }
    }

    companion object {
        const val MIN_FREE_BYTES: Long = 120L * 1024L * 1024L
        private const val PROGRESS_INTERVAL_MS = 150L
        private const val PROGRESS_BYTES_STEP = 256L * 1024L
    }
}
