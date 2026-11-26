package com.local.ttsreader

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.ingest.ImportException
import com.local.ttsreader.playback.TtsPlaybackService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ProcessTextActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val text = intent
            ?.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)
            ?.toString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        if (text == null) {
            if (!isFinishing && !isDestroyed) finish()
            return
        }

        val app = application as TtsReaderApp
        Toast.makeText(app, "Đang đọc...", Toast.LENGTH_SHORT).show()
        app.appScope.launch {
            try {
                val docId = withContext(Dispatchers.IO) {
                    app.container.documentImporter.importPlainText(
                        text = text,
                        title = null,
                        sourceType = SourceType.PROCESS_TEXT
                    )
                }
                app.container.playbackController.playQuickSnippet(docId)
                TtsPlaybackService.start(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val message = if (e is ImportException) {
                    e.message?.takeIf { it.isNotBlank() } ?: "Không thể đọc hoặc nhập nội dung."
                } else {
                    "Không thể đọc hoặc nhập nội dung."
                }
                Toast.makeText(app, message, Toast.LENGTH_LONG).show()
            } finally {
                if (!isFinishing && !isDestroyed) {
                    finish()
                }
            }
        }
    }
}
