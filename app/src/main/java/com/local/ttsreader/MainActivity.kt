package com.local.ttsreader

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.lifecycleScope
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.ingest.ImportException
import com.local.ttsreader.playback.TtsPlaybackService
import com.local.ttsreader.ui.navigation.AppNavHost
import com.local.ttsreader.ui.theme.TtsReaderTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val container: AppContainer
        get() = (application as TtsReaderApp).container

    private var openPlayerTrigger by mutableIntStateOf(0)
    private var importJob: Job? = null

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestNotificationPermissionIfNeeded()

        if (savedInstanceState == null) {
            if (intent?.getBooleanExtra(EXTRA_OPEN_PLAYER, false) == true) {
                openPlayerTrigger++
            }
            handleIntent(intent)
        }

        setContent {
            TtsReaderTheme {
                AppNavHost(
                    container = container,
                    openPlayerTrigger = openPlayerTrigger
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_OPEN_PLAYER, false)) {
            openPlayerTrigger++
        }
        handleIntent(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val streamUri = IntentCompat.getParcelableExtra(
                    intent,
                    Intent.EXTRA_STREAM,
                    Uri::class.java
                )
                if (streamUri != null) {
                    launchImport { container.documentImporter.importUri(streamUri) }
                    return
                }
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
                    ?.toString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return
                val isSingleWebUrl = (text.startsWith("http://", ignoreCase = true) ||
                    text.startsWith("https://", ignoreCase = true)) &&
                    text.none { it.isWhitespace() }
                launchImport {
                    if (isSingleWebUrl) {
                        container.documentImporter.importWebUrl(text)
                    } else {
                        container.documentImporter.importPlainText(text, null, SourceType.PASTE)
                    }
                }
            }

            Intent.ACTION_VIEW -> {
                val uri = intent.data ?: return
                launchImport { container.documentImporter.importUri(uri) }
            }
        }
    }

    private fun launchImport(importAction: suspend () -> Long) {
        importJob?.cancel()
        importJob = lifecycleScope.launch {
            try {
                val docId = withContext(Dispatchers.IO) { importAction() }
                container.playbackController.playDocument(docId)
                TtsPlaybackService.start(this@MainActivity)
                openPlayerTrigger++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = if (e is ImportException) {
                    e.message?.takeIf { it.isNotBlank() } ?: "Không thể đọc hoặc nhập nội dung."
                } else {
                    "Không thể đọc hoặc nhập nội dung."
                }
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    companion object {
        const val EXTRA_OPEN_PLAYER = "open_player"
    }
}
