package com.local.ttsreader.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        DocumentEntity::class,
        ChapterEntity::class,
        SentenceEntity::class,
        QueueItemEntity::class,
        PronunciationRuleEntity::class
    ],
    version = 2,
    exportSchema = false
)
@TypeConverters(DbConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun documentDao(): DocumentDao
    abstract fun queueDao(): QueueDao
    abstract fun dictionaryDao(): DictionaryDao

    companion object {
        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE documents ADD COLUMN totalChars INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE documents ADD COLUMN currentGlobalSentenceIndex INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE pronunciation_rules ADD COLUMN wholeWord INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "UPDATE documents SET totalChars = COALESCE(" +
                        "(SELECT SUM(LENGTH(text)) FROM sentences WHERE sentences.documentId = documents.id), 0)"
                )
                db.execSQL(
                    "UPDATE documents SET currentGlobalSentenceIndex = COALESCE(" +
                        "(SELECT SUM(sentenceCount) FROM chapters WHERE chapters.documentId = documents.id " +
                        "AND chapters.chapterIndex < documents.currentChapterIndex), 0) + currentSentenceIndex"
                )
            }
        }
    }
}
