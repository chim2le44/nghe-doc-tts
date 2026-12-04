package com.local.ttsreader.data.db

import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Relation
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

data class QueueItemWithDocument(
    @Embedded val item: QueueItemEntity,
    @Relation(parentColumn = "documentId", entityColumn = "id")
    val document: DocumentEntity
)

@Dao
interface DocumentDao {
    @Insert
    suspend fun insertDocument(doc: DocumentEntity): Long

    @Insert
    suspend fun insertChapters(chapters: List<ChapterEntity>)

    @Insert
    suspend fun insertSentences(sentences: List<SentenceEntity>)

    @Query("SELECT * FROM documents ORDER BY lastOpenedAt DESC, id DESC")
    fun observeAllDocuments(): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents WHERE id = :id")
    suspend fun getDocumentById(id: Long): DocumentEntity?

    @Query("SELECT * FROM chapters WHERE documentId = :documentId ORDER BY chapterIndex ASC")
    suspend fun getChapters(documentId: Long): List<ChapterEntity>

    @Query(
        "SELECT * FROM sentences WHERE documentId = :documentId AND chapterIndex = :chapterIndex " +
            "ORDER BY sentenceIndex ASC"
    )
    suspend fun getSentencesForChapter(documentId: Long, chapterIndex: Int): List<SentenceEntity>

    @Query(
        "UPDATE documents SET currentChapterIndex = :chapterIndex, " +
            "currentSentenceIndex = :sentenceIndex, lastOpenedAt = :lastOpenedAt WHERE id = :documentId"
    )
    suspend fun updateProgress(
        documentId: Long,
        chapterIndex: Int,
        sentenceIndex: Int,
        lastOpenedAt: Long
    )

    @Query(
        "UPDATE documents SET currentChapterIndex = :chapterIndex, " +
            "currentSentenceIndex = :sentenceIndex, " +
            "currentGlobalSentenceIndex = :globalSentenceIndex, " +
            "lastOpenedAt = :lastOpenedAt WHERE id = :documentId"
    )
    suspend fun updateProgressWithGlobal(
        documentId: Long,
        chapterIndex: Int,
        sentenceIndex: Int,
        globalSentenceIndex: Int,
        lastOpenedAt: Long
    )

    @Query("UPDATE documents SET title = :title WHERE id = :documentId")
    suspend fun renameDocument(documentId: Long, title: String)

    @Query(
        "UPDATE documents SET currentChapterIndex = 0, currentSentenceIndex = 0, " +
            "currentGlobalSentenceIndex = 0, isCompleted = 0, lastOpenedAt = :lastOpenedAt " +
            "WHERE id = :documentId"
    )
    suspend fun resetProgress(documentId: Long, lastOpenedAt: Long)

    @Query("SELECT * FROM documents WHERE isCompleted = 0 ORDER BY lastOpenedAt DESC, id DESC LIMIT 1")
    suspend fun getMostRecentActiveDocument(): DocumentEntity?

    @Query(
        "UPDATE documents SET preferredEngineId = :engineId, preferredVoiceId = :voiceId " +
            "WHERE id = :documentId"
    )
    suspend fun updatePreferredVoice(documentId: Long, engineId: EngineId?, voiceId: String?)

    @Query("UPDATE documents SET isCompleted = :completed WHERE id = :documentId")
    suspend fun markCompleted(documentId: Long, completed: Boolean)

    @Query("DELETE FROM documents WHERE id = :documentId")
    suspend fun deleteDocument(documentId: Long)
}

@Dao
interface QueueDao {
    @Transaction
    @Query("SELECT * FROM queue_items ORDER BY position ASC, id ASC")
    fun observeQueueWithDocuments(): Flow<List<QueueItemWithDocument>>

    @Transaction
    @Query("SELECT * FROM queue_items ORDER BY position ASC, id ASC")
    suspend fun getQueueOrdered(): List<QueueItemWithDocument>

    @Query("SELECT * FROM queue_items WHERE documentId = :documentId LIMIT 1")
    suspend fun getItemByDocumentId(documentId: Long): QueueItemEntity?

    @Query("SELECT * FROM queue_items WHERE id = :id LIMIT 1")
    suspend fun getItemById(id: Long): QueueItemEntity?

    @Query("SELECT MAX(position) FROM queue_items")
    suspend fun getMaxPosition(): Int?

    @Insert
    suspend fun insertItem(item: QueueItemEntity): Long

    @Query("UPDATE queue_items SET position = :position WHERE id = :id")
    suspend fun updatePosition(id: Long, position: Int)

    @Transaction
    suspend fun appendToQueue(documentId: Long) {
        if (getItemByDocumentId(documentId) != null) return
        val nextPosition = (getMaxPosition() ?: -1) + 1
        insertItem(QueueItemEntity(documentId = documentId, position = nextPosition))
    }

    @Query("DELETE FROM queue_items WHERE documentId = :documentId")
    suspend fun removeFromQueue(documentId: Long)

    @Transaction
    suspend fun swapPositions(firstId: Long, secondId: Long) {
        if (firstId == secondId) return
        val first = getItemById(firstId) ?: return
        val second = getItemById(secondId) ?: return
        updatePosition(first.id, second.position)
        updatePosition(second.id, first.position)
    }

    @Query("DELETE FROM queue_items WHERE documentId IN (SELECT id FROM documents WHERE isCompleted = 1)")
    suspend fun clearCompleted()
}

@Dao
interface DictionaryDao {
    @Query("SELECT * FROM pronunciation_rules ORDER BY sortOrder ASC, id ASC")
    fun observeAllRules(): Flow<List<PronunciationRuleEntity>>

    @Query("SELECT * FROM pronunciation_rules WHERE isEnabled = 1 ORDER BY sortOrder ASC, id ASC")
    suspend fun getEnabledRulesOrdered(): List<PronunciationRuleEntity>

    @Upsert
    suspend fun upsertRule(rule: PronunciationRuleEntity): Long

    @Query("DELETE FROM pronunciation_rules WHERE id = :ruleId")
    suspend fun deleteRule(ruleId: Long)

    @Query("DELETE FROM pronunciation_rules")
    suspend fun deleteAllRules()

    @Insert
    suspend fun insertRules(rules: List<PronunciationRuleEntity>)

    @Transaction
    suspend fun replaceAllRules(rules: List<PronunciationRuleEntity>) {
        deleteAllRules()
        insertRules(rules)
    }
}
