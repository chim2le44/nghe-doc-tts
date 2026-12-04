package com.local.ttsreader

import android.content.Context
import android.os.PowerManager
import android.os.Process
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import com.local.ttsreader.data.db.AppDatabase
import com.local.ttsreader.data.prefs.SettingsRepository
import com.local.ttsreader.ingest.DocumentImporter
import com.local.ttsreader.ingest.WebArticleFetcher
import com.local.ttsreader.playback.PlaybackController
import com.local.ttsreader.playback.TtsPlaybackService
import com.local.ttsreader.tts.AndroidSystemTtsEngine
import com.local.ttsreader.tts.ModelDownloadManager
import com.local.ttsreader.tts.PiperModelManager
import com.local.ttsreader.tts.PiperVitsTtsEngine
import com.local.ttsreader.tts.VieNeuNanoTtsEngine
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.asCoroutineDispatcher
import okhttp3.OkHttpClient

private val Context.appSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "tts_reader_settings"
)

class AppContainer(context: Context) {

    private val appContext: Context = context.applicationContext

    val db: AppDatabase = Room.databaseBuilder(
        appContext,
        AppDatabase::class.java,
        "tts_reader.db"
    )
        .addMigrations(AppDatabase.MIGRATION_1_2)
        .build()

    val settingsRepository: SettingsRepository = SettingsRepository(appContext.appSettingsDataStore)

    val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    val webFetcher: WebArticleFetcher = WebArticleFetcher(okHttpClient)

    val documentImporter: DocumentImporter = DocumentImporter(
        context = appContext,
        db = db,
        settingsRepo = settingsRepository,
        webFetcher = webFetcher
    )

    private val modelDir: File = File(appContext.noBackupFilesDir, "vieneu_v3_nano")

    val modelDownloadManager: ModelDownloadManager = ModelDownloadManager(
        modelDir = modelDir,
        client = okHttpClient
    )

    val androidTtsEngine: AndroidSystemTtsEngine = AndroidSystemTtsEngine(appContext)

    private val vieNeuSynthExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            runnable.run()
        }, "vieneu-synth")
    }

    private val screenInteractiveProvider: () -> Boolean = {
        appContext.getSystemService(PowerManager::class.java)?.isInteractive ?: true
    }

    val vieNeuTtsEngine: VieNeuNanoTtsEngine = VieNeuNanoTtsEngine(
        modelDir = modelDir,
        workDispatcher = vieNeuSynthExecutor.asCoroutineDispatcher(),
        screenInteractiveProvider = screenInteractiveProvider
    )

    private val piperDir: File = File(appContext.noBackupFilesDir, "piper_vi")

    val piperModelManager: PiperModelManager = PiperModelManager(
        baseDir = piperDir,
        client = okHttpClient
    )

    private val piperSynthExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            runnable.run()
        }, "piper-synth")
    }

    val piperTtsEngine: PiperVitsTtsEngine = PiperVitsTtsEngine(
        modelManager = piperModelManager,
        workDispatcher = piperSynthExecutor.asCoroutineDispatcher(),
        screenInteractiveProvider = screenInteractiveProvider
    )

    val playbackController: PlaybackController = PlaybackController(
        db = db,
        settingsRepo = settingsRepository,
        androidEngine = androidTtsEngine,
        vieNeuEngine = vieNeuTtsEngine,
        piperEngine = piperTtsEngine
    )

    init {
        TtsPlaybackService.setControllerProvider { playbackController }
        playbackController.restoreLastSessionIfIdle()
    }

    fun onTrimMemory(level: Int) {
        playbackController.onTrimMemory(level)
    }

    fun onTrimMemory() {
        playbackController.onTrimMemory()
    }

    fun release() {
        TtsPlaybackService.setControllerProvider(null)
        playbackController.release()
        vieNeuSynthExecutor.shutdown()
        piperSynthExecutor.shutdown()
        db.close()
    }
}
