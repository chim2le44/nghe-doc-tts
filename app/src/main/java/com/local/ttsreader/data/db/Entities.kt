package com.local.ttsreader.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.TypeConverter

enum class SourceType { PASTE, PROCESS_TEXT, WEB, TXT, EPUB, PDF }

enum class EngineId { ANDROID_TTS, PIPER_VITS }

class DbConverters {
    @TypeConverter
    fun fromSourceType(value: SourceType): String = value.name

    @TypeConverter
    fun toSourceType(value: String): SourceType = SourceType.valueOf(value)

    @TypeConverter
    fun fromEngineId(value: EngineId?): String? = value?.name

    @TypeConverter
    fun toEngineId(value: String?): EngineId? = value?.let {
        runCatching { EngineId.valueOf(it) }.getOrElse { EngineId.PIPER_VITS }
    }
}

@Entity(tableName = "documents")
data class DocumentEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val sourceType: SourceType,
    val sourceRef: String?,
    val createdAt: Long,
    val lastOpenedAt: Long,
    val currentChapterIndex: Int = 0,
    val currentSentenceIndex: Int = 0,
    val totalSentences: Int,
    val isCompleted: Boolean = false,
    val preferredEngineId: EngineId? = null,
    val preferredVoiceId: String? = null,
    val totalChars: Int = 0,
    val currentGlobalSentenceIndex: Int = 0
)

@Entity(
    tableName = "chapters",
    foreignKeys = [
        ForeignKey(
            entity = DocumentEntity::class,
            parentColumns = ["id"],
            childColumns = ["documentId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["documentId"])]
)
data class ChapterEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val documentId: Long,
    val chapterIndex: Int,
    val title: String,
    val sentenceCount: Int
)

@Entity(
    tableName = "sentences",
    foreignKeys = [
        ForeignKey(
            entity = DocumentEntity::class,
            parentColumns = ["id"],
            childColumns = ["documentId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["documentId", "chapterIndex", "sentenceIndex"])]
)
data class SentenceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val documentId: Long,
    val chapterIndex: Int,
    val sentenceIndex: Int,
    val paragraphIndex: Int,
    val text: String
)

@Entity(
    tableName = "queue_items",
    foreignKeys = [
        ForeignKey(
            entity = DocumentEntity::class,
            parentColumns = ["id"],
            childColumns = ["documentId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index(value = ["documentId"], unique = true)]
)
data class QueueItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val documentId: Long,
    val position: Int
)

@Entity(tableName = "pronunciation_rules")
data class PronunciationRuleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val pattern: String,
    val replacement: String,
    val isRegex: Boolean = false,
    val ignoreCase: Boolean = true,
    val isEnabled: Boolean = true,
    val sortOrder: Int = 0,
    val wholeWord: Boolean = false
)
