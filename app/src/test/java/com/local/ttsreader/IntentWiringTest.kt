package com.local.ttsreader

import android.content.ComponentCallbacks2
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.playback.TtsPlaybackService
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class IntentWiringTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val app: TtsReaderApp
        get() = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        app.container.playbackController.pause()
    }

    @Test
    fun processTextActivity_finishesCleanlyAfterServiceStartAndImportsViaAppScope() = runBlocking {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_PROCESS_TEXT, "Xin chào Việt Nam. Đây là đoạn đọc nhanh.")
        }

        val controller = Robolectric.buildActivity(ProcessTextActivity::class.java, intent).create()

        val doc = awaitCondition {
            app.container.db.documentDao().observeAllDocuments().first()
                .firstOrNull { it.sourceType == SourceType.PROCESS_TEXT }
        }
        assertNotNull(doc)
        assertNotNull(
            awaitCondition {
                if (app.container.playbackController.state.value.documentId == doc!!.id) true else null
            }
        )

        val startedService = awaitCondition {
            Shadows.shadowOf(app).nextStartedService
        }
        assertNotNull(startedService)
        assertEquals(TtsPlaybackService::class.java.name, startedService?.component?.className)

        assertNotNull(
            awaitCondition {
                if (controller.get().isFinishing) true else null
            }
        )
    }

    @Test
    fun processTextActivity_blankText_finishesImmediately() {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_PROCESS_TEXT, "   ")
        }
        val controller = Robolectric.buildActivity(ProcessTextActivity::class.java, intent).create()
        assertTrue(controller.get().isFinishing)
    }

    @Test
    fun mainActivity_handlesActionSendPlainTextAndActionViewFile() = runBlocking {
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Đoạn văn bản được chia sẻ từ ứng dụng khác.")
        }
        Robolectric.buildActivity(MainActivity::class.java, sendIntent).setup()

        val pastedDoc = awaitCondition {
            app.container.db.documentDao().observeAllDocuments().first()
                .firstOrNull { it.sourceType == SourceType.PASTE }
        }
        assertNotNull(pastedDoc)

        val txtFile = File(tempFolder.root, "sample.txt").apply {
            writeText("Nội dung tệp văn bản mở bằng ACTION_VIEW.")
        }
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(Uri.fromFile(txtFile), "text/plain")
        }
        Robolectric.buildActivity(MainActivity::class.java, viewIntent).setup()

        val txtDoc = awaitCondition {
            app.container.db.documentDao().observeAllDocuments().first()
                .firstOrNull { it.sourceType == SourceType.TXT }
        }
        assertNotNull(txtDoc)
    }

    @Test
    fun mainActivity_handlesExtraOpenPlayerOnCreateAndOnNewIntent() {
        val launchIntent = Intent(app, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, launchIntent).setup()
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(controller.get().isFinishing)

        val newIntent = Intent(app, MainActivity::class.java).apply {
            putExtra(MainActivity.EXTRA_OPEN_PLAYER, true)
        }
        controller.newIntent(newIntent)
        Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(controller.get().isFinishing)
    }

    @Test
    fun application_onTrimMemoryForwardsWithoutError() {
        app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
        @Suppress("DEPRECATION")
        app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
        @Suppress("DEPRECATION")
        app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    @Test
    fun extractSharedWebUrl_extractsTitlePlusUrlShare_andRejectsMultiParagraphText() {
        assertEquals(
            "https://vnexpress.net/bai-viet-123.html",
            MainActivity.extractSharedWebUrl("https://vnexpress.net/bai-viet-123.html")
        )
        assertEquals(
            "https://vnexpress.net/bai-viet-123.html",
            MainActivity.extractSharedWebUrl("Tin mới trong ngày\nhttps://vnexpress.net/bai-viet-123.html.")
        )
        assertNull(
            MainActivity.extractSharedWebUrl("Đoạn văn bản thông thường không có đường dẫn.")
        )
        assertNull(
            MainActivity.extractSharedWebUrl("Xem https://a.com và https://b.com nhé")
        )
    }

    private suspend fun <T> awaitCondition(timeoutMs: Long = 5_000L, check: suspend () -> T?): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            val result = check()
            if (result != null) return result
            delay(25)
        }
        return null
    }
}
