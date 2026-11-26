package com.local.ttsreader.data.db

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverters

@Database(
    entities = [
        DocumentEntity::class,
        ChapterEntity::class,
        SentenceEntity::class,
        QueueItemEntity::class,
        PronunciationRuleEntity::class
    ],
    version = 1,
    exportSchema = false
)
@TypeConverters(DbConverters::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun documentDao(): DocumentDao
    abstract fun queueDao(): QueueDao
    abstract fun dictionaryDao(): DictionaryDao
}
