package com.local.ttsreader

import android.content.Context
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
    ).build()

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
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) }
            runnable.run()
        }, "vieneu-synth")
    }

    val vieNeuTtsEngine: VieNeuNanoTtsEngine = VieNeuNanoTtsEngine(
        modelDir = modelDir,
        workDispatcher = vieNeuSynthExecutor.asCoroutineDispatcher()
    )

    val playbackController: PlaybackController = PlaybackController(
        db = db,
        settingsRepo = settingsRepository,
        androidEngine = androidTtsEngine,
        vieNeuEngine = vieNeuTtsEngine
    )

    init {
        TtsPlaybackService.setControllerProvider { playbackController }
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
        db.close()
    }
}
