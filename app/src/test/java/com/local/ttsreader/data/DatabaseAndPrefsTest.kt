package com.local.ttsreader.data

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.local.ttsreader.data.db.AppDatabase
import com.local.ttsreader.data.db.ChapterEntity
import com.local.ttsreader.data.db.DocumentEntity
import com.local.ttsreader.data.db.EngineId
import com.local.ttsreader.data.db.PronunciationRuleEntity
import com.local.ttsreader.data.db.SentenceEntity
import com.local.ttsreader.data.db.SourceType
import com.local.ttsreader.data.prefs.CleanupOptions
import com.local.ttsreader.data.prefs.SettingsRepository
import com.local.ttsreader.data.prefs.VieNeuQuality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DatabaseAndPrefsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var dsScope: CoroutineScope

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        db.close()
        dsScope.cancel()
    }

    @Test
    fun documentCascadeDelete_removesChaptersSentencesAndQueueItem() = runTest {
        val docId = db.documentDao().insertDocument(
            DocumentEntity(
                title = "Truyện Kiều",
                sourceType = SourceType.TXT,
                sourceRef = "kieu.txt",
                createdAt = 1000L,
                lastOpenedAt = 1000L,
                totalSentences = 2
            )
        )
        db.documentDao().insertChapters(
            listOf(
                ChapterEntity(
                    documentId = docId,
                    chapterIndex = 0,
                    title = "Chương 1",
                    sentenceCount = 2
                )
            )
        )
        db.documentDao().insertSentences(
            listOf(
                SentenceEntity(
                    documentId = docId,
                    chapterIndex = 0,
                    sentenceIndex = 0,
                    paragraphIndex = 0,
                    text = "Trăm năm trong cõi người ta."
                ),
                SentenceEntity(
                    documentId = docId,
                    chapterIndex = 0,
                    sentenceIndex = 1,
                    paragraphIndex = 0,
                    text = "Chữ tài chữ mệnh khéo là ghét nhau."
                )
            )
        )
        db.queueDao().appendToQueue(docId)

        assertEquals(1, db.documentDao().getChapters(docId).size)
        assertEquals(2, db.documentDao().getSentencesForChapter(docId, 0).size)
        assertEquals(1, db.queueDao().getQueueOrdered().size)

        db.documentDao().deleteDocument(docId)

        assertNull(db.documentDao().getDocumentById(docId))
        assertTrue(db.documentDao().getChapters(docId).isEmpty())
        assertTrue(db.documentDao().getSentencesForChapter(docId, 0).isEmpty())
        assertTrue(db.queueDao().getQueueOrdered().isEmpty())
    }

    @Test
    fun updateProgress_andPreferredVoice_persistsExactPositionAndNullableOverride() = runTest {
        val docId = db.documentDao().insertDocument(
            DocumentEntity(
                title = "Sách mẫu",
                sourceType = SourceType.EPUB,
                sourceRef = "content://sample.epub",
                createdAt = 100L,
                lastOpenedAt = 100L,
                totalSentences = 120
            )
        )

        db.documentDao().updateProgress(
            documentId = docId,
            chapterIndex = 2,
            sentenceIndex = 47,
            lastOpenedAt = 5000L
        )
        db.documentDao().updatePreferredVoice(
            documentId = docId,
            engineId = EngineId.VIENEU_NANO,
            voiceId = "Bình"
        )

        val updated = db.documentDao().getDocumentById(docId)!!
        assertEquals(2, updated.currentChapterIndex)
        assertEquals(47, updated.currentSentenceIndex)
        assertEquals(5000L, updated.lastOpenedAt)
        assertEquals(EngineId.VIENEU_NANO, updated.preferredEngineId)
        assertEquals("Bình", updated.preferredVoiceId)

        db.documentDao().updatePreferredVoice(
            documentId = docId,
            engineId = null,
            voiceId = null
        )
        val cleared = db.documentDao().getDocumentById(docId)!!
        assertNull(cleared.preferredEngineId)
        assertNull(cleared.preferredVoiceId)
    }

    @Test
    fun queueOrdering_andClearCompleted_preservesRelativeOrder() = runTest {
        val doc1 = db.documentDao().insertDocument(
            DocumentEntity(
                title = "Bài 1",
                sourceType = SourceType.PASTE,
                sourceRef = null,
                createdAt = 1L,
                lastOpenedAt = 1L,
                totalSentences = 3
            )
        )
        val doc2 = db.documentDao().insertDocument(
            DocumentEntity(
                title = "Bài 2",
                sourceType = SourceType.WEB,
                sourceRef = "https://example.com/2",
                createdAt = 2L,
                lastOpenedAt = 2L,
                totalSentences = 4
            )
        )
        val doc3 = db.documentDao().insertDocument(
            DocumentEntity(
                title = "Bài 3",
                sourceType = SourceType.PDF,
                sourceRef = "doc3.pdf",
                createdAt = 3L,
                lastOpenedAt = 3L,
                totalSentences = 5
            )
        )

        db.queueDao().appendToQueue(doc1)
        db.queueDao().appendToQueue(doc2)
        db.queueDao().appendToQueue(doc3)
        // Appending duplicate should be idempotent
        db.queueDao().appendToQueue(doc2)

        val initial = db.queueDao().getQueueOrdered()
        assertEquals(listOf(doc1, doc2, doc3), initial.map { it.document.id })

        // Swap first and second queue items -> [doc2, doc1, doc3]
        db.queueDao().swapPositions(initial[0].item.id, initial[1].item.id)
        val afterSwap = db.queueDao().getQueueOrdered()
        assertEquals(listOf(doc2, doc1, doc3), afterSwap.map { it.document.id })

        // Mark doc1 completed and clear completed -> [doc2, doc3]
        db.documentDao().markCompleted(doc1, true)
        db.queueDao().clearCompleted()

        val afterClear = db.queueDao().getQueueOrdered()
        assertEquals(listOf(doc2, doc3), afterClear.map { it.document.id })

        // Also sanity-check DictionaryDao ordering
        db.dictionaryDao().upsertRule(
            PronunciationRuleEntity(pattern = "AI", replacement = "ây ai", sortOrder = 2)
        )
        db.dictionaryDao().upsertRule(
            PronunciationRuleEntity(pattern = "TTS", replacement = "ti ti ét", sortOrder = 1)
        )
        assertEquals(listOf("TTS", "AI"), db.dictionaryDao().getEnabledRulesOrdered().map { it.pattern })
    }

    @Test
    fun settingsRepository_defaultsMatchSpec_andUpdatesPersist() = runTest {
        val dataStore = PreferenceDataStoreFactory.create(
            scope = dsScope,
            produceFile = { tempFolder.newFile("test_settings.preferences_pb") }
        )
        val repo = SettingsRepository(dataStore)

        val defaults = repo.settings.first()
        assertEquals(EngineId.ANDROID_TTS, defaults.defaultEngine)
        assertNull(defaults.defaultAndroidVoice)
        assertEquals("Ái Hân", defaults.defaultVieNeuVoice)
        assertEquals(1.0f, defaults.speechSpeed, 0.001f)
        assertEquals(VieNeuQuality.FAST_8, defaults.vieNeuQuality)
        assertEquals(8, defaults.vieNeuQuality.steps)
        assertEquals(-1.0f, defaults.vieNeuQuality.sway, 0.001f)
        assertEquals(CleanupOptions(true, true, true, true), defaults.cleanup)

        repo.setDefaultEngine(EngineId.VIENEU_NANO)
        repo.setDefaultAndroidVoice("vi-vn-voice")
        repo.setDefaultVieNeuVoice("Tùng")
        repo.setVieNeuQuality(VieNeuQuality.QUALITY_16)
        repo.setCleanupOptions(
            CleanupOptions(
                stripUrls = false,
                unwrapLines = true,
                stripPdfHeadersFooters = false,
                stripControlChars = true
            )
        )

        repo.setSpeechSpeed(5.0f)
        assertEquals(3.0f, repo.settings.first().speechSpeed, 0.001f)

        repo.setSpeechSpeed(0.1f)
        assertEquals(0.5f, repo.settings.first().speechSpeed, 0.001f)

        repo.setSpeechSpeed(1.5f)

        val updated = repo.settings.first()
        assertEquals(EngineId.VIENEU_NANO, updated.defaultEngine)
        assertEquals("vi-vn-voice", updated.defaultAndroidVoice)
        assertEquals("Tùng", updated.defaultVieNeuVoice)
        assertEquals(1.5f, updated.speechSpeed, 0.001f)
        assertEquals(VieNeuQuality.QUALITY_16, updated.vieNeuQuality)
        assertEquals(16, updated.vieNeuQuality.steps)
        assertEquals(0.0f, updated.vieNeuQuality.sway, 0.001f)
        assertEquals(
            CleanupOptions(
                stripUrls = false,
                unwrapLines = true,
                stripPdfHeadersFooters = false,
                stripControlChars = true
            ),
            updated.cleanup
        )
    }

    @Test
    fun migration1To2_backfillsTotalCharsGlobalIndexAndWholeWordWithoutDataLoss() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = tempFolder.newFile("migration_v1_to_v2.db")

        val v1Helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `documents` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "`title` TEXT NOT NULL, `sourceType` TEXT NOT NULL, `sourceRef` TEXT, " +
                                "`createdAt` INTEGER NOT NULL, `lastOpenedAt` INTEGER NOT NULL, " +
                                "`currentChapterIndex` INTEGER NOT NULL, `currentSentenceIndex` INTEGER NOT NULL, " +
                                "`totalSentences` INTEGER NOT NULL, `isCompleted` INTEGER NOT NULL, " +
                                "`preferredEngineId` TEXT, `preferredVoiceId` TEXT)"
                        )
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `chapters` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "`documentId` INTEGER NOT NULL, `chapterIndex` INTEGER NOT NULL, " +
                                "`title` TEXT NOT NULL, `sentenceCount` INTEGER NOT NULL, " +
                                "FOREIGN KEY(`documentId`) REFERENCES `documents`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_chapters_documentId` ON `chapters` (`documentId`)")
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `sentences` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "`documentId` INTEGER NOT NULL, `chapterIndex` INTEGER NOT NULL, " +
                                "`sentenceIndex` INTEGER NOT NULL, `paragraphIndex` INTEGER NOT NULL, `text` TEXT NOT NULL, " +
                                "FOREIGN KEY(`documentId`) REFERENCES `documents`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                        )
                        db.execSQL("CREATE INDEX IF NOT EXISTS `index_sentences_documentId_chapterIndex_sentenceIndex` ON `sentences` (`documentId`, `chapterIndex`, `sentenceIndex`)")
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `queue_items` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "`documentId` INTEGER NOT NULL, `position` INTEGER NOT NULL, " +
                                "FOREIGN KEY(`documentId`) REFERENCES `documents`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE)"
                        )
                        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_queue_items_documentId` ON `queue_items` (`documentId`)")
                        db.execSQL(
                            "CREATE TABLE IF NOT EXISTS `pronunciation_rules` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "`pattern` TEXT NOT NULL, `replacement` TEXT NOT NULL, `isRegex` INTEGER NOT NULL, " +
                                "`ignoreCase` INTEGER NOT NULL, `isEnabled` INTEGER NOT NULL, `sortOrder` INTEGER NOT NULL)"
                        )
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        v1Helper.writableDatabase.use { sqlDb ->
            sqlDb.execSQL(
                "INSERT INTO documents (id, title, sourceType, sourceRef, createdAt, lastOpenedAt, " +
                    "currentChapterIndex, currentSentenceIndex, totalSentences, isCompleted, preferredEngineId, preferredVoiceId) " +
                    "VALUES (1, 'Sách v1', 'TXT', NULL, 100, 200, 1, 1, 5, 0, NULL, NULL)"
            )
            sqlDb.execSQL("INSERT INTO chapters (documentId, chapterIndex, title, sentenceCount) VALUES (1, 0, 'C1', 2)")
            sqlDb.execSQL("INSERT INTO chapters (documentId, chapterIndex, title, sentenceCount) VALUES (1, 1, 'C2', 3)")
            sqlDb.execSQL("INSERT INTO sentences (documentId, chapterIndex, sentenceIndex, paragraphIndex, text) VALUES (1, 0, 0, 0, '12345')")
            sqlDb.execSQL("INSERT INTO sentences (documentId, chapterIndex, sentenceIndex, paragraphIndex, text) VALUES (1, 0, 1, 0, '12345')")
            sqlDb.execSQL("INSERT INTO sentences (documentId, chapterIndex, sentenceIndex, paragraphIndex, text) VALUES (1, 1, 0, 0, '12345')")
            sqlDb.execSQL("INSERT INTO sentences (documentId, chapterIndex, sentenceIndex, paragraphIndex, text) VALUES (1, 1, 1, 0, '12345')")
            sqlDb.execSQL("INSERT INTO sentences (documentId, chapterIndex, sentenceIndex, paragraphIndex, text) VALUES (1, 1, 2, 0, '12345')")
            sqlDb.execSQL(
                "INSERT INTO pronunciation_rules (pattern, replacement, isRegex, ignoreCase, isEnabled, sortOrder) " +
                    "VALUES ('TTS', 'ti ti ét', 0, 1, 1, 0)"
            )
        }
        v1Helper.close()

        val migratedDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            val doc = migratedDb.documentDao().getDocumentById(1L)!!
            assertEquals("Sách v1", doc.title)
            assertEquals(25, doc.totalChars)
            assertEquals(3, doc.currentGlobalSentenceIndex)

            val rules = migratedDb.dictionaryDao().getEnabledRulesOrdered()
            assertEquals(1, rules.size)
            assertEquals(false, rules[0].wholeWord)

            migratedDb.documentDao().renameDocument(1L, "Sách đã đổi tên")
            assertEquals("Sách đã đổi tên", migratedDb.documentDao().getDocumentById(1L)!!.title)

            migratedDb.documentDao().resetProgress(1L, 999L)
            val resetDoc = migratedDb.documentDao().getDocumentById(1L)!!
            assertEquals(0, resetDoc.currentChapterIndex)
            assertEquals(0, resetDoc.currentSentenceIndex)
            assertEquals(0, resetDoc.currentGlobalSentenceIndex)
            assertEquals(999L, resetDoc.lastOpenedAt)
        } finally {
            migratedDb.close()
        }
    }
}
