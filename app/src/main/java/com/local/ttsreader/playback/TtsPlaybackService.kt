package com.local.ttsreader.playback

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.local.ttsreader.MainActivity
import com.local.ttsreader.diag.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Foreground Media3 session service handling audio focus, noisy disconnects, and memory trim. */
@OptIn(UnstableApi::class)
class TtsPlaybackService : MediaSessionService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var controller: PlaybackController? = null
    private var mediaSession: MediaSession? = null
    private var audioManager: AudioManager? = null
    private var focusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private var hasAudioFocus = false
    private var pausedByFocusLoss = false
    private var noisyReceiverRegistered = false
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val pm = getSystemService(PowerManager::class.java)
            val playing = controller?.state?.value?.isPlaying == true
            val ignoringOpt = pm?.isIgnoringBatteryOptimizations(packageName) ?: false
            AppLogger.i(
                "Service",
                "$action playing=$playing wakeLockHeld=${wakeLock?.isHeld == true} ignoringBatteryOpt=$ignoringOpt"
            )
            if (action == Intent.ACTION_SCREEN_OFF && playing) {
                acquirePlaybackWakeLock()
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                AppLogger.i("Service", "AUDIO_BECOMING_NOISY -> pause")
                pausedByFocusLoss = false
                abandonAudioFocus()
                controller?.pause()
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        val ctrl = controller ?: return@OnAudioFocusChangeListener
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                AppLogger.d("Service", "AudioFocus GAIN (pausedByFocusLoss=$pausedByFocusLoss)")
                hasAudioFocus = true
                if (pausedByFocusLoss) {
                    pausedByFocusLoss = false
                    ctrl.resume()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (ctrl.state.value.isPlaying) {
                    AppLogger.i("Service", "AudioFocus transient loss ($focusChange) -> pause")
                    pausedByFocusLoss = true
                    ctrl.pause()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                AppLogger.i("Service", "AudioFocus permanent loss -> pause")
                pausedByFocusLoss = false
                abandonAudioFocus()
                if (ctrl.state.value.isPlaying) {
                    ctrl.pause()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val resolvedController = controllerProvider?.invoke(applicationContext)
        if (resolvedController == null) {
            stopSelf()
            return
        }
        controller = resolvedController
        audioManager = getSystemService(AudioManager::class.java)
        val powerManager = getSystemService(PowerManager::class.java)
        wakeLock = powerManager?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG)?.apply {
            setReferenceCounted(false)
        }
        AppLogger.i("Service", "TtsPlaybackService created")

        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(audioAttributes)
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(audioFocusListener, Handler(Looper.getMainLooper()))
            .build()

        val player = TtsMediaPlayer(Looper.getMainLooper(), resolvedController)
        val sessionBuilder = MediaSession.Builder(this, player)
        val launchIntent = (packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, MainActivity::class.java)).apply {
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        sessionBuilder.setSessionActivity(pendingIntent)
        val session = sessionBuilder.build()
        mediaSession = session
        addSession(session)

        ContextCompat.registerReceiver(
            this,
            becomingNoisyReceiver,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        noisyReceiverRegistered = true

        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        screenReceiverRegistered = true

        serviceScope.launch {
            var wasPlaying = false
            var lastDocumentId: Long? = null
            var lastSentenceIndex: Int = -1
            resolvedController.state.collect { state ->
                if (state.documentId != lastDocumentId) {
                    pausedByFocusLoss = false
                    lastDocumentId = state.documentId
                }
                if (state.isPlaying && !wasPlaying) {
                    pausedByFocusLoss = false
                    if (!requestAudioFocus()) {
                        AppLogger.w("Service", "AudioFocus denied -> pause")
                        resolvedController.pause()
                    } else {
                        acquirePlaybackWakeLock()
                    }
                } else if (state.isPlaying && state.sentenceIndex != lastSentenceIndex) {
                    acquirePlaybackWakeLock()
                } else if (!state.isPlaying && wasPlaying) {
                    releasePlaybackWakeLock()
                    if (!pausedByFocusLoss) {
                        abandonAudioFocus()
                    }
                }
                lastSentenceIndex = state.sentenceIndex
                wasPlaying = state.isPlaying
            }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = mediaSession

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (controller?.state?.value?.isPlaying != true) {
            stopSelf()
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        controller?.onTrimMemory(level)
    }

    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        AppLogger.d(
            "Service",
            "onUpdateNotification fgRequired=$startInForegroundRequired playing=${controller?.state?.value?.isPlaying == true}"
        )
        super.onUpdateNotification(session, startInForegroundRequired)
    }

    override fun onDestroy() {
        AppLogger.i("Service", "TtsPlaybackService destroyed")
        pausedByFocusLoss = false
        releasePlaybackWakeLock()
        abandonAudioFocus()
        if (noisyReceiverRegistered) {
            runCatching { unregisterReceiver(becomingNoisyReceiver) }
            noisyReceiverRegistered = false
        }
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        serviceScope.cancel()
        mediaSession?.run {
            player.release()
            release()
        }
        mediaSession = null
        controller?.pause()
        controller = null
        super.onDestroy()
    }

    private fun acquirePlaybackWakeLock() {
        val wl = wakeLock ?: return
        val wasHeld = wl.isHeld
        runCatching {
            wl.acquire(WAKE_LOCK_TIMEOUT_MS)
        }.onSuccess {
            if (!wasHeld) {
                AppLogger.d("Service", "WakeLock acquired (timeout=${WAKE_LOCK_TIMEOUT_MS / 60_000}m)")
            }
        }
    }

    private fun releasePlaybackWakeLock() {
        val wl = wakeLock ?: return
        if (wl.isHeld) {
            runCatching { wl.release() }
            AppLogger.d("Service", "WakeLock released")
        }
    }

    private fun requestAudioFocus(): Boolean {
        val manager = audioManager ?: return false
        val request = focusRequest ?: return false
        val granted = manager.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        hasAudioFocus = granted
        return granted
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        val request = focusRequest ?: return
        audioManager?.abandonAudioFocusRequest(request)
        hasAudioFocus = false
    }

    companion object {
        private const val WAKE_LOCK_TAG = "TtsReader::PlaybackWakeLock"
        private const val WAKE_LOCK_TIMEOUT_MS = 30L * 60L * 1000L

        @Volatile
        private var controllerProvider: ((Context) -> PlaybackController)? = null

        fun setControllerProvider(provider: ((Context) -> PlaybackController)?) {
            controllerProvider = provider
        }

        fun start(context: Context) {
            val intent = Intent(context, TtsPlaybackService::class.java)
            runCatching { context.startService(intent) }
                .onFailure { ContextCompat.startForegroundService(context, intent) }
        }
    }
}
